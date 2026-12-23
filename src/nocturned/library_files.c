/*
 * library_files.c — a track's footprint on disk. See library_files.h.
 *
 * Atomicity: file moves and DB updates cannot share a transaction. A move
 * converges on retry after a crash between link and unlink (EEXIST with the
 * same inode finishes the unlink) and after a crash between the tracks.path
 * and residency updates (tracks.path already under the target segment: only
 * the row is updated). A crash between unlink and the tracks.path update is
 * RACE-04 in RACES.md.
 */

#define _GNU_SOURCE

#include "library_files.h"
#include "actions.h"
#include "db.h"
#include "paths.h"
#include "rotate.h"
#include "track_repo.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include <sqlite3.h>

/* ---- test seam (mirrors migrate.c) ---- */
static library_files_link_fn g_link_override = NULL;
void library_files_set_link_fn_for_testing(library_files_link_fn fn) { g_link_override = fn; }
static int do_link(const char *o, const char *n)
{
    if (g_link_override) return g_link_override(o, n);
    return link(o, n);
}

static int mkparents(const char *path)
{
    char *dup = strdup(path);
    if (!dup) return -1;
    char *slash = strrchr(dup, '/');
    if (!slash || slash == dup) { free(dup); return 0; }
    *slash = '\0';
    int rc = paths_mkdir_p(dup, 0755);
    free(dup);
    return rc;
}

/* Copy src → dst byte-for-byte, fsync, leave src in place. Returns 0 on
 * success, -1 on failure (with dst removed). */
static int copy_only(const char *src, const char *dst)
{
    int s = open(src, O_RDONLY | O_CLOEXEC);
    if (s < 0) return -1;
    int d = open(dst, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
    if (d < 0) { close(s); return -1; }
    char *buf = malloc(64 * 1024);
    if (!buf) { close(s); close(d); unlink(dst); return -1; }
    ssize_t n;
    int rc = 0;
    while ((n = read(s, buf, 64 * 1024)) > 0) {
        ssize_t w = 0;
        while (w < n) {
            ssize_t k = write(d, buf + w, (size_t) (n - w));
            if (k < 0) { rc = -1; goto done; }
            w += k;
        }
    }
    if (n < 0) rc = -1;
done:
    free(buf);
    if (rc == 0 && fsync(d) != 0) rc = -1;
    close(d); close(s);
    if (rc != 0) { unlink(dst); return -1; }
    return 0;
}

static int copy_and_unlink(const char *src, const char *dst)
{
    if (copy_only(src, dst) != 0) return -1;
    if (unlink(src) != 0) return -1;
    return 0;
}

/* Replace the leading `archive/` segment of `cur` with `resident/`,
 * or vice versa. `cur` MUST start with <library_root>/<from>/. */
static char *swap_segment(const char *library_root, const char *cur,
                          const char *from, const char *to)
{
    size_t rootn = strlen(library_root);
    size_t fromn = strlen(from);
    if (strncmp(cur, library_root, rootn) != 0 || cur[rootn] != '/') return NULL;
    const char *rel = cur + rootn + 1;
    if (strncmp(rel, from, fromn) != 0 || rel[fromn] != '/') return NULL;
    const char *tail = rel + fromn + 1;
    size_t need = rootn + 1 + strlen(to) + 1 + strlen(tail) + 1;
    char *out = malloc(need);
    if (!out) return NULL;
    snprintf(out, need, "%s/%s/%s", library_root, to, tail);
    return out;
}

static char *lookup_track_path(struct sqlite3 *raw, const char *sha)
{
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT path FROM tracks WHERE sha256=?", -1, &stmt, NULL) != SQLITE_OK)
        return NULL;
    sqlite3_bind_text(stmt, 1, sha, -1, SQLITE_TRANSIENT);
    char *out = NULL;
    if (sqlite3_step(stmt) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(stmt, 0);
        if (t) out = strdup((const char *) t);
    }
    sqlite3_finalize(stmt);
    return out;
}

static int upsert_residency(struct sqlite3 *raw, const char *sha,
                            const char *location, const char *iso)
{
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "INSERT INTO residency_state (sha256, location, updated_at) "
            "VALUES (?, ?, ?) "
            "ON CONFLICT(sha256) DO UPDATE SET location=excluded.location, "
            "updated_at=excluded.updated_at",
            -1, &stmt, NULL) != SQLITE_OK)
        return -1;
    sqlite3_bind_text(stmt, 1, sha, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 2, location, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 3, iso, -1, SQLITE_TRANSIENT);
    int rc = sqlite3_step(stmt);
    sqlite3_finalize(stmt);
    return rc == SQLITE_DONE ? 0 : -1;
}

/* Same as upsert_residency but also writes the transcode_path / size /
 * format columns. Used only by the transcode-promote path. */
static int upsert_residency_transcode(struct sqlite3 *raw, const char *sha,
                                      const char *iso,
                                      const char *transcode_path,
                                      long long transcode_size,
                                      const char *transcode_format,
                                      const struct transcode_result *lvl)
{
    /* `lvl` NULL = the copy was not re-encoded this time (idempotent skip),
     * so whatever loudness the row already records still describes the
     * file: keep it. Otherwise record exactly what this encode did — NaN
     * (levelling off / measurement failed) is stored as NULL. */
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "INSERT INTO residency_state (sha256, location, updated_at, "
            "  transcode_path, transcode_size_bytes, transcode_format, "
            "  transcode_gain_db, transcode_lufs) "
            "VALUES (?1, 'resident', ?2, ?3, ?4, ?5, ?6, ?7) "
            "ON CONFLICT(sha256) DO UPDATE SET location='resident', "
            "  updated_at=excluded.updated_at, "
            "  transcode_path=excluded.transcode_path, "
            "  transcode_size_bytes=excluded.transcode_size_bytes, "
            "  transcode_format=excluded.transcode_format, "
            "  transcode_gain_db=CASE WHEN ?8 THEN residency_state.transcode_gain_db "
            "                         ELSE excluded.transcode_gain_db END, "
            "  transcode_lufs=CASE WHEN ?8 THEN residency_state.transcode_lufs "
            "                      ELSE excluded.transcode_lufs END",
            -1, &stmt, NULL) != SQLITE_OK)
        return -1;
    sqlite3_bind_text(stmt, 1, sha, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 2, iso, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 3, transcode_path, -1, SQLITE_TRANSIENT);
    sqlite3_bind_int64(stmt, 4, transcode_size);
    sqlite3_bind_text(stmt, 5, transcode_format, -1, SQLITE_TRANSIENT);
    if (lvl && !isnan(lvl->gain_db)) sqlite3_bind_double(stmt, 6, lvl->gain_db);
    else sqlite3_bind_null(stmt, 6);
    if (lvl && !isnan(lvl->source_lufs)) sqlite3_bind_double(stmt, 7, lvl->source_lufs);
    else sqlite3_bind_null(stmt, 7);
    sqlite3_bind_int(stmt, 8, lvl == NULL);
    int rc = sqlite3_step(stmt);
    sqlite3_finalize(stmt);
    return rc == SQLITE_DONE ? 0 : -1;
}

