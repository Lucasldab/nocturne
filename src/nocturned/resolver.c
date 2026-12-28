/*
 * resolver.c — pure(ish) function from (db_snapshot, config) → manifest.
 *
 * Six canonical buckets:
 *
 *   recent_adds (priority 5)   ORDER BY date_added DESC LIMIT count
 *   top_played  (priority 7)   plays minus quick skips, phone-only, time-windowed
 *   recent_plays(priority 6)   played_at DESC, phone-only, distinct sha256
 *   loved       (priority 8)   liked=1 ORDER BY updated_at DESC
 *   exploration (priority 2)   tracks with no phone plays, ranked by a
 *                              per-track hash seeded by ISO-week (or config
 *                              seed); lowest `count` ranks win
 *   manual_pins (priority 10)  pins.unit='track'/'album'
 *
 * Set-union dedup: a sha256 reached via multiple buckets is
 * counted ONCE toward the cap; its `buckets` array lists every contributing
 * bucket name.
 *
 * Cap: cap_effective_bytes = cap_bytes * effective_ratio.
 * Sort candidates by (priority DESC, sha256 ASC). Admit greedily while sum
 * stays under cap_effective_bytes.
 *
 * Hysteresis: consult manifest_current for the previous
 * resident set. A track currently IN gets a 10% size discount before the
 * cap check; a track currently OUT gets a 10% size surcharge. Stable
 * across small score perturbations.
 *
 * Sync eligibility: a track the user unsynced (unsync_overrides, until NULL
 * or still in the future) or blacklisted ("didn't like") is never a
 * candidate. Every bucket query excludes it, so it takes neither a bucket
 * slot nor cap bytes, and used_bytes is exactly what the phone receives.
 * A timed rest ends once its `until` passes. Pins obey the same rule;
 * ingest clears the override when the user pins the track again.
 *
 * Cold-start: when phone plays < cold_start_play_threshold,
 * only recent_adds + exploration contribute. Manifest still non-empty.
 *
 * Determinism: generated_at_iso is derived from sha256 of the
 * sorted resident sha256 list (prefix "deterministic-" + 12 hex chars).
 * No wall-clock anywhere in this module.
 */

#define _GNU_SOURCE

#include "resolver.h"

#include "config.h"
#include "db.h"
#include "sync_eligible.h"

#include <ctype.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <sqlite3.h>

#include "../../vendor/sha256/sha256.h"

/* === bucket priority table =============================================== */

static int bucket_priority(const char *name)
{
    if (!name) return 0;
    if (!strcmp(name, "manual_pins"))  return 10;
    if (!strcmp(name, "loved"))        return 8;
    if (!strcmp(name, "top_played"))   return 7;
    if (!strcmp(name, "recent_plays")) return 6;
    if (!strcmp(name, "recent_adds"))  return 5;
    if (!strcmp(name, "exploration"))  return 2;
    return 1;
}

/* === candidate accumulator =============================================== */

struct cand {
    char *sha256;       /* owned */
    long long size_bytes;
    int priority;       /* max over contributing buckets */
    char **buckets;     /* growing list of bucket names (borrowed pointers) */
    size_t buckets_n;
    size_t buckets_cap;
};

struct cand_set {
    struct cand *items;
    size_t count;
    size_t capacity;
};

static struct cand *cand_find(struct cand_set *s, const char *sha)
{
    for (size_t i = 0; i < s->count; i++) {
        if (!strcmp(s->items[i].sha256, sha)) return &s->items[i];
    }
    return NULL;
}

static int cand_grow(struct cand_set *s)
{
    size_t cap = s->capacity ? s->capacity * 2 : 64;
    struct cand *p = realloc(s->items, cap * sizeof(*p));
    if (!p) return -1;
    s->items = p;
    s->capacity = cap;
    return 0;
}

/* Add (or extend) the candidate. `bucket_name` is borrowed (lifetime
 * exceeds the resolver call). */
