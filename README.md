# b2-player

An Android music player for your own library stored in a Backblaze B2 bucket. The music sits in the
bucket as plain files (originals, no transcoding or encryption) and the player streams it straight
from B2. There is no server: the phone talks to B2 itself, and the catalog, covers and lyrics are
prepared in advance by a script on the computer that holds the library.

<p>
  <img src="docs/screenshots/library.jpg" width="32%" alt="Library">
  <img src="docs/screenshots/nowplaying.jpg" width="32%" alt="Now playing">
  <img src="docs/screenshots/album.jpg" width="32%" alt="Album">
</p>
<p>
  <img src="docs/screenshots/queue.jpg" width="32%" alt="Queue">
  <img src="docs/screenshots/playlists.jpg" width="32%" alt="Playlists">
  <img src="docs/screenshots/search.jpg" width="32%" alt="Search">
</p>

```
<bucket>/
  music/<same as the music folder>  originals: FLAC, MP3, M4A (ALAC), ...
  catalog.json.gz          catalog built from tags
  covers/<album-id>.jpg    512 px covers
  lyrics/<album-id>.json   lyrics from tags
  state/likes.json         likes (differences from the catalog's flags)
  state/playlists.json     playlists
  state/ratings.json       album ratings 1-10 (from the listening diary, and set in the app or cmus)
  state/history.tsv        listening history: time, track id and device (phone, mac, arch; none on old lines)
  state/now-playing.json   the session playing now: played tracks, current track, the rest and the position, from the phone or cmus
  state/sessions.json      Recently played: the last 50 sessions before it, same shape
  state/signal.json        where the players tell each other what changed: the "url", "topic" and "token" of an ntfy server
  state/tags.json          tag edits made on the phone, not yet written to files
  logs/<date>.log          phone log, once a day and after errors
```

With the B2 lifecycle rule "Keep all versions" the bucket doubles as a music backup: B2 keeps old
versions of every file.

## Library computer: upload and catalog

You need rclone with a remote for the bucket (a Read and Write key, e.g.
`rclone config create b2music b2 account … key …`), `python-mutagen` and `python-pillow`.
The scripts take their paths from environment variables:

| Variable | Meaning |
|---|---|
| `B2_PLAYER_REMOTE` | the bucket in rclone, e.g. `b2music:my-music` |
| `B2_PLAYER_MUSIC` | the music folder, `~/Music` by default |
| `B2_PLAYER_OUT` | where catalog builds and reports go, `~/.cache/b2-player` by default |

```bash
tools/sync-music.sh --dry-run          # show what would change
tools/sync-music.sh                    # upload new and changed files of the music folder -> music/
tools/sync-music.sh -- "rock/Artist"   # only these subfolders
tools/publish-catalog.sh               # check that every path is in the bucket, then upload catalog + covers
tools/make_lite.py                     # light Opus copies for slow networks (publish-catalog.sh runs it too)
tools/apply-tags.py                    # tag edits from the phone: what would change in the files
tools/apply-tags.py --apply            # write them to the files and drop them from state/tags.json
tools/sync-ratings.py                  # album ratings: what would change in the diary and state/ratings.json
tools/sync-ratings.py --apply          # write them (b2-ratings.timer runs this every 10 minutes)
```

`sync-music.sh` does not start while a restic backup is running on the machine, so the two don't
compete for disk and network; `WAIT_FOR_RESTIC=1` makes it wait instead.

The music folder may keep only part of the music: `sync-music.sh` never deletes from the bucket, and
`publish-catalog.sh` keeps the tracks that are still in the bucket in the catalog (with their old tags,
likes and lyrics). To remove an album from the bucket, or the old folder after a rename, use
`rclone purge "$B2_PLAYER_REMOTE/music/<folder>"`. Tag edits and `fetch-lyrics.py` only reach local files.

