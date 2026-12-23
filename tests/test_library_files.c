/*
 * test_library_files.c — a track's footprint on disk, through the
 * library_files interface, on a throwaway library root.
 *
 *   1. move: archive → resident links covers and records the row; back again.
 *   2. move: EXDEV falls back to copy + unlink.
 *   3. move: a crash after the unlink (DB still says archive/) converges.
 *   4. promote begin/end: records the transcode and links covers; a second
 *      begin finds the copy and end reports already-applied, keeping gain.
 *   5. promote end with a failed encode removes the partial output.
 *   6. demote: transcode removed, row cleared, archive untouched.
 *   7. relocate: a renamed archive source drags its transcode along.
 *   8. tidy: orphan transcodes go (transcode mode only), sidecar-only folders
 *      are pruned, folders holding anything else stay, covers are backfilled.
 *   9. remove_track: files go, forget runs, the last track's cover and
 *      emptied folders go; a sibling keeps the album; a failed forget keeps
 *      the folder.
 */

#define _GNU_SOURCE

#include <errno.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <sqlite3.h>

#include "actions.h"
#include "db.h"
#include "library_files.h"
#include "rotate.h"
#include "runner.h"
#include "transcode.h"

#define SHA_A "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
#define SHA_B "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
#define ISO   "2026-12-05T00:00:00Z"

struct lib { char root[128]; char dbp[160]; struct nocturne_db *db; };

static void lib_open(struct lib *l)
{
    snprintf(l->root, sizeof(l->root), "/tmp/nocturne-lf-XXXXXX");
    if (!mkdtemp(l->root)) l->root[0] = '\0';
    snprintf(l->dbp, sizeof(l->dbp), "%s/db", l->root);
    l->db = db_open(l->dbp, NULL, NULL);
}

static void lib_close(struct lib *l)
{
    db_close(l->db);
    char cmd[256];
    snprintf(cmd, sizeof(cmd), "rm -rf -- %s", l->root);
    if (strncmp(l->root, "/tmp/", 5) == 0 && system(cmd) != 0) { /* best-effort */ }
}

static void path_of(char *out, size_t cap, const struct lib *l, const char *rel)
{
    snprintf(out, cap, "%s/%s", l->root, rel);
}

static void touch(const struct lib *l, const char *rel, const char *content)
{
    char path[512];
    path_of(path, sizeof(path), l, rel);
    for (char *c = path + strlen(l->root) + 1; *c; c++) {
        if (*c != '/') continue;
        *c = '\0'; mkdir(path, 0755); *c = '/';
    }
    FILE *f = fopen(path, "wb");
    if (f) { fputs(content, f); fclose(f); }
}

static int exists(const struct lib *l, const char *rel)
{
    char path[512]; struct stat st;
    path_of(path, sizeof(path), l, rel);
    return lstat(path, &st) == 0;
}

static void sql(const struct lib *l, const char *q)
{
    sqlite3_exec(db_handle(l->db), q, NULL, NULL, NULL);
}

static void seed_track(const struct lib *l, const char *sha, const char *rel)
{
    char path[512], q[1024];
    path_of(path, sizeof(path), l, rel);
    snprintf(q, sizeof(q),
        "INSERT INTO tracks (sha256, path, mtime_ns, size_bytes, tags_status, "
        "date_added, last_seen_at) VALUES ('%s', '%s', 0, 7, 'ok', '%s', '%s')",
        sha, path, ISO, ISO);
    sql(l, q);
}

static void seed_transcode(const struct lib *l, const char *sha, const char *rel)
{
    char path[512], q[1024];
    path_of(path, sizeof(path), l, rel);
    snprintf(q, sizeof(q),
        "INSERT INTO residency_state (sha256, location, updated_at, "
        "transcode_path, transcode_size_bytes, transcode_format, transcode_gain_db) "
        "VALUES ('%s', 'resident', '%s', '%s', 4, 'opus', -3.5)", sha, ISO, path);
    sql(l, q);
}

