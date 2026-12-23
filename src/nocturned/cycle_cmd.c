/*
 * cycle_cmd.c — `nocturned cycle` orchestrator.
 *
 * Runs the daily-rotation pipeline as a single atomic operation:
 *   scan -> ingest -> resolve -> rotate -> publish
 *
 * Designed for systemd-timer / cron driving. Each step is the same handler
 * the standalone subcommand uses (no duplicated logic). A step that could
 * not do its work stops the cycle and its exit code is returned; one that
 * only had trouble with single files (exit 1) is reported and the cycle goes
 * on, so one bad file never keeps the rest from the phone.
 *
 * The writer lock is held from the first step to the last. Released between
 * steps, `nocturned watch` could take it and abort the cycle halfway.
 */

#define _GNU_SOURCE

#include "cli.h"
#include "lock.h"
#include "paths.h"

#include <errno.h>
#include <stdio.h>
#include <string.h>

/* How long to wait for another writer: a watcher's subtree scan or a delete
 * takes seconds. */
#define CYCLE_LOCK_WAIT_MS 10000

int scan_cmd_main(struct cli_args *args);
int ingest_cmd_main(struct cli_args *args);
int resolve_cmd_main(struct cli_args *args);
int rotate_cmd_main(struct cli_args *args);
int publish_cmd_main(struct cli_args *args);

static int run_steps(struct cli_args *args);

int cycle_cmd_main(struct cli_args *args)
{
    if (!cli_resolve_library(args)) {
        fprintf(stderr,
            "nocturned cycle: library path required as positional arg\n"
            "  e.g. nocturned cycle /home/lucas/music\n");
        return NOCT_EXIT_USAGE;
    }

    const char *pidfile = paths_pidfile();
    int busy_pid = 0;
    struct nocturne_lock *lock =
        lock_acquire_for_process(pidfile, CYCLE_LOCK_WAIT_MS, &busy_pid);
    if (!lock) {
        if (errno == EWOULDBLOCK) {
            fprintf(stderr,
                "nocturned: another instance is running (pid=%d); "
                "single-writer lock at %s\n", busy_pid, pidfile);
            return NOCT_EXIT_LOCK_BUSY;
        }
        fprintf(stderr, "nocturned cycle: lock_acquire failed: %s\n",
                strerror(errno));
        return NOCT_EXIT_FAILURE;
    }
    int rc = run_steps(args);
    lock_release(lock);
    return rc;
}

static int run_steps(struct cli_args *args)
{
    int rc;

    fprintf(stderr, "cycle: [1/5] scan\n");
    rc = scan_cmd_main(args);
    if (rc != NOCT_EXIT_OK && rc != 1 /* some files unreadable */) {
        fprintf(stderr, "cycle: scan failed (rc=%d), aborting\n", rc);
        return rc;
    }
    if (rc == 1)
        fprintf(stderr, "cycle: scan could not read some files, continuing\n");

    /* ingest is best-effort: phone may not have produced any new JSONL,
     * which is not an error. The handler exits 0 on a no-op.
     *
     * 2026-05-01: per-file failures used to abort the entire cycle
     * (manifest never published, Syncthing stuck out-of-sync). One bad
     * action / parse error / DB transaction collision should NOT kill
     * resolve+rotate+publish. Treat ingest non-zero as a warning and
     * continue — the operator can investigate via journalctl. */
    fprintf(stderr, "cycle: [2/5] ingest\n");
    rc = ingest_cmd_main(args);
    if (rc != NOCT_EXIT_OK) {
        fprintf(stderr, "cycle: ingest had per-file errors (rc=%d), continuing\n", rc);
        /* fall through to resolve so manifest still publishes */
    }

    fprintf(stderr, "cycle: [3/5] resolve\n");
    rc = resolve_cmd_main(args);
    if (rc != NOCT_EXIT_OK && rc != 1 /* cold-start non-zero */) {
        fprintf(stderr, "cycle: resolve failed (rc=%d), aborting\n", rc);
        return rc;
    }

    fprintf(stderr, "cycle: [4/5] rotate\n");
    rc = rotate_cmd_main(args);
    if (rc != NOCT_EXIT_OK && rc != 1 /* some tracks failed */) {
        fprintf(stderr, "cycle: rotate failed (rc=%d), aborting\n", rc);
        return rc;
    }
    if (rc == 1)
        fprintf(stderr, "cycle: rotate had per-track errors, continuing; "
                "the next cycle retries them\n");

    fprintf(stderr, "cycle: [5/5] publish\n");
    rc = publish_cmd_main(args);
    if (rc != NOCT_EXIT_OK) {
        fprintf(stderr, "cycle: publish failed (rc=%d), aborting\n", rc);
        return rc;
    }

    fprintf(stderr, "cycle: done\n");
    return NOCT_EXIT_OK;
}
