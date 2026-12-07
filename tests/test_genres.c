/*
 * test_genres.c — curated genres in catalog.json.
 *
 * genres.tsv (artist, album or *, title or *, genre) replaces the file's own
 * genre tag when the catalog is written. Track beats album beats artist beats
 * tag; the tracks table keeps the original. A broken file never costs a
 * publish: every track falls back to its tag.
 */

#define _GNU_SOURCE

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <jansson.h>
#include <sqlite3.h>

#include "catalog.h"
#include "db.h"
#include "paths.h"
#include "runner.h"

static void write_genres(const char *text)
{
    FILE *f = fopen(paths_genres_file(), "wb");
    if (!f) { perror("genres.tsv"); exit(1); }
    fputs(text, f);
    fclose(f);
}

/* The genre the catalog gives the track whose id ends in `id`; "" if none. */
static const char *genre_of(struct nocturne_db *db, const char *id)
{
    static char out[128];
    out[0] = '\0';
    char *buf = NULL;
    size_t len = 0;
    FILE *f = open_memstream(&buf, &len);
    int rc = catalog_emit_at(db, f, "t");
    fclose(f);
    json_t *root = rc == 0 ? json_loadb(buf, len, 0, NULL) : NULL;
    size_t i;
    json_t *t;
    json_array_foreach(json_object_get(root, "tracks"), i, t) {
        if (strcmp(json_string_value(json_object_get(t, "id")), id) != 0) continue;
        json_t *g = json_array_get(json_object_get(t, "genre"), 0);
        if (g) snprintf(out, sizeof(out), "%s", json_string_value(g));
    }
    if (!root) snprintf(out, sizeof(out), "(no catalog)");
    json_decref(root);
    free(buf);
    return out;
}

#define expect_genre(id, want, msg) expect(strcmp(genre_of(db, id), want) == 0, msg)

int main(void)
{
    char dir[] = "/tmp/nocturne-genres-XXXXXX";
    if (!mkdtemp(dir)) return 1;
    setenv("XDG_CONFIG_HOME", dir, 1);
    char path[256];
    snprintf(path, sizeof(path), "%s/nocturne", dir);
    mkdir(path, 0755);
    snprintf(path, sizeof(path), "%s/t.db", dir);
    struct nocturne_db *db = db_open(path, NULL, NULL);

    sqlite3_exec(db_handle(db),
        "INSERT INTO tracks (sha256, path, mtime_ns, size_bytes, format, title, "
        "artist, album, album_artist, genre, tags_status, date_added, last_seen_at) VALUES "
        "('a','/a',1,1,'flac','Numb','Linkin Park','Meteora','Linkin Park','Pop','ok','d','d'),"
        "('b','/b',1,1,'flac','Heavy','Linkin Park','One More Light','Linkin Park','Rock','ok','d','d'),"
        "('c','/c',1,1,'flac','Battle Symphony','Linkin Park','One More Light','Linkin Park','Rock','ok','d','d'),"
        "('d','/d',1,1,'flac','Song','[\"First\",\"Second\"]',NULL,NULL,NULL,'ok','d','d'),"
        "('e','/e',1,1,'flac','Other','Nobody','X','Nobody','Blues','ok','d','d'),"
        "('f','/f',1,1,'flac','Guest','Guest Artist','Comp','Linkin Park','Pop','ok','d','d')",
        NULL, NULL, NULL);

    expect_genre("a", "Pop", "no genres.tsv: the file tag is used");

    write_genres("# comment\n"
                 "\n"
                 "LINKIN park\t*\t*\tNu Metal\n"
                 " Linkin Park \tOne More Light\t*\tElectropop\r\n"
                 "Linkin Park\tOne More Light\tHeavy\tPop\n"
                 "First\t*\t*\tJazz\n");
    expect_genre("a", "Nu Metal", "artist entry, ASCII case ignored");
    expect_genre("c", "Electropop", "album beats artist; spaces and CR trimmed");
    expect_genre("b", "Pop", "track beats album");
    expect_genre("d", "Jazz", "no album artist: first track artist; untagged track gets a genre");
    expect_genre("e", "Blues", "artist without an entry keeps the tag");
    expect_genre("f", "Nu Metal", "album artist decides, not the track artist");

    sqlite3_stmt *st = NULL;
    sqlite3_prepare_v2(db_handle(db), "SELECT genre FROM tracks WHERE sha256='a'", -1, &st, NULL);
    expect(sqlite3_step(st) == SQLITE_ROW
           && strcmp((const char *) sqlite3_column_text(st, 0), "Pop") == 0,
           "the tracks table keeps the original tag");
    sqlite3_finalize(st);

    write_genres("Linkin Park\t*\t*\tNu Metal\nLinkin Park\t*\tNu Metal\n");
    expect_genre("a", "Pop", "a line with a missing column: all tags as before");
    write_genres("Linkin Park\t*\t*\tNu Metal\nLinkin Park\t*\t*\t\n");
    expect_genre("a", "Pop", "an empty genre: all tags as before");
    write_genres("Linkin Park\t*\t*\tNu Metal\nlinkin park\t*\t*\tRock\n");
    expect_genre("a", "Pop", "the same entry twice: all tags as before");
    write_genres("Linkin Park\t*\t*\tNu \xff Metal\n");
    expect_genre("a", "Pop", "invalid UTF-8: all tags as before");

    db_close(db);
    char cmd[300];
    snprintf(cmd, sizeof(cmd), "rm -rf -- %s", dir);
    if (system(cmd) != 0) return 1;
    return test_finish("test_genres");
}