static int cand_add(struct cand_set *s, const char *sha, long long size_bytes,
                    const char *bucket_name)
{
    struct cand *c = cand_find(s, sha);
    if (!c) {
        if (s->count == s->capacity && cand_grow(s) != 0) return -1;
        c = &s->items[s->count++];
        memset(c, 0, sizeof(*c));
        c->sha256 = strdup(sha);
        if (!c->sha256) return -1;
        c->size_bytes = size_bytes;
        c->priority = 0;
    }
    int prio = bucket_priority(bucket_name);
    if (prio > c->priority) c->priority = prio;
    if (c->buckets_n == c->buckets_cap) {
        size_t cap = c->buckets_cap ? c->buckets_cap * 2 : 4;
        char **p = realloc(c->buckets, cap * sizeof(*p));
        if (!p) return -1;
        c->buckets = p;
        c->buckets_cap = cap;
    }
    /* Skip duplicates within the same bucket name. */
    for (size_t i = 0; i < c->buckets_n; i++) {
        if (!strcmp(c->buckets[i], bucket_name)) return 0;
    }
    c->buckets[c->buckets_n++] = (char *) bucket_name;
    return 0;
}

static void cand_set_free(struct cand_set *s)
{
    if (!s) return;
    for (size_t i = 0; i < s->count; i++) {
        free(s->items[i].sha256);
        free(s->items[i].buckets);
    }
    free(s->items);
    memset(s, 0, sizeof(*s));
}

/* === bucket queries ====================================================== */

/* Run a SELECT that returns sha256 (and size_bytes via JOIN tracks); add
 * each row to `s` under `bucket_name`. */
static int run_bucket_select(struct sqlite3 *raw, const char *sql,
                             struct cand_set *s, const char *bucket_name,
                             const struct bucket_config *bc)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw, sql, -1, &st, NULL) != SQLITE_OK) return -1;
    /* The count limit is the last parameter. Windowed statements have two;
     * their ?1 is the cutoff (epoch seconds, 0 = no window). */
    int nparams = sqlite3_bind_parameter_count(st);
    if (nparams == 2) {
        long now = (long) time(NULL);
        long cutoff = bc->window_days > 0 ? now - bc->window_days * 86400L : 0;
        sqlite3_bind_int64(st, 1, (long long) cutoff);
    }
    sqlite3_bind_int(st, nparams, bc->count);

    int rc = 0, step;
    while ((step = sqlite3_step(st)) == SQLITE_ROW) {
        const unsigned char *sha = sqlite3_column_text(st, 0);
        long long sz = sqlite3_column_int64(st, 1);
        if (!sha) continue;
        if (cand_add(s, (const char *) sha, sz, bucket_name) != 0) {
            rc = -1; break;
        }
    }
    sqlite3_finalize(st);
    /* A bucket cut short would take the missing tracks off the phone. */
    return rc == 0 && step != SQLITE_DONE ? -1 : rc;
}

/* Per-bucket SQL templates. Every query returns (sha256, size_bytes) and
 * keeps only tracks that may sync (see the header comment). strftime gives
 * TEXT, and any TEXT is greater than any number to SQLite: without the CAST
 * a window never excludes anything. */

static const char *SQL_RECENT_ADDS =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "WHERE" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY t.date_added DESC, t.sha256 ASC LIMIT ?";

/* A quick skip: left after 1-30 s heard. Under a second is flicking past to
 * another song. Skips are forgotten after 90 days, and those before
 * 2026-11-09 never count: the phone logged them but lost many plays then.
 * A skip in a vibe mix means "wrong mood" and never counts either.
 * The phone's "most" sort uses the same rule (StatsAggregator.kt). */
#define QUICK_SKIP \
    " is_skip=1 AND event_kind <> 'vibe_skip' " \
    " AND played_ms >= 1000 AND played_ms < 30000 " \
    " AND CAST(strftime('%s', played_at) AS INTEGER) >= " \
    "     MAX(1794182400, CAST(strftime('%s', 'now', '-90 days') AS INTEGER)) "

