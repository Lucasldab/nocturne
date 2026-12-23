#ifndef NOCTURNE_NOCTURNED_LIBRARY_FILES_H
#define NOCTURNE_NOCTURNED_LIBRARY_FILES_H

/*
 * library_files — what a track owns on disk, and the verbs that change it.
 *
 * Under <library_root> a track's footprint is:
 *   - its archive source, archive/<rel> (tracks.path);
 *   - its resident copy: without transcoding the original itself, moved to
 *     resident/<rel>; with transcoding a derived file resident/<rel>.<ext>
 *     (residency_state.transcode_path) while the source stays in archive/;
 *   - the album folder's cover sidecars (COVER_SIDECAR_NAMES), hardlinked
 *     next to the resident copy so the phone gets art;
 *   - the album and artist folders, which go when nothing but covers is left;
 *   - the residency_state row recording where the copy is.
 *
 * Callers decide WHICH tracks move (rotate) or go (actions); this module
 * keeps every piece of the footprint consistent when they do. All paths are
 * derived by swapping the leading archive/ ↔ resident/ segment of a stored
 * path: no `..` resolution, nothing outside <library_root>.
 *
 * Per-track verbs count into the caller's stats and never abort a run:
 * a failure bumps `errors` (and logs) and the next track goes on.
 */

#include <stddef.h>

#include "transcode.h"

struct nocturne_db;
struct rotate_stats;
struct action_stats;

/* Album-folder cover files, NULL-terminated. */
extern const char *const COVER_SIDECAR_NAMES[];

/* Test seam for the link(2) every move and cover link goes through. The
 * override receives (oldpath, newpath); return 0 or set errno + -1. NULL
 * restores link(2). */
typedef int (*library_files_link_fn)(const char *oldpath, const char *newpath);
void library_files_set_link_fn_for_testing(library_files_link_fn fn);

/* ---- rotate: resident copies ---- */

/* 1 if the residency row of `sha` records a transcode, 0 if not, -1 on a DB
 * error. */
int library_files_has_transcode(struct nocturne_db *db, const char *sha);

/* 1 if another track's residency row records the same transcode file as
 * `sha`'s: one of the two would play the other's audio. */
int library_files_transcode_shared(struct nocturne_db *db, const char *sha);

/* Create <library_root>/resident/.nomedia so Android's media scanner skips
 * the synced tree. Best-effort. */
void library_files_mark_resident_tree(const char *library_root);

/* Path of `sha`'s resident copy as recorded (transcode_path in transcode
 * mode, tracks.path otherwise), or NULL. Caller frees. Whether the file is
 * really there is the caller's question to ask. */
char *library_files_resident_copy(struct nocturne_db *db, const char *sha,
                                  int transcode_on);

/* Non-transcode mode: move the original archive/<rel> → resident/<rel>
 * (`to_resident` 1) or back (0) by link + unlink, copy + unlink across
 * filesystems. Updates tracks.path and the residency row; a promote also
 * links the album covers. Converges after a crash at any step.
 * Returns 0 moved, 1 already applied, -1 failed (counted). */
int library_files_move(struct nocturne_db *db, const char *library_root,
                       const char *sha, int to_resident, const char *iso,
                       struct rotate_stats *out);

/* Transcode-mode promote, split around the encode so encodes can run in
 * parallel: begin derives resident/<rel>.<ext> and creates its folder;
 * the caller encodes archive_path → transcode_path (through tmp_dir, see
 * transcode_audio_atomic) unless `already`; end records the copy in residency_state and links the album covers. */
struct library_files_promote {
    const char *sha;            /* borrowed */
    char *archive_path;         /* NULL after a failed begin */
    char *transcode_path;
    char *tmp_dir;              /* where to encode before the rename */
    int already;                /* copy already on disk: skip the encode */
};

/* Returns 0 with `p` filled, or -1 (counted, `p` empty but sha set). */
int library_files_promote_begin(struct nocturne_db *db, const char *library_root,
                                const char *sha, const struct transcode_cfg *tc,
                                struct library_files_promote *p,
                                struct rotate_stats *out);

/* `encode_rc` and `lvl` describe the encode (ignored when p->already). A
 * failed encode's partial output is removed. Consumes `p`.
 * Returns 0 promoted, 1 already applied, -1 failed (counted). */
int library_files_promote_end(struct nocturne_db *db,
                              struct library_files_promote *p,
                              const struct transcode_cfg *tc, int encode_rc,
                              const struct transcode_result *lvl,
                              const char *iso, struct rotate_stats *out);

void library_files_promote_free(struct library_files_promote *p);

/* Transcode-mode demote: remove the resident transcode, clear the row's
 * transcode columns, location='archive'. The archive source is untouched.
 * If the file cannot be removed the row is kept, so the next run retries.
 * Returns 0 or -1 (counted). */
int library_files_demote(struct nocturne_db *db, const char *sha,
                         const char *iso, struct rotate_stats *out);

/* Reset `sha`'s residency row to 'archive' without touching any file, for a
 * copy that is already gone or belongs to another track. Returns 0 or -1
 * (counted). */
int library_files_forget_copy(struct nocturne_db *db, const char *sha,
                              const char *iso, struct rotate_stats *out);

/* Transcode mode: when the archive source was renamed (beets case merge),
 * move the existing transcode to the path now derived from it, without
 * re-encoding, and re-link covers. No-op when it is already there. */
void library_files_relocate(struct nocturne_db *db, const char *library_root,
                            const char *sha, const char *iso,
                            struct rotate_stats *out);

/* After a rotate's moves: in transcode mode remove resident audio no row
 * references (orphans_removed); remove resident folders holding nothing
 * but covers; link covers next to every resident copy that lacks them.
 * Best-effort, never counts errors. */
void library_files_tidy(struct nocturne_db *db, const char *library_root,
                        int transcode_on, struct rotate_stats *out);

/* ---- actions: a track leaves the library ---- */

/* Remove every file `sha` owns: the resident transcode, then the archive
 * source (ENOENT is fine; counted in files_removed / bytes_freed / errors),
 * then call `forget` to drop its rows. If a file cannot be removed, stops
 * there and returns -1 without calling `forget`, so nothing is recorded as
 * deleted while its audio is still on disk. Only when `forget` returns
 * 0: if the album folder is left holding nothing but covers (and so is its
 * resident twin), remove the covers and the emptied album and artist
 * folders. Returns forget's result. */
int library_files_remove_track(struct nocturne_db *db, const char *sha,
                               int (*forget)(struct nocturne_db *db,
                                             const char *sha, void *ctx),
                               void *ctx, struct action_stats *out);

/* rmdir the album and artist folders of `track_path` if empty. Never goes
 * above the artist folder. Best-effort. */
void library_files_prune_album_dirs(const char *track_path);

#endif /* NOCTURNE_NOCTURNED_LIBRARY_FILES_H */
