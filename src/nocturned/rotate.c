/*
 * rotate.c — apply manifest_current diff to the path-layout via
 * hardlink+unlink (or copy+unlink on EXDEV).
 *
 * Diff:
 *   manifest_set        = SELECT sha256 FROM manifest_current
 *   current_resident    = SELECT sha256 FROM residency_state WHERE location='resident'
 *   to_add    = manifest_set      - current_resident
 *   to_remove = current_resident  - manifest_set
 *
 * Adds run BEFORE removes (phone never below cap during
 * rotation). This file decides WHICH tracks move and in what order, and
 * runs transcode encodes in parallel; library_files.c does the moving
 * (paths, links, residency rows, covers, pruning, crash convergence).
 */

#define _GNU_SOURCE

#include "rotate.h"
#include "db.h"
#include "library_files.h"
#include "syncthing_api.h"
#include "transcode.h"

#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <sqlite3.h>

void rotate_set_link_fn_for_testing(rotate_link_fn fn)
{
    library_files_set_link_fn_for_testing(fn);
}

static void iso_now_buf(char buf[40])
{
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tm;
    gmtime_r(&ts.tv_sec, &tm);
    char scratch[64];
    int n = snprintf(scratch, sizeof(scratch),
                     "%04u-%02u-%02uT%02u:%02u:%02u.%06luZ",
                     (unsigned) (tm.tm_year + 1900),
                     (unsigned) (tm.tm_mon + 1),
                     (unsigned) tm.tm_mday,
                     (unsigned) tm.tm_hour,
                     (unsigned) tm.tm_min,
                     (unsigned) tm.tm_sec,
                     (unsigned long) (ts.tv_nsec / 1000));
    if (n < 0) n = 0;
    if (n >= 40) n = 39;
    memcpy(buf, scratch, (size_t) n);
    buf[n] = '\0';
}

/* In-memory string set for the diff. Linear scan is fine — manifest
 * sizes are O(thousands), not millions. */
struct sha_set {
    char **items;
    size_t n;
    size_t cap;
};

static int set_add(struct sha_set *s, const char *sha)
{
    if (s->n + 1 > s->cap) {
        size_t newcap = s->cap ? s->cap * 2 : 64;
        char **t = realloc(s->items, newcap * sizeof(*t));
        if (!t) return -1;
        s->items = t;
        s->cap = newcap;
    }
    s->items[s->n] = strdup(sha);
    if (!s->items[s->n]) return -1;
    s->n++;
    return 0;
}

static int sha_cmp(const void *a, const void *b)
{
    return strcmp(*(const char **) a, *(const char **) b);
}

static void set_sort(struct sha_set *s)
{
    if (s->n > 1) qsort(s->items, s->n, sizeof(*s->items), sha_cmp);
}

static int set_contains(const struct sha_set *s, const char *sha)
{
    /* set is sorted; binary search */
    size_t lo = 0, hi = s->n;
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        int c = strcmp(s->items[mid], sha);
        if (c == 0) return 1;
        if (c < 0) lo = mid + 1; else hi = mid;
    }
    return 0;
}

static void set_free(struct sha_set *s)
{
    for (size_t i = 0; i < s->n; i++) free(s->items[i]);
    free(s->items);
    memset(s, 0, sizeof(*s));
}

static int load_set(struct sqlite3 *raw, const char *sql, struct sha_set *out)
{
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw, sql, -1, &stmt, NULL) != SQLITE_OK) return -1;
    int rc;
    while ((rc = sqlite3_step(stmt)) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(stmt, 0);
        if (t && set_add(out, (const char *) t) != 0) {
            sqlite3_finalize(stmt); return -1;
        }
    }
    sqlite3_finalize(stmt);
    /* A set cut short by a read error is not a smaller set: a short manifest
     * would demote everything missing from it. */
    if (rc != SQLITE_DONE) {
        fprintf(stderr, "rotate: reading the track lists failed: %s\n",
                sqlite3_errmsg(raw));
        return -1;
    }
    set_sort(out);
    return 0;
}


/* Drop residency rows from `set` whose expected on-disk audio file is
 * missing. Each drop is counted in stats->respawned, the DB row is left
 * untouched (the promote will overwrite it), and the
 * track flows back through the ADD loop on this same rotate pass — so a
 * single cycle heals the gap instead of waiting for a manual rebuild.
 *
 * Why: residency_state.location='resident' is a DB-only assertion. If
 * the resident file disappears out of band (low-disk cleanup, manual rm,
 * partial prior rotate, fs error during transcode write), the previous
 * code would skip the track forever because set_contains(&resident,sha)
 * returned true. Effect: pinned tracks the phone never receives because
 * Syncthing has nothing to send. Discovered 2026-05-07 with 49/62 pinned
 * tracks broken on disk.
 *
 * Filter is in-order so the sorted-set invariant survives. */