static const char *SQL_TOP_PLAYED =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "JOIN (SELECT sha256, COUNT(*) AS plays FROM plays "
    "      WHERE src LIKE 'phone-%' AND is_skip=0 "
    "        AND (?1=0 OR CAST(strftime('%s', played_at) AS INTEGER) >= ?1) "
    "      GROUP BY sha256) p ON p.sha256 = t.sha256 "
    "LEFT JOIN (SELECT sha256, COUNT(*) AS skips FROM plays "
    "           WHERE src LIKE 'phone-%' AND" QUICK_SKIP
    "           GROUP BY sha256) k ON k.sha256 = t.sha256 "
    "WHERE" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY p.plays - COALESCE(k.skips, 0) DESC, t.sha256 ASC LIMIT ?2";

static const char *SQL_RECENT_PLAYS =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "JOIN (SELECT sha256, MAX(played_at) AS last_played FROM plays "
    "      WHERE src LIKE 'phone-%' AND is_skip=0 "
    "        AND (?1=0 OR CAST(strftime('%s', played_at) AS INTEGER) >= ?1) "
    "      GROUP BY sha256) p ON p.sha256 = t.sha256 "
    "WHERE" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY p.last_played DESC, t.sha256 ASC LIMIT ?2";

/* Schema 0004 reshaped likes from (sha256 PK, liked, updated_at) to
 * (unit, id, liked, ts) so album-level likes are addressable. The resolver
 * only consumes track-level likes — album-level likes are stored by the
 * ingester but ignored here (forward-compat for a future loved-album
 * bucket). LWW key is `ts` (unix-ms) instead of the old ISO-8601
 * `updated_at`. */
static const char *SQL_LOVED =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "JOIN likes l ON l.unit='track' AND l.id = t.sha256 "
    "WHERE l.liked = 1 AND" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY l.ts DESC, t.sha256 ASC LIMIT ?";

static const char *SQL_PINS_TRACKS =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "JOIN pins p ON p.unit='track' AND p.id = t.sha256 "
    "WHERE p.pinned = 1 AND" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY p.ts DESC, t.sha256 ASC LIMIT ?";

/* Weekly Discovery — 20 picks for the current week, written by
 * `nocturned discover` once a week (Monday 00:00 systemd timer). The picker
 * is responsible for the rules (never_played > aged_out > adjacent_to_loved
 * > random + per-album cap of 2); the resolver just consumes the picks.
 * We pull only the most recent week_start so old weeks don't accumulate
 * resident slots. */
static const char *SQL_WEEKLY_DISCOVERY_PICKS =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "JOIN weekly_discovery_picks w ON w.sha256 = t.sha256 "
    "WHERE w.week_start = (SELECT MAX(week_start) FROM weekly_discovery_picks) "
    "  AND" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY w.picked_at ASC, t.sha256 ASC LIMIT ?";

/* For exploration we want all candidate sha256s (tracks with no phone
 * plays); each is ranked in C by explore_rank(). */
static const char *SQL_EXPLORATION_CANDIDATES =
    "SELECT t.sha256, t.size_bytes FROM tracks t "
    "WHERE NOT EXISTS (SELECT 1 FROM plays p "
    "                  WHERE p.sha256 = t.sha256 AND p.src LIKE 'phone-%') "
    "  AND" SYNC_ELIGIBLE("t.sha256")
    "ORDER BY t.sha256 ASC";

/* === deterministic exploration ranking =================================== */

/* Each candidate's rank depends only on (seed, its own sha256), never on the
 * rest of the candidate list. A whole-list shuffle reordered every pick
 * whenever a single track was added, removed or first played, so each
 * library change re-transferred the entire exploration bucket to the phone.
 * With a per-track rank, a change only moves the pick at the margin; the
 * weekly seed still rotates the whole bucket. */
static uint64_t explore_rank(uint64_t seed, const char *sha)
{
    uint64_t h = 0xcbf29ce484222325ULL;          /* FNV-1a 64 */
    for (const unsigned char *p = (const unsigned char *) sha; *p; p++) {
        h ^= *p;
        h *= 0x100000001b3ULL;
    }
    uint64_t z = h ^ seed;                       /* splitmix64 finaliser */
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
    return z ^ (z >> 31);
}

struct ranked {
    uint64_t rank;
    char *sha;
    long long size;
};