Lite streaming, for a slow network: `make_lite.py` encodes every file of the catalog from 256 kbps up
(lossless, 320 kbps MP3) to Opus 128 kbps as `lite/<path>.mp4`, from the music folder or, for files that
are only in the bucket, through the bucket mount (`~/b2music`). Lighter files are left as they are.
`publish-catalog.sh` runs it for new and changed files, uploads the copies and gives each track the size of
its copy (`"lite"`). The LITE button in Now playing switches the phone to them; downloaded tracks and
originals already in the stream cache still play from there. A copy that is newer than its file in the bucket
counts as done, so another computer can take over the encoding: mount the bucket's `music/`, run
`make_lite.py --mount <mount> --lite-files <listing>`, `rclone move` its `lite/` to the bucket and publish. The copies take about a quarter of the
library's size. They are MP4 with an index at the start, not Ogg, which has none: the player starts one in the
middle with two requests instead of five.

Tag editing: "Track info" in a track's menu → Edit. The phone puts edits into `state/tags.json`
(`{"tracks": {"<path>": {"GENRE": "…"}}}`, an empty value removes the tag) and shows them over the
file's own tags. `apply-tags.py --apply` writes them to the files with mutagen and prints the command
`sync-music.sh -- <folders> && publish-catalog.sh`. When a file's size changes in the catalog, the
phone drops its old copy from the stream cache.

Album ratings: the listening diary (`послушал <year>.md`, lines like `207. Youth of America (1981) - Wipers,
12.11.2026, 7/10`) is the source. `sync-ratings.py` matches its lines to catalog albums by artist and title
(also without `(edition)`/`[label]` parts and with small typos), the last rating of an album wins, and
uploads `state/ratings.json` (`{"albums": {"<album-id>": {"rating": 7}}}`). A rating set on the phone or
in cmus goes there as `{"rating": 8, "time": <ms>, "pending": true}`; the script appends it to the diary
as a new line in the same format and then reads it back like the others. Unmatched diary lines are in
`~/.cache/b2-player/ratings-unmatched.txt`; `~/.config/b2-player/rating-aliases.tsv`
(`artist<TAB>title<TAB>album-id`, as written in the diary) names their albums by hand.

`make_catalog.py`:
- groups tracks into albums by folder (`CD1`/`Disc 2` merge into the parent), and within a folder by the album tag;
- fixes cp1251 tags that were written as latin1;
- splits "one file + CUE" rips into tracks (`start` + `duration`, clipped in the player);
- the cover is a cover/folder/front file in the folder, otherwise the first image, otherwise the embedded one;
- an album whose files have no genre or year takes them from `~/.config/b2-player/album-tags.tsv`
  (`album-id<TAB>genre<TAB>year`, more columns are notes); tags in the files win. Filling them there doesn't
  change the files, so nothing is uploaded, encoded or downloaded again;
- if the `--favourites` folder exists (`~/Favourite Music` by default), marks tracks that are also in it
  as liked and writes the ones it can't match to `unmatched-favourites.txt`. Handy if favourites used to be
  copied into a separate folder; that folder is not uploaded.

## Phone

Kotlin + Jetpack Compose + Media3 (ExoPlayer, `MediaSessionService` for background playback and the notification).
ALAC and anything else the platform can't decode goes through `org.jellyfin.media3:media3-ffmpeg-decoder`.

- B2 access: `b2_authorize_account` (native API), then GET `…/file/<bucket>/<key>` with the token.
- Stream cache: 4 GB SimpleCache, LRU; the cache key is a `b2://` URI, independent of the token.
- Discover, in the Library: new albums not played yet, albums started but not finished, unheard albums with the best
  guess at their rating (learned from the ratings and the sound), albums rated 8 and up and liked tracks not played in
  60 days, other unheard albums, and tracks that sound like an album played a lot lately. A tap on a section's title
  opens its whole list; the order changes every day (`Suggestions.kt` in `core/`).
- Similar tracks, in a track's menu, and "Continue with similar tracks" at the end of the queue: tracks that sound alike,
  found on the phone (`Sound` in `core/`) with `sound.bin` from the bucket, no Claude key needed. `tools/publish-sound.sh` makes
  the file on a computer with torch and onnxruntime from whole tracks and adds new albums to it; without it both are hidden.
  "Similar albums" and "Similar artists", in the ⋯ menu of an album and an artist, compare the mean of all their tracks.