/* Demote in transcode mode: clear transcode_* columns alongside flipping
 * location to 'archive'. */
static int upsert_residency_archive_clear_transcode(struct sqlite3 *raw,
                                                    const char *sha,
                                                    const char *iso)
{
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "INSERT INTO residency_state (sha256, location, updated_at, "
            "  transcode_path, transcode_size_bytes, transcode_format) "
            "VALUES (?, 'archive', ?, NULL, NULL, NULL) "
            "ON CONFLICT(sha256) DO UPDATE SET location='archive', "
            "  updated_at=excluded.updated_at, "
            "  transcode_path=NULL, "
            "  transcode_size_bytes=NULL, "
            "  transcode_format=NULL, "
            "  transcode_gain_db=NULL, "
            "  transcode_lufs=NULL",
            -1, &stmt, NULL) != SQLITE_OK)
        return -1;
    sqlite3_bind_text(stmt, 1, sha, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 2, iso, -1, SQLITE_TRANSIENT);
    int rc = sqlite3_step(stmt);
    sqlite3_finalize(stmt);
    return rc == SQLITE_DONE ? 0 : -1;
}

/* Read the current transcode_path for a sha (NULL if absent). Caller frees. */
static char *lookup_transcode_path(struct sqlite3 *raw, const char *sha)
{
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT transcode_path FROM residency_state WHERE sha256=?",
            -1, &stmt, NULL) != SQLITE_OK)
        return NULL;
    sqlite3_bind_text(stmt, 1, sha, -1, SQLITE_TRANSIENT);
    char *out = NULL;
    if (sqlite3_step(stmt) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(stmt, 0);
        if (t) out = strdup((const char *) t);
    }
    sqlite3_finalize(stmt);
    return out;
}

/* Replace the file extension on `path` with `new_ext` (which must include
 * the leading dot). If `path` has no dot in its basename, append. Caller
 * frees. */
static char *path_with_ext(const char *path, const char *new_ext)
{
    if (!path || !new_ext) return NULL;
    const char *slash = strrchr(path, '/');
    const char *base = slash ? slash + 1 : path;
    const char *dot = strrchr(base, '.');
    size_t prefix_len = dot ? (size_t)(dot - path) : strlen(path);
    size_t ext_len = strlen(new_ext);
    char *out = malloc(prefix_len + ext_len + 1);
    if (!out) return NULL;
    memcpy(out, path, prefix_len);
    memcpy(out + prefix_len, new_ext, ext_len);
    out[prefix_len + ext_len] = '\0';
    return out;
}

/* The resident path a transcode of `sha` belongs at: `resident_path` (its
 * archive path with the segment swapped) with `new_ext`. Two sources in one
 * folder that differ only in extension (01.flac + 01.mp3) would both map to
 * 01.opus and share one file, so all but the lowest sha get their sha in the
 * name. That depends only on the tracks table, never on what is resident, so
 * a name does not change as tracks come and go. Caller frees. */
static char *transcode_path_for(struct sqlite3 *raw, const char *sha,
                                const char *archive_path,
                                const char *resident_path,
                                const char *new_ext)
{
    char *plain = path_with_ext(resident_path, new_ext);
    char *stem = path_with_ext(archive_path, ".");
    if (!plain || !stem) { free(plain); free(stem); return NULL; }

    /* "<stem>." up to "<stem>/": a range on the path index. A further dot
     * means a longer stem ("01.live.flac"), which maps elsewhere. */
    sqlite3_stmt *st = NULL;
    int twin = -1;
    if (sqlite3_prepare_v2(raw,
            "SELECT 1 FROM tracks "
            "WHERE path >= ?1 AND path < substr(?1, 1, length(?1) - 1) || '/' "
            "  AND instr(substr(path, length(?1) + 1), '.') = 0 "
            "  AND instr(substr(path, length(?1) + 1), '/') = 0 "
            "  AND sha256 < ?2 LIMIT 1",
            -1, &st, NULL) == SQLITE_OK) {
        sqlite3_bind_text(st, 1, stem, -1, SQLITE_TRANSIENT);
        sqlite3_bind_text(st, 2, sha, -1, SQLITE_TRANSIENT);
        int rc = sqlite3_step(st);
        twin = rc == SQLITE_ROW ? 1 : rc == SQLITE_DONE ? 0 : -1;
    }
    sqlite3_finalize(st);
    free(stem);
    if (twin == 0) return plain;

    char *out = NULL;
    if (twin == 1) {
        char *ext = NULL;
        if (asprintf(&ext, ".%.8s%s", sha, new_ext) >= 0) {
            out = path_with_ext(resident_path, ext);
            free(ext);
        }
    }
    free(plain);
    return out;
}

/* Who else uses `path`: 2 if it is a track's original, 1 if another track's
 * residency row records it as its transcode, 0 if nobody, -1 on a DB error. */
static int path_taken(struct sqlite3 *raw, const char *sha, const char *path)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT CASE "
            "  WHEN EXISTS (SELECT 1 FROM tracks WHERE path = ?1) THEN 2 "
            "  WHEN EXISTS (SELECT 1 FROM residency_state "
            "               WHERE transcode_path = ?1 AND sha256 <> ?2) THEN 1 "
            "  ELSE 0 END",
            -1, &st, NULL) != SQLITE_OK) return -1;
    sqlite3_bind_text(st, 1, path, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(st, 2, sha, -1, SQLITE_TRANSIENT);
    int hit = sqlite3_step(st) == SQLITE_ROW ? sqlite3_column_int(st, 0) : -1;
    sqlite3_finalize(st);
    return hit;
}

int library_files_has_transcode(struct nocturne_db *db, const char *sha)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(db_handle(db),
            "SELECT EXISTS (SELECT 1 FROM residency_state "
            "               WHERE sha256 = ?1 AND transcode_path IS NOT NULL)",
            -1, &st, NULL) != SQLITE_OK) return -1;
    sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
    int hit = sqlite3_step(st) == SQLITE_ROW ? sqlite3_column_int(st, 0) : -1;
    sqlite3_finalize(st);
    return hit;
}