/* One TEXT column of one row, or NULL. Caller frees. */
static char *query_text(const struct lib *l, const char *q, const char *sha)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(db_handle(l->db), q, -1, &st, NULL) != SQLITE_OK) return NULL;
    sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
    char *out = NULL;
    if (sqlite3_step(st) == SQLITE_ROW && sqlite3_column_text(st, 0))
        out = strdup((const char *) sqlite3_column_text(st, 0));
    sqlite3_finalize(st);
    return out;
}

static int text_is(const struct lib *l, const char *q, const char *sha,
                   const char *want_rel)
{
    char *got = query_text(l, q, sha);
    int ok;
    if (!want_rel) {
        ok = (got == NULL);
    } else {
        char want[512];
        path_of(want, sizeof(want), l, want_rel);
        ok = got && (strcmp(got, want) == 0 || strcmp(got, want_rel) == 0);
    }
    free(got);
    return ok;
}

#define LOCATION  "SELECT location FROM residency_state WHERE sha256=?"
#define TPATH     "SELECT transcode_path FROM residency_state WHERE sha256=?"
#define TRACKPATH "SELECT path FROM tracks WHERE sha256=?"

static int g_exdev = 0;
static int link_exdev(const char *o, const char *n)
{
    (void) o; (void) n;
    g_exdev++;
    errno = EXDEV;
    return -1;
}

static void test_move_round_trip(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    touch(&l, "archive/Art/Alb/cover.jpg", "art");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");

    struct rotate_stats s = {0};
    int rc = library_files_move(l.db, l.root, SHA_A, 1, ISO, &s);
    expect(rc == 0 && s.errors == 0, "move: promote succeeds");
    expect(exists(&l, "resident/Art/Alb/01.flac"), "move: original now under resident/");
    expect(!exists(&l, "archive/Art/Alb/01.flac"), "move: archive copy gone");
    expect(exists(&l, "resident/Art/Alb/cover.jpg"), "move: promote links the album cover");
    expect(text_is(&l, TRACKPATH, SHA_A, "resident/Art/Alb/01.flac"), "move: tracks.path follows");
    expect(text_is(&l, LOCATION, SHA_A, "resident"), "move: row says resident");

    char *copy = library_files_resident_copy(l.db, SHA_A, 0);
    char want[512]; path_of(want, sizeof(want), &l, "resident/Art/Alb/01.flac");
    expect(copy && !strcmp(copy, want), "resident_copy: tracks.path without transcoding");
    free(copy);

    rc = library_files_move(l.db, l.root, SHA_A, 0, ISO, &s);
    expect(rc == 0 && s.errors == 0, "move: demote succeeds");
    expect(exists(&l, "archive/Art/Alb/01.flac"), "move: original back in archive/");
    expect(!exists(&l, "resident/Art/Alb/01.flac"), "move: resident copy gone");
    expect(text_is(&l, LOCATION, SHA_A, "archive"), "move: row says archive");
    lib_close(&l);
}

static void test_move_exdev(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    g_exdev = 0;
    library_files_set_link_fn_for_testing(link_exdev);
    struct rotate_stats s = {0};
    int rc = library_files_move(l.db, l.root, SHA_A, 1, ISO, &s);
    library_files_set_link_fn_for_testing(NULL);
    expect(rc == 0 && g_exdev == 1, "move: EXDEV tried link once");
    expect(s.fallback_copies == 1, "move: EXDEV counted as a fallback copy");
    expect(exists(&l, "resident/Art/Alb/01.flac") && !exists(&l, "archive/Art/Alb/01.flac"),
           "move: EXDEV copy + unlink lands the file");
    lib_close(&l);
}

static void test_move_converges_after_crash(void)
{
    struct lib l; lib_open(&l);
    /* Crash after the unlink, before the row update: the file is already
     * in resident/ and tracks.path says so too, but the row says archive. */
    touch(&l, "resident/Art/Alb/01.flac", "audio");
    seed_track(&l, SHA_A, "resident/Art/Alb/01.flac");
    struct rotate_stats s = {0};
    int rc = library_files_move(l.db, l.root, SHA_A, 1, ISO, &s);
    expect(rc == 1 && s.already_applied == 1, "move: already-applied is detected");
    expect(text_is(&l, LOCATION, SHA_A, "resident"), "move: row catches up");
    lib_close(&l);
}

