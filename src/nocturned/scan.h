#ifndef NOCTURNE_NOCTURNED_SCAN_H
#define NOCTURNE_NOCTURNED_SCAN_H

#include <stddef.h>

struct nocturne_db;

struct scan_stats {
    size_t files_seen;
    size_t files_added;
    size_t files_updated;
    size_t files_removed;
    size_t files_skipped_unchanged;
    size_t tag_parse_failed;
    size_t hash_failed;
    size_t tags_read;          /* files opened with TagLib (unchanged ones are not) */
    size_t elapsed_ms;
};

/* Walk `library_root` once, syncing the tracks table to disk content.
 *
 * Rows of missing files are removed, except when a folder could not be read
 * (its files only look missing). A file that exists but cannot be read keeps
 * its row.
 *
 * Returns 0 on full success, 1 on partial (some hash_failed / parse_failed
 * but the run still produced a usable DB), -1 on hard error (root
 * inaccessible, db error). Stats always populated, even on error. */
int scan_run(struct nocturne_db *db, const char *library_root,
             struct scan_stats *out);

/* Walk a subtree of an already-scanned library. Watcher uses this after a
 * debounced inotify event to apply incremental changes scoped to the
 * affected directory, leaving rows under sibling dirs untouched.
 *
 * Same return contract as scan_run, but never removes rows: a file missing
 * from `subdir` may have moved to a dir not yet rescanned. Deletions are
 * reconciled by the next full scan_run. */
int scan_run_subtree(struct nocturne_db *db, const char *library_root,
                     const char *subdir, struct scan_stats *out);

#endif /* NOCTURNE_NOCTURNED_SCAN_H */