static void filter_resident_present(struct nocturne_db *db,
                                    struct sha_set *set,
                                    const struct sha_set *manifest,
                                    int transcode_on, const char *iso,
                                    struct rotate_stats *out)
{
    size_t write_idx = 0;
    for (size_t i = 0; i < set->n; i++) {
        char *sha = set->items[i];
        char *path = library_files_resident_copy(db, sha, transcode_on);
        struct stat st;
        int present = (path && stat(path, &st) == 0 && S_ISREG(st.st_mode));
        const char *why = !present ? "file missing"
            : transcode_on && library_files_transcode_shared(db, sha)
                ? "file shared with another track" : NULL;
        if (why) {
            /* A row nobody wants will never be fixed by a promote: reset it. */
            int wanted = set_contains(manifest, sha);
            fprintf(stderr, "rotate: %s residency='resident' but %s (%s); %s\n",
                    sha, why, path ? path : "(no path)",
                    wanted ? "will re-promote" : "row reset to archive");
            if (wanted) out->respawned++;
            else library_files_forget_copy(db, sha, iso, out);
            free(sha);
            free(path);
            continue;
        }
        free(path);
        set->items[write_idx++] = sha;
    }
    set->n = write_idx;
}

/* One transcode-mode promote, split so the ffmpeg run can happen off the
 * main thread: library_files_promote_begin (DB reads, path derivation,
 * mkdir) and _end (DB writes, covers) stay serial; only transcode_audio,
 * which touches nothing but its own src/dst files, runs in parallel. */
struct promote_job {
    struct library_files_promote p;
    int deferred;               /* shares transcode_path with an earlier job */
    int trc;                    /* transcode_audio rc */
    struct transcode_result lvl;
};

static int promote_prepare(struct nocturne_db *db, const char *library_root,
                           const char *sha, const struct transcode_cfg *tc,
                           struct rotate_stats *out, struct promote_job *j)
{
    memset(j, 0, sizeof(*j));
    j->lvl.gain_db = NAN;
    j->lvl.source_lufs = NAN;
    return library_files_promote_begin(db, library_root, sha, tc, &j->p, out);
}

static void promote_encode(struct promote_job *j, const struct transcode_cfg *tc)
{
    if (j->p.already) return;
    j->trc = transcode_audio_atomic(j->p.archive_path, j->p.transcode_path,
                                    j->p.tmp_dir, j->p.sha, tc, &j->lvl);
}

/* Consumes `j`. Returns 0 (promoted), 1 (already applied) or -1. */
static int promote_finish(struct nocturne_db *db, struct promote_job *j,
                          const struct transcode_cfg *tc,
                          const char *iso, struct rotate_stats *out)
{
    return library_files_promote_end(db, &j->p, tc, j->trc, &j->lvl, iso, out);
}

static int promote_transcode(struct nocturne_db *db, const char *library_root,
                             const char *sha,
                             const struct transcode_cfg *tc,
                             const char *iso, struct rotate_stats *out)
{
    struct promote_job j;
    if (promote_prepare(db, library_root, sha, tc, out, &j) != 0) return -1;
    promote_encode(&j, tc);
    return promote_finish(db, &j, tc, iso, out);
}

/* Upper bound on concurrent ffmpeg encodes. hearth also keeps a large
 * LLM resident in RAM, so this stays small regardless of core count. */
#define ROTATE_MAX_TRANSCODE_JOBS 4

static int transcode_parallelism(void)
{
    long n = sysconf(_SC_NPROCESSORS_ONLN);
    if (n < 1) n = 1;
    if (n > ROTATE_MAX_TRANSCODE_JOBS) n = ROTATE_MAX_TRANSCODE_JOBS;
    return (int) n;
}

struct encode_pool {
    struct promote_job *jobs;
    size_t n;
    size_t next;
    pthread_mutex_t mu;
    const struct transcode_cfg *tc;
};

static void *encode_worker(void *arg)
{
    struct encode_pool *p = arg;
    for (;;) {
        pthread_mutex_lock(&p->mu);
        size_t i = p->next++;
        pthread_mutex_unlock(&p->mu);
        if (i >= p->n) break;
        struct promote_job *j = &p->jobs[i];
        if (j->p.archive_path && !j->deferred) promote_encode(j, p->tc);
    }
    return NULL;
}