static void test_promote(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    touch(&l, "archive/Art/Alb/folder.png", "art");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    struct transcode_cfg tc = { .enabled = true, .format = "opus", .bitrate_kbps = 128 };

    struct rotate_stats s = {0};
    struct library_files_promote p;
    int rc = library_files_promote_begin(l.db, l.root, SHA_A, &tc, &p, &s);
    char want[512]; path_of(want, sizeof(want), &l, "resident/Art/Alb/01.opus");
    expect(rc == 0 && p.transcode_path && !strcmp(p.transcode_path, want),
           "promote: derives resident/<rel>.opus");
    expect(!p.already, "promote: nothing on disk yet");
    touch(&l, "resident/Art/Alb/01.opus", "enc");   /* the caller's encode */
    struct transcode_result lvl = { .gain_db = -2.0, .source_lufs = -16.0 };
    rc = library_files_promote_end(l.db, &p, &tc, 0, &lvl, ISO, &s);
    expect(rc == 0 && s.errors == 0, "promote: end records the copy");
    expect(text_is(&l, TPATH, SHA_A, "resident/Art/Alb/01.opus"), "promote: row has transcode_path");
    expect(text_is(&l, LOCATION, SHA_A, "resident"), "promote: row says resident");
    expect(exists(&l, "resident/Art/Alb/folder.png"), "promote: links the album cover");
    expect(exists(&l, "archive/Art/Alb/01.flac"), "promote: archive source stays");

    rc = library_files_promote_begin(l.db, l.root, SHA_A, &tc, &p, &s);
    expect(rc == 0 && p.already, "promote: second begin finds the copy");
    rc = library_files_promote_end(l.db, &p, &tc, 0, NULL, ISO, &s);
    expect(rc == 1 && s.already_applied == 1, "promote: second end is already-applied");
    char *gain = query_text(&l, "SELECT transcode_gain_db FROM residency_state WHERE sha256=?", SHA_A);
    expect(gain && fabs(atof(gain) + 2.0) < 1e-9, "promote: already-applied keeps the recorded gain");
    free(gain);

    char *copy = library_files_resident_copy(l.db, SHA_A, 1);
    expect(copy && !strcmp(copy, want), "resident_copy: transcode_path with transcoding");
    free(copy);
    lib_close(&l);
}

static void test_promote_failed_encode(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    struct transcode_cfg tc = { .enabled = true, .format = "opus", .bitrate_kbps = 128 };
    struct rotate_stats s = {0};
    struct library_files_promote p;
    library_files_promote_begin(l.db, l.root, SHA_A, &tc, &p, &s);
    /* The source is not audio, so ffmpeg fails (or is not installed). */
    int enc = transcode_audio_atomic(p.archive_path, p.transcode_path, p.tmp_dir,
                                     p.sha, &tc, NULL);
    expect(enc != 0, "promote: encoding garbage fails");
    int rc = library_files_promote_end(l.db, &p, &tc, enc, NULL, ISO, &s);
    expect(rc == -1 && s.errors == 1, "promote: failed encode is an error");
    expect(!exists(&l, "resident/Art/Alb/01.opus"), "promote: no partial output in resident/");
    expect(!exists(&l, TRANSCODE_TMP_DIR "/" SHA_A ".opus"), "promote: no partial output left over");
    expect(text_is(&l, LOCATION, SHA_A, NULL), "promote: no row written");

    struct library_files_promote q;
    rc = library_files_promote_begin(l.db, l.root, SHA_B, &tc, &q, &s);
    expect(rc == -1 && s.errors == 2 && q.archive_path == NULL,
           "promote: unknown track fails begin");
    lib_close(&l);
}

static void test_demote(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    touch(&l, "resident/Art/Alb/01.opus", "enc");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    seed_transcode(&l, SHA_A, "resident/Art/Alb/01.opus");
    struct rotate_stats s = {0};
    int rc = library_files_demote(l.db, SHA_A, ISO, &s);
    expect(rc == 0 && s.errors == 0, "demote: succeeds");
    expect(!exists(&l, "resident/Art/Alb/01.opus"), "demote: transcode removed");
    expect(exists(&l, "archive/Art/Alb/01.flac"), "demote: archive untouched");
    expect(text_is(&l, LOCATION, SHA_A, "archive"), "demote: row says archive");
    expect(text_is(&l, TPATH, SHA_A, NULL), "demote: transcode_path cleared");
    lib_close(&l);
}