int library_files_transcode_shared(struct nocturne_db *db, const char *sha)
{
    struct sqlite3 *raw = db_handle(db);
    char *path = lookup_transcode_path(raw, sha);
    int hit = path ? path_taken(raw, sha, path) : 0;
    free(path);
    return hit > 0;
}

/* Album-folder cover sidecars to propagate from archive/ → resident/.
 * Phone-side AlbumArtRepository falls back to these when MMR returns no
 * embedded picture (opus drops it during transcode). Without the link,
 * Syncthing only ships the resident audio and the phone gets no art. */
const char *const COVER_SIDECAR_NAMES[] = {
    "cover.jpg", "cover.png", "folder.jpg", "folder.png", NULL,
};

/* Hardlink (or copy on EXDEV) every cover sidecar that exists in
 * `archive_audio_path`'s directory into the corresponding directory of
 * `resident_audio_path`. Idempotent: skips when the destination already
 * exists. Best-effort — sidecar failures are logged but never fail the
 * rotate (a missing cover is cosmetic, not a sync correctness issue). */
static void link_album_covers(const char *archive_audio_path,
                              const char *resident_audio_path)
{
    if (!archive_audio_path || !resident_audio_path) return;
    const char *a_slash = strrchr(archive_audio_path, '/');
    const char *r_slash = strrchr(resident_audio_path, '/');
    if (!a_slash || !r_slash) return;
    size_t a_dirlen = (size_t)(a_slash - archive_audio_path);
    size_t r_dirlen = (size_t)(r_slash - resident_audio_path);

    for (int i = 0; COVER_SIDECAR_NAMES[i]; i++) {
        const char *name = COVER_SIDECAR_NAMES[i];
        size_t nlen = strlen(name);
        char *src = malloc(a_dirlen + 1 + nlen + 1);
        char *dst = malloc(r_dirlen + 1 + nlen + 1);
        if (!src || !dst) { free(src); free(dst); continue; }
        memcpy(src, archive_audio_path, a_dirlen);
        src[a_dirlen] = '/';
        memcpy(src + a_dirlen + 1, name, nlen + 1);
        memcpy(dst, resident_audio_path, r_dirlen);
        dst[r_dirlen] = '/';
        memcpy(dst + r_dirlen + 1, name, nlen + 1);

        struct stat sst;
        if (stat(src, &sst) != 0 || !S_ISREG(sst.st_mode)) {
            free(src); free(dst);
            continue;
        }
        struct stat dst_st;
        if (stat(dst, &dst_st) == 0) {
            free(src); free(dst);
            continue;  /* sidecar already present — leave it alone */
        }

        /* Ensure the destination directory exists. The audio promote
         * created resident/<artist>/<album> via mkparents on the audio
         * file path — but if rotate is being called for cover sidecar
         * propagation OUTSIDE the promote path (e.g. backfill loop on
         * a track whose resident dir was somehow lost), the directory
         * might not exist yet, and link() / open() would fail with
         * ENOENT. Belt-and-suspenders mkparents on the dst sidecar. */
        if (mkparents(dst) != 0) {
            fprintf(stderr,
                "rotate: cover sidecar mkparents(%s) failed: %s\n",
                dst, strerror(errno));
            free(src); free(dst);
            continue;
        }

        int rc = do_link(src, dst);
        if (rc != 0 && errno == EXDEV) {
            if (copy_only(src, dst) != 0) {
                fprintf(stderr,
                    "rotate: cover sidecar %s → %s cross-fs copy failed: %s\n",
                    src, dst, strerror(errno));
            }
        } else if (rc != 0 && errno != EEXIST) {
            fprintf(stderr,
                "rotate: cover sidecar link(%s, %s) failed: %s (errno=%d)\n",
                src, dst, strerror(errno), errno);
        }
        free(src); free(dst);
    }
}

/* Transcode-mode promote (archive → resident). archive/X.flac stays; the
 * transcode lands at swap_segment + extension swap; residency_state gets
 * location + transcode metadata. tracks.path UNCHANGED. */
void library_files_promote_free(struct library_files_promote *p)
{
    free(p->archive_path);
    free(p->transcode_path);
    free(p->tmp_dir);
    p->archive_path = NULL;
    p->transcode_path = NULL;
    p->tmp_dir = NULL;
}

int library_files_promote_begin(struct nocturne_db *db, const char *library_root,
                                const char *sha, const struct transcode_cfg *tc,
                                struct library_files_promote *j,
                                struct rotate_stats *out)
{
    memset(j, 0, sizeof(*j));
    j->sha = sha;

    struct sqlite3 *raw = db_handle(db);
    char *archive_path = lookup_track_path(raw, sha);
    if (!archive_path) {
        fprintf(stderr, "rotate: no tracks row for %.*s; skipping\n",
                (int) strlen(sha), sha);
        out->errors++;
        return -1;
    }

    /* tracks.path must point under archive/. If it's under resident/ this
     * library hasn't been migrated yet — refuse rather than silently doing
     * the wrong thing. */
    char *resident_dir_path = swap_segment(library_root, archive_path, "archive", "resident");
    if (!resident_dir_path) {
        fprintf(stderr,
            "rotate: %.*s tracks.path %.*s is not under archive/; "
            "run `nocturned transcode-migrate --apply` first\n",
            (int) strlen(sha), sha,
            (int) strlen(archive_path), archive_path);
        out->errors++;
        free(archive_path);
        return -1;
    }

    const char *new_ext = transcode_dst_ext(tc);
    if (!new_ext) {
        fprintf(stderr,
            "rotate: unsupported transcode format %s\n",
            tc->format ? tc->format : "(null)");
        out->errors++;
        free(archive_path);
        free(resident_dir_path);
        return -1;
    }

    char *transcode_path = transcode_path_for(raw, sha, archive_path,
                                              resident_dir_path, new_ext);
    free(resident_dir_path);
    if (!transcode_path ||
        asprintf(&j->tmp_dir, "%s/" TRANSCODE_TMP_DIR, library_root) < 0) {
        j->tmp_dir = NULL;
        out->errors++;
        free(archive_path); free(transcode_path);
        return -1;
    }

