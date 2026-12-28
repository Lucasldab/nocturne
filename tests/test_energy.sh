#!/usr/bin/env bash
# Unit test for config/bin/nocturne-energy.
#
# What it proves:
#   1. A loud, dense track scores higher than a quiet, sparse one; every score
#      is a whole number from 0 to 100.
#   2. Each track is measured once: a second run opens no audio file.
#   3. A file that cannot be read is left out, does not stop the others, and
#      is tried again on the next run.
#   4. A track that left the library leaves energy.json.
#   5. Nothing is rewritten when nothing changed (no Syncthing churn).
#   6. A bass-heavy track gets the same score at any sample rate or channel count.

set -euo pipefail
BIN="$PWD/config/bin/nocturne-energy"
test -f "$BIN" || { echo "missing: $BIN" >&2; exit 1; }
WORK=$(mktemp -d -t nocturne-energy-XXXXXX)
trap 'rm -rf "$WORK"' EXIT
export NOCTURNE_META="$WORK/meta" NOCTURNE_DB="$WORK/n.db" NOCTURNE_ENERGY="$WORK/store.json"
mkdir -p "$WORK/meta"
run() { python3 -I "$BIN" "$@"; }
check() { python3 -I -c "import json,sys; e=json.load(open('$WORK/meta/energy.json')); assert e['v']==1; t=e['tracks']; assert $1, t"; }
ff() { ffmpeg -nostdin -y -v error "$@"; }

ff -f lavfi -i "sine=f=220:d=20:r=44100" -af "volume=-30dB,tremolo=f=0.2:d=0.9" "$WORK/calm.flac"
ff -f lavfi -i "anoisesrc=d=20:c=pink:a=0.9:r=44100:s=1" -af "apulsator=hz=4:amount=0.6" "$WORK/heavy.flac"
ff -f lavfi -i "sine=f=60:d=20:r=44100" -af "volume=12dB,tremolo=f=3:d=0.8" -ac 1 "$WORK/bass.flac"
ff -i "$WORK/bass.flac" -ar 48000 -ac 2 "$WORK/bass48.flac"
echo "not audio" > "$WORK/bad.flac"
python3 -I - "$WORK" <<'PY'
import sqlite3, sys
db = sqlite3.connect(sys.argv[1] + "/n.db")
db.execute("create table tracks (sha256 text, path text)")
db.executemany("insert into tracks values (?,?)", [(n, f"{sys.argv[1]}/{n}.flac") for n in ("calm", "heavy", "bass", "bass48", "bad")])
db.commit()
PY

run 2> "$WORK/err"
grep -q "bad" "$WORK/err" || { echo "FAIL: unreadable file not reported"; exit 1; }
check "set(t)=={'calm','heavy','bass','bass48'}"
check "all(type(x) is int and 0<=x<=100 for x in t.values())"
check "t['heavy']>t['calm']+20"
check "abs(t['bass']-t['bass48'])<=2"

# Measured tracks are not opened again; the bad one is, and works once fixed.
touch -d '2020-01-01' "$WORK/meta/energy.json" "$WORK/store.json"
mv "$WORK/calm.flac" "$WORK/away.flac"
run 2> /dev/null
[ "$(stat -c %Y "$WORK/meta/energy.json")" = "$(date -d 2020-01-01 +%s)" ] || { echo "FAIL: rewritten without a change"; exit 1; }
cp "$WORK/heavy.flac" "$WORK/bad.flac"
run
check "t['bad']==t['heavy'] and 'calm' in t"

python3 -I -c "import sqlite3; d=sqlite3.connect('$WORK/n.db'); d.execute(\"delete from tracks where sha256='calm'\"); d.commit()"
run
check "'calm' not in t and 'heavy' in t"
echo "==> nocturne-energy tests PASSED"