static int cmp_ranked(const void *a, const void *b)
{
    const struct ranked *x = (const struct ranked *) a;
    const struct ranked *y = (const struct ranked *) b;
    if (x->rank != y->rank) return x->rank < y->rank ? -1 : 1;
    return strcmp(x->sha, y->sha);
}

unsigned long resolver_week_seed(const struct tm *utc)
{
    char buf[32];
    /* %G%V is ISO year + ISO week. */
    strftime(buf, sizeof(buf), "%G%V", utc);
    /* XOR, not OR: OR-ing with 0xDEADBEEF hid almost every bit the week
     * number changes in, so the 53 weeks of 2026 got only two seeds and
     * exploration sat still for weeks at a time. XOR keeps every week
     * distinct. */
    return strtoul(buf, NULL, 10) ^ 0xDEADBEEFUL;
}

static unsigned long iso_week_seed(void)
{
    time_t now = time(NULL);
    struct tm tm; gmtime_r(&now, &tm);
    return resolver_week_seed(&tm);
}

/* === hysteresis (prev manifest) ========================================== */

struct prev_set {
    char **shas;
    size_t n;
};

static int prev_set_load(struct sqlite3 *raw, struct prev_set *out)
{
    memset(out, 0, sizeof(*out));
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw, "SELECT sha256 FROM manifest_current",
                           -1, &st, NULL) != SQLITE_OK) return -1;
    size_t cap = 0;
    int rc;
    while ((rc = sqlite3_step(st)) == SQLITE_ROW) {
        const unsigned char *t = sqlite3_column_text(st, 0);
        if (!t) continue;
        if (out->n == cap) {
            size_t want = cap ? cap * 2 : 64;
            char **p = realloc(out->shas, want * sizeof(*p));
            if (!p) break;
            out->shas = p;
            cap = want;
        }
        out->shas[out->n] = strdup((const char *) t);
        if (!out->shas[out->n]) break;
        out->n++;
    }
    sqlite3_finalize(st);
    return rc == SQLITE_DONE ? 0 : -1;
}

static int prev_set_contains(const struct prev_set *p, const char *sha)
{
    for (size_t i = 0; i < p->n; i++) {
        if (!strcmp(p->shas[i], sha)) return 1;
    }
    return 0;
}

static void prev_set_free(struct prev_set *p)
{
    if (!p) return;
    for (size_t i = 0; i < p->n; i++) free(p->shas[i]);
    free(p->shas);
    memset(p, 0, sizeof(*p));
}

/* === sort comparators ==================================================== */

static int cmp_str(const void *a, const void *b)
{
    return strcmp(*(const char *const *) a, *(const char *const *) b);
}

/* (priority DESC, sha256 ASC) for cap admission. */
static int cmp_cand_priority(const void *a, const void *b)
{
    const struct cand *x = (const struct cand *) a;
    const struct cand *y = (const struct cand *) b;
    if (x->priority != y->priority) return y->priority - x->priority;
    return strcmp(x->sha256, y->sha256);
}

/* sha256 ASC for final manifest output. */
static int cmp_track_sha(const void *a, const void *b)
{
    const struct manifest_track *x = (const struct manifest_track *) a;
    const struct manifest_track *y = (const struct manifest_track *) b;
    return strcmp(x->sha256, y->sha256);
}

/* === core ================================================================ */

/* 1 or 0; -1 on a DB error, which must not pass for "no plays yet": a cold
 * start leaves most buckets out. */
static int has_min_phone_plays(struct sqlite3 *raw, int threshold)
{
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT COUNT(*) FROM plays WHERE src LIKE 'phone-%'",
            -1, &st, NULL) != SQLITE_OK) return -1;
    long long n = -1;
    if (sqlite3_step(st) == SQLITE_ROW) n = sqlite3_column_int64(st, 0);
    sqlite3_finalize(st);
    return n < 0 ? -1 : n >= threshold;
}

/* With transcoding, what a track costs on the phone is its transcode, not the
 * archive file: replace each candidate's size. A track that has no transcode
 * yet is charged the average ratio of those that do, or, with none at all,
 * the bitrate against a typical CD-quality FLAC (900 kbps). */