    /* Idempotence: existing transcode at the same path → skip the ffmpeg
     * run, just refresh the residency row. Not when another row records that
     * file too: it may hold the other track's audio, so encode over it. A
     * file that is some track's original must never be encoded over. */
    int taken = path_taken(raw, sha, transcode_path);
    if (taken < 0 || taken == 2) {
        fprintf(stderr, "rotate: %s: %s %s; skipping\n", sha, transcode_path,
                taken == 2 ? "is another track's original" : "lookup failed");
        out->errors++;
        free(archive_path); free(transcode_path);
        free(j->tmp_dir);
        j->tmp_dir = NULL;
        return -1;
    }
    struct stat st;
    j->already = (taken == 0 && stat(transcode_path, &st) == 0 &&
                  S_ISREG(st.st_mode));

    if (!j->already && mkparents(transcode_path) != 0) {
        fprintf(stderr, "rotate: mkdir -p for %.*s failed: %s\n",
                (int) strlen(transcode_path), transcode_path,
                strerror(errno));
        out->errors++;
        free(archive_path); free(transcode_path);
        free(j->tmp_dir);
        j->tmp_dir = NULL;
        return -1;
    }
    j->archive_path = archive_path;
    j->transcode_path = transcode_path;
    return 0;
}

int library_files_promote_end(struct nocturne_db *db,
                              struct library_files_promote *j,
                              const struct transcode_cfg *tc, int encode_rc,
                              const struct transcode_result *lvl,
                              const char *iso, struct rotate_stats *out)
{
    struct sqlite3 *raw = db_handle(db);
    const char *sha = j->sha;
    struct stat st;

    if (!j->already) {
        if (encode_rc != 0) {
            fprintf(stderr, "rotate: transcode failed for %.*s (rc=%d)\n",
                    (int) strlen(sha), sha, encode_rc);
            out->errors++;
            /* No partial output to clean up: transcode_audio_atomic only
             * renames finished files into resident/. */
            library_files_promote_free(j);
            return -1;
        }
    }
    if (stat(j->transcode_path, &st) != 0) {
        fprintf(stderr, "rotate: stat(%s) post-transcode failed: %s\n",
                j->transcode_path, strerror(errno));
        out->errors++;
        library_files_promote_free(j);
        return -1;
    }

    if (upsert_residency_transcode(raw, sha, iso, j->transcode_path,
                                   (long long) st.st_size, tc->format,
                                   j->already ? NULL : lvl) != 0) {
        fprintf(stderr, "rotate: residency_state upsert for %.*s failed\n",
                (int) strlen(sha), sha);
        out->errors++;
        library_files_promote_free(j);
        return -1;
    }

    /* Cover sidecar propagation: archive/<album>/cover.jpg has to reach the
     * phone alongside the transcode for AlbumArtRepository to render art for
     * opus tracks (which lose embedded picture during the encode). Idempotent
     * + best-effort — failures don't fail the promote. */
    link_album_covers(j->archive_path, j->transcode_path);

    int already = j->already;
    library_files_promote_free(j);
    if (already) out->already_applied++;
    return already ? 1 : 0;
}

/* Transcode-mode demote (resident → archive). Unlink the resident
 * transcode (if present), clear residency_state.transcode_*, set
 * location='archive'. archive/X.flac unchanged. */
int library_files_demote(struct nocturne_db *db, const char *sha,
                         const char *iso, struct rotate_stats *out)
{
    struct sqlite3 *raw = db_handle(db);
    char *transcode_path = lookup_transcode_path(raw, sha);
    if (transcode_path) {
        /* A file somebody else records too stays for them. */
        if (path_taken(raw, sha, transcode_path) == 0 &&
            unlink(transcode_path) != 0 && errno != ENOENT) {
            fprintf(stderr, "rotate: unlink(%s) failed: %s\n",
                    transcode_path, strerror(errno));
            /* Keep the row: clearing it would leave the file on the phone
             * with nothing referring to it. The next rotate retries. */
            out->errors++;
            free(transcode_path);
            return -1;
        }
        free(transcode_path);
    }
    return library_files_forget_copy(db, sha, iso, out);
}

int library_files_forget_copy(struct nocturne_db *db, const char *sha,
                              const char *iso, struct rotate_stats *out)
{
    if (upsert_residency_archive_clear_transcode(db_handle(db), sha, iso) != 0) {
        fprintf(stderr, "rotate: residency clear for %.*s failed\n",
                (int) strlen(sha), sha);
        out->errors++;
        return -1;
    }
    return 0;
}

/* Point residency_state.transcode_path at a relocated transcode. Size is
 * refreshed from disk; location and format are left as they were. */
static int update_transcode_path(struct sqlite3 *raw, const char *sha,
                                 const char *transcode_path,
                                 long long transcode_size, const char *iso)
{
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "UPDATE residency_state SET transcode_path=?, "
            "  transcode_size_bytes=?, updated_at=? WHERE sha256=?",
            -1, &stmt, NULL) != SQLITE_OK)
        return -1;
    sqlite3_bind_text(stmt, 1, transcode_path, -1, SQLITE_TRANSIENT);
    sqlite3_bind_int64(stmt, 2, transcode_size);
    sqlite3_bind_text(stmt, 3, iso, -1, SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 4, sha, -1, SQLITE_TRANSIENT);
    int rc = sqlite3_step(stmt);
    sqlite3_finalize(stmt);
    return rc == SQLITE_DONE ? 0 : -1;
}

/* Transcode-mode relocation. The resident transcode lives at a path
 * DERIVED from tracks.path (swap archive→resident, swap extension). When
 * the archive FLAC moves — beets renaming a dir, e.g. a case merge
 * archive/ERRA/… → archive/Erra/… — the scan updates tracks.path (sha
 * unchanged) but nothing moved the transcode, and filter_resident_present
 * only checks that the OLD transcode still exists. The stale copy then sat
 * at resident/ERRA/… forever while newer tracks landed in resident/Erra/…,
 * and the phone's case-insensitive storage deadlocked Syncthing on the two
 * spellings.
 *
 * For a DB-resident sha (the caller has checked its transcode is present),
 * compute the expected path and, if it differs, rename the existing file
 * there — no re-transcode — then update the row and re-link the album
 * covers. The expected path keeps the EXISTING file's extension so a
 * rename can never mislabel contents (format changes are not handled
 * here). If the expected path is already occupied by a regular file
 * (half-finished earlier relocation), the stale copy is unlinked and the
 * row adopts the file that is there.
 *
 * Old resident dirs are left to library_files_tidy, which runs after the
 * demotes. */
