#!/usr/bin/env bash
# Unit test for config/bin/nocturne-track-history.
#
# What it proves:
#   1. A played track that leaves the catalog keeps its name, and points at the
#      same song's new id (guest credits, case and accents ignored, same album
#      preferred); a song that is really gone has now = null.
#   2. Tracks still in the catalog and tracks never played are not published.
#   3. --seed learns names from an old catalog.json and an old nocturne.db, and
#      never replaces a name that is already known.
#   4. Nothing is rewritten when nothing changed (no Syncthing churn).
#   5. A half-written catalog fails without touching either file; a half-synced
#      stats line is ignored.

set -euo pipefail
BIN="$PWD/config/bin/nocturne-track-history"
test -f "$BIN" || { echo "missing: $BIN" >&2; exit 1; }
WORK=$(mktemp -d -t nocturne-history-XXXXXX)
trap 'rm -rf "$WORK"' EXIT
export NOCTURNE_META="$WORK/meta" NOCTURNE_TRACK_NAMES="$WORK/names.json"
mkdir -p "$WORK/meta/stats"
run() { python3 -I "$BIN" "$@"; }

python3 -I - "$WORK" <<'PY'
import json, sqlite3, sys
w = sys.argv[1]
def t(i, title, artist, album): return dict(id=i, title=title, artist=[artist], album=album, album_artist=[artist], genre=["Rock"], path="x")
def cat(p, *ts): json.dump(dict(v=1, generated_at="", tracks=list(ts)), open(p, "w"))
cat(w + "/first.json", t("a1", "Déjà Vu", "ERRA", "One"), t("b1", "Gone", "Muse", "Two"), t("c1", "Stays", "Muse", "Two"), t("d1", "Unplayed", "Muse", "Two"))
cat(w + "/second.json", t("a3", "Deja vu", "Erra", "Live"), t("a2", "deja vu", "Erra feat. Someone", "One"), t("c1", "Stays", "Muse", "Two"))
cat(w + "/old.json", t("e1", "Seeded", "Tool", "Three"), t("a1", "WRONG", "WRONG", "WRONG"))
db = sqlite3.connect(w + "/old.db")
db.execute("create table tracks (sha256 text, title text, artist text, album text, album_artist text, genre text)")
db.execute("insert into tracks values ('f1','From DB','[\"Air\",\"Beck\"]','Four','Air',null)")
db.commit()
with open(w + "/meta/stats/phone-x.jsonl", "w") as f:
    for i in ("a1", "b1", "c1", "e1", "f1"):
        f.write(json.dumps(dict(v=1, ts=1, kind="play", track=i, played_ms=1, duration_ms=1)) + "\n")
    f.write('{"v":1,"ts":2,"kin')
PY

cp "$WORK/first.json" "$WORK/meta/catalog.json"; run
cp "$WORK/second.json" "$WORK/meta/catalog.json"; run
run --seed "$WORK/old.json" "$WORK/old.db"

python3 -I - "$WORK" <<'PY'
import json, sys
h = json.load(open(sys.argv[1] + "/meta/track-history.json"))
assert h["v"] == 1
t = {x["id"]: x for x in h["tracks"]}
assert set(t) == {"a1", "b1", "e1", "f1"}, set(t)
assert t["a1"]["now"] == "a2" and t["a1"]["title"] == "Déjà Vu", t["a1"]
assert t["b1"]["now"] is None
assert t["e1"]["title"] == "Seeded"
assert t["f1"]["artist"] == ["Air", "Beck"] and t["f1"]["album_artist"] == ["Air"] and t["f1"]["genre"] == [], t["f1"]
assert "path" not in t["a1"]
PY

touch -d '2020-01-01' "$WORK/meta/track-history.json" "$WORK/names.json"
run
[ "$(stat -c %Y "$WORK/meta/track-history.json" "$WORK/names.json" | sort -u)" = "$(date -d '2020-01-01' +%s)" ] || { echo "FAIL: rewrote unchanged files" >&2; exit 1; }

printf '{"v":1,"tracks":[' > "$WORK/meta/catalog.json"
before=$(cat "$WORK/meta/track-history.json" "$WORK/names.json" | sha256sum)
if run 2>/dev/null; then echo "FAIL: accepted a broken catalog" >&2; exit 1; fi
[ "$before" = "$(cat "$WORK/meta/track-history.json" "$WORK/names.json" | sha256sum)" ] || { echo "FAIL: broken catalog changed files" >&2; exit 1; }
echo "test_track_history: OK"
