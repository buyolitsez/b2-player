#!/usr/bin/env bash
# Analyze how the tracks added to the catalog sound and upload sound.bin for "Similar tracks" in the app.
# Does nothing when there are none. PYTHON is a Python with torch, transformers and onnxruntime, EFFNET the model's file
# (see make_sound.py).
set -euo pipefail

REMOTE="${B2_PLAYER_REMOTE:-b2music:buyolitsez-music}"
OUT="${B2_PLAYER_OUT:-$HOME/.cache/b2-player}"
here="$(cd "$(dirname "$0")" && pwd)"

mkdir -p "$OUT"
rclone copyto "$REMOTE/catalog.json.gz" "$OUT/catalog.json.gz"
rclone serve http "$REMOTE" --read-only --addr 127.0.0.1:8765 --buffer-size 0 2> "$OUT/sound-http.log" & serve=$!
trap 'kill $serve' EXIT
"${PYTHON:-python3}" "$here/make_sound.py" --source http://127.0.0.1:8765 --catalog "$OUT/catalog.json.gz" --out "$OUT" \
  --effnet "${EFFNET:-$OUT/discogs_artist_embeddings-effnet-bs64-1.onnx}"
rclone copyto --checksum "$OUT/sound.bin" "$REMOTE/sound.bin"