- Offline: "Offline" on an album or "Download" in Liked downloads whole files (WorkManager).
  Without a network, the queue goes on past a track that isn't on the phone to the next one that is downloaded or cached
  (can be turned off in Settings).
- Likes live in the bucket in `state/likes.json` as differences from the catalog's flags (`added`/`removed`).
  Every tap on the heart is uploaded right away; on start the app pulls the file from the bucket unless the
  phone has changes that aren't uploaded yet. That's why the phone's key needs write access.
  `times` keeps when each track in `added` was liked (epoch ms), for "Recently liked"; cmus doesn't write it,
  so the phone stamps likes from cmus when it first sees them and puts dropped times back.

- One queue on the phone and in cmus: on play, pause and track change the phone writes the tracks played
  before (up to 100), the current one, the ones after it (up to 200, in play order) and the position to
  `state/now-playing.json` (cmus does the same with `contrib/cmus-b2-now` in the cmus fork). When cmus played
  after the phone and the phone is not playing, the app takes that queue over, paused at that track and
  position; Play goes on from there.
- One session across devices: the queue in `now-playing.json` is the one thing that plays, the devices only pick
  where it sounds. Play on any of them goes on with it however long ago it paused; a new album, playlist or track
  started on the phone plays where music plays now (the computer that plays, else the phone), one started in cmus
  stops the device that played. A new start ends the session: it goes to `state/sessions.json`, Library → Recent,
  with its name, the device and where it stopped. A row shows the artists and the next tracks, its button the whole
  queue. A tap goes on from there; a queue longer than the 1000 tracks kept
  (the shuffled library) is built again from its album, playlist, likes or library.
