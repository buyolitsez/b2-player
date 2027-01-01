#!/usr/bin/env bash
# Rebuild the catalog and upload it with the cover thumbnails.
#   tools/publish-catalog.sh                  # whole library
#   tools/publish-catalog.sh "rock/Swans" ... # only these subfolders: build in $OUT, don't upload (tests)
set -euo pipefail

REMOTE="${B2_PLAYER_REMOTE:-b2music:buyolitsez-music}"
OUT="${B2_PLAYER_OUT:-$HOME/.cache/b2-player}"
here="$(cd "$(dirname "$0")" && pwd)"

mkdir -p "$OUT"
# Each listing waits seconds for B2 with an idle CPU: run them at once.
list_lite() { rclone lsf -R --files-only --fast-list --format tsp --separator $'\t' "$REMOTE/lite" > "$OUT/lite-files.txt"; }
list_lite & lite_pid=$!
rclone lsf -R --files-only --fast-list "$REMOTE/music" > "$OUT/bucket-files.txt" & music_pid=$!
# Tracks deleted from the music folder but still in the bucket stay in the catalog.
rclone copyto "$REMOTE/catalog.json.gz" "$OUT/previous-catalog.json.gz"
wait $music_pid
python3 "$here/make_catalog.py" --out "$OUT" \
  --previous "$OUT/previous-catalog.json.gz" --bucket-files "$OUT/bucket-files.txt" "$@"
if [ $# -gt 0 ]; then
  wait $lite_pid
  echo "built $OUT/catalog.json.gz from part of the library; not uploaded"
  exit 0
fi

# Every catalog path must exist in the bucket (catches unsynced files and name-encoding mismatches).
python3 - "$OUT/catalog.json.gz" "$OUT/bucket-files.txt" <<'EOF'
import gzip, json, sys
cat = json.load(gzip.open(sys.argv[1], "rt", encoding="utf-8"))
remote = set(open(sys.argv[2], encoding="utf-8").read().splitlines())
paths = {t["path"] for a in cat["albums"] for t in a["tracks"]}
missing = sorted(paths - remote)
print(f"catalog paths: {len(paths)}, missing in bucket: {len(missing)}")
for p in missing[:20]:
    print("  missing:", p)
if missing:
    sys.exit("not published: run tools/sync-music.sh first")
EOF

# Light copies of new files for streaming on a slow network; the catalog gives the sizes of those in the bucket.
# LITE=0 only marks the copies already in the bucket: encoding the rest takes hours (cmus-b2-add uses it).
wait $lite_pid
if [ "${LITE:-1}" != 0 ]; then
  python3 "$here/make_lite.py" --catalog "$OUT/catalog.json.gz" --out "$OUT" --lite-files "$OUT/lite-files.txt"
  # rclone move lists all of lite/ in the bucket even with nothing to move
  if [ -n "$(find "$OUT/lite" -name '*.mp4' -print -quit 2>/dev/null)" ]; then
    rclone move "$OUT/lite" "$REMOTE/lite" --fast-list --transfers 8 --exclude "*.part"
    list_lite
  fi
fi
python3 "$here/make_lite.py" --catalog "$OUT/catalog.json.gz" --mark "$OUT/lite-files.txt"

rclone copy "$OUT/covers" "$REMOTE/covers" --fast-list --transfers 16 & covers_pid=$!
rclone copy "$OUT/lyrics" "$REMOTE/lyrics" --fast-list --transfers 16
wait $covers_pid
# Tracks deleted or renamed while this ran (light copies take long to encode) would come back: once more, from the new catalog.
rclone copyto "$REMOTE/catalog.json.gz" "$OUT/current-catalog.json.gz"
cmp -s "$OUT/current-catalog.json.gz" "$OUT/previous-catalog.json.gz" || exec "$here/publish-catalog.sh"
# the catalog goes last, when the covers and lyrics it names are in the bucket
rclone copyto "$OUT/catalog.json.gz" "$REMOTE/catalog.json.gz"
"$here/tell.py" catalog.json.gz