/* A file that cannot be unlinked: a directory in its place (works as root). */
static void test_demote_unlink_fails(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    touch(&l, "resident/Art/Alb/01.opus/x", "");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    seed_transcode(&l, SHA_A, "resident/Art/Alb/01.opus");
    struct rotate_stats s = {0};
    int rc = library_files_demote(l.db, SHA_A, ISO, &s);
    expect(rc == -1 && s.errors == 1, "demote: failed unlink is an error");
    expect(text_is(&l, TPATH, SHA_A, "resident/Art/Alb/01.opus"),
           "demote: failed unlink keeps the row for a retry");
    lib_close(&l);
}

/* 01.flac and 01.mp3 both derive resident/.../01.opus. */
static void test_same_stem(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "one");
    touch(&l, "archive/Art/Alb/01.mp3", "two");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    seed_track(&l, SHA_B, "archive/Art/Alb/01.mp3");
    struct transcode_cfg tc = { .enabled = true, .format = "opus", .bitrate_kbps = 128 };
    struct rotate_stats s = {0};
    struct library_files_promote a, b;
    library_files_promote_begin(l.db, l.root, SHA_A, &tc, &a, &s);
    library_files_promote_begin(l.db, l.root, SHA_B, &tc, &b, &s);
    char want[512]; path_of(want, sizeof(want), &l, "resident/Art/Alb/01.opus");
    expect(a.transcode_path && !strcmp(a.transcode_path, want), "same stem: lowest sha keeps the plain name");
    path_of(want, sizeof(want), &l, "resident/Art/Alb/01.bbbbbbbb.opus");
    expect(b.transcode_path && !strcmp(b.transcode_path, want), "same stem: the other gets its sha in the name");
    library_files_promote_free(&a);
    library_files_promote_free(&b);

    /* The state older versions left behind: both rows on one file. */
    touch(&l, "resident/Art/Alb/01.opus", "either");
    seed_transcode(&l, SHA_A, "resident/Art/Alb/01.opus");
    seed_transcode(&l, SHA_B, "resident/Art/Alb/01.opus");
    expect(library_files_transcode_shared(l.db, SHA_A) && library_files_transcode_shared(l.db, SHA_B),
           "same stem: a shared file is noticed");
    library_files_promote_begin(l.db, l.root, SHA_A, &tc, &a, &s);
    expect(!a.already, "same stem: a shared file is encoded again, not adopted");
    library_files_promote_free(&a);
    library_files_demote(l.db, SHA_B, ISO, &s);
    expect(exists(&l, "resident/Art/Alb/01.opus"), "same stem: demote leaves the file the other row uses");
    library_files_relocate(l.db, l.root, SHA_A, ISO, &s);
    expect(s.relocated == 0 && s.errors == 0, "same stem: names are stable");

    /* A row whose new name is another track's copy must not adopt it. */
    sql(&l, "UPDATE residency_state SET transcode_path = replace(transcode_path, '01.opus', 'old.opus') "
            "WHERE sha256='" SHA_A "'");
    touch(&l, "resident/Art/Alb/old.opus", "a");
    touch(&l, "resident/Art/Alb/01.opus", "b");
    sql(&l, "UPDATE residency_state SET transcode_path = (SELECT replace(transcode_path, 'old.opus', '01.opus') "
            "FROM residency_state WHERE sha256='" SHA_A "') WHERE sha256='" SHA_B "'");
    library_files_relocate(l.db, l.root, SHA_A, ISO, &s);
    expect(exists(&l, "resident/Art/Alb/old.opus") &&
           text_is(&l, TPATH, SHA_A, "resident/Art/Alb/old.opus"),
           "relocate: another track's copy is not adopted");
    lib_close(&l);
}

