/*
 * test_scan.c — exercise scan_run end-to-end against a copy-of-fixtures dir.
 *
 * Each test case clones tests/fixtures into a fresh /tmp/nocturne-scan-... dir
 * so we can mutate (touch / delete / overwrite) freely. Uses a fresh temp DB
 * per case so the unseen-sweep logic doesn't see leftover rows.
 *
 * Behaviours under test (≥ 12 assertions):
 *   1. Empty fixture dir → scan succeeds, all stats zero.
 *   2. Single-MP3 fixture → row inserted, sha256 64-char hex, tags_status='ok'.
 *   3. Re-scan unchanged → files_skipped_unchanged matches files_seen,
 *      files_added=0.
 *   4. Touch fixture → files_updated=1.
 *   5. Replace fixture content → files_updated=1, sha256 changed.
 *   6. Delete fixture between scans → files_removed=1, row gone.
 *   7. Broken MP3 (random bytes) → tags_status='parse_failed', row inserted.
 *   8. Missing-album-artist FLAC → tags_status='incomplete', tag_warning set.
 */

#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <sqlite3.h>

#include "db.h"
#include "scan.h"
#include "track_repo.h"
#include "runner.h"

static int rm_rf(const char *path)
{
    if (!path || strncmp(path, "/tmp/", 5) != 0) return -1;
    char cmd[4096];
    snprintf(cmd, sizeof(cmd), "rm -rf -- %s", path);
    return system(cmd);
}

static char *make_tmpdir(const char *tag)
{
    char tmpl[256];
    snprintf(tmpl, sizeof(tmpl), "/tmp/nocturne-scan-%s-XXXXXX", tag);
    char *p = strdup(tmpl);
    if (!p) return NULL;
    if (!mkdtemp(p)) { free(p); return NULL; }
    return p;
}

static int copy_one(const char *src, const char *dst)
{
    FILE *in = fopen(src, "rb");
    if (!in) return -1;
    FILE *out = fopen(dst, "wb");
    if (!out) { fclose(in); return -1; }
    char buf[8192]; size_t n;
    int ret = 0;
    while ((n = fread(buf, 1, sizeof(buf), in)) > 0) {
        if (fwrite(buf, 1, n, out) != n) { ret = -1; break; }
    }
    fclose(in); fclose(out);
    return ret;
}

static char *fix_path(const char *fixdir, const char *name)
{
    size_t n = strlen(fixdir) + 1 + strlen(name) + 1;
    char *p = malloc(n);
    if (!p) return NULL;
    snprintf(p, n, "%s/%s", fixdir, name);
    return p;
}

static char *tmp_db_path(void)
{
    char tmpl[] = "/tmp/nocturne-scan-db-XXXXXX.db";
    int fd = mkstemps(tmpl, 3);
    if (fd < 0) return NULL;
    close(fd);
    return strdup(tmpl);
}

/* Read a single text column out of the tracks table for a given path.
 * Returns malloc'd string (caller frees) or NULL on miss / error. */
static char *select_text(struct nocturne_db *db, const char *path, const char *col)
{
    char sql[128];
    snprintf(sql, sizeof(sql), "SELECT %s FROM tracks WHERE path=?", col);
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(db_handle(db), sql, -1, &st, NULL) != SQLITE_OK) return NULL;
    sqlite3_bind_text(st, 1, path, -1, SQLITE_TRANSIENT);
    char *out = NULL;
    if (sqlite3_step(st) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(st, 0);
        if (t) out = strdup((const char *) t);
    }
    sqlite3_finalize(st);
    return out;
}