void library_files_relocate(struct nocturne_db *db, const char *library_root,
                            const char *sha, const char *iso,
                            struct rotate_stats *out)
{
    struct sqlite3 *raw = db_handle(db);
    char *archive_path = lookup_track_path(raw, sha);
    char *cur = lookup_transcode_path(raw, sha);
    char *res_base = archive_path
        ? swap_segment(library_root, archive_path, "archive", "resident")
        : NULL;
    /* Only touch transcodes that are themselves under resident/. */
    char *cur_check = cur
        ? swap_segment(library_root, cur, "resident", "resident")
        : NULL;
    const char *cur_slash = cur ? strrchr(cur, '/') : NULL;
    const char *cur_ext = cur_slash ? strrchr(cur_slash, '.') : NULL;
    char *expected = (res_base && cur_check && cur_ext)
        ? transcode_path_for(raw, sha, archive_path, res_base, cur_ext) : NULL;
    free(res_base);
    free(cur_check);

    if (!expected || !strcmp(expected, cur)) {
        free(archive_path); free(cur); free(expected);
        return;
    }

    struct stat st;
    int occupied = (lstat(expected, &st) == 0);
    if (occupied && !S_ISREG(st.st_mode)) {
        fprintf(stderr,
            "rotate: relocate %s: %s exists and is not a regular file; "
            "skipping\n", sha, expected);
        out->errors++;
        free(archive_path); free(cur); free(expected);
        return;
    }
    if (occupied && path_taken(raw, sha, expected) != 0) {
        /* Another track's copy, which moves away on its own turn. Adopting it
         * would play the wrong song; the next rotate gets the free name. */
        fprintf(stderr, "rotate: relocate %s: %s belongs to another track; "
                "will retry\n", sha, expected);
        free(archive_path); free(cur); free(expected);
        return;
    }
    if (occupied) {
        if (unlink(cur) != 0 && errno != ENOENT) {
            fprintf(stderr, "rotate: relocate unlink(%s) failed: %s\n",
                    cur, strerror(errno));
            out->errors++;
            free(archive_path); free(cur); free(expected);
            return;
        }
    } else {
        if (mkparents(expected) != 0 || rename(cur, expected) != 0 ||
            stat(expected, &st) != 0) {
            fprintf(stderr, "rotate: relocate %s → %s failed: %s\n",
                    cur, expected, strerror(errno));
            out->errors++;
            free(archive_path); free(cur); free(expected);
            return;
        }
    }
    if (update_transcode_path(raw, sha, expected,
                              (long long) st.st_size, iso) != 0) {
        fprintf(stderr,
            "rotate: residency_state relocate update for %s failed\n", sha);
        out->errors++;
        free(archive_path); free(cur); free(expected);
        return;
    }
    fprintf(stderr, "rotate: relocated %s → %s\n", cur, expected);
    link_album_covers(archive_path, expected);
    out->relocated++;
    free(archive_path); free(cur); free(expected);
}

static int is_cover_sidecar_name(const char *name)
{
    for (int i = 0; COVER_SIDECAR_NAMES[i]; i++)
        if (!strcmp(name, COVER_SIDECAR_NAMES[i])) return 1;
    return 0;
}

/* Post-order prune of one directory under resident/. Returns 1 if `dir`
 * was removed, 0 if it was kept.
 *
 * A directory is removed only when, after its subdirectories have been
 * pruned, every remaining entry is a regular file named in
 * COVER_SIDECAR_NAMES — the files rotate itself propagates. Those are
 * unlinked, then the dir is rmdir'd. Anything else (audio, unknown files,
 * symlinks, dot-entries such as Syncthing's .stfolder / temp files)
 * keeps the dir, untouched. Dot-directories are never descended into. */
static int prune_dir(const char *dir)
{
    DIR *d = opendir(dir);
    if (!d) return 0;
    int keep = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        const char *name = de->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        if (name[0] == '.') { keep = 1; continue; }
        size_t need = strlen(dir) + 1 + strlen(name) + 1;
        char *child = malloc(need);
        if (!child) { keep = 1; continue; }
        snprintf(child, need, "%s/%s", dir, name);
        struct stat st;
        if (lstat(child, &st) != 0) {
            keep = 1;
        } else if (S_ISDIR(st.st_mode)) {
            if (!prune_dir(child)) keep = 1;
        } else if (!(S_ISREG(st.st_mode) && is_cover_sidecar_name(name))) {
            keep = 1;
        }
        free(child);
    }
    closedir(d);
    if (keep) return 0;

    /* Second pass: only known sidecars remain. Re-check each before
     * unlinking so a file that appeared mid-walk is never removed. */
    d = opendir(dir);
    if (!d) return 0;
    while ((de = readdir(d)) != NULL) {
        const char *name = de->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        if (!is_cover_sidecar_name(name)) { keep = 1; continue; }
        size_t need = strlen(dir) + 1 + strlen(name) + 1;
        char *child = malloc(need);
        if (!child) { keep = 1; continue; }
        snprintf(child, need, "%s/%s", dir, name);
        struct stat st;
        if (lstat(child, &st) == 0 && S_ISREG(st.st_mode)) {
            if (unlink(child) != 0) keep = 1;
        } else {
            keep = 1;
        }
        free(child);
    }
    closedir(d);
    if (keep) return 0;
    if (rmdir(dir) != 0) {
        if (errno != ENOTEMPTY && errno != EEXIST)
            fprintf(stderr, "rotate: prune rmdir(%s) failed: %s\n",
                    dir, strerror(errno));
        return 0;
    }
    fprintf(stderr, "rotate: pruned %s\n", dir);
    return 1;
}

/* (dev, ino) identity of every file residency_state references. Matching
 * by inode rather than by path string means a library_root spelled
 * differently from the stored paths (symlink, trailing slash) can never
 * make every resident file look unreferenced. */
struct file_id { dev_t dev; ino_t ino; };
struct file_id_set { struct file_id *v; size_t n, cap; };

static int file_id_cmp(const void *a, const void *b)
{
    const struct file_id *x = a, *y = b;
    if (x->dev != y->dev) return x->dev < y->dev ? -1 : 1;
    if (x->ino != y->ino) return x->ino < y->ino ? -1 : 1;
    return 0;
}

static int file_id_set_has(const struct file_id_set *s, const struct stat *st)
{
    struct file_id k = { st->st_dev, st->st_ino };
    return s->n && bsearch(&k, s->v, s->n, sizeof(k), file_id_cmp) != NULL;
}