/* Run the pending encodes in `jobs` on up to transcode_parallelism()
 * threads. Falls back to running them inline if threads can't start. */
static void run_encodes(struct promote_job *jobs, size_t n,
                        const struct transcode_cfg *tc)
{
    size_t pending = 0;
    for (size_t i = 0; i < n; i++)
        if (jobs[i].p.archive_path && !jobs[i].deferred && !jobs[i].p.already) pending++;
    if (pending == 0) return;

    struct encode_pool pool = { .jobs = jobs, .n = n, .next = 0, .tc = tc };
    pthread_mutex_init(&pool.mu, NULL);

    size_t want = (size_t) transcode_parallelism();
    if (want > pending) want = pending;
    pthread_t th[ROTATE_MAX_TRANSCODE_JOBS];
    size_t started = 0;
    for (size_t t = 1; t < want; t++) {
        if (pthread_create(&th[started], NULL, encode_worker, &pool) != 0) break;
        started++;
    }
    encode_worker(&pool);   /* the calling thread is one of the workers */
    for (size_t t = 0; t < started; t++) pthread_join(th[t], NULL);
    pthread_mutex_destroy(&pool.mu);
}

/* All ADDs in transcode mode. Same per-track outcome and counters as
 * calling promote_transcode for each sha in manifest order; only the
 * ffmpeg runs overlap. A job whose transcode_path collides with an earlier
 * job's is deferred and run whole, serially, at its turn — exactly what the
 * sequential loop did (it then adopts the earlier job's output). */
static void promote_all_transcode(struct nocturne_db *db, const char *library_root,
                                  const struct sha_set *manifest,
                                  const struct sha_set *resident,
                                  const struct transcode_cfg *tc,
                                  const char *iso, struct rotate_stats *out)
{
    size_t n = 0;
    for (size_t i = 0; i < manifest->n; i++)
        if (!set_contains(resident, manifest->items[i])) n++;
    if (n == 0) return;

    struct promote_job *jobs = calloc(n, sizeof(*jobs));
    if (!jobs) {
        for (size_t i = 0; i < manifest->n; i++) {
            const char *sha = manifest->items[i];
            if (set_contains(resident, sha)) continue;
            long long before = out->errors;
            int rc = promote_transcode(db, library_root, sha, tc, iso, out);
            if (rc == 0 && out->errors == before) out->added++;
        }
        return;
    }

    size_t k = 0;
    for (size_t i = 0; i < manifest->n; i++) {
        const char *sha = manifest->items[i];
        if (set_contains(resident, sha)) continue;
        struct promote_job *j = &jobs[k++];
        if (promote_prepare(db, library_root, sha, tc, out, j) != 0) {
            /* p.archive_path NULL marks a failed prepare */
            continue;
        }
        for (size_t e = 0; e + 1 < k; e++) {
            if (jobs[e].p.transcode_path &&
                strcmp(jobs[e].p.transcode_path, j->p.transcode_path) == 0) {
                j->deferred = 1;
                break;
            }
        }
    }

    run_encodes(jobs, n, tc);

    for (size_t i = 0; i < n; i++) {
        struct promote_job *j = &jobs[i];
        if (!j->p.archive_path) continue;   /* prepare failed, already counted */
        long long before = out->errors;
        int rc;
        if (j->deferred) {
            const char *sha = j->p.sha;
            library_files_promote_free(&j->p);
            rc = promote_transcode(db, library_root, sha, tc, iso, out);
        } else {
            rc = promote_finish(db, j, tc, iso, out);
        }
        if (rc == 0 && out->errors == before) out->added++;
        /* rc == 1 means already_applied (counter was incremented inside
         * promote_finish); do NOT also count as added. */
    }

    free(jobs);
}


int rotate_run(struct nocturne_db *db, const char *library_root,
               struct rotate_stats *out)
{
    return rotate_run_ex(db, library_root, NULL, out);
}