static int use_transcode_sizes(struct sqlite3 *raw, struct cand_set *s, int kbps)
{
    double ratio = 0.0;
    sqlite3_stmt *st = NULL;
    if (sqlite3_prepare_v2(raw,
            "SELECT SUM(r.transcode_size_bytes) * 1.0 / SUM(t.size_bytes) "
            "FROM residency_state r JOIN tracks t USING (sha256) "
            "WHERE r.transcode_size_bytes > 0 AND t.size_bytes > 0",
            -1, &st, NULL) != SQLITE_OK) return -1;
    int rc = sqlite3_step(st);
    if (rc == SQLITE_ROW) ratio = sqlite3_column_double(st, 0);
    sqlite3_finalize(st);
    if (rc != SQLITE_ROW) return -1;
    if (ratio <= 0.0) ratio = kbps / 900.0;
    if (ratio > 1.0) ratio = 1.0;

    if (sqlite3_prepare_v2(raw,
            "SELECT transcode_size_bytes FROM residency_state "
            "WHERE sha256=? AND transcode_size_bytes > 0",
            -1, &st, NULL) != SQLITE_OK) return -1;
    for (size_t i = 0; i < s->count; i++) {
        struct cand *c = &s->items[i];
        sqlite3_reset(st);
        sqlite3_bind_text(st, 1, c->sha256, -1, SQLITE_TRANSIENT);
        rc = sqlite3_step(st);
        if (rc == SQLITE_ROW) c->size_bytes = sqlite3_column_int64(st, 0);
        else if (rc == SQLITE_DONE) c->size_bytes = (long long) (c->size_bytes * ratio);
        else break;
    }
    sqlite3_finalize(st);
    return rc == SQLITE_ROW || rc == SQLITE_DONE ? 0 : -1;
}

/* Compute deterministic generated_at_iso from sorted resident shas. */
static char *deterministic_generated_at(const struct manifest_track *resident,
                                        size_t n)
{
    struct sha256_ctx ctx;
    sha256_init(&ctx);
    for (size_t i = 0; i < n; i++) {
        sha256_update(&ctx, resident[i].sha256, strlen(resident[i].sha256));
        sha256_update(&ctx, "\n", 1);
    }
    uint8_t digest[SHA256_DIGEST_LEN];
    sha256_final(&ctx, digest);
    char hex[65]; sha256_hex(digest, hex);
    char out[64];
    snprintf(out, sizeof(out), "deterministic-%.12s", hex);
    return strdup(out);
}

int resolver_run(struct nocturne_db *db,
                 const struct nocturne_config *cfg,
                 struct manifest *out)
{
    if (!db || !cfg || !out) return -1;
    memset(out, 0, sizeof(*out));
    out->resolver_version = RESOLVER_VERSION;
    out->cap_bytes = cfg->cap_bytes;
    out->cap_effective_bytes = (long long) (cfg->cap_bytes * cfg->cap_effective_ratio);

    struct sqlite3 *raw = db_handle(db);
    if (!raw) return -1;

    int warm = has_min_phone_plays(raw, cfg->cold_start_play_threshold);
    if (warm < 0) {
        fprintf(stderr, "resolver: reading plays failed: %s\n", sqlite3_errmsg(raw));
        return -1;
    }
    int cold = !warm;
    out->cold_start = cold;

    struct cand_set s = {0};
    int rc = 0;