/* Extensions rotate's transcode promote can produce (transcode_dst_ext,
 * minus .flac: a resident .flac may be a pre-migration original). */
static int is_transcode_output_name(const char *name)
{
    const char *dot = strrchr(name, '.');
    return dot && (!strcmp(dot, ".opus") || !strcmp(dot, ".m4a"));
}

static void remove_orphans_in(const char *dir, const struct file_id_set *refs,
                              struct rotate_stats *out)
{
    DIR *d = opendir(dir);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        const char *name = de->d_name;
        if (name[0] == '.') continue;   /* ., .., .stfolder, Syncthing temps */
        size_t need = strlen(dir) + 1 + strlen(name) + 1;
        char *child = malloc(need);
        if (!child) continue;
        snprintf(child, need, "%s/%s", dir, name);
        struct stat st;
        if (lstat(child, &st) == 0) {
            if (S_ISDIR(st.st_mode)) {
                remove_orphans_in(child, refs, out);
            } else if (S_ISREG(st.st_mode) && is_transcode_output_name(name) &&
                       !file_id_set_has(refs, &st)) {
                if (unlink(child) == 0) {
                    fprintf(stderr, "rotate: removed orphan %s\n", child);
                    out->orphans_removed++;
                } else {
                    fprintf(stderr, "rotate: unlink orphan %s failed: %s\n",
                            child, strerror(errno));
                }
            }
        }
        free(child);
    }
    closedir(d);
}

/* Transcode mode ONLY: delete audio under resident/ that no
 * residency_state.transcode_path or tracks.path references. Those files are derived — the
 * archive FLAC is the source — and nothing manages them: no covers, never
 * demoted, and they pin their dirs against prune_resident_tree. They came
 * from tracks rows deleted while their transcode stayed on disk (see
 * track_repo_delete). Never called in non-transcode mode, where resident
 * files ARE the originals. If the reference set cannot be read, nothing is
 * removed. */
static void remove_orphan_transcodes(struct sqlite3 *raw,
                                     const char *library_root,
                                     struct rotate_stats *out)
{
    struct file_id_set refs = {0};
    sqlite3_stmt *stmt = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT transcode_path FROM residency_state "
            "WHERE transcode_path IS NOT NULL "
            /* Originals that predate transcoding still live under resident/
             * until transcode-migrate moves them; .opus and .m4a ones look
             * just like transcodes. */
            "UNION ALL SELECT path FROM tracks "
            "WHERE instr(path, '/resident/') > 0",
            -1, &stmt, NULL) != SQLITE_OK)
        return;
    int rc;
    while ((rc = sqlite3_step(stmt)) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(stmt, 0);
        struct stat st;
        if (!t || stat((const char *) t, &st) != 0) continue;
        if (refs.n == refs.cap) {
            size_t nc = refs.cap ? refs.cap * 2 : 256;
            struct file_id *nv = realloc(refs.v, nc * sizeof(*nv));
            if (!nv) { rc = SQLITE_NOMEM; break; }
            refs.v = nv; refs.cap = nc;
        }
        refs.v[refs.n].dev = st.st_dev;
        refs.v[refs.n].ino = st.st_ino;
        refs.n++;
    }
    sqlite3_finalize(stmt);
    if (rc != SQLITE_DONE) {
        fprintf(stderr, "rotate: orphan sweep skipped (reference read failed)\n");
        free(refs.v);
        return;
    }
    if (refs.n > 1) qsort(refs.v, refs.n, sizeof(*refs.v), file_id_cmp);

    size_t need = strlen(library_root) + sizeof("/resident");
    char *root = malloc(need);
    if (root) {
        snprintf(root, need, "%s/resident", library_root);
        remove_orphans_in(root, &refs, out);
        free(root);
    }
    free(refs.v);
}

/* Remove resident directories left holding no audio — the old album dir
 * after a relocation or demote keeps only its hardlinked cover.jpg, which
 * keeps the (possibly stale-case) dir alive on the phone. Walks every
 * child of <library_root>/resident; resident/ itself is never removed.
 * Best-effort: never bumps out->errors. */
static void prune_resident_tree(const char *library_root)
{
    size_t need = strlen(library_root) + sizeof("/resident");
    char *root = malloc(need);
    if (!root) return;
    snprintf(root, need, "%s/resident", library_root);
    DIR *d = opendir(root);
    if (!d) { free(root); return; }
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        const char *name = de->d_name;
        if (name[0] == '.') continue;   /* ., .., .stfolder, .nomedia, … */
        size_t cn = strlen(root) + 1 + strlen(name) + 1;
        char *child = malloc(cn);
        if (!child) continue;
        snprintf(child, cn, "%s/%s", root, name);
        struct stat st;
        if (lstat(child, &st) == 0 && S_ISDIR(st.st_mode)) prune_dir(child);
        free(child);
    }
    closedir(d);
    free(root);
}

/* Apply one direction of motion. `from`/`to` are the path segment
 * names; `target_location` is what residency_state should record after
 * this move.
 *
 * Returns:
 *    0 — file moved successfully
 *    1 — already_applied (file was at destination; only DB updated)
 *   -1 — per-track failure (counted in errors before return) */
static int move_one(struct nocturne_db *db, const char *library_root,
                    const char *sha, const char *from, const char *to,
                    const char *target_location, const char *iso,
                    struct rotate_stats *out)
{
    struct sqlite3 *raw = db_handle(db);
    char *cur = lookup_track_path(raw, sha);
    if (!cur) {
        fprintf(stderr, "rotate: no tracks row for %.*s; skipping\n",
                (int) strlen(sha), sha);
        out->errors++;
        return -1;
    }

    /* The current path may legitimately be EITHER under from/ (normal
     * case) or already under to/ (recovery: previous run unlinked
     * source but DB update didn't persist). Handle both. */
    char *new_path = swap_segment(library_root, cur, from, to);
    char *recovery_path = NULL;
    if (!new_path) {
        /* Maybe the path is already at to/ — try the inverse swap to
         * see if cur lives under to/. */
        recovery_path = swap_segment(library_root, cur, to, from);
        if (recovery_path) {
            /* cur is at to/<rel>; from-side is recovery_path. The file
             * IS where target_location says it should be. Just update
             * DB metadata. */
            free(recovery_path);
            int u = upsert_residency(raw, sha, target_location, iso);
            free(cur);
            if (u != 0) { out->errors++; return -1; }
            out->already_applied++;
            return 1;
        }
        fprintf(stderr,
            "rotate: %.*s tracks.path %.*s does not match expected "
            "%s/ or %s/ layout; skipping\n",
            (int) strlen(sha), sha, (int) strlen(cur), cur, from, to);
        out->errors++;
        free(cur);
        return -1;
    }

