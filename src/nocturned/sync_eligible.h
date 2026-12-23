#ifndef NOCTURNE_NOCTURNED_SYNC_ELIGIBLE_H
#define NOCTURNE_NOCTURNED_SYNC_ELIGIBLE_H

/* SQL condition: the track with sha256 `col` may be on the phone, i.e. it has
 * no active unsync or timed rest and is not blacklisted. `until` is ISO-8601
 * UTC, so a string compare against now is a time compare. */
#define SYNC_ELIGIBLE(col) \
    " NOT EXISTS (SELECT 1 FROM unsync_overrides u WHERE u.sha256 = " col \
    "             AND (u.until IS NULL " \
    "                  OR u.until > strftime('%Y-%m-%dT%H:%M:%SZ','now'))) " \
    " AND NOT EXISTS (SELECT 1 FROM track_blacklist b WHERE b.sha256 = " col ") "

#endif /* NOCTURNE_NOCTURNED_SYNC_ELIGIBLE_H */
