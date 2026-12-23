#ifndef NOCTURNE_NOCTURNED_PATHS_H
#define NOCTURNE_NOCTURNED_PATHS_H

#include <sys/types.h>

/* Resolved at first call and cached. Callers must not free. */
const char *paths_db_file(void);     /* ${XDG_DATA_HOME:-$HOME/.local/share}/nocturne/nocturne.db */
const char *paths_pidfile(void);     /* ${XDG_CACHE_HOME:-$HOME/.cache}/nocturne/nocturned.pid */
/* Watcher-instance lock, held for the watcher's lifetime. Distinct from
 * paths_pidfile(): that one is the single-writer DB lock, which the
 * watcher now takes only around a scan so short write commands can run. */
const char *paths_watch_pidfile(void);
const char *paths_config_file(void); /* ${XDG_CONFIG_HOME:-$HOME/.config}/nocturne/config.toml */
const char *paths_genres_file(void); /* genres.tsv beside config.toml; see genres.h */

/* mkdir -p equivalent. Returns 0 on success or if already exists, -1 on
 * error with errno set. `mode` is applied to created components. */
int paths_mkdir_p(const char *dir, mode_t mode);

/* `dir` as the scanner spells it: symlinks resolved, no trailing slash. Stored
 * track paths start with exactly this, and rotate matches them by prefix. A
 * folder that is not there (yet) only loses its trailing slashes. Caller
 * frees; NULL on OOM. */
char *paths_real_dir(const char *dir);

#endif /* NOCTURNE_NOCTURNED_PATHS_H */