    if (mkparents(new_path) != 0) {
        fprintf(stderr,
            "rotate: mkdir -p for %.*s failed: %s\n",
            (int) strlen(new_path), new_path, strerror(errno));
        out->errors++;
        free(cur); free(new_path);
        return -1;
    }

    int rc = do_link(cur, new_path);
    int link_errno = errno;

    int already = 0;
    if (rc != 0 && link_errno == EEXIST) {
        struct stat a, b;
        if (stat(cur, &a) == 0 && stat(new_path, &b) == 0 &&
            a.st_dev == b.st_dev && a.st_ino == b.st_ino) {
            /* same inode → fall through to unlink + DB update.
             * Count as already_applied: the file is already where
             * residency_state will say it should be. */
            rc = 0;
            already = 1;
            out->already_applied++;
        } else {
            fprintf(stderr,
                "rotate: %.*s: destination %.*s exists with different "
                "inode; skipping\n",
                (int) strlen(sha), sha,
                (int) strlen(new_path), new_path);
            out->errors++;
            free(cur); free(new_path);
            return -1;
        }
    }
    if (rc != 0 && link_errno == EXDEV) {
        fprintf(stderr,
            "rotate: %.*s on cross-fs; falling back to copy+unlink\n",
            (int) strlen(sha), sha);
        if (copy_and_unlink(cur, new_path) != 0) {
            fprintf(stderr,
                "rotate: cross-fs copy failed for %.*s: %s\n",
                (int) strlen(sha), sha, strerror(errno));
            out->errors++;
            free(cur); free(new_path);
            return -1;
        }
        out->fallback_copies++;
        /* track_repo + residency below */
    } else if (rc != 0) {
        fprintf(stderr,
            "rotate: link(%.*s, %.*s) failed: %s\n",
            (int) strlen(cur), cur,
            (int) strlen(new_path), new_path, strerror(link_errno));
        out->errors++;
        free(cur); free(new_path);
        return -1;
    } else {
        if (unlink(cur) != 0 && errno != ENOENT) {
            fprintf(stderr,
                "rotate: unlink(%.*s) failed: %s\n",
                (int) strlen(cur), cur, strerror(errno));
            out->errors++;
        }
    }

    if (track_repo_update_path(db, sha, new_path, iso) != 0) {
        fprintf(stderr, "rotate: tracks.path update for %.*s failed\n",
                (int) strlen(sha), sha);
        out->errors++;
    }
    if (upsert_residency(raw, sha, target_location, iso) != 0) {
        fprintf(stderr, "rotate: residency_state upsert for %.*s failed\n",
                (int) strlen(sha), sha);
        out->errors++;
    }

    /* Promote-only sidecar propagation: when moving archive→resident, also
     * hardlink the album's cover.jpg-style sidecars into resident/<album>/
     * so Syncthing ships them to the phone for AlbumArtRepository fallback.
     * `cur` is the old archive path; its directory still holds the sidecar
     * after the audio unlink. Skip on demote — sidecar can stay where it is. */
    if (!strcmp(target_location, "resident")) {
        link_album_covers(cur, new_path);
    }

    free(cur);
    free(new_path);
    return already ? 1 : 0;
}

/* Ensure <library_root>/resident/.nomedia exists. Syncthing's `sync-files`
 * folder is rooted at resident/, so this empty sentinel rides over to the
 * phone and tells Android's MediaScanner to skip the entire subtree —
 * cover.jpg sidecars stop appearing in Photos/Gallery. Best-effort: log on
 * unexpected error, never bump out->errors. */
void library_files_mark_resident_tree(const char *library_root)
{
    char path[1024];
    if ((size_t)snprintf(path, sizeof(path), "%s/resident/.nomedia",
                         library_root) >= sizeof(path)) return;
    int fd = open(path, O_WRONLY | O_CREAT | O_CLOEXEC, 0644);
    if (fd < 0) {
        if (errno != EEXIST) {
            fprintf(stderr, "rotate: ensure_resident_nomedia(%s): %s\n",
                    path, strerror(errno));
        }
        return;
    }
    close(fd);
}

int library_files_move(struct nocturne_db *db, const char *library_root,
                       const char *sha, int to_resident, const char *iso,
                       struct rotate_stats *out)
{
    if (to_resident)
        return move_one(db, library_root, sha, "archive", "resident",
                        "resident", iso, out);
    return move_one(db, library_root, sha, "resident", "archive",
                    "archive", iso, out);
}

char *library_files_resident_copy(struct nocturne_db *db, const char *sha,
                                  int transcode_on)
{
    struct sqlite3 *raw = db_handle(db);
    return transcode_on ? lookup_transcode_path(raw, sha)
                        : lookup_track_path(raw, sha);
}

/* Cover sidecar backfill: walk every track that is currently resident and
 * ensure cover.jpg-style sidecars exist next to the resident audio file.
 * Idempotent — link_album_covers skips when the dst sidecar already exists,
 * so this is cheap on steady-state runs.
 *
 * Catches:
 *   1. tracks promoted before cover linking shipped (no cover ever linked)
 *   2. albums whose cover.jpg landed in archive AFTER the track promote
 *   3. resident dirs that lost the sidecar somehow (manual cleanup, etc.)
 *
 * Best-effort: failures log inside link_album_covers but never bump
 * out->errors. */
static void backfill_covers(struct sqlite3 *raw, const char *library_root,
                            int transcode_on)
{
    fprintf(stderr, "rotate: backfill cover sidecars (transcode_on=%d)\n", transcode_on);
    const char *sql_resident_with_paths =
        transcode_on
          ? "SELECT t.path, r.transcode_path FROM tracks t "
            "JOIN residency_state r ON r.sha256 = t.sha256 "
            "WHERE r.location = 'resident' AND r.transcode_path IS NOT NULL"
          : "SELECT t.path, NULL FROM tracks t "
            "JOIN residency_state r ON r.sha256 = t.sha256 "
            "WHERE r.location = 'resident'";
    sqlite3_stmt *stmt = NULL;
    int prep_rc = sqlite3_prepare_v2(raw, sql_resident_with_paths, -1, &stmt, NULL);
    fprintf(stderr, "rotate: backfill prep rc=%d\n", prep_rc);
    if (prep_rc != SQLITE_OK) return;
    int row_count = 0;
    while (sqlite3_step(stmt) == SQLITE_ROW) {
        row_count++;
        const unsigned char *track_path = sqlite3_column_text(stmt, 0);
        const unsigned char *xcode_path = sqlite3_column_text(stmt, 1);
        if (!track_path) continue;
        if (transcode_on) {
            /* tracks.path = archive/...flac; transcode_path = resident/...opus */
            if (xcode_path) {
                link_album_covers((const char *) track_path,
                                  (const char *) xcode_path);
            }
        } else {
            /* tracks.path = resident/...flac; archive dir computed by swap. */
            char *archive_audio = swap_segment(library_root,
                                               (const char *) track_path,
                                               "resident", "archive");
            if (archive_audio) {
                link_album_covers(archive_audio, (const char *) track_path);
                free(archive_audio);
            }
        }
    }
    fprintf(stderr, "rotate: backfill scanned %d rows\n", row_count);
    sqlite3_finalize(stmt);
}

