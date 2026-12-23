/*
 * actions.c — unsync + delete-everywhere implementations.
 *
 * Both flow from phone long-press JSONL writes (unsync-phone-*.jsonl /
 * delete-phone-*.jsonl) ingested by the existing phone-stats path, OR from
 * the manual `nocturned unsync <sha>` / `nocturned delete <sha>` CLIs for
 * testing without the phone in the loop.
 *
 * unsync_track:
 *   - Clear pin (UPDATE pins SET pinned=0 WHERE id=?)
 *   - Insert unsync_overrides row (sha, until=NULL, added_at=now)
 *   - resolver.c reads unsync_overrides, demotes regardless of bucket
 *   - rotate.c (transcode-mode demote) deletes resident/<rel>.opus, archive
 *     untouched, residency_state.location='archive'
 *   - All stats survive (likes/plays/pins-history); re-pinning restores
 *
 * delete_track_everywhere:
 *   - Read tracks.path (archive) and residency_state.transcode_path (resident)
 *   - unlink both files (ENOENT is fine)
 *   - INSERT INTO track_blacklist (sha, reason='didnt_like', added_at)
 *   - DELETE FROM tracks WHERE sha256=? — cascades plays/residency_state/
 *     manifest_current/weekly_discovery_picks (ON DELETE CASCADE) and clears
 *     the no-FK companions pins/likes/unsync_overrides via the AFTER DELETE
 *     trigger added in schema v8. Without that cleanup a deleted-while-pinned
 *     track left a stale pins.pinned=1 row the phone treated as pinned
 *     forever (orphan-pin bug, 2026-06-13). The trigger covers every delete
 *     path — this CLI/ingest action AND the scan unseen-sweep/re-hash deletes.
 *   - scan.c on next walk refuses to insert a row for any blacklisted sha,
 *     so re-imports (e.g. streamrip re-running the same Spotify CSV) skip
 *   - When that was the album's last audio, its cover and the emptied album
 *     and artist folders go too. Nothing else would ever remove them.
 *     library_files owns the files; this module owns the rows.
 *   - The beets row is not touched: nocturned knows nothing about beets.
 *     music-import runs music-prune-orphans before each import.
 *
 * There are no album-level actions. The phone's album id is a hash of the
 * album artist and title that the daemon does not store, and a wrong match
 * would delete music. The phone sends one action per track instead.
 */

#define _GNU_SOURCE

#include "actions.h"
#include "db.h"
#include "library_files.h"
#include "track_repo.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <sqlite3.h>

static void iso_now_buf(char buf[40])
{
    time_t now = time(NULL);
    struct tm tm;
    gmtime_r(&now, &tm);
    strftime(buf, 40, "%Y-%m-%dT%H:%M:%SZ", &tm);
}

int unsync_track(struct nocturne_db *db, const char *sha, long long ts_ms,
                 struct action_stats *out)
{
    if (!db || !sha || !out) return -1;
    struct sqlite3 *raw = db_handle(db);
    if (!raw) return -1;
    char iso[40]; iso_now_buf(iso);

    /* Clear any pin, and record when: a pin event older than this unsync that
     * is only ingested later must not bring the track back. */
    {
        sqlite3_stmt *st = NULL;
        int ok = sqlite3_prepare_v2(raw,
            "INSERT INTO pins (unit, id, pinned, updated_at, ts) "
            "SELECT 'track', sha256, 0, ?2, ?3 FROM tracks WHERE sha256=?1 "
            "ON CONFLICT(unit, id) DO UPDATE SET pinned=0, "
            "  updated_at=excluded.updated_at, ts=MAX(pins.ts, excluded.ts)",
            -1, &st, NULL) == SQLITE_OK;
        if (ok) {
            sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
            sqlite3_bind_text(st, 2, iso, -1, SQLITE_TRANSIENT);
            sqlite3_bind_int64(st, 3, ts_ms);
            ok = sqlite3_step(st) == SQLITE_DONE;
        }
        sqlite3_finalize(st);
        if (!ok) { out->errors++; return -1; }
    }
    /* Add the override. */
    {
        sqlite3_stmt *st = NULL;
        sqlite3_prepare_v2(raw,
            "INSERT INTO unsync_overrides (sha256, until, added_at) "
            "VALUES (?, NULL, ?) "
            /* A plain unsync has no end, also when a timed rest was running. */
            "ON CONFLICT(sha256) DO UPDATE SET until=excluded.until, "
            "  added_at=excluded.added_at",
            -1, &st, NULL);
        sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(st, 2, iso, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(st) != SQLITE_DONE) { sqlite3_finalize(st); out->errors++; return -1; }
        sqlite3_finalize(st);
    }
    out->touched++;
    return 0;
}

/* Blacklist + tracks-row delete as one atomic unit. SAVEPOINT (not
 * BEGIN) so it nests safely: this runs bare from the `delete` CLI but
 * already inside ingest's BEGIN IMMEDIATE when driven by phone JSONL.
 * Blacklist FIRST so a racing scan tick can't re-add the sha in the gap
 * between delete and commit.
 *
 * The DELETE FROM tracks fans out automatically: plays/residency_state/
 * manifest_current/weekly_discovery_picks via ON DELETE CASCADE, and the
 * no-FK companions pins/likes/unsync_overrides via the AFTER DELETE
 * trigger trg_tracks_after_delete_cleanup (schema v8) — same statement,
 * same transaction, so no orphan rows survive regardless of call path. */
static int blacklist_and_forget(struct nocturne_db *db, const char *sha, void *ctx)
{
    struct action_stats *out = ctx;
    struct sqlite3 *raw = db_handle(db);
    char iso[40]; iso_now_buf(iso);

    if (sqlite3_exec(raw, "SAVEPOINT del_track", NULL, NULL, NULL) != SQLITE_OK) {
        out->errors++; return -1;
    }
    int failed = 0;

    sqlite3_stmt *st = NULL;
    sqlite3_prepare_v2(raw,
        "INSERT INTO track_blacklist (sha256, reason, added_at) "
        "VALUES (?, 'didnt_like', ?) "
        "ON CONFLICT(sha256) DO UPDATE SET added_at=excluded.added_at",
        -1, &st, NULL);
    sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(st, 2, iso, -1, SQLITE_TRANSIENT);
    if (sqlite3_step(st) != SQLITE_DONE) failed = 1;
    sqlite3_finalize(st);

    if (!failed) {
        st = NULL;
        sqlite3_prepare_v2(raw, "DELETE FROM tracks WHERE sha256=?", -1, &st, NULL);
        sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(st) != SQLITE_DONE) failed = 1;
        sqlite3_finalize(st);
    }

    if (failed) {
        sqlite3_exec(raw, "ROLLBACK TO del_track", NULL, NULL, NULL);
        sqlite3_exec(raw, "RELEASE del_track", NULL, NULL, NULL);
        out->errors++; return -1;
    }
    sqlite3_exec(raw, "RELEASE del_track", NULL, NULL, NULL);
    return 0;
}

int delete_track_everywhere(struct nocturne_db *db, const char *sha,
                            struct action_stats *out)
{
    if (!db || !sha || !out) return -1;
    if (!db_handle(db)) return -1;
    int rc = library_files_remove_track(db, sha, blacklist_and_forget, out, out);
    if (rc != 0) return rc;
    out->touched++;
    return 0;
}