- The players tell each other at once who plays and which file in `state/` they changed (`Signals.kt`, `tell()` in the cmus
  fork), over an [ntfy](https://ntfy.sh) server of one's own: `state/signal.json` has its address, a topic and a token that may
  read and write it. The files stay in the bucket. A player reads them on such a message and once as it connects, the
  phone being connected only with the app open or playing. Without a server or a connection they look in the bucket: for
  who plays every few seconds, the phone in the background once a minute on mobile data, and for likes, ratings, playlists and
  the catalog once a minute. The scripts here that write such a file tell the players with `tools/tell.py`.

- Playlists, `.m3u` import (e.g. from Musicolet): tracks are matched by file name and folder, then by `#EXTINF` "artist - title".
- A play counts after half the track or 4 minutes (tracks shorter than 30 s don't count); the same rule applies
  to history and Last.fm scrobbling (likes stay in the bucket: Last.fm love needs Last.fm Pro). The Last.fm API key and
  login are entered in Settings → Accounts, the password is not stored.

- Assistant (the ✦ button in the top bar): a chat with Claude, by text or voice. The Claude API key is entered in
  Settings → Accounts and requests go from the phone straight to the API. It finds and plays music and answers questions
  about listening history; changes to likes and playlists apply only after "Apply". The conversation lasts
  until the app is closed. The same assistant runs in cmus on the computer (`cmus-b2-ask`, see Assistant in cmus below).

- Lyrics: from file tags (the catalog puts them in `lyrics/<album-id>.json`). The app goes to lrclib.net only when
  the tags have no synced lyrics, and saves what it finds to `found-lyrics/` in the bucket. `tools/fetch-lyrics.py`
  looks up synced lyrics on lrclib.net for the whole library (tracks without lyrics first, then ones with unsynced
  lyrics) and with `--apply` writes them into the tags together with what the phone found; without the flag it
  only searches and writes a `lyrics-report.txt` report to `B2_PLAYER_OUT`. An interrupted run resumes where it
  stopped. Afterwards run `tools/sync-music.sh && tools/publish-catalog.sh`.
  The translate button in lyrics: Claude (with the assistant's key) translates the song line by line into English
  or Russian, shown next to the original. Cached per track and language in `files/lyrics-translations`.
- Logs: `files/logs/app.log` in the app, rotated at 512 KB, ~1.5 MB at most. After errors they are copied
  to the bucket as `logs/<date>.log` (one version per day). To read them:
  `rclone cat <remote>:<bucket>/logs/<date>.log` or
  `adb logcat -s 'B2P/*'` (the same lines go to logcat; `run-as` only works with a debug build).

## Install

A ready arm64 APK (Android 10+) is in [Releases](../../releases/latest). On first launch, enter the B2 key's
keyID and applicationKey and the bucket name in Settings → Accounts (it opens by itself). The key needs Read and Write access so that likes,
playlists and history can sync.

After that the app updates itself: on start it checks GitHub Releases, shows the titles of the commits since the
installed version and, on "Update", downloads the newest APK in the background with its progress in a notification
(Android asks once to allow installs from B2 Player). When it is ready, Install in the app or a tap on the notification
starts the install.
Settings → About → Check for updates does the same by hand.

Build (JDK 21, Android SDK):

```bash
./gradlew assembleRelease && adb install -r app/build/outputs/apk/release/app-release.apk
```

Install the release build: the debug build is several times slower (catalog parsing ≈1 s instead of
≈0.16 s, startup ≈470 ms instead of ≈200 ms). Both are signed with the debug key, so switching between
them keeps the app's data.

### Emulator

For testing without the phone, the library computer (arch, x86_64 with KVM) runs a headless emulator. The arm64-only
APK works there through the image's ARM translation, so it is fine for checking features but not for timing them.

```bash
# once: SDK in ~/Android/Sdk, then
sdkmanager platform-tools emulator "platforms;android-37.2" "build-tools;37.0.0" \
  "system-images;android-34;google_apis;x86_64"
avdmanager create avd -n b2test -k "system-images;android-34;google_apis;x86_64" -d pixel_6

# start (drop -no-window to see it) and stop
emulator -avd b2test -no-window -no-audio -gpu swiftshader_indirect -no-snapshot-save -no-boot-anim &
adb -s emulator-5554 emu kill

# build and install (the phone is often on the same adb, so always pass -s)
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ANDROID_HOME=~/Android/Sdk ./gradlew assembleRelease
adb -s emulator-5554 install -r app/build/outputs/apk/release/app-release.apk
```

The emulator uses its own read-only B2 key, so tests never write likes, playlists, history or logs to the bucket
(uploads fail with HTTP 401, and a "Sync failed" line stays on top of the screen).
An APK built with another machine's debug key does not install over the phone's app.

The version is `baseVersion.N` (e.g. 0.5.35), where N is the number of commits in `HEAD`. The versionCode is the
commit time of `HEAD` in minutes, so it keeps growing after a squash merge.
Every push to main publishes a `vX.Y.N` release on GitHub Releases. CI signs it with the debug key from the
`DEBUG_KEYSTORE` secret (the keystore in base64), so releases install over local builds. Bump `baseVersion` in
`app/build.gradle.kts` when shipping notable features.

## Assistant in cmus

`core/` holds the assistant itself: the prompt, the tools and the conversation with Claude. The app (`Assistant.kt`) and
`cli/`, a terminal chat for [cmus](https://github.com/buyolitsez/cmus), only give it the player: what plays, the queue,
likes, playlists and history. A change to the assistant in `core/` works on the phone and in cmus alike.

`cmus-b2-ask` plays in a running cmus through `cmus-remote`, the tracks named as `contrib/cmus-b2` of the cmus fork adds
them, and reads and writes `state/*` in the bucket with rclone (`b2music:buyolitsez-music`). Likes and playlists are changed
on top of the bucket copy after `y`. The key is `ANTHROPIC_API_KEY=...` in `~/.config/cmus-b2/env`; the log goes to
`~/.cache/cmus-b2/assistant.log`. Install it on the computer with JDK 21 (no Android SDK needed):

```bash
./gradlew --configure-on-demand :cli:installDist && rm -rf ~/.local/opt/cmus-b2-ask && cp -r cli/build/install/cmus-b2-ask ~/.local/opt/
```

and run it with `contrib/cmus-b2-ask` of the cmus fork.