int main(int argc, char **argv)
{
    const char *fixdir = (argc > 1) ? argv[1] : "tests/fixtures";

    /* 1. Empty dir scan. */
    {
        char *empty = make_tmpdir("empty");
        char *dbp   = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        int rc = scan_run(db, empty, &s);
        expect(rc == 0, "empty: scan_run returns 0");
        expect(s.files_seen == 0 && s.files_added == 0 && s.files_removed == 0,
               "empty: all stats zero");
        db_close(db);
        unlink(dbp); free(dbp);
        rm_rf(empty); free(empty);
    }

    /* 2 + 3 + 4 + 5 + 6: single-MP3 lifecycle. */
    {
        char *root = make_tmpdir("life");
        char *dst  = fix_path(root, "track.mp3");
        char *src  = fix_path(fixdir, "clean_id3v24.mp3");
        if (copy_one(src, dst) != 0) {
            fprintf(stderr, "copy %s -> %s failed\n", src, dst);
            return 1;
        }

        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);

        /* 2. Insert. */
        struct scan_stats s = {0};
        int rc = scan_run(db, root, &s);
        expect(rc == 0, "life: scan_run #1 returns 0");
        expect(s.files_seen == 1 && s.files_added == 1 && s.files_skipped_unchanged == 0,
               "life: first scan adds 1 row");
        expect(s.tags_read == 1, "life: first scan reads tags of the new file");

        char *sha = select_text(db, dst, "sha256");
        expect(sha != NULL && strlen(sha) == 64, "life: sha256 column is 64 hex chars");
        char *status = select_text(db, dst, "tags_status");
        expect(status && !strcmp(status, "ok"), "life: tags_status='ok' for clean MP3");
        free(status);

        /* 3. Incremental no-op. */
        memset(&s, 0, sizeof(s));
        rc = scan_run(db, root, &s);
        expect(rc == 0, "life: scan_run #2 returns 0");
        expect(s.files_skipped_unchanged == 1 && s.files_added == 0 && s.files_updated == 0,
               "life: second scan is no-op (DAEMON-02)");
        expect(s.files_seen == 1 && s.tags_read == 0,
               "life: unchanged file is skipped before tag extraction");

        /* 4. Touch — bump mtime, expect files_updated. */
        {
            struct timespec times[2];
            clock_gettime(CLOCK_REALTIME, &times[0]);
            times[1] = times[0];
            times[1].tv_sec += 5;  /* 5s into the future to be safe */
            utimensat(AT_FDCWD, dst, times, 0);
        }
        memset(&s, 0, sizeof(s));
        rc = scan_run(db, root, &s);
        expect(rc == 0, "life: scan_run #3 (post-touch) returns 0");
        expect(s.files_updated == 1 && s.files_added == 0,
               "life: touch triggers files_updated=1 (re-hash same content)");
        expect(s.tags_read == 1, "life: touched file has its tags re-read");

        /* 5. Replace content (different bytes). All fixture MP3s encode the
         *    same 1s silence source through libmp3lame so they share audio
         *    frames; copy clean_id3v24 then append a kilobyte of payload so
         *    the post-ID3 audio bytes genuinely differ. */
        copy_one(src, dst);
        FILE *appendf = fopen(dst, "ab");
        expect(appendf != NULL, "life: open dst for append succeeds");
        if (appendf) {
            char extra[1024];
            for (size_t i = 0; i < sizeof(extra); i++) extra[i] = (char) (i & 0xff);
            fwrite(extra, 1, sizeof(extra), appendf);
            fclose(appendf);
        }
        memset(&s, 0, sizeof(s));
        rc = scan_run(db, root, &s);
        /* rc may be 1 (partial) if TagLib rejects the appended-byte file;
         * the row + sha256 update path doesn't depend on tag parsing. */
        expect(rc == 0 || rc == 1, "life: scan_run #4 (post-replace) returns 0/1");
        expect(s.files_updated == 1, "life: replacing content triggers files_updated=1");
        char *sha2 = select_text(db, dst, "sha256");
        expect(sha2 && strcmp(sha2, sha) != 0,
               "life: sha256 changed after content replacement");
        free(sha); free(sha2);

        /* 6. Delete. */
        unlink(dst);
        memset(&s, 0, sizeof(s));
        rc = scan_run(db, root, &s);
        expect(rc == 0, "life: scan_run #5 (post-delete) returns 0");
        expect(s.files_removed == 1, "life: deleted file produces files_removed=1");
        expect(track_repo_count(db) == 0, "life: row is gone after delete-sweep");

        db_close(db);
        unlink(dbp); free(dbp);
        free(dst); free(src);
        rm_rf(root); free(root);
    }

    /* 7. Broken MP3 → parse_failed. */
    {
        char *root = make_tmpdir("broken");
        char *dst  = fix_path(root, "broken.mp3");
        char *src  = fix_path(fixdir, "broken_audio.mp3");
        copy_one(src, dst);

        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        int rc = scan_run(db, root, &s);
        /* Broken MP3 returns rc=1 (partial) since it counts a parse_failed. */
        expect(rc == 0 || rc == 1, "broken: scan_run returns 0 or 1");
        expect(s.files_seen == 1, "broken: file_seen=1");

        /* TagLib 2.x is permissive about random bytes named .mp3 — it may
         * or may not return tag_read_failed. The observable invariant is
         * that the row gets tagged either 'parse_failed' (TagLib refused)
         * or 'incomplete' (TagLib parsed but no canonical fields). */
        char *status = select_text(db, dst, "tags_status");
        expect(status && (!strcmp(status, "parse_failed") || !strcmp(status, "incomplete")),
               "broken: tags_status is parse_failed or incomplete");
        free(status);

        db_close(db);
        unlink(dbp); free(dbp);
        free(dst); free(src);
        rm_rf(root); free(root);
    }

    /* 8. Missing-album-artist FLAC → incomplete. */
    {
        char *root = make_tmpdir("incomp");
        char *dst  = fix_path(root, "missing_aa.flac");
        char *src  = fix_path(fixdir, "missing_album_artist.flac");
        copy_one(src, dst);

        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        int rc = scan_run(db, root, &s);
        expect(rc == 0 || rc == 1, "incomp: scan_run returns 0 or 1");
        char *status = select_text(db, dst, "tags_status");
        expect(status && !strcmp(status, "incomplete"),
               "incomp: tags_status='incomplete'");
        free(status);
        char *warn = select_text(db, dst, "tag_warning");
        expect(warn && strlen(warn) > 0, "incomp: tag_warning is non-empty");
        free(warn);

        db_close(db);
        unlink(dbp); free(dbp);
        free(dst); free(src);
        rm_rf(root); free(root);
    }

    /* 9. Subtree sweep must not touch sibling dirs that only match the
     *    prefix under LIKE semantics: a case-only variant ("Flawed Mangoes"
     *    vs "flawed mangoes") and an underscore standing in for another
     *    character ("A_B" vs "AxB"). Deleting those rows fires the
     *    after-delete trigger and silently drops their pins. */
    {
        char *root = make_tmpdir("sibling");
        char *src  = fix_path(fixdir, "clean_id3v24.mp3");
        const char *dirs[] = { "Flawed Mangoes", "flawed mangoes", "A_B", "AxB" };
        char *paths[4];
        for (int i = 0; i < 4; i++) {
            char *d = fix_path(root, dirs[i]);
            mkdir(d, 0755);
            paths[i] = fix_path(d, "track.mp3");
            free(d);
            /* Distinct trailing bytes so each file hashes to its own sha. */
            copy_one(src, paths[i]);
            FILE *f = fopen(paths[i], "ab");
            if (f) {
                char extra[1024];
                for (size_t k = 0; k < sizeof(extra); k++) extra[k] = (char) ((k + i) & 0xff);
                fwrite(extra, 1, sizeof(extra), f);
                fclose(f);
            }
        }

        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        scan_run(db, root, &s);
        expect(track_repo_count(db) == 4, "sibling: full scan adds 4 rows");

        char *lower_sha = select_text(db, paths[1], "sha256");
        sqlite3_stmt *st = NULL;
        sqlite3_prepare_v2(db_handle(db),
            "INSERT INTO pins (unit, id, pinned, updated_at, ts) "
            "VALUES ('track', ?, 1, '2026-09-11T11:00:55.707Z', 1789124455707)",
            -1, &st, NULL);
        sqlite3_bind_text(st, 1, lower_sha, -1, SQLITE_TRANSIENT);
        sqlite3_step(st);
        sqlite3_finalize(st);

        /* Rescan one subtree of each pair. */
        for (int i = 0; i < 4; i += 2) {
            char *d = fix_path(root, dirs[i]);
            memset(&s, 0, sizeof(s));
            int rc = scan_run_subtree(db, root, d, &s);
            expect(rc == 0 || rc == 1, "sibling: subtree scan returns 0/1");
            expect(s.files_removed == 0, "sibling: subtree scan removes no sibling rows");
            free(d);
        }
        expect(track_repo_count(db) == 4, "sibling: all 4 rows survive subtree scans");

        long pins = 0;
        sqlite3_prepare_v2(db_handle(db),
            "SELECT COUNT(*) FROM pins WHERE id=?", -1, &st, NULL);
        sqlite3_bind_text(st, 1, lower_sha, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(st) == SQLITE_ROW) pins = sqlite3_column_int64(st, 0);
        sqlite3_finalize(st);
        expect(pins == 1, "sibling: pin on case-variant sibling survives");

        free(lower_sha);
        db_close(db);
        unlink(dbp); free(dbp);
        for (int i = 0; i < 4; i++) free(paths[i]);
        free(src);
        rm_rf(root); free(root);
    }

    /* 10. A file moved between dirs keeps its row (and pin) whichever
     *     subtree the watcher rescans first. The source dir rescanned alone
     *     can't know the file went elsewhere, so it must not delete; the
     *     next full scan is what reconciles real deletions. */
    {
        char *root = make_tmpdir("move");
        char *src  = fix_path(fixdir, "clean_id3v24.mp3");
        char *da = fix_path(root, "A");
        char *db_dir = fix_path(root, "B");
        mkdir(da, 0755);
        mkdir(db_dir, 0755);
        char *pa = fix_path(da, "track.mp3");
        char *pb = fix_path(db_dir, "track.mp3");
        copy_one(src, pa);

        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        scan_run(db, root, &s);
        char *sha = select_text(db, pa, "sha256");
        expect(sha != NULL, "move: row exists before the move");

        sqlite3_stmt *st = NULL;
        sqlite3_prepare_v2(db_handle(db),
            "INSERT INTO pins (unit, id, pinned, updated_at, ts) "
            "VALUES ('track', ?, 1, '2026-09-17T12:00:00.000Z', 1789646400000)",
            -1, &st, NULL);
        sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
        sqlite3_step(st);
        sqlite3_finalize(st);

        rename(pa, pb);

        /* Watcher drains the source dir first. */
        memset(&s, 0, sizeof(s));
        scan_run_subtree(db, root, da, &s);
        expect(s.files_removed == 0, "move: source-dir subtree scan removes nothing");
        expect(track_repo_count(db) == 1, "move: row survives source-dir scan");

        memset(&s, 0, sizeof(s));
        scan_run_subtree(db, root, db_dir, &s);
        char *sha_b = select_text(db, pb, "sha256");
        expect(sha_b && !strcmp(sha_b, sha), "move: row now at new path, same sha");

        long pins = 0;
        sqlite3_prepare_v2(db_handle(db),
            "SELECT COUNT(*) FROM pins WHERE id=?", -1, &st, NULL);
        sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
        if (sqlite3_step(st) == SQLITE_ROW) pins = sqlite3_column_int64(st, 0);
        sqlite3_finalize(st);
        expect(pins == 1, "move: pin survives the move");

        /* A real deletion is still reconciled — by the full scan. */
        unlink(pb);
        memset(&s, 0, sizeof(s));
        scan_run_subtree(db, root, db_dir, &s);
        expect(track_repo_count(db) == 1, "move: subtree scan leaves a deleted row for the full scan");
        memset(&s, 0, sizeof(s));
        scan_run(db, root, &s);
        expect(s.files_removed == 1 && track_repo_count(db) == 0,
               "move: full scan removes the deleted row");

        free(sha); free(sha_b);
        db_close(db);
        unlink(dbp); free(dbp);
        free(pa); free(pb); free(da); free(db_dir); free(src);
        rm_rf(root); free(root);
    }

    /* Track-row deletes must take the resident transcode with them. The
     * row delete cascades residency_state away, so a transcode left on
     * disk is referenced by nothing: Syncthing keeps shipping it and
     * rotate never manages it again. (2026-09-16: 22 such orphans.) */
    {
        char *root = make_tmpdir("orphan");
        char *dbp  = tmp_db_path();
        char d[1024];
        snprintf(d, sizeof(d), "mkdir -p '%s/archive/A' '%s/archive/B' "
                 "'%s/resident/A' '%s/resident/B'", root, root, root, root);
        system(d);
        struct nocturne_db *db = db_open(dbp, NULL, NULL);

        /* (a) unseen-sweep: archive file gone, transcode still present. */
        char gone[1024]; snprintf(gone, sizeof(gone), "%s/archive/A/gone.flac", root);
        char gone_x[1024]; snprintf(gone_x, sizeof(gone_x), "%s/resident/A/gone.opus", root);
        FILE *f = fopen(gone_x, "wb"); if (f) { fputs("opus", f); fclose(f); }
        const char *sha_gone = "1111111111111111111111111111111111111111111111111111111111111111";

        /* (b) content change: same archive path, different audio. */
        char *src = fix_path(fixdir, "clean_all.flac");
        char chg[1024]; snprintf(chg, sizeof(chg), "%s/archive/B/t.flac", root);
        copy_one(src, chg);
        free(src);
        char chg_x[1024]; snprintf(chg_x, sizeof(chg_x), "%s/resident/B/t.opus", root);
        f = fopen(chg_x, "wb"); if (f) { fputs("old audio", f); fclose(f); }
        const char *sha_old = "2222222222222222222222222222222222222222222222222222222222222222";

        char sql[8192];
        snprintf(sql, sizeof(sql),
            "INSERT INTO tracks (sha256, path, mtime_ns, size_bytes, tags_status, "
            "date_added, last_seen_at) VALUES "
            "('%s', '%s', 0, 1, 'ok', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z'), "
            "('%s', '%s', 0, 1, 'ok', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z');"
            "INSERT INTO residency_state (sha256, location, updated_at, "
            "transcode_path, transcode_size_bytes, transcode_format) VALUES "
            "('%s', 'resident', '2026-01-01T00:00:00Z', '%s', 4, 'opus'), "
            "('%s', 'resident', '2026-01-01T00:00:00Z', '%s', 9, 'opus');",
            sha_gone, gone, sha_old, chg, sha_gone, gone_x, sha_old, chg_x);
        char *err = NULL;
        sqlite3_exec(db_handle(db), sql, NULL, NULL, &err);
        expect(err == NULL, "orphan: seed rows");
        sqlite3_free(err);

        struct scan_stats s = {0};
        int rc = scan_run(db, root, &s);
        expect(rc == 0, "orphan: scan_run returns 0");
        expect(s.files_removed == 1, "orphan: unseen row swept");
        char *sha_new = select_text(db, chg, "sha256");
        expect(sha_new && strcmp(sha_new, sha_old) != 0,
               "orphan: content-changed path re-inserted under the new sha");
        free(sha_new);
        struct stat st;
        expect(stat(gone_x, &st) != 0,
               "orphan: swept row's transcode unlinked");
        expect(stat(chg_x, &st) != 0,
               "orphan: content-changed row's stale transcode unlinked");
        expect(stat(chg, &st) == 0, "orphan: archive file untouched");

        db_close(db);
        unlink(dbp); free(dbp);
        rm_rf(root); free(root);
    }

    /* 11. Reading errors never cost a row its history. Root ignores file
     *     modes, so these cases need an ordinary user. */
    if (geteuid() == 0) {
        printf("[SKIP] tests/test_scan.c: unreadable-file cases need a non-root user\n");
    } else {
        char *root = make_tmpdir("unread");
        char *src  = fix_path(fixdir, "clean_id3v24.mp3");
        char *flac = fix_path(fixdir, "clean_all.flac");
        char *da = fix_path(root, "A");
        mkdir(da, 0755);
        char *pa = fix_path(da, "in-dir.mp3");
        char *pb = fix_path(root, "file.flac");
        copy_one(src, pa);
        copy_one(flac, pb);
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        scan_run(db, root, &s);
        expect(track_repo_count(db) == 2, "unreadable: two rows to start with");

        chmod(da, 0);
        int rc = scan_run(db, root, &s);
        expect(rc == 1 && s.files_removed == 0 && track_repo_count(db) == 2,
               "unreadable: a folder that cannot be read removes nothing");
        chmod(da, 0755);

        struct timespec times[2] = { { .tv_sec = 1000 }, { .tv_sec = 1000 } };
        utimensat(AT_FDCWD, pb, times, 0);
        chmod(pb, 0);
        rc = scan_run(db, root, &s);
        expect(rc == 1 && s.files_removed == 0 && track_repo_count(db) == 2,
               "unreadable: a file that cannot be read keeps its row");
        chmod(pb, 0644);
        rc = scan_run(db, root, &s);
        expect(rc == 0 && s.files_updated == 1, "unreadable: it is read again once it can be");

        db_close(db);
        unlink(dbp); free(dbp);
        free(pa); free(pb); free(da); free(src); free(flac);
        rm_rf(root); free(root);
    }

    /* 12. A tag edit changes a FLAC's sha; the song keeps its history. A
     *     different song at the same path does not inherit it. */
    {
        char *root = make_tmpdir("retag");
        char *src  = fix_path(fixdir, "clean_all.flac");
        char *p    = fix_path(root, "t.flac");
        copy_one(src, p);
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        scan_run(db, root, &s);
        const char *seed =
            "DELETE FROM plays; DELETE FROM pins; DELETE FROM likes; DELETE FROM unsync_overrides;"
            "UPDATE tracks SET sha256='old', mtime_ns=0, date_added='2026-01-01T00:00:00Z';"
            "INSERT INTO plays (sha256, played_at, src) VALUES ('old', '2026-02-01T00:00:00Z', 'phone-X');"
            "INSERT INTO pins (unit, id, pinned, updated_at, ts) VALUES ('track', 'old', 1, '', 5);"
            "INSERT INTO likes (unit, id, liked, ts) VALUES ('track', 'old', 1, 5);"
            "INSERT INTO unsync_overrides (sha256, until, added_at) VALUES ('old', NULL, '');";
        const char *count =
            "SELECT (SELECT COUNT(*) FROM plays JOIN tracks USING (sha256)) || "
            "(SELECT COUNT(*) FROM pins JOIN tracks ON id=sha256) || "
            "(SELECT COUNT(*) FROM likes JOIN tracks ON id=sha256) || "
            "(SELECT COUNT(*) FROM unsync_overrides JOIN tracks USING (sha256)) || "
            "(SELECT date_added LIKE '2026-01-01%' FROM tracks) || "
            "(SELECT COUNT(*) FROM tracks WHERE sha256='old')";
        for (int same = 1; same >= 0; same--) {
            char *err = NULL;
            sqlite3_exec(db_handle(db), seed, NULL, NULL, &err);
            expect(err == NULL, "retag: seed history");
            sqlite3_free(err);
            if (!same) sqlite3_exec(db_handle(db), "UPDATE tracks SET title='Another song'",
                                    NULL, NULL, NULL);
            scan_run(db, root, &s);
            sqlite3_stmt *st = NULL;
            sqlite3_prepare_v2(db_handle(db), count, -1, &st, NULL);
            sqlite3_step(st);
            const char *got = (const char *) sqlite3_column_text(st, 0);
            expect(got && !strcmp(got, same ? "111110" : "000000"),
                   same ? "retag: plays, pin, like, unsync and date move to the new sha"
                        : "retag: another song at that path starts clean");
            sqlite3_finalize(st);
        }
        db_close(db);
        unlink(dbp); free(dbp);
        free(p); free(src);
        rm_rf(root); free(root);
    }

    /* 13. Two files that swap names keep their own rows. */
    {
        char *root = make_tmpdir("swap");
        char *s1 = fix_path(fixdir, "clean_id3v24.mp3");
        char *s2 = fix_path(fixdir, "clean_id3v24.mp3");
        char *p1 = fix_path(root, "1.mp3"), *p2 = fix_path(root, "2.mp3");
        copy_one(s1, p1);
        copy_one(s2, p2);
        FILE *f = fopen(p2, "ab");
        if (f) { for (int i = 0; i < 1024; i++) fputc(i & 0xff, f); fclose(f); }
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct scan_stats s = {0};
        scan_run(db, root, &s);
        char *a = select_text(db, p1, "sha256"), *b = select_text(db, p2, "sha256");
        char *tmp = fix_path(root, "tmp");
        rename(p1, tmp); rename(p2, p1); rename(tmp, p2);
        int rc = scan_run(db, root, &s);
        char *a2 = select_text(db, p2, "sha256"), *b2 = select_text(db, p1, "sha256");
        expect(rc >= 0, "swap: scan succeeds");
        expect(a && b && a2 && b2 && !strcmp(a, a2) && !strcmp(b, b2) &&
               track_repo_count(db) == 2, "swap: both rows follow their audio");
        free(a); free(b); free(a2); free(b2); free(tmp);
        db_close(db);
        unlink(dbp); free(dbp);
        free(p1); free(p2); free(s1); free(s2);
        rm_rf(root); free(root);
    }

    /* 14. Without transcoding, an .opus original that rotate moved into
     *     resident/ keeps its row; an unknown .opus there is still ignored. */
    {
        char *root = make_tmpdir("resopus");
        char cmd[1024];
        snprintf(cmd, sizeof(cmd), "mkdir -p '%s/archive' '%s/resident'", root, root);
        system(cmd);
        char *src = fix_path(fixdir, "clean_id3v24.mp3");
        char *known = fix_path(root, "resident/known.opus");
        char *other = fix_path(root, "resident/other.opus");
        copy_one(src, known);
        copy_one(src, other);
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct stat st;
        stat(known, &st);
        char sql[2048];
        snprintf(sql, sizeof(sql),
            "INSERT INTO tracks (sha256, path, mtime_ns, size_bytes, date_added, last_seen_at) "
            "VALUES ('k', '%s', %lld, %lld, '2026-01-01', '2026-01-01')", known,
            (long long) st.st_mtim.tv_sec * 1000000000LL + st.st_mtim.tv_nsec,
            (long long) st.st_size);
        sqlite3_exec(db_handle(db), sql, NULL, NULL, NULL);
        struct scan_stats s = {0};
        scan_run(db, root, &s);
        char *sha = select_text(db, known, "sha256");
        expect(sha && !strcmp(sha, "k") && track_repo_count(db) == 1,
               "resident opus: a known original is kept, an unknown file ignored");
        free(sha);
        db_close(db);
        unlink(dbp); free(dbp);
        free(known); free(other); free(src);
        rm_rf(root); free(root);
    }

    return test_finish(__FILE__);
}
