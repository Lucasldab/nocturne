#!/usr/bin/env bash
# The commands that can lose music, run for real in a throwaway HOME.
#
# What it proves:
#   1. delete/unsync: an unknown id fails, an ambiguous or short one is
#      refused, a unique prefix works, --album is refused; nothing is deleted
#      unless a track matched.
#   2. transcode-migrate never unlinks a file whose archive twin is another
#      file, finishes a track an earlier run left half-done, and keeps an
#      .m4a original.
#   3. cycle publishes although one file cannot be read, waits for a short
#      lock holder, and keeps the lock from the first step to the last.
#   4. publish with a broken config writes nothing.
#   5. A library path that is a symlink or ends in a slash still rotates.
#   6. discover run twice in a week keeps the first picks, and never picks an
#      unsynced track.
#   7. watch follows a renamed and a moved-in folder, and retries a scan that
#      found the writer lock busy.
#
# ffmpeg is a stub. Skips (exit 77) without sqlite3 or flock.

set -euo pipefail

BIN="${BIN:-$PWD/build/nocturned}"
[[ "$BIN" = /* ]] || BIN="$PWD/$BIN"
test -x "$BIN" || { echo "missing: $BIN" >&2; exit 1; }
command -v sqlite3 >/dev/null && command -v flock >/dev/null \
    || { echo "==> SKIP: sqlite3 or flock missing"; exit 77; }
FIX="$PWD/tests/fixtures"

WORK=$(mktemp -d -t nocturne-safety-XXXXXX)
WPID=
trap '[ -z "$WPID" ] || kill "$WPID" 2>/dev/null || true; chmod -R u+rwX "$WORK"; rm -rf "$WORK"' EXIT
unset XDG_CONFIG_HOME XDG_DATA_HOME XDG_STATE_HOME XDG_CACHE_HOME
fail() { echo "FAIL: $*" >&2; [ ! -f "$WORK/log" ] || tail -20 "$WORK/log" >&2; exit 1; }

mkdir "$WORK/bin"
cat > "$WORK/bin/ffmpeg" <<'STUB'
#!/bin/sh
for a; do dst=$a; done
printf 'encoded' > "$dst"
STUB
chmod +x "$WORK/bin/ffmpeg"
export PATH="$WORK/bin:$PATH"

# fresh NAME — new HOME and library; sets LIB, DB, META, PIDFILE.
fresh() {
    export HOME="$WORK/$1"
    LIB="$HOME/library"; META="$HOME/meta"
    DB="$HOME/.local/share/nocturne/nocturne.db"
    PIDFILE="$HOME/.cache/nocturne/nocturned.pid"
    mkdir -p "$LIB/archive" "$LIB/resident" "$HOME/.config/nocturne" "$(dirname "$PIDFILE")"
    printf '[library]\npath = "%s"\n[sync_meta]\npath = "%s"\n' "$LIB" "$META" \
        > "$HOME/.config/nocturne/config.toml"
}
run() { rc=0; "$BIN" "$@" >"$WORK/log" 2>&1 || rc=$?; }
q() { sqlite3 "$DB" "$1"; }
track() { q "INSERT INTO tracks (sha256, path, mtime_ns, size_bytes, date_added, last_seen_at)
             VALUES ('$1', '$2', 0, 1, '2026-01-01', '2026-01-01')"; }
A=$(printf 'aaaaaaaa%056d' 1); B=$(printf 'aaaaaaaa%056d' 2); C=$(printf 'cccccccc%056d' 3)

echo "==> [1/7] delete / unsync ids"
fresh ids; run scan
for x in "$A" "$B" "$C"; do echo x > "$LIB/archive/$x.flac"; track "$x" "$LIB/archive/$x.flac"; done
for cmd in "delete --yes" "unsync"; do
    # shellcheck disable=SC2086
    { run $cmd dddddddddddd;   [ $rc = 1 ]  || fail "$cmd unknown id: rc=$rc"
      run $cmd aaaaaaaa;       [ $rc = 1 ]  || fail "$cmd ambiguous id: rc=$rc"
      run $cmd aaaa;           [ $rc = 64 ] || fail "$cmd short id: rc=$rc"
      run $cmd "Some Album";   [ $rc = 64 ] || fail "$cmd non-hex id: rc=$rc"
      run $cmd --album "$A";   [ $rc = 64 ] || fail "$cmd --album: rc=$rc"; }
done
[ "$(q 'SELECT COUNT(*) FROM tracks')|$(q 'SELECT COUNT(*) FROM track_blacklist')|$(q 'SELECT COUNT(*) FROM unsync_overrides')" = "3|0|0" ] \
    || fail "a refused command changed something"
run unsync CCCCCCCC;         [ $rc = 0 ] || fail "unsync by prefix: rc=$rc"
[ "$(q 'SELECT sha256 FROM unsync_overrides')" = "$C" ] || fail "unsync hit the wrong track"
run delete cccccccc0 --yes;  [ $rc = 0 ] || fail "delete by prefix: rc=$rc"
[ ! -e "$LIB/archive/$C.flac" ] && [ "$(q 'SELECT COUNT(*) FROM tracks')" = 2 ] || fail "delete by prefix"

echo "==> [2/7] transcode-migrate"
fresh migrate; run scan
echo "only copy"  > "$LIB/resident/other.flac"; echo "something else" > "$LIB/archive/other.flac"
echo half         > "$LIB/resident/half.flac";  ln "$LIB/resident/half.flac" "$LIB/archive/half.flac"
echo encoded      > "$LIB/resident/half.opus"
echo original     > "$LIB/resident/orig.m4a"
track "$A" "$LIB/resident/other.flac"; track "$B" "$LIB/resident/half.flac"
run transcode-migrate --apply; [ $rc = 1 ] || fail "migrate should report the mismatch: rc=$rc"
[ "$(cat "$LIB/resident/other.flac")" = "only copy" ] || fail "migrate destroyed the only copy"
[ "$(q "SELECT path FROM tracks WHERE sha256='$B'")" = "$LIB/archive/half.flac" ] \
    || fail "migrate left a half-done track as it was"
[ ! -e "$LIB/resident/half.flac" ] && [ "$(cat "$LIB/archive/half.flac")" = half ] || fail "half-done track's files"
q "DELETE FROM tracks WHERE sha256='$A'"; track "$C" "$LIB/resident/orig.m4a"
run transcode-migrate --apply --format aac; [ $rc = 0 ] || fail "migrate .m4a: rc=$rc"
[ "$(cat "$LIB/archive/orig.m4a")" = original ] && [ "$(cat "$LIB/resident/orig.m4a")" = encoded ] \
    || fail "migrate .m4a: original must end in archive/, the copy in resident/"

echo "==> [3/7] cycle"
fresh cycle
cp "$FIX/clean_all.flac" "$LIB/archive/good.flac"
cp "$FIX/clean_id3v24.mp3" "$LIB/archive/bad.mp3"
chmod 000 "$LIB/archive/bad.mp3"
run cycle; [ $rc = 0 ] || fail "cycle with an unreadable file: rc=$rc"
[ -s "$META/manifest.json" ] || fail "cycle did not publish"
flock "$PIDFILE" sleep 2 & sleep 0.3
run cycle; [ $rc = 0 ] || fail "cycle did not wait for the lock: rc=$rc"
wait $! || true
# The stub encoder looks at the lock while rotate runs.
printf '[transcode]\nenabled = 1\n' >> "$HOME/.config/nocturne/config.toml"
q "UPDATE tracks SET path=replace(path,'/resident/','/archive/')"; mv "$LIB"/resident/*.flac "$LIB/archive/" 2>/dev/null || true
q "DELETE FROM residency_state"
sed "2i flock -n '$PIDFILE' true \&\& echo free >> '$WORK/lockstate' || echo held >> '$WORK/lockstate'" \
    -i "$WORK/bin/ffmpeg"
run cycle; [ $rc = 0 ] || fail "transcoding cycle: rc=$rc"
[ "$(sort -u "$WORK/lockstate")" = held ] || fail "lock not held while rotating"
[ ! -e "$PIDFILE" ] || fail "lock file left behind"

echo "==> [4/7] publish with a broken config"
cp -r "$META" "$WORK/meta-before"; sleep 0.1
echo 'broken line' >> "$HOME/.config/nocturne/config.toml"
run publish; [ $rc = 3 ] || fail "publish with a broken config: rc=$rc"
diff -r "$META" "$WORK/meta-before" >/dev/null || fail "publish wrote despite a broken config"

echo "==> [5/7] library path spelling"
fresh spelling
mv "$LIB" "$HOME/real"; ln -s "$HOME/real" "$LIB"
sed -i "s|library\"|library/\"|" "$HOME/.config/nocturne/config.toml"
cp "$FIX/clean_all.flac" "$HOME/real/archive/t.flac"
run cycle "$LIB/"; [ $rc = 0 ] || fail "cycle: rc=$rc"
[ -e "$HOME/real/resident/t.flac" ] || fail "nothing rotated in through the symlink"

echo "==> [6/7] discover twice"
fresh discover; run scan
for i in $(seq 1 60); do track "$(printf 'dddddddd%056d' "$i")" "$LIB/archive/$i.flac"; done
q "INSERT INTO unsync_overrides SELECT sha256, NULL, '' FROM tracks WHERE CAST(substr(sha256,-2) AS INT) <= 30"
run discover; [ $rc = 0 ] || fail "discover: rc=$rc"
picks=$(q "SELECT group_concat(sha256) FROM (SELECT sha256 FROM weekly_discovery_picks ORDER BY 1)")
[ "$(q "SELECT COUNT(*) FROM weekly_discovery_picks JOIN unsync_overrides USING (sha256)")" = 0 ] \
    || fail "discover picked an unsynced track"
q "DELETE FROM unsync_overrides"
for i in $(seq 61 90); do track "$(printf 'dddddddd%056d' "$i")" "$LIB/archive/$i.flac"; done
run discover; [ $rc = 0 ] || fail "second discover: rc=$rc"
[ "$(q "SELECT group_concat(sha256) FROM (SELECT sha256 FROM weekly_discovery_picks ORDER BY 1)")" = "$picks" ] \
    || fail "a second discover changed the week's picks"

echo "==> [7/7] watch: renamed and moved-in folders, busy lock"
fresh watch
mkdir -p "$LIB/archive/Old" "$HOME/outside/New/Album"
run scan
"$BIN" watch --debounce-ms 200 >"$WORK/log" 2>&1 &
WPID=$!
wait_for() {   # wait_for PATH — a row for PATH within 12 s
    for _ in $(seq 1 60); do
        [ "$(q "SELECT COUNT(*) FROM tracks WHERE path='$1'")" = 1 ] && return 0
        sleep 0.2
    done
    fail "no row for $1"
}
for _ in $(seq 1 50); do grep -q "watches=" "$WORK/log" && break; sleep 0.1; done
mv "$LIB/archive/Old" "$LIB/archive/Renamed"; sleep 0.6
cp "$FIX/clean_id3v24.mp3" "$LIB/archive/Renamed/a.mp3"
wait_for "$LIB/archive/Renamed/a.mp3"
mv "$HOME/outside/New" "$LIB/archive/New"; sleep 0.6
cp "$FIX/clean_all.flac" "$LIB/archive/New/Album/b.flac"
wait_for "$LIB/archive/New/Album/b.flac"
flock "$PIDFILE" sleep 2 & sleep 0.2
cp "$FIX/missing_album_artist.flac" "$LIB/archive/New/c.flac"
wait_for "$LIB/archive/New/c.flac"
grep -q "writer lock busy" "$WORK/log" || fail "the lock was never busy; the retry was not tested"
kill "$WPID"; wait "$WPID" || true; WPID=

echo "==> cli safety: all checks passed"