    /* Run each configured bucket against its appropriate query. In cold
     * start mode we run only recent_adds + exploration. */
    for (size_t i = 0; i < cfg->buckets_n && rc == 0; i++) {
        const struct bucket_config *bc = &cfg->buckets[i];
        if (!bc->name || bc->count <= 0) continue;
        /* Cold-start: only recent_adds + exploration contribute by default,
         * BUT manual_pins is explicit user override and always runs. */
        if (cold && strcmp(bc->name, "recent_adds")  != 0
                 && strcmp(bc->name, "exploration")  != 0
                 && strcmp(bc->name, "manual_pins")  != 0) continue;

        const char *sql = NULL;
        if (!bc->source) {
            fprintf(stderr, "resolver: [buckets.%s] has no source; ignored\n", bc->name);
            continue;
        } else if (!strcmp(bc->source, "recent_adds_by_mtime")) {
            sql = SQL_RECENT_ADDS;
        } else if (!strcmp(bc->source, "top_played_phone")) {
            sql = SQL_TOP_PLAYED;
        } else if (!strcmp(bc->source, "recent_plays_phone")) {
            sql = SQL_RECENT_PLAYS;
        } else if (!strcmp(bc->source, "loved")) {
            sql = SQL_LOVED;
        } else if (!strcmp(bc->source, "manual_pins")) {
            sql = SQL_PINS_TRACKS;
        } else if (!strcmp(bc->source, "weekly_discovery_picks")) {
            sql = SQL_WEEKLY_DISCOVERY_PICKS;
        } else if (!strcmp(bc->source, "exploration_random")) {
            /* Read all candidates; rank each by explore_rank(); take the
             * lowest `count`. */
            uint64_t seed = cfg->random_seed ? cfg->random_seed
                                             : (uint64_t) iso_week_seed();
            sqlite3_stmt *st = NULL;
            if (sqlite3_prepare_v2(raw, SQL_EXPLORATION_CANDIDATES, -1, &st, NULL)
                != SQLITE_OK) { rc = -1; break; }
            struct ranked *rk = NULL; size_t n = 0, cap = 0;
            int step;
            while ((step = sqlite3_step(st)) == SQLITE_ROW) {
                const unsigned char *sha = sqlite3_column_text(st, 0);
                if (!sha) continue;
                if (n == cap) {
                    size_t want = cap ? cap * 2 : 16;
                    struct ranked *p = realloc(rk, want * sizeof(*rk));
                    if (!p) break;
                    rk = p;
                    cap = want;
                }
                rk[n].sha = strdup((const char *) sha);
                if (!rk[n].sha) break;
                rk[n].size = sqlite3_column_int64(st, 1);
                rk[n].rank = explore_rank(seed, rk[n].sha);
                n++;
            }
            sqlite3_finalize(st);
            if (step != SQLITE_DONE) rc = -1;

            if (n > 1) qsort(rk, n, sizeof(*rk), cmp_ranked);
            int take = bc->count < (int) n ? bc->count : (int) n;
            for (int k = 0; k < take && rc == 0; k++) {
                rc = cand_add(&s, rk[k].sha, rk[k].size, bc->name);
            }
            for (size_t k = 0; k < n; k++) free(rk[k].sha);
            free(rk);
        } else {
            fprintf(stderr, "resolver: [buckets.%s] has an unknown source \"%s\"; "
                    "ignored\n", bc->name, bc->source);
        }
        if (sql) rc = run_bucket_select(raw, sql, &s, bc->name, bc);
    }

    if (rc == 0 && cfg->transcode_enabled)
        rc = use_transcode_sizes(raw, &s, cfg->transcode_bitrate_kbps > 0
                                          ? cfg->transcode_bitrate_kbps : 128);

    /* Load previous manifest for hysteresis. */
    struct prev_set prev = {0};
    if (rc == 0) rc = prev_set_load(raw, &prev);

    if (rc != 0) {
        /* No manifest beats a partial one: rotate would apply it. */
        fprintf(stderr, "resolver: reading the library failed: %s\n",
                sqlite3_errmsg(raw));
        cand_set_free(&s);
        prev_set_free(&prev);
        return -1;
    }

    if (s.count > 1) qsort(s.items, s.count, sizeof(*s.items), cmp_cand_priority);

