/*
 * test_resolver.c — property tests for resolver_run.
 *
 * Behaviours under test (≥ 15 assertions):
 *   1. Empty DB → cold_start=1, resident=0.
 *   2. DB with N tracks zero plays → cold_start=1, recent_adds populates resident.
 *   3. Set-union: a track in 3 buckets appears once with all 3 bucket names.
 *   4. Cap math: cap_bytes=1GiB, effective=0.7 → cap_effective_bytes=716M; sum stays under.
 *   5. Idempotency: resolver_run twice on same DB produces identical JSON.
 *   6. Cold-start fallback: zero plays + recent_adds bucket populates manifest.
 *   7. --explain handled by resolve_cmd (smoke).
 *   8. Hysteresis: track in prev manifest gets discount, stays admitted.
 *   9. cap_effective_bytes is exactly cap_bytes * effective_ratio.
 *  10. resolver_version field == 1.
 *  11. generated_at_iso starts with "deterministic-".
 *  12. Pins (priority 10) push past cap (pins override the cap).
 *  13. Loved bucket: only liked=1 rows.
 *  14. Top-played bucket: only phone- src plays.
 *  15. Exploration picks are stable under candidate-set changes.
 *  16. Sync eligibility: unsynced/rested/blacklisted tracks take no cap or
 *      bucket slots; an expired rest is eligible again.
 *  17. The default exploration seed differs from week to week.
 *  21. Quick skips push a track down top_played; old, long, sub-second and vibe-mix
 *      skips do not.
 */

#define _GNU_SOURCE

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <sqlite3.h>

#include "config.h"
#include "db.h"
#include "resolver.h"
#include "runner.h"

static char *tmp_db_path(void)
{
    char tmpl[] = "/tmp/nocturne-resolver-XXXXXX.db";
    int fd = mkstemps(tmpl, 3);
    if (fd < 0) return NULL;
    close(fd);
    return strdup(tmpl);
}

static int exec_sql(struct nocturne_db *db, const char *sql)
{
    char *err = NULL;
    int rc = sqlite3_exec(db_handle(db), sql, NULL, NULL, &err);
    if (err) sqlite3_free(err);
    return rc == SQLITE_OK ? 0 : -1;
}

/* Insert a synthetic track. */
static void insert_track(struct nocturne_db *db, const char *sha,
                         const char *path, long long size, const char *date_added)
{
    char sql[1024];
    snprintf(sql, sizeof(sql),
        "INSERT INTO tracks (sha256, path, mtime_ns, size_bytes, "
        "tags_status, date_added, last_seen_at) VALUES "
        "('%s', '%s', 0, %lld, 'ok', '%s', '%s')",
        sha, path, size, date_added, date_added);
    exec_sql(db, sql);
}

static int resident_index(const struct manifest *m, const char *sha)
{
    for (size_t i = 0; i < m->resident_n; i++) {
        if (!strcmp(m->resident[i].sha256, sha)) return (int) i;
    }
    return -1;
}

static int bucket_in_track(const struct manifest_track *t, const char *name)
{
    for (size_t i = 0; i < t->buckets_n; i++) {
        if (!strcmp(t->buckets[i], name)) return 1;
    }
    return 0;
}

