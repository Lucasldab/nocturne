#ifndef NOCTURNE_NOCTURNED_GENRES_H
#define NOCTURNE_NOCTURNED_GENRES_H

#include <jansson.h>

/* Curated genres. File tags come from shops and rippers and cannot be
 * corrected in place: a track id is the hash of the whole file. genres.tsv
 * holds the correction instead, one per line, tab-separated:
 *
 *   artist <TAB> album or * <TAB> title or * <TAB> genre
 *
 * The artist is the album artist, or the first track artist without one.
 * Names match exactly apart from surrounding spaces and ASCII case. Blank
 * lines and lines starting with # are skipped. */

/* Load the file. Returns NULL when it is missing, and also when any line is
 * malformed or repeated (logged with its line number): half a file would
 * change genres at random. Caller json_decref()s. */
json_t *genres_load(const char *path);

/* The genre for a track: title entry, then album, then artist. NULL when
 * there is none. `genres` may be NULL; album and title may be NULL. */
const char *genres_lookup(json_t *genres, const char *artist,
                          const char *album, const char *title);

#endif