int rotate_run_ex(struct nocturne_db *db, const char *library_root,
                  const struct transcode_cfg *tc, struct rotate_stats *out)
{
    if (!db || !library_root || !out) return -1;
    memset(out, 0, sizeof(*out));
    library_files_mark_resident_tree(library_root);
    int transcode_on = (tc && tc->enabled);

    char iso_now[40];
    iso_now_buf(iso_now);

    struct sqlite3 *raw = db_handle(db);
    if (!raw) return -1;

    struct sha_set manifest = {0};
    struct sha_set resident = {0};
    if (load_set(raw, "SELECT sha256 FROM manifest_current", &manifest) != 0) {
        set_free(&manifest); return -1;
    }
    if (load_set(raw,
            "SELECT sha256 FROM residency_state WHERE location='resident'",
            &resident) != 0) {
        set_free(&manifest); set_free(&resident); return -1;
    }

    /* Transcoding was switched off: the copies made while it was on are not
     * originals, so move_one cannot take them back. Drop them all first; the
     * wanted ones flow through the ADD loop as originals. */
    if (!transcode_on) {
        size_t keep = 0;
        for (size_t i = 0; i < resident.n; i++) {
            char *sha = resident.items[i];
            if (library_files_has_transcode(db, sha) == 1 &&
                library_files_demote(db, sha, iso_now, out) == 0) {
                if (!set_contains(&manifest, sha)) {
                    out->to_remove++;
                    out->removed++;
                }
                free(sha);
                continue;
            }
            resident.items[keep++] = sha;
        }
        resident.n = keep;
    }

    /* Heal the residency set against the actual filesystem before diffing.
     * Anything DB-resident but missing on disk gets dropped here so the
     * ADD loop re-promotes it instead of skipping forever. */
    filter_resident_present(db, &resident, &manifest, transcode_on, iso_now, out);

    /* Transcodes whose archive source moved follow it to the new derived
     * path. Non-transcode mode has no derived path: tracks.path IS the
     * resident file (the archive copy was moved, not kept), so there is
     * nothing for it to go stale against — beets never sees the file while
     * it is resident, so it cannot rename it, and the scan already tracks
     * wherever it is. */
    if (transcode_on)
        for (size_t i = 0; i < resident.n; i++)
            library_files_relocate(db, library_root, resident.items[i],
                                   iso_now, out);

    for (size_t i = 0; i < manifest.n; i++) {
        if (!set_contains(&resident, manifest.items[i])) out->to_add++;
    }
    for (size_t i = 0; i < resident.n; i++) {
        if (!set_contains(&manifest, resident.items[i])) out->to_remove++;
    }

    /* ADDS first: never go below cap during rotation. */
    if (transcode_on) {
        promote_all_transcode(db, library_root, &manifest, &resident,
                              tc, iso_now, out);
    } else {
        for (size_t i = 0; i < manifest.n; i++) {
            const char *sha = manifest.items[i];
            if (set_contains(&resident, sha)) continue;
            long long before = out->errors;
            int rc = library_files_move(db, library_root, sha, 1,
                                        iso_now, out);
            if (rc == 0 && out->errors == before) out->added++;
        }
    }

    /* REMOVES second. */
    for (size_t i = 0; i < resident.n; i++) {
        const char *sha = resident.items[i];
        if (set_contains(&manifest, sha)) continue;
        long long before = out->errors;
        int rc;
        if (transcode_on) {
            rc = library_files_demote(db, sha, iso_now, out);
        } else {
            rc = library_files_move(db, library_root, sha, 0, iso_now, out);
        }
        if (rc == 0 && out->errors == before) out->removed++;
    }

    /* Orphans, sidecar-only folders, missing covers. */
    library_files_tidy(db, library_root, transcode_on, out);

    {
        sqlite3_stmt *stmt = NULL;
        if (sqlite3_prepare_v2(raw,
            "INSERT INTO manifest_meta (key, value) VALUES ('last_rotation_at', ?) "
            "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            -1, &stmt, NULL) == SQLITE_OK) {
            sqlite3_bind_text(stmt, 1, iso_now, -1, SQLITE_TRANSIENT);
            sqlite3_step(stmt);
            sqlite3_finalize(stmt);
        }
    }

    /* Best-effort Syncthing rescan POST. Failure is non-fatal —
     * Syncthing's own watcher will pick up the directory changes
     * within its scan interval. Folder id comes from env
     * (NOCTURNE_SYNCFILES_FOLDER_ID) with a default of "sync-files". */
    {
        const char *folder_id = getenv("NOCTURNE_SYNCFILES_FOLDER_ID");
        if (!folder_id || !*folder_id) folder_id = "sync-files";
        int rc = syncthing_rescan(folder_id);
        if (rc == -1) {
            fprintf(stderr,
                "warn: syncthing rescan POST failed; rotate succeeded "
                "but Syncthing will pick up changes via its own scan "
                "interval\n");
        }
        /* rc == 1 (config not loaded) is silent here — rotate_cmd.c
         * already printed the warning at start. */
    }

    set_free(&manifest);
    set_free(&resident);
    return 0;
}
