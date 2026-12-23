/*
 * actions_cmd.c — `nocturned unsync` + `nocturned delete` CLI handlers.
 *
 * Single-writer lock acquired for the duration. The target is a track's
 * sha256 or a prefix of it, at least 8 characters and matching one track.
 *
 * Exit codes:
 *   0  success (touched >= 1)
 *   1  no track matched, or its files could not be removed
 *   3  hard error (lock failure, db open failed, run -1, missing positional)
 *   4  lock busy
 *   64 bad arguments, --album included (see actions.c)
 */

#define _GNU_SOURCE

#include "actions.h"
#include "cli.h"
#include "db.h"
#include "lock.h"
#include "paths.h"

#include <ctype.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include <sqlite3.h>

/* Track whose sha256 starts with `prefix` (lowercase hex) into `out`.
 * Returns how many match, counting to 2, or -1 on a DB error. */
static int resolve_track(struct sqlite3 *raw, const char *prefix, char out[65])
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT sha256 FROM tracks "
            "WHERE sha256 >= ?1 AND sha256 < ?1 || 'g' LIMIT 2",
            -1, &st, NULL) != SQLITE_OK) return -1;
    sqlite3_bind_text(st, 1, prefix, -1, SQLITE_TRANSIENT);
    int n = 0, rc;
    while ((rc = sqlite3_step(st)) == SQLITE_ROW) {
        snprintf(out, 65, "%s", (const char *) sqlite3_column_text(st, 0));
        n++;
    }
    sqlite3_finalize(st);
    return rc == SQLITE_DONE ? n : -1;
}

static int run_with_lock(struct cli_args *args, int is_delete)
{
    if (!args || !args->action_target) {
        fprintf(stderr,
            "nocturned %s: missing positional (track sha256 or a prefix of it)\n",
            is_delete ? "delete" : "unsync");
        return NOCT_EXIT_USAGE;
    }

    const char *cmd = is_delete ? "delete" : "unsync";
    if (args->action_is_album) {
        fprintf(stderr,
            "nocturned %s: album actions are not supported; run it once per "
            "track. Nothing was changed.\n", cmd);
        return NOCT_EXIT_USAGE;
    }
    char id[65];
    size_t len = strlen(args->action_target);
    if (len < 8 || len > 64 ||
        strspn(args->action_target, "0123456789abcdefABCDEF") != len) {
        fprintf(stderr, "nocturned %s: '%s' is not a track id (8 to 64 hex "
                "characters)\n", cmd, args->action_target);
        return NOCT_EXIT_USAGE;
    }
    for (size_t i = 0; i <= len; i++)
        id[i] = (char) tolower((unsigned char) args->action_target[i]);

    if (is_delete && !args->action_yes) {
        fprintf(stderr,
            "nocturned delete: this is destructive (unlinks archive/ + "
            "resident/ files, blacklists the content, drops DB rows).\n"
            "Re-run with --yes to confirm.\n");
        return NOCT_EXIT_USAGE;
    }

    const char *pidfile = paths_pidfile();
    int busy_pid = 0;
    struct nocturne_lock *lock = lock_acquire(pidfile, &busy_pid);
    if (!lock) {
        if (errno == EWOULDBLOCK) {
            fprintf(stderr,
                "nocturned: another instance is running (pid=%d)\n", busy_pid);
            return NOCT_EXIT_LOCK_BUSY;
        }
        fprintf(stderr, "nocturned: lock_acquire failed: %s\n", strerror(errno));
        return 1;
    }

    const char *db_path = paths_db_file();
    struct nocturne_db *db = db_open(db_path, NULL, NULL);
    if (!db) { lock_release(lock); return 3; }

    char sha[65];
    int found = resolve_track(db_handle(db), id, sha);
    if (found != 1) {
        fprintf(stderr, found < 0 ? "nocturned %s: looking up %s failed\n"
                      : found > 1 ? "nocturned %s: %s matches several tracks; use more characters\n"
                                  : "nocturned %s: no track with id %s\n", cmd, id);
        db_close(db);
        lock_release(lock);
        return found < 0 ? 3 : 1;
    }

    struct action_stats stats = {0};
    int rc = is_delete
             ? delete_track_everywhere(db, sha, &stats)
             : unsync_track(db, sha, (long long) time(NULL) * 1000, &stats);

    fprintf(stdout,
        "%s: target=%s touched=%lld files_removed=%lld bytes_freed=%lld errors=%lld\n",
        cmd, sha,
        stats.touched, stats.files_removed, stats.bytes_freed, stats.errors);

    db_close(db);
    lock_release(lock);

    if (rc < 0) return 3;
    if (stats.touched == 0) return 1;
    return stats.errors > 0 ? 1 : 0;
}

int unsync_cmd_main(struct cli_args *args) { return run_with_lock(args, 0); }
int delete_cmd_main(struct cli_args *args) { return run_with_lock(args, 1); }
