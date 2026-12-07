/*
 * genres.c — curated genres from genres.tsv; see genres.h.
 *
 * Kept as one jansson object: "artist\talbum\ttitle" → genre, lower-cased.
 */

#define _GNU_SOURCE

#include "genres.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* Append `s` to `out` without surrounding spaces, ASCII lower-cased (other
 * bytes untouched, whatever the locale). Returns the new end. */
static char *put_folded(char *out, const char *s)
{
    size_t n = s ? strlen(s) : 0;
    while (n && *s == ' ') { s++; n--; }
    while (n && s[n - 1] == ' ') n--;
    for (size_t i = 0; i < n; i++)
        *out++ = (s[i] >= 'A' && s[i] <= 'Z') ? (char) (s[i] + 32) : s[i];
    return out;
}

static char *make_key(const char *artist, const char *album, const char *title)
{
    const char *part[3] = { artist, album, title };
    size_t cap = 3;
    for (int i = 0; i < 3; i++) cap += part[i] ? strlen(part[i]) : 0;
    char *key = malloc(cap);
    if (!key) return NULL;
    char *p = key;
    for (int i = 0; i < 3; i++) {
        if (i) *p++ = '\t';
        p = put_folded(p, part[i]);
    }
    *p = '\0';
    return key;
}

/* Add one line. Returns NULL, or what is wrong with it. */
static const char *add_line(json_t *genres, char *line)
{
    char *col[4];
    for (int i = 0; i < 4; i++) {
        col[i] = strsep(&line, "\t");
        if (!col[i]) return "expected 4 tab-separated columns";
    }
    if (line) return "expected 4 tab-separated columns";

    char *genre = col[3] + strspn(col[3], " ");
    size_t n = strlen(genre);
    while (n && genre[n - 1] == ' ') genre[--n] = '\0';
    if (!n) return "empty genre";

    char *key = make_key(col[0], col[1], col[2]);
    if (!key) return "out of memory";
    const char *bad = NULL;
    if (key[0] == '\t') bad = "empty artist";
    else if (json_object_get(genres, key)) bad = "same entry twice";
    else if (json_object_set_new(genres, key, json_string(genre)) != 0) bad = "not valid UTF-8";
    free(key);
    return bad;
}

json_t *genres_load(const char *path)
{
    FILE *f = path ? fopen(path, "rb") : NULL;
    if (!f) {
        if (path && errno != ENOENT)
            fprintf(stderr, "genres: %s: %s; using file tags\n", path, strerror(errno));
        return NULL;
    }
    json_t *genres = json_object();
    char *line = NULL;
    size_t cap = 0;
    const char *bad = NULL;
    long no = 0;
    while (!bad && getline(&line, &cap, f) >= 0) {
        no++;
        line[strcspn(line, "\r\n")] = '\0';
        if (line[0] == '\0' || line[0] == '#') continue;
        bad = add_line(genres, line);
    }
    if (!bad && ferror(f)) bad = "read error";
    free(line);
    fclose(f);
    if (bad) {
        fprintf(stderr, "genres: %s:%ld: %s; using file tags\n", path, no, bad);
        json_decref(genres);
        return NULL;
    }
    return genres;
}

const char *genres_lookup(json_t *genres, const char *artist,
                          const char *album, const char *title)
{
    if (!genres || !artist) return NULL;
    const char *try[3][2] = { { album, title }, { album, "*" }, { "*", "*" } };
    for (int i = 0; i < 3; i++) {
        char *key = make_key(artist, try[i][0], try[i][1]);
        json_t *g = key ? json_object_get(genres, key) : NULL;
        free(key);
        if (g) return json_string_value(g);
    }
    return NULL;
}