void library_files_tidy(struct nocturne_db *db, const char *library_root,
                        int transcode_on, struct rotate_stats *out)
{
    struct sqlite3 *raw = db_handle(db);
    /* Relocations, demotes and orphan removal leave album dirs holding
     * only sidecars (or nothing). Prune them before the backfill so it
     * runs against the final layout. */
    if (transcode_on) remove_orphan_transcodes(raw, library_root, out);
    prune_resident_tree(library_root);
    backfill_covers(raw, library_root, transcode_on);
}

/* ---- a track leaves the library ---- */

/* Pull a single TEXT column from a single-row query. Caller frees. */
static char *fetch_text(struct sqlite3 *raw, const char *sql, const char *bind)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw, sql, -1, &st, NULL) != SQLITE_OK) return NULL;
    sqlite3_bind_text(st, 1, bind, -1, SQLITE_TRANSIENT);
    char *out = NULL;
    if (sqlite3_step(st) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(st, 0);
        if (t) out = strdup((const char *) t);
    }
    sqlite3_finalize(st);
    return out;
}

static long long fetch_size_bytes(struct sqlite3 *raw, const char *sha)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT size_bytes FROM tracks WHERE sha256=?",
            -1, &st, NULL) != SQLITE_OK) return 0;
    sqlite3_bind_text(st, 1, sha, -1, SQLITE_TRANSIENT);
    long long n = 0;
    if (sqlite3_step(st) == SQLITE_ROW) n = sqlite3_column_int64(st, 0);
    sqlite3_finalize(st);
    return n;
}

/* rmdir the album and artist folders of `path` if empty. Never goes above the
 * artist folder. Best-effort. */
static void prune_album_dirs(const char *path)
{
    char *dup = strdup(path);
    if (!dup) return;
    char *slash = strrchr(dup, '/');
    for (int level = 0; level < 2 && slash && slash > dup; level++) {
        *slash = '\0';
        if (rmdir(dup) != 0) break;  /* not empty / no perms */
        slash = strrchr(dup, '/');
    }
    free(dup);
}

/* A missing folder counts as holding only covers; an unreadable one does not. */
static int holds_only_covers(const char *dir)
{
    DIR *d = opendir(dir);
    if (!d) return errno == ENOENT;
    int only = 1;
    struct dirent *de;
    while (only && (de = readdir(d)) != NULL) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        only = is_cover_sidecar_name(de->d_name);
    }
    closedir(d);
    return only;
}

/* `dir` with its /archive/ segment swapped for /resident/; NULL if it has none. */
static char *resident_twin(const char *dir)
{
    static const char seg[] = "/archive/";
    const char *at = strstr(dir, seg);
    if (!at) return NULL;
    char *out = NULL;
    if (asprintf(&out, "%.*s/resident/%s", (int) (at - dir), dir,
                 at + sizeof(seg) - 1) < 0)
        return NULL;
    return out;
}

/* After `track_path` is gone: if only covers remain beside it, remove them and
 * the emptied album and artist folders. Anything we do not recognise keeps the
 * folder. Without transcoding, rotate moves promoted tracks into resident/, so
 * an archive folder holding only a cover can still be a live album: its
 * resident twin has to be clear too. Best-effort. */
static void remove_album_leftovers(const char *track_path)
{
    const char *slash = strrchr(track_path, '/');
    if (!slash || slash == track_path) return;
    char *dir = strndup(track_path, (size_t) (slash - track_path));
    if (!dir) return;
    char *twin = resident_twin(dir);
    if (holds_only_covers(dir) && (!twin || holds_only_covers(twin))) {
        for (int i = 0; COVER_SIDECAR_NAMES[i]; i++) {
            char *cover = NULL;
            if (asprintf(&cover, "%s/%s", dir, COVER_SIDECAR_NAMES[i]) < 0) continue;
            unlink(cover);
            free(cover);
        }
        prune_album_dirs(track_path);
    }
    free(twin);
    free(dir);
}

int library_files_remove_track(struct nocturne_db *db, const char *sha,
                               int (*forget)(struct nocturne_db *db,
                                             const char *sha, void *ctx),
                               void *ctx, struct action_stats *out)
{
    struct sqlite3 *raw = db_handle(db);
    long long size = fetch_size_bytes(raw, sha);

    char *archive_path = fetch_text(raw, "SELECT path FROM tracks WHERE sha256=?", sha);
    char *transcode_path = fetch_text(raw,
        "SELECT transcode_path FROM residency_state WHERE sha256=?", sha);

    /* Unlink files (ENOENT non-fatal — file may already be gone). The copy
     * goes first: if it cannot be removed the original is still untouched. */
    int rc = 0;
    if (transcode_path && path_taken(raw, sha, transcode_path) != 2) {
        if (unlink(transcode_path) == 0) {
            out->files_removed++;
            /* transcode size lookup is in the row we're about to drop; let it go */
        } else if (errno != ENOENT) {
            fprintf(stderr, "delete: unlink(%s): %s\n", transcode_path, strerror(errno));
            out->errors++;
            rc = 1;
        }
    }
    if (rc == 0 && archive_path) {
        if (unlink(archive_path) == 0) {
            out->files_removed++;
            out->bytes_freed += size;
        } else if (errno != ENOENT) {
            fprintf(stderr, "delete: unlink(%s): %s\n", archive_path, strerror(errno));
            out->errors++;
            rc = 1;
        }
    }

    if (rc == 0) rc = forget(db, sha, ctx);
    if (rc == 0 && archive_path) remove_album_leftovers(archive_path);

    free(archive_path); free(transcode_path);
    return rc;
}