    /* Walk admission with hysteresis-adjusted size. */
    long long used = 0;
    /* At most every candidate is admitted. */
    out->resident = calloc(s.count, sizeof(*out->resident));
    out->resident_n = 0;
    if (!out->resident && s.count > 0) {
        cand_set_free(&s); prev_set_free(&prev); return -1;
    }
    for (size_t i = 0; i < s.count; i++) {
        struct cand *c = &s.items[i];
        long long effective_size = c->size_bytes;
        if (cfg->hysteresis_ratio > 0.0) {
            int was_in = prev_set_contains(&prev, c->sha256);
            double mult = was_in
                ? (1.0 - cfg->hysteresis_ratio)   /* discount: easier to keep */
                : (1.0 + cfg->hysteresis_ratio);  /* surcharge: harder to admit */
            effective_size = (long long) (c->size_bytes * mult);
        }
        if (used + effective_size > out->cap_effective_bytes) {
            /* manual_pins always go through (priority 10) — pins are by
             * design allowed to push past the cap edge. */
            if (c->priority < 10) continue;
        }
        used += c->size_bytes;  /* charge actual size, not adjusted */

        struct manifest_track *mt = &out->resident[out->resident_n++];
        mt->sha256 = strdup(c->sha256);
        mt->size_bytes = c->size_bytes;
        mt->buckets = calloc(c->buckets_n, sizeof(*mt->buckets));
        if (mt->buckets) {
            for (size_t k = 0; k < c->buckets_n; k++) {
                mt->buckets[k] = strdup(c->buckets[k]);
            }
            mt->buckets_n = c->buckets_n;
            qsort(mt->buckets, mt->buckets_n, sizeof(*mt->buckets), cmp_str);
        }
    }

    /* Sort residents by sha256 for stable output. */
    qsort(out->resident, out->resident_n, sizeof(*out->resident), cmp_track_sha);

    out->used_bytes = used;
    out->generated_at_iso = deterministic_generated_at(out->resident, out->resident_n);

    cand_set_free(&s);
    prev_set_free(&prev);
    return 0;
}

void manifest_free(struct manifest *m)
{
    if (!m) return;
    free(m->generated_at_iso);
    for (size_t i = 0; i < m->resident_n; i++) {
        free(m->resident[i].sha256);
        for (size_t j = 0; j < m->resident[i].buckets_n; j++) {
            free(m->resident[i].buckets[j]);
        }
        free(m->resident[i].buckets);
    }
    free(m->resident);
    memset(m, 0, sizeof(*m));
}

/* === JSON emission ======================================================= */

static int emit_str(FILE *f, const char *s)
{
    fputc('"', f);
    if (s) {
        for (const char *p = s; *p; p++) {
            unsigned char c = (unsigned char) *p;
            switch (c) {
            case '"':  fputs("\\\"", f); break;
            case '\\': fputs("\\\\", f); break;
            case '\n': fputs("\\n", f); break;
            case '\r': fputs("\\r", f); break;
            case '\t': fputs("\\t", f); break;
            default:
                if (c < 0x20) fprintf(f, "\\u%04x", c);
                else fputc(c, f);
            }
        }
    }
    fputc('"', f);
    return 0;
}

int manifest_emit_json(const struct manifest *m, FILE *f)
{
    if (!m || !f) return -1;
    fprintf(f, "{\n");
    fprintf(f, "  \"resolver_version\": %d,\n", m->resolver_version);
    fprintf(f, "  \"generated_at\": ");
    emit_str(f, m->generated_at_iso ? m->generated_at_iso : "");
    fprintf(f, ",\n");
    fprintf(f, "  \"cap_bytes\": %lld,\n", m->cap_bytes);
    fprintf(f, "  \"cap_effective_bytes\": %lld,\n", m->cap_effective_bytes);
    fprintf(f, "  \"used_bytes\": %lld,\n", m->used_bytes);
    fprintf(f, "  \"cold_start\": %s,\n", m->cold_start ? "true" : "false");
    fprintf(f, "  \"resident\": [");
    for (size_t i = 0; i < m->resident_n; i++) {
        fprintf(f, "%s\n    {\"sha256\": ", i == 0 ? "" : ",");
        emit_str(f, m->resident[i].sha256);
        fprintf(f, ", \"size_bytes\": %lld, \"buckets\": [",
                m->resident[i].size_bytes);
        for (size_t j = 0; j < m->resident[i].buckets_n; j++) {
            if (j) fputs(", ", f);
            emit_str(f, m->resident[i].buckets[j]);
        }
        fprintf(f, "]}");
    }
    fprintf(f, m->resident_n ? "\n  ]\n}" : "]\n}");
    fputc('\n', f);
    return 0;
}
