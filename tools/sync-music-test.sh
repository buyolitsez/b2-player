#!/usr/bin/env bash
# sync-music.sh lists the files of exactly the folders it is given, whatever their names start with.
set -euo pipefail
tools="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/music/-name" "$tmp/music/rock/A b" "$tmp/music/other"
touch "$tmp/music/-name/1.flac" "$tmp/music/rock/A b/2.flac" "$tmp/music/rock/A b/.DS_Store" "$tmp/music/other/3.flac"
# instead of rclone: print the list of files
cat > "$tmp/bin/rclone" <<'R'
#!/usr/bin/env bash
while [ $# -gt 0 ]; do [ "$1" = --files-from-raw ] && sort "$2"; shift; done
R
chmod +x "$tmp/bin/rclone"
got="$(PATH="$tmp/bin:$PATH" B2_PLAYER_MUSIC="$tmp/music" "$tools/sync-music.sh" -- -name "rock/A b")"
[ "$got" = "$(printf '%s\n' "-name/1.flac" "rock/A b/2.flac" | sort)" ] || { echo "listed: $got"; exit 1; }