int main(int argc, char **argv)
{
    (void) argc; (void) argv;

    /* 1. Empty DB. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        struct nocturne_config cfg; config_default(&cfg);
        struct manifest m;
        int rc = resolver_run(db, &cfg, &m);
        expect(rc == 0, "empty: resolver_run returns 0");
        expect(m.cold_start == 1, "empty: cold_start=1");
        expect(m.resident_n == 0, "empty: resident is empty");
        expect(m.resolver_version == RESOLVER_VERSION,
               "empty: resolver_version field set");
        expect(m.generated_at_iso != NULL &&
               strncmp(m.generated_at_iso, "deterministic-", 14) == 0,
               "empty: generated_at_iso prefix is 'deterministic-'");
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 2. Recent_adds cold-start populates resident. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        for (int i = 0; i < 10; i++) {
            char sha[16]; snprintf(sha, sizeof(sha), "ra%07d", i);
            char path[64]; snprintf(path, sizeof(path), "/tmp/ra%d.mp3", i);
            char date[32]; snprintf(date, sizeof(date), "2026-04-%02dT00:00:00Z", (i % 28) + 1);
            insert_track(db, sha, path, 5 * 1024 * 1024, date);
        }
        struct nocturne_config cfg; config_default(&cfg);
        struct manifest m;
        resolver_run(db, &cfg, &m);
        expect(m.cold_start == 1, "cold-start: cold_start=1 with no plays");
        expect(m.resident_n > 0,
               "cold-start: resident populated by recent_adds + exploration");
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 3. Set-union: a track in 3 buckets. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        insert_track(db, "multi", "/tmp/multi.mp3", 1024, "2026-04-26T00:00:00Z");
        /* Make it loved + pinned + give it phone plays so top_played also picks it. */
        /* Schema 0004: likes is (unit, id, liked, ts) keyed on (unit,id);
         * resolver SQL_LOVED reads only unit='track'. ts is unix-ms. */
        exec_sql(db,
            "INSERT INTO likes (unit, id, liked, ts) VALUES "
            "('track', 'multi', 1, 1745678910000)");
        exec_sql(db,
            "INSERT INTO pins (unit, id, pinned, updated_at) VALUES "
            "('track', 'multi', 1, '2026-04-26T00:00:00Z')");
        for (int i = 0; i < 20; i++) {
            char sql[256];
            snprintf(sql, sizeof(sql),
                "INSERT INTO plays (sha256, played_at, is_skip, src) VALUES "
                "('multi', strftime('%%Y-%%m-%%dT%%H:%%M:%%SZ', 'now', '-%d hours'), "
                "0, 'phone-LK4F')", i + 1);
            exec_sql(db, sql);
        }
        struct nocturne_config cfg; config_default(&cfg);
        struct manifest m;
        resolver_run(db, &cfg, &m);
        int idx = resident_index(&m, "multi");
        expect(idx >= 0, "set-union: 'multi' track is in resident");
        if (idx >= 0) {
            const struct manifest_track *t = &m.resident[idx];
            expect(t->buckets_n >= 3,
                   "set-union: 'multi' has 3+ buckets recorded");
            expect(bucket_in_track(t, "loved"),
                   "set-union: 'loved' bucket recorded");
            expect(bucket_in_track(t, "manual_pins"),
                   "set-union: 'manual_pins' bucket recorded");
            expect(bucket_in_track(t, "top_played"),
                   "set-union: 'top_played' bucket recorded");
            /* size counted ONCE toward used_bytes. */
            expect(m.used_bytes == 1024,
                   "set-union: size counted once toward used_bytes");
        }
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 4. Cap respected. cap_bytes = 1 GiB → cap_effective = 716M. We add
     *    50 tracks of 50 MB each = 2.5 GiB; resolver should pick at most
     *    14-15 (14*50MB=700MB, 15*50MB=750MB > 716MB). */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        for (int i = 0; i < 50; i++) {
            char sha[32]; snprintf(sha, sizeof(sha), "cap%07d", i);
            char path[64]; snprintf(path, sizeof(path), "/tmp/cap%d.mp3", i);
            char date[32]; snprintf(date, sizeof(date), "2026-04-%02dT00:00:00Z", (i % 28) + 1);
            insert_track(db, sha, path, 50LL * 1024 * 1024, date);
        }
        struct nocturne_config cfg; config_default(&cfg);
        cfg.cap_bytes = 1LL * 1024 * 1024 * 1024;
        cfg.cap_effective_ratio = 0.70;
        cfg.hysteresis_ratio = 0.0;  /* simplify cap math for this assertion */
        struct manifest m;
        resolver_run(db, &cfg, &m);
        long long expected_cap = (long long) (cfg.cap_bytes * cfg.cap_effective_ratio);
        expect(m.cap_effective_bytes == expected_cap,
               "cap: cap_effective_bytes = cap_bytes * 0.70");
        expect(m.used_bytes <= m.cap_effective_bytes,
               "cap: used_bytes stays under cap_effective_bytes");
        expect(m.resident_n > 0, "cap: at least one track admitted");
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 5. Idempotency: same DB → same JSON. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        for (int i = 0; i < 5; i++) {
            char sha[32]; snprintf(sha, sizeof(sha), "idem%07d", i);
            char path[64]; snprintf(path, sizeof(path), "/tmp/idem%d.mp3", i);
            insert_track(db, sha, path, 100 * 1024, "2026-04-26T00:00:00Z");
        }
        struct nocturne_config cfg; config_default(&cfg);
        cfg.random_seed = 12345;  /* fix seed for exploration */

        struct manifest m1, m2;
        resolver_run(db, &cfg, &m1);
        resolver_run(db, &cfg, &m2);

        FILE *f1 = tmpfile(); FILE *f2 = tmpfile();
        manifest_emit_json(&m1, f1);
        manifest_emit_json(&m2, f2);
        rewind(f1); rewind(f2);
        char b1[8192] = {0}, b2[8192] = {0};
        size_t n1 = fread(b1, 1, sizeof(b1) - 1, f1);
        size_t n2 = fread(b2, 1, sizeof(b2) - 1, f2);
        fclose(f1); fclose(f2);
        expect(n1 == n2 && !memcmp(b1, b2, n1),
               "idempotency: two runs produce byte-identical JSON");

        manifest_free(&m1); manifest_free(&m2); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 8. Hysteresis: a marginal track stays in if it was previously resident. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        /* 5 tracks of 100MB each. Cap = 350MB → can hold 3. */
        for (int i = 0; i < 5; i++) {
            char sha[32]; snprintf(sha, sizeof(sha), "hyst%05d", i);
            char path[64]; snprintf(path, sizeof(path), "/tmp/hyst%d.mp3", i);
            /* Stagger date_added so recent_adds ordering is deterministic. */
            char date[32]; snprintf(date, sizeof(date), "2026-04-2%dT00:00:00Z", i);
            insert_track(db, sha, path, 100LL * 1024 * 1024, date);
        }
        /* Pre-populate manifest_current with 'hyst00002' (the marginal one
         * — tracks 4, 3, 2 are the most recent by date_added). */
        exec_sql(db,
            "INSERT INTO manifest_current (sha256, buckets_csv, size_bytes) VALUES "
            "('hyst00002', 'recent_adds', 104857600)");

        struct nocturne_config cfg; config_default(&cfg);
        cfg.cap_bytes = 350LL * 1024 * 1024;
        cfg.cap_effective_ratio = 1.0;  /* skip the 70% rule for clarity */
        cfg.hysteresis_ratio = 0.10;
        struct manifest m;
        resolver_run(db, &cfg, &m);
        int idx = resident_index(&m, "hyst00002");
        expect(idx >= 0, "hysteresis: previously-resident marginal track stays in");
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 12. Pins push past the cap. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        /* One pinned track > cap_effective_bytes — must still be admitted. */
        insert_track(db, "pin000", "/tmp/pin0.mp3", 200LL * 1024 * 1024, "2026-04-26T00:00:00Z");
        exec_sql(db,
            "INSERT INTO pins (unit, id, pinned, updated_at) VALUES "
            "('track', 'pin000', 1, '2026-04-26T00:00:00Z')");
        struct nocturne_config cfg; config_default(&cfg);
        cfg.cap_bytes = 100LL * 1024 * 1024;
        cfg.cap_effective_ratio = 0.70;  /* cap_effective ~ 70 MB */
        struct manifest m;
        resolver_run(db, &cfg, &m);
        int idx = resident_index(&m, "pin000");
        expect(idx >= 0, "pins: 200MB pinned track admitted past 70MB cap");
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 13. Loved bucket only includes liked=1. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        insert_track(db, "lov001", "/tmp/lov1.mp3", 1024, "2026-04-26T00:00:00Z");
        insert_track(db, "lov002", "/tmp/lov2.mp3", 1024, "2026-04-26T00:00:00Z");
        /* Schema 0004 likes shape: (unit, id, liked, ts) PK(unit,id). */
        exec_sql(db,
            "INSERT INTO likes (unit, id, liked, ts) VALUES "
            "('track', 'lov001', 1, 1745678910000), "
            "('track', 'lov002', 0, 1745678910000)");
        /* Force at least 10 phone plays so we're NOT in cold-start. */
        for (int i = 0; i < 12; i++) {
            char sql[256];
            snprintf(sql, sizeof(sql),
                "INSERT INTO plays (sha256, played_at, is_skip, src) VALUES "
                "('lov001', '2026-04-26T0%d:00:00Z', 0, 'phone-XX')", i % 10);
            exec_sql(db, sql);
        }
        struct nocturne_config cfg; config_default(&cfg);
        struct manifest m;
        resolver_run(db, &cfg, &m);
        expect(m.cold_start == 0, "loved: not cold-start with 12 phone plays");
        int liked_idx = resident_index(&m, "lov001");
        expect(liked_idx >= 0 && bucket_in_track(&m.resident[liked_idx], "loved"),
               "loved: lov001 (liked=1) has 'loved' bucket");
        int unliked_idx = resident_index(&m, "lov002");
        if (unliked_idx >= 0) {
            expect(!bucket_in_track(&m.resident[unliked_idx], "loved"),
                   "loved: lov002 (liked=0) does NOT have 'loved' bucket");
        } else {
            /* not in resident at all is also fine */
            expect(1, "loved: lov002 (liked=0) absent from resident");
        }
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 14. Top-played bucket only counts phone- src. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        insert_track(db, "top001", "/tmp/top1.mp3", 1024, "2026-04-26T00:00:00Z");
        for (int i = 0; i < 20; i++) {
            char sql[256];
            snprintf(sql, sizeof(sql),
                "INSERT INTO plays (sha256, played_at, is_skip, src) VALUES "
                "('top001', '2026-04-26T0%d:00:00Z', 0, 'desktop-PC')", i % 10);
            exec_sql(db, sql);
        }
        struct nocturne_config cfg; config_default(&cfg);
        struct manifest m;
        resolver_run(db, &cfg, &m);
        /* We're cold-start (zero phone plays) so loved/top_played don't
         * contribute. The track might still be in resident via recent_adds
         * — but it must NOT carry the top_played bucket. */
        int idx = resident_index(&m, "top001");
        if (idx >= 0) {
            expect(!bucket_in_track(&m.resident[idx], "top_played"),
                   "top_played: desktop plays don't promote to top_played bucket");
        } else {
            expect(1, "top_played: track absent from resident (cold start)");
        }
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 15. Exploration is stable under candidate-set changes. Removing
     *     tracks the bucket did not pick must not change its picks, and
     *     removing one it did pick must replace exactly that one. A
     *     whole-list shuffle reshuffled every pick on any library change,
     *     re-transferring ~40 tracks to the phone each time. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        for (int i = 0; i < 200; i++) {
            char sha[32]; snprintf(sha, sizeof(sha), "expl%05d", i);
            char path[64]; snprintf(path, sizeof(path), "/tmp/expl%d.mp3", i);
            insert_track(db, sha, path, 1024, "2026-04-26T00:00:00Z");
        }
        struct nocturne_config cfg; config_default(&cfg);
        cfg.random_seed = 12345;
        int want = 0;
        for (size_t i = 0; i < cfg.buckets_n; i++) {
            if (strcmp(cfg.buckets[i].name, "exploration") != 0) cfg.buckets[i].count = 0;
            else want = cfg.buckets[i].count;
        }

        struct manifest m1;
        resolver_run(db, &cfg, &m1);
        expect((int) m1.resident_n == want, "explore: bucket fills to its count");

        /* Remove two tracks that were NOT picked. */
        int removed = 0;
        for (int i = 0; i < 200 && removed < 2; i++) {
            char sha[32]; snprintf(sha, sizeof(sha), "expl%05d", i);
            if (resident_index(&m1, sha) >= 0) continue;
            char sql[128];
            snprintf(sql, sizeof(sql), "DELETE FROM tracks WHERE sha256='%s'", sha);
            exec_sql(db, sql);
            removed++;
        }
        struct manifest m2;
        resolver_run(db, &cfg, &m2);
        int same = 0;
        for (size_t i = 0; i < m2.resident_n; i++)
            if (resident_index(&m1, m2.resident[i].sha256) >= 0) same++;
        expect(m2.resident_n == m1.resident_n && same == (int) m1.resident_n,
               "explore: removing unpicked tracks leaves picks unchanged");

        /* Remove one track that WAS picked. */
        char sql[128];
        snprintf(sql, sizeof(sql), "DELETE FROM tracks WHERE sha256='%s'",
                 m1.resident[0].sha256);
        exec_sql(db, sql);
        struct manifest m3;
        resolver_run(db, &cfg, &m3);
        same = 0;
        for (size_t i = 0; i < m3.resident_n; i++)
            if (resident_index(&m1, m3.resident[i].sha256) >= 0) same++;
        expect((int) m3.resident_n == want && same == want - 1,
               "explore: removing one pick replaces exactly one");

        /* A different seed (next week) still rotates the bucket. */
        cfg.random_seed = 67890;
        struct manifest m4;
        resolver_run(db, &cfg, &m4);
        same = 0;
        for (size_t i = 0; i < m4.resident_n; i++)
            if (resident_index(&m3, m4.resident[i].sha256) >= 0) same++;
        expect(same < want / 2, "explore: a new seed picks a mostly new set");

        manifest_free(&m1); manifest_free(&m2); manifest_free(&m3); manifest_free(&m4);
        config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 16. Sync eligibility is decided before the cap is spent. Tracks the
     *     user unsynced, rested (until in the future) or blacklisted still
     *     qualify via recent_adds, but must not take cap or bucket slots
     *     from tracks that can actually go to the phone. A rest whose
     *     `until` has passed counts as eligible again. The ineligible
     *     tracks are both the newest (first in recent_adds) and the lowest
     *     sha256 (first in cap admission), so any leak shows. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        static const char *const ineligible[] = { "elig00000", "elig00001", "elig00002" };
        for (int i = 0; i < 8; i++) {
            char sha[32]; snprintf(sha, sizeof(sha), "elig%05d", i);
            char path[64]; snprintf(path, sizeof(path), "/tmp/elig%d.mp3", i);
            char date[32]; snprintf(date, sizeof(date), "2026-04-1%dT00:00:00Z", 7 - i);
            insert_track(db, sha, path, 100LL * 1024 * 1024, date);
        }
        exec_sql(db,
            "INSERT INTO unsync_overrides (sha256, until, added_at) VALUES "
            "('elig00000', NULL, '2026-04-20T00:00:00Z'), "
            "('elig00001', '2999-01-01T00:00:00Z', '2026-04-20T00:00:00Z'), "
            "('elig00003', '2000-01-01T00:00:00Z', '2026-04-20T00:00:00Z')");
        exec_sql(db,
            "INSERT INTO track_blacklist (sha256, reason, added_at) VALUES "
            "('elig00002', 'didnt_like', '2026-04-20T00:00:00Z')");

        /* recent_adds only, cap = 3 tracks. */
        struct nocturne_config cfg; config_default(&cfg);
        for (size_t i = 0; i < cfg.buckets_n; i++) {
            if (strcmp(cfg.buckets[i].name, "recent_adds") != 0) cfg.buckets[i].count = 0;
            else cfg.buckets[i].count = 100;
        }
        cfg.cap_bytes = 300LL * 1024 * 1024;
        cfg.cap_effective_ratio = 1.0;
        cfg.hysteresis_ratio = 0.0;

        struct manifest m;
        resolver_run(db, &cfg, &m);
        expect(resident_index(&m, "elig00000") < 0,
               "eligibility: unsynced track is not resident");
        expect(resident_index(&m, "elig00001") < 0,
               "eligibility: track rested until a future time is not resident");
        expect(resident_index(&m, "elig00002") < 0,
               "eligibility: blacklisted track is not resident");
        expect(resident_index(&m, "elig00003") >= 0,
               "eligibility: track whose rest has expired is resident again");
        long long sent = 0;
        for (size_t i = 0; i < m.resident_n; i++) {
            int skip = 0;
            for (size_t k = 0; k < sizeof(ineligible) / sizeof(*ineligible); k++)
                if (!strcmp(m.resident[i].sha256, ineligible[k])) skip = 1;
            if (!skip) sent += m.resident[i].size_bytes;
        }
        expect(m.resident_n == 3 && sent == 300LL * 1024 * 1024,
               "eligibility: cap filled with 3 eligible tracks");
        expect(m.used_bytes == sent,
               "eligibility: used_bytes is the size of the tracks sent");
        manifest_free(&m);

        /* Bucket slots too: recent_adds count=4 with a huge cap yields the
         * 4 newest eligible tracks, not 4 minus the ineligible ones. */
        for (size_t i = 0; i < cfg.buckets_n; i++) {
            if (!strcmp(cfg.buckets[i].name, "recent_adds")) cfg.buckets[i].count = 4;
        }
        cfg.cap_bytes = 100LL * 1024 * 1024 * 1024;
        resolver_run(db, &cfg, &m);
        expect(m.resident_n == 4 &&
               resident_index(&m, "elig00003") >= 0 &&
               resident_index(&m, "elig00006") >= 0,
               "eligibility: a bucket's count is filled with eligible tracks");
        manifest_free(&m);

        /* Pins are subject to the same rule: an unsync newer than the pin
         * (ingest clears the override on re-pin) keeps the track off. */
        exec_sql(db,
            "INSERT INTO pins (unit, id, pinned, updated_at) VALUES "
            "('track', 'elig00000', 1, '2026-04-19T00:00:00Z')");
        resolver_run(db, &cfg, &m);
        expect(resident_index(&m, "elig00000") < 0,
               "eligibility: an unsynced pinned track is not resident");
        manifest_free(&m);

        config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 17. The default exploration seed changes every ISO week. It used to
     *     be the week number OR-ed with a constant that hid almost every bit
     *     the week changes in: 2026 had two seeds for 53 weeks, so the
     *     exploration bucket stayed the same for months. */
    {
        static const char *const days[] = {
            "2026-11-23", "2026-11-30", "2026-12-07", "2026-12-14",
            "2026-12-21", "2026-12-28", "2027-01-04", "2027-01-11",
        };
        const size_t n = sizeof(days) / sizeof(days[0]);
        unsigned long seeds[sizeof(days) / sizeof(days[0])];
        for (size_t i = 0; i < n; i++) {
            struct tm tm = {0};
            strptime(days[i], "%Y-%m-%d", &tm);
            tm.tm_hour = 12;
            timegm(&tm);  /* fills tm_wday / tm_yday for %G%V */
            seeds[i] = resolver_week_seed(&tm);
        }
        int distinct = 1;
        for (size_t i = 0; i < n; i++)
            for (size_t j = i + 1; j < n; j++)
                if (seeds[i] == seeds[j]) distinct = 0;
        expect(distinct, "explore: every week gets its own default seed");

        struct tm mon = {0}, sun = {0};
        strptime("2026-12-14", "%Y-%m-%d", &mon); timegm(&mon);
        strptime("2026-12-20", "%Y-%m-%d", &sun); timegm(&sun);
        expect(resolver_week_seed(&mon) == resolver_week_seed(&sun),
               "explore: the seed holds for the whole ISO week");
    }

    /* 18. window_days limits the play buckets. It never did: strftime gives
     *     TEXT, which SQLite sorts after every number. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        insert_track(db, "now", "/tmp/now.mp3", 1024, "2026-01-01T00:00:00Z");
        insert_track(db, "old", "/tmp/old.mp3", 1024, "2026-01-01T00:00:00Z");
        for (int i = 0; i < 12; i++) {
            exec_sql(db, "INSERT INTO plays (sha256, played_at, is_skip, src) VALUES "
                "('now', strftime('%Y-%m-%dT%H:%M:%SZ','now','-1 day'), 0, 'phone-X'),"
                "('old', strftime('%Y-%m-%dT%H:%M:%SZ','now','-200 days'), 0, 'phone-X')");
        }
        struct nocturne_config cfg; config_default(&cfg);
        for (int windowed = 1; windowed >= 0; windowed--) {
            if (!windowed)
                for (size_t i = 0; i < cfg.buckets_n; i++) cfg.buckets[i].window_days = 0;
            struct manifest m;
            resolver_run(db, &cfg, &m);
            int o = resident_index(&m, "old"), n = resident_index(&m, "now");
            expect(n >= 0 && bucket_in_track(&m.resident[n], "top_played") &&
                   bucket_in_track(&m.resident[n], "recent_plays"),
                   "window: a track played yesterday is in both play buckets");
            int in = o >= 0 && (bucket_in_track(&m.resident[o], "top_played") ||
                                bucket_in_track(&m.resident[o], "recent_plays"));
            expect(in == !windowed, windowed
                   ? "window: a track last played 200 days ago is in neither"
                   : "window: window_days = 0 still means all time");
            manifest_free(&m);
        }
        config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 19. With transcoding, the cap counts what lands on the phone. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        insert_track(db, "a", "/tmp/a.flac", 1000, "2026-01-01T00:00:00Z");
        insert_track(db, "b", "/tmp/b.flac", 2000, "2026-01-01T00:00:00Z");
        exec_sql(db, "INSERT INTO residency_state (sha256, location, updated_at, "
                     "transcode_path, transcode_size_bytes) VALUES ('a', 'resident', '', '/x', 200)");
        struct nocturne_config cfg; config_default(&cfg);
        struct manifest m;
        resolver_run(db, &cfg, &m);
        expect(m.used_bytes == 3000, "cap: archive sizes without transcoding");
        manifest_free(&m);
        cfg.transcode_enabled = 1;
        resolver_run(db, &cfg, &m);
        expect(m.used_bytes == 200 + 400, "cap: real transcode size, or the average ratio");
        manifest_free(&m); config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 20. A bucket without a source is ignored; a DB error fails the run
     *     instead of giving a smaller manifest. */
    {
        char *dbp = tmp_db_path();
        struct nocturne_db *db = db_open(dbp, NULL, NULL);
        insert_track(db, "a", "/tmp/a.flac", 1000, "2026-01-01T00:00:00Z");
        struct nocturne_config cfg; config_default(&cfg);
        free(cfg.buckets[0].source);
        cfg.buckets[0].source = NULL;
        struct manifest m;
        expect(resolver_run(db, &cfg, &m) == 0, "no source: bucket ignored, no crash");
        manifest_free(&m);
        config_free(&cfg);
        config_default(&cfg);
        exec_sql(db, "DROP TABLE unsync_overrides");
        expect(resolver_run(db, &cfg, &m) == -1, "db error: resolve fails");
        config_free(&cfg);
        db_close(db); unlink(dbp); free(dbp);
    }

    /* 21. Each quick skip (1-30 s heard) takes one play off a track's
     *     top_played score. One slot, two tracks: "skipped" has more plays,
     *     so it holds the slot unless its skips count. */
    {
        static const struct { const char *at, *ms; int counts; const char *what, *kind; } cases[] = {
            { "strftime('%Y-%m-%dT%H:%M:%SZ','now','-1 day')", "5000", 1,
              "skips: quick skips push a track below one with fewer plays", "skip" },
            { "strftime('%Y-%m-%dT%H:%M:%SZ','now','-1 day')", "30000", 0,
              "skips: leaving after 30 s does not count", "skip" },
            { "strftime('%Y-%m-%dT%H:%M:%SZ','now','-1 day')", "999", 0,
              "skips: flicking past in under a second does not count", "skip" },
            { "strftime('%Y-%m-%dT%H:%M:%SZ','now','-91 days')", "5000", 0,
              "skips: a skip is forgotten after 90 days", "skip" },
            { "'2026-11-08T23:59:59Z'", "5000", 0,
              "skips: those from before plays were logged fully do not count", "skip" },
            { "strftime('%Y-%m-%dT%H:%M:%SZ','now','-1 day')", "5000", 0,
              "skips: one in a vibe mix does not count", "vibe_skip" },
        };
        for (size_t c = 0; c < sizeof(cases) / sizeof(cases[0]); c++) {
            char *dbp = tmp_db_path();
            struct nocturne_db *db = db_open(dbp, NULL, NULL);
            insert_track(db, "skipped", "/tmp/s.mp3", 1024, "2026-01-01T00:00:00Z");
            insert_track(db, "steady", "/tmp/t.mp3", 1024, "2026-01-01T00:00:00Z");
            for (int i = 0; i < 12; i++) {
                char sql[512];
                snprintf(sql, sizeof(sql),
                    "INSERT INTO plays (sha256, played_at, played_ms, is_skip, src) VALUES "
                    "('%s', strftime('%%Y-%%m-%%dT%%H:%%M:%%SZ','now','-1 day'), 200000, 0, 'phone-X')",
                    i < 7 ? "skipped" : "steady");
                exec_sql(db, sql);
            }
            for (int i = 0; i < 3; i++) {
                char sql[512];
                snprintf(sql, sizeof(sql),
                    "INSERT INTO plays (sha256, played_at, played_ms, is_skip, src, event_kind) VALUES "
                    "('skipped', %s, %s, 1, 'phone-X', '%s')", cases[c].at, cases[c].ms,
                    cases[c].kind);
                exec_sql(db, sql);
            }
            struct nocturne_config cfg; config_default(&cfg);
            for (size_t i = 0; i < cfg.buckets_n; i++) {
                if (strcmp(cfg.buckets[i].name, "top_played")) continue;
                cfg.buckets[i].count = 1;
                cfg.buckets[i].window_days = 0;
            }
            struct manifest m;
            resolver_run(db, &cfg, &m);
            int i = resident_index(&m, cases[c].counts ? "steady" : "skipped");
            expect(i >= 0 && bucket_in_track(&m.resident[i], "top_played"), cases[c].what);
            manifest_free(&m); config_free(&cfg);
            db_close(db); unlink(dbp); free(dbp);
        }
    }

    return test_finish(__FILE__);
}
