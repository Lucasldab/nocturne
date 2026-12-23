/*
 * cli.c — argv parser for nocturned.
 *
 * getopt_long-driven, mirroring src/tagcheck/cli style. Subcommand is the
 * first positional; remaining positionals (e.g. library path) are taken
 * from optind onwards. Options recognised globally so any subcommand may
 * carry them; per-subcommand validation is done at dispatch time.
 */

#define _GNU_SOURCE

#include "cli.h"
#include "config.h"
#include "paths.h"

#ifndef NOCTURNE_VERSION
#define NOCTURNE_VERSION "unknown"
#endif

#include <getopt.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

void cli_print_usage(FILE *f)
{
    fprintf(f,
        "nocturned — single-writer daemon for the nocturne library\n"
        "\n"
        "Usage: nocturned <subcommand> [options] [args...]\n"
        "\n"
        "Subcommands:\n"
        "  scan <library>    Walk the library, hash audio bytes, sync DB rows\n"
        "  watch <library>   Run a long-lived inotify watcher; rescan on changes\n"
        "  resolve           Compute the manifest from current DB + config buckets\n"
        "  publish           Atomically write catalog.json + manifest.json\n"
        "  migrate <lib>     Move flat library into archive/<rel> (dry-run by default)\n"
        "  rotate            Apply manifest_current diff via hardlink+unlink\n"
        "  sync-config       Emit (or apply) Syncthing folder XML\n"
        "  ingest [--meta-dir <path>] [--dry-run]\n"
        "                    Replay phone JSONL into DB (offset-tracked, idempotent)\n"
        "  cycle [<library>] Run scan -> ingest -> resolve -> rotate -> publish\n"
        "                    in sequence (intended for systemd timer / cron)\n"
        "  why <track-id>    Explain why a track is on the phone (read-only)\n"
        "                    <track-id>: full 64-char sha256 hex OR unique >=8-char prefix\n"
        "  doctor            Print library + DB health report\n"
        "  diskcheck         Verify resident-set has >=1 GiB margin against cap AND\n"
        "                    Syncthing minHomeDiskFree (TUNE-02; read-only, no lock)\n"
        "  transcode <src> <dst> [--format opus|aac] [--bitrate N]\n"
        "                    Re-encode <src> → <dst> via ffmpeg (preserves embedded\n"
        "                    art + tags). Standalone for hand-testing quality.\n"
        "  transcode-migrate [--apply] [--format f] [--bitrate N]\n"
        "                    One-time migration: convert all current FLAC residents\n"
        "                    into transcoded copies, restore archive hardlinks.\n"
        "                    Default is dry-run; pass --apply to execute.\n"
        "  transcode-level [--apply]\n"
        "                    Re-encode resident transcodes that predate loudness\n"
        "                    levelling at [transcode] level_lufs. Dry-run default.\n"
        "  discover          Pick this week's Weekly Discovery tracks; resolver\n"
        "                    promotes them via the [buckets.weekly_discovery]\n"
        "                    bucket on the next cycle. Idempotent per Monday.\n"
        "  unsync <sha>      \"Unpin and unload\" — clear pin, force-demote.\n"
        "                    Files in archive/ untouched; reversible by\n"
        "                    re-pinning. <sha>: 8+ characters of the track id.\n"
        "  delete <sha>      \"Didn't like it\" — DESTRUCTIVE: rm archive +\n"
        "                    resident files, blacklist sha (refused on future\n"
        "                    re-imports), DELETE tracks row + cascades.\n"
        "                    --yes skips confirmation. One track at a time.\n"
        "  download [--meta-dir <path>]\n"
        "                    Process phone-initiated download requests from\n"
        "                    downloads-phone-*.jsonl by shelling out to\n"
        "                    ~/.local/bin/flacget. Status reports back via\n"
        "                    downloads-desktop.jsonl. Holds its own lockfile;\n"
        "                    safe to run alongside cycle.\n"
        "\n");
    /* Split into a second fprintf so neither string literal exceeds the
     * C99 4095-byte cap (-Woverlength-strings). */
    fprintf(f,
        "Options:\n"
        "  -h, --help              Print this help and exit\n"
        "  -V, --version           Print version and exit\n"
        "      --config <path>     Override config.toml location\n"
        "      --out <dir>         (publish) Output directory for catalog/manifest\n"
        "      --dry-run           (resolve) Don't write; report what would change\n"
        "      --explain           (resolve) Per-track inclusion reason output\n"
        "      --diff              (resolve) With --dry-run: print manifest delta vs current\n"
        "                          (no DB write; skip-on-busy lock policy)\n"
        "      --debounce-ms N     (watch) Coalesce events for N ms (default 1000)\n"
        "      --periodic-rescan-sec N\n"
        "                          (watch) Periodic rescan interval when in ENOSPC\n"
        "                          fallback mode (default 300)\n"
        "      --json              (doctor) Emit JSON instead of text\n"
        "      --apply             (migrate, sync-config) Execute (default: dry-run/print)\n"
        "      --print             (sync-config) Print XML to stdout (default)\n"
        "      --side desktop|phone\n"
        "                          (sync-config) Which endpoint to emit (default: desktop)\n"
        "      --meta-dir <path>   (ingest) Override sync metadata folder (default: config sync_meta.path)\n"
        "      --manifest <path>   (why) Override <sync_meta>/manifest.json source path\n"
        "\n"
        "WiFi-only sync is a Syncthing-Fork app-level setting on the phone — not in this XML.\n"
        "Trashcan/file versioning is disabled (type=\"none\") on sync-files for both sides.\n"
        "\n");
}