/* Turning transcoding on: the sweep must know the originals in resident/. */
static void test_orphan_sweep_keeps_originals(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "resident/Art/Alb/01.m4a", "original");
    touch(&l, "resident/Art/Alb/02.opus", "leftover");
    seed_track(&l, SHA_A, "resident/Art/Alb/01.m4a");
    struct rotate_stats s = {0};
    library_files_tidy(l.db, l.root, 1, &s);
    expect(exists(&l, "resident/Art/Alb/01.m4a"), "tidy: an original in resident/ is never an orphan");
    expect(!exists(&l, "resident/Art/Alb/02.opus") && s.orphans_removed == 1, "tidy: real orphans still go");
    lib_close(&l);
}

static void test_relocate(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Erra/Alb/01.flac", "audio");
    touch(&l, "archive/Erra/Alb/cover.jpg", "art");
    touch(&l, "resident/ERRA/Alb/01.opus", "enc");
    seed_track(&l, SHA_A, "archive/Erra/Alb/01.flac");
    seed_transcode(&l, SHA_A, "resident/ERRA/Alb/01.opus");
    struct rotate_stats s = {0};
    library_files_relocate(l.db, l.root, SHA_A, ISO, &s);
    expect(s.relocated == 1 && s.errors == 0, "relocate: counted once");
    expect(exists(&l, "resident/Erra/Alb/01.opus"), "relocate: transcode at the new path");
    expect(!exists(&l, "resident/ERRA/Alb/01.opus"), "relocate: old path empty");
    expect(text_is(&l, TPATH, SHA_A, "resident/Erra/Alb/01.opus"), "relocate: row follows");
    expect(exists(&l, "resident/Erra/Alb/cover.jpg"), "relocate: cover re-linked");
    library_files_relocate(l.db, l.root, SHA_A, ISO, &s);
    expect(s.relocated == 1, "relocate: idempotent");
    lib_close(&l);
}

static void test_tidy(void)
{
    struct lib l; lib_open(&l);
    /* Live resident track whose cover never got linked. */
    touch(&l, "archive/Live/Alb/01.flac", "audio");
    touch(&l, "archive/Live/Alb/cover.jpg", "art");
    touch(&l, "resident/Live/Alb/01.opus", "enc");
    seed_track(&l, SHA_A, "archive/Live/Alb/01.flac");
    seed_transcode(&l, SHA_A, "resident/Live/Alb/01.opus");
    /* Folder left with only a cover. */
    touch(&l, "resident/Gone/Alb/cover.jpg", "art");
    /* Folder holding something we do not know. */
    touch(&l, "resident/Keep/Alb/notes.txt", "x");
    /* Orphan transcode, and a dot-file next to it. */
    touch(&l, "resident/Orphan/Alb/01.opus", "enc");
    touch(&l, "resident/Orphan/Alb/.stignore-tmp", "x");

    struct rotate_stats s = {0};
    library_files_tidy(l.db, l.root, 0, &s);
    expect(s.orphans_removed == 0 && exists(&l, "resident/Orphan/Alb/01.opus"),
           "tidy: no orphan sweep without transcoding");

    library_files_tidy(l.db, l.root, 1, &s);
    expect(s.orphans_removed == 1 && !exists(&l, "resident/Orphan/Alb/01.opus"),
           "tidy: unreferenced transcode removed");
    expect(exists(&l, "resident/Orphan/Alb/.stignore-tmp"), "tidy: dot-files kept");
    expect(!exists(&l, "resident/Gone"), "tidy: sidecar-only folders pruned");
    expect(exists(&l, "resident/Keep/Alb/notes.txt"), "tidy: unknown files keep their folder");
    expect(exists(&l, "resident/Live/Alb/01.opus"), "tidy: referenced transcode stays");
    expect(exists(&l, "resident/Live/Alb/cover.jpg"), "tidy: missing cover backfilled");
    expect(exists(&l, "resident"), "tidy: resident/ itself stays");
    expect(s.errors == 0, "tidy: never counts errors");
    lib_close(&l);
}

static int g_forget_calls = 0;
static int forget_ok(struct nocturne_db *db, const char *sha, void *ctx)
{
    (void) ctx;
    g_forget_calls++;
    char q[256];
    snprintf(q, sizeof(q), "DELETE FROM tracks WHERE sha256='%s'", sha);
    return sqlite3_exec(db_handle(db), q, NULL, NULL, NULL) == SQLITE_OK ? 0 : -1;
}
static int forget_fails(struct nocturne_db *db, const char *sha, void *ctx)
{
    (void) db; (void) sha; (void) ctx;
    g_forget_calls++;
    return -1;
}

