#ifndef NOCTURNE_NOCTURNED_ACTIONS_H
#define NOCTURNE_NOCTURNED_ACTIONS_H

struct nocturne_db;

struct action_stats {
    long long touched;        /* total tracks acted on */
    long long files_removed;  /* unlinked archive + resident files */
    long long bytes_freed;    /* sum of sizes for files_removed */
    long long errors;
};

/* Unsync: clear pin if any, write unsync_overrides row. Resolver picks it
 * up next cycle and demotes. Idempotent (re-running on same sha is a
 * no-op), and it ends a timed rest: the unsync has no end date. `ts_ms` is
 * when the user asked (unix ms); pins compare against it, newest wins.
 * Caller holds the single-writer lock. */
int unsync_track(struct nocturne_db *db, const char *sha, long long ts_ms,
                 struct action_stats *out);

/* Delete-everywhere: rm archive + resident files, blacklist the sha,
 * cascade DELETE tracks row. If that was the album's last audio, also removes
 * its cover and the emptied album + artist folders. Permanent. Caller holds
 * the lock.
 *
 * Returns 0; 1 when a file could not be removed, with the track kept whole
 * and not blacklisted; -1 on a DB error. */
int delete_track_everywhere(struct nocturne_db *db, const char *sha,
                            struct action_stats *out);

#endif /* NOCTURNE_NOCTURNED_ACTIONS_H */