void cli_print_version(FILE *f)
{
    fprintf(f, "nocturned %s\n", NOCTURNE_VERSION);
}

static enum nocturned_subcommand subcommand_from_string(const char *s)
{
    if (!s) return CMD_NONE;
    if (!strcmp(s, "scan"))    return CMD_SCAN;
    if (!strcmp(s, "watch"))   return CMD_WATCH;
    if (!strcmp(s, "why"))     return CMD_WHY;
    if (!strcmp(s, "resolve")) return CMD_RESOLVE;
    if (!strcmp(s, "publish")) return CMD_PUBLISH;
    if (!strcmp(s, "ingest"))  return CMD_INGEST;
    if (!strcmp(s, "doctor"))  return CMD_DOCTOR;
    if (!strcmp(s, "diskcheck")) return CMD_DISKCHECK;
    if (!strcmp(s, "migrate")) return CMD_MIGRATE;
    if (!strcmp(s, "rotate"))  return CMD_ROTATE;
    if (!strcmp(s, "sync-config")) return CMD_SYNC_CONFIG;
    if (!strcmp(s, "cycle"))   return CMD_CYCLE;
    if (!strcmp(s, "transcode")) return CMD_TRANSCODE;
    if (!strcmp(s, "transcode-migrate")) return CMD_TRANSCODE_MIGRATE;
    if (!strcmp(s, "transcode-level"))   return CMD_TRANSCODE_LEVEL;
    if (!strcmp(s, "discover")) return CMD_DISCOVER;
    if (!strcmp(s, "unsync")) return CMD_UNSYNC;
    if (!strcmp(s, "delete")) return CMD_DELETE;
    if (!strcmp(s, "download")) return CMD_DOWNLOAD;
    if (!strcmp(s, "help"))    return CMD_HELP;
    if (!strcmp(s, "version")) return CMD_VERSION;
    return CMD_NONE;
}

enum nocturned_subcommand cli_parse(int argc, char **argv, struct cli_args *out)
{
    static const struct option long_opts[] = {
        { "help",                no_argument,       NULL, 'h' },
        { "version",             no_argument,       NULL, 'V' },
        { "config",              required_argument, NULL, 'c' },
        { "out",                 required_argument, NULL, 'o' },
        { "dry-run",             no_argument,       NULL, 1000 },
        { "explain",             no_argument,       NULL, 1001 },
        { "debounce-ms",         required_argument, NULL, 1002 },
        { "periodic-rescan-sec", required_argument, NULL, 1003 },
        { "json",                no_argument,       NULL, 1004 },
        { "apply",               no_argument,       NULL, 1005 },
        { "print",               no_argument,       NULL, 1006 },
        { "side",                required_argument, NULL, 1007 },
        { "meta-dir",            required_argument, NULL, 1008 },
        { "manifest",            required_argument, NULL, 1009 },
        { "diff",                no_argument,       NULL, 1010 },
        { "format",              required_argument, NULL, 1011 },
        { "bitrate",             required_argument, NULL, 1012 },
        { "album",               no_argument,       NULL, 1013 },
        { "yes",                 no_argument,       NULL, 1014 },
        { 0, 0, 0, 0 }
    };

    if (out) {
        out->cmd                  = CMD_NONE;
        out->library_path         = NULL;
        out->out_dir              = NULL;
        out->config_path          = NULL;
        out->dry_run              = 0;
        out->explain              = 0;
        out->diff                 = 0;
        out->debounce_ms          = 0;
        out->periodic_rescan_sec  = 0;
        out->json                 = 0;
        out->apply                = 0;
        out->sync_config_side     = NULL;
        out->sync_config_print    = 0;
        out->meta_dir             = NULL;
        out->track_id                = NULL;
        out->manifest_path_override  = NULL;
        out->transcode_src           = NULL;
        out->transcode_dst           = NULL;
        out->transcode_format        = NULL;
        out->transcode_bitrate_kbps  = 0;
        out->action_target           = NULL;
        out->action_is_album         = 0;
        out->action_yes              = 0;
    }
    if (!out || argc < 1) return CMD_NONE;