static void test_remove_track(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/.keep", "");
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    touch(&l, "archive/Art/Alb/02.flac", "audio");
    touch(&l, "archive/Art/Alb/cover.jpg", "art");
    touch(&l, "resident/Art/Alb/01.opus", "enc");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    seed_track(&l, SHA_B, "archive/Art/Alb/02.flac");
    seed_transcode(&l, SHA_A, "resident/Art/Alb/01.opus");

    struct action_stats a = {0};
    g_forget_calls = 0;
    int rc = library_files_remove_track(l.db, SHA_A, forget_ok, NULL, &a);
    expect(rc == 0 && g_forget_calls == 1, "remove: forget runs once");
    expect(a.files_removed == 2 && a.bytes_freed == 7 && a.errors == 0,
           "remove: archive + transcode counted");
    expect(!exists(&l, "archive/Art/Alb/01.flac") && !exists(&l, "resident/Art/Alb/01.opus"),
           "remove: both files gone");
    expect(exists(&l, "archive/Art/Alb/cover.jpg"), "remove: sibling keeps the album cover");

    rc = library_files_remove_track(l.db, SHA_B, forget_fails, NULL, &a);
    expect(rc == -1, "remove: forget's failure is returned");
    expect(!exists(&l, "archive/Art/Alb/02.flac"), "remove: files go before forget");
    expect(exists(&l, "archive/Art/Alb/cover.jpg"), "remove: failed forget keeps the folder");

    /* Same album, forget succeeds this time: last track takes the folder. */
    seed_track(&l, SHA_A, "archive/Art/Alb/03.flac");
    touch(&l, "archive/Art/Alb/03.flac", "audio");
    sql(&l, "DELETE FROM tracks WHERE sha256='" SHA_B "'");
    rc = library_files_remove_track(l.db, SHA_A, forget_ok, NULL, &a);
    expect(rc == 0 && !exists(&l, "archive/Art/Alb"), "remove: last track takes cover + album folder");
    expect(!exists(&l, "archive/Art"), "remove: emptied artist folder goes");
    expect(exists(&l, "archive"), "remove: archive/ itself stays");
    lib_close(&l);
}

static void test_remove_track_unlink_fails(void)
{
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac/x", "");
    touch(&l, "resident/Art/Alb/01.opus", "enc");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    seed_transcode(&l, SHA_A, "resident/Art/Alb/01.opus");
    struct action_stats a = {0};
    g_forget_calls = 0;
    int rc = library_files_remove_track(l.db, SHA_A, forget_ok, NULL, &a);
    expect(rc == -1 && a.errors == 1 && g_forget_calls == 0,
           "remove: a file that stays is not forgotten");
    lib_close(&l);
}

static void test_remove_track_resident_twin(void)
{
    /* Without transcoding a promoted sibling lives in resident/: the archive
     * folder holding only a cover is still a live album. */
    struct lib l; lib_open(&l);
    touch(&l, "archive/Art/Alb/01.flac", "audio");
    touch(&l, "archive/Art/Alb/cover.jpg", "art");
    touch(&l, "resident/Art/Alb/02.flac", "audio");
    seed_track(&l, SHA_A, "archive/Art/Alb/01.flac");
    struct action_stats a = {0};
    library_files_remove_track(l.db, SHA_A, forget_ok, NULL, &a);
    expect(exists(&l, "archive/Art/Alb/cover.jpg"), "remove: resident twin keeps the cover");
    lib_close(&l);
}

int main(int argc, char **argv)
{
    (void) argc; (void) argv;
    test_move_round_trip();
    test_move_exdev();
    test_move_converges_after_crash();
    test_promote();
    test_promote_failed_encode();
    test_demote();
    test_demote_unlink_fails();
    test_same_stem();
    test_orphan_sweep_keeps_originals();
    test_relocate();
    test_tidy();
    test_remove_track();
    test_remove_track_unlink_fails();
    test_remove_track_resident_twin();
    return test_finish("test_library_files");
}
