/*
 * main.c — nocturned entry point: subcommand dispatch.
 *
 * Each handler owns its lock acquisition. Lock policy:
 *   - scan / watch / resolve / publish / ingest: take exclusive lock,
 *     write subcommands.
 *   - doctor: read-only, skip lock so it works while a long watch is
 *     running.
 */

#define _GNU_SOURCE

#include <stdio.h>
#include <stdlib.h>

#include "cli.h"

int scan_cmd_main(struct cli_args *args);
int watch_cmd_main(struct cli_args *args);
int doctor_cmd_main(struct cli_args *args);
int resolve_cmd_main(struct cli_args *args);
int publish_cmd_main(struct cli_args *args);
int migrate_cmd_main(struct cli_args *args);
int rotate_cmd_main(struct cli_args *args);
int sync_config_cmd_main(struct cli_args *args);
int ingest_cmd_main(struct cli_args *args);
int cycle_cmd_main(struct cli_args *args);
int why_cmd_main(struct cli_args *args);
int diskcheck_cmd_main(struct cli_args *args);
int transcode_cmd_main(struct cli_args *args);
int transcode_migrate_cmd_main(struct cli_args *args);
int transcode_level_cmd_main(struct cli_args *args);
int discover_cmd_main(struct cli_args *args);
int unsync_cmd_main(struct cli_args *args);
int delete_cmd_main(struct cli_args *args);
int download_cmd_main(struct cli_args *args);

int main(int argc, char **argv)
{
    struct cli_args args;
    enum nocturned_subcommand cmd = cli_parse(argc, argv, &args);

    switch (cmd) {
    case CMD_HELP:
        cli_print_usage(stdout);
        return NOCT_EXIT_OK;
    case CMD_VERSION:
        cli_print_version(stdout);
        return NOCT_EXIT_OK;
    case CMD_SCAN:    return scan_cmd_main(&args);
    case CMD_WATCH:   return watch_cmd_main(&args);
    case CMD_RESOLVE: return resolve_cmd_main(&args);
    case CMD_PUBLISH: return publish_cmd_main(&args);
    case CMD_INGEST:  return ingest_cmd_main(&args);
    case CMD_DOCTOR:  return doctor_cmd_main(&args);
    case CMD_MIGRATE: return migrate_cmd_main(&args);
    case CMD_ROTATE:  return rotate_cmd_main(&args);
    case CMD_SYNC_CONFIG: return sync_config_cmd_main(&args);
    case CMD_CYCLE:   return cycle_cmd_main(&args);
    case CMD_WHY:     return why_cmd_main(&args);
    case CMD_DISKCHECK: return diskcheck_cmd_main(&args);
    case CMD_TRANSCODE: return transcode_cmd_main(&args);
    case CMD_TRANSCODE_MIGRATE: return transcode_migrate_cmd_main(&args);
    case CMD_TRANSCODE_LEVEL:   return transcode_level_cmd_main(&args);
    case CMD_DISCOVER: return discover_cmd_main(&args);
    case CMD_UNSYNC: return unsync_cmd_main(&args);
    case CMD_DELETE: return delete_cmd_main(&args);
    case CMD_DOWNLOAD: return download_cmd_main(&args);
    case CMD_NONE:
    default:
        cli_print_usage(stderr);
        return NOCT_EXIT_USAGE;
    }
}