    /* Flags may appear anywhere: GNU getopt_long permutes argv, so once it
     * returns -1 the subcommand is the first non-option at optind. */
    int c;
    optind = 1;
    while ((c = getopt_long(argc, argv, "hVc:o:", long_opts, NULL)) != -1) {
        switch (c) {
        case 'h': out->cmd = CMD_HELP;    return CMD_HELP;
        case 'V': out->cmd = CMD_VERSION; return CMD_VERSION;
        case 'c': out->config_path = optarg; break;
        case 'o': out->out_dir = optarg; break;
        case 1000: out->dry_run = 1; break;
        case 1001: out->explain = 1; break;
        case 1002: out->debounce_ms = atoi(optarg); break;
        case 1003: out->periodic_rescan_sec = atoi(optarg); break;
        case 1004: out->json = 1; break;
        case 1005: out->apply = 1; break;
        case 1006: out->sync_config_print = 1; break;
        case 1007: out->sync_config_side = optarg; break;
        case 1008: out->meta_dir = optarg; break;
        case 1009: out->manifest_path_override = optarg; break;
        case 1010: out->diff = 1; break;
        case 1011: out->transcode_format = optarg; break;
        case 1012: out->transcode_bitrate_kbps = atoi(optarg); break;
        case 1013: out->action_is_album = 1; break;
        case 1014: out->action_yes = 1; break;
        case '?':
        default:
            out->cmd = CMD_NONE;
            return CMD_NONE;
        }
    }

    if (optind >= argc) {
        out->cmd = CMD_HELP;
        return CMD_HELP;
    }

    enum nocturned_subcommand sub = subcommand_from_string(argv[optind]);
    if (sub == CMD_NONE) {
        fprintf(stderr, "nocturned: unknown subcommand '%s'\n", argv[optind]);
        out->cmd = CMD_NONE;
        return CMD_NONE;
    }
    optind++;
    out->cmd = sub;

    /* First trailing positional is the library path for scan/watch/migrate/cycle. */
    if ((sub == CMD_SCAN || sub == CMD_WATCH || sub == CMD_MIGRATE || sub == CMD_CYCLE) && optind < argc) {
        out->library_path = argv[optind++];
    }

    /* `why` takes a single trailing positional: the track id (full sha256 hex
     * or >=8-char prefix). Validation of charset/length happens in
     * why_cmd_main; we only capture the string here. */
    if (sub == CMD_WHY && optind < argc) {
        out->track_id = argv[optind++];
    }

    /* `transcode` takes two positionals: src + dst. */
    if (sub == CMD_TRANSCODE) {
        if (optind < argc) out->transcode_src = argv[optind++];
        if (optind < argc) out->transcode_dst = argv[optind++];
    }

    /* `unsync` / `delete` take one positional: a sha256 or a prefix of it. */
    if ((sub == CMD_UNSYNC || sub == CMD_DELETE) && optind < argc) {
        out->action_target = argv[optind++];
    }

    return sub;
}

/*
 * cli_resolve_library — fill args->library_path from [library].path when the
 * caller gave no positional path.
 *
 * The systemd units used to pass the library as argv, which meant the path
 * lived in two places (config.toml AND the unit files) and a host whose
 * library was not ~/music needed unit overrides. Commands now fall back to
 * the config file, so the unit files carry no path at all.
 *
 * Returns 1 when args->library_path is usable. The strdup is owned for the
 * process lifetime: these are one-shot commands, and `watch` holds it until
 * it exits.
 */
int cli_resolve_library(struct cli_args *args)
{
    static char *owned = NULL;
    if (!args) return 0;
    if (args->library_path && *args->library_path) {
        if (args->library_path == owned) return 1;
        /* Same spelling as config_load gives rotate; see paths_real_dir. */
        char *real = paths_real_dir(args->library_path);
        if (!real) return 0;
        free(owned);
        args->library_path = owned = real;
        return 1;
    }

    struct nocturne_config cfg;
    const char *cfg_path = args->config_path ? args->config_path
                                             : paths_config_file();
    if (config_load(cfg_path, &cfg) != 0) {
        config_free(&cfg);
        return 0;
    }
    if (cfg.library_root && *cfg.library_root) {
        free(owned);
        args->library_path = owned = strdup(cfg.library_root);
    }
    config_free(&cfg);
    return args->library_path && *args->library_path;
}
