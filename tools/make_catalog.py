#!/usr/bin/env python3
"""Build catalog.json.gz and cover thumbnails for the b2-player app.

Reads tags from the music library (FLAC, MP3, M4A/ALAC, ...), groups tracks
into albums by folder, splits single-file CUE rips into tracks, marks tracks
that also exist in the favourites folder (--favourites) as liked, and writes:

  OUT/catalog.json.gz   the catalog the app downloads
  OUT/covers/<id>.jpg   512px album thumbnails
  OUT/unmatched-favourites.txt  favourites with no match in the library

Paths in the catalog are relative to the library root; in the bucket they
live under music/. With --previous and --bucket-files, tracks of the previous
catalog that were deleted from the library but are still in the bucket stay
in the catalog, so the library can keep only part of the music.
"""
import argparse
import collections
import datetime
import gzip
import hashlib
import io
import json
import os
import re
import sys

import mutagen
from PIL import Image

AUDIO_EXT = {".flac", ".mp3", ".m4a", ".ogg", ".opus", ".wav", ".ape", ".wv", ".aac"}
# copies Syncthing leaves when a file changed on two devices
SYNC_CONFLICT = re.compile(r"\.sync-conflict-\d{8}-\d{6}-[A-Z0-9]+")


def conflict_copy(name, names):
    """True for a Syncthing conflict copy whose original is in names too."""
    return SYNC_CONFLICT.search(name) is not None and SYNC_CONFLICT.sub("", name) in names
IMAGE_EXT = {".jpg", ".jpeg", ".png", ".webp", ".bmp"}
DISC_DIR = re.compile(r"^\s*(cd|disc|disk|диск)\s*\d+\s*$", re.I)
DISC_IN_NAME = re.compile(r"(?<![^\W\d_])(?:cd|disc|disk|lp|диск)\s*\.?\s*(\d{1,2})(?!\w)", re.I)
COVER_NAMES = ("cover", "folder", "front", "обложка")
THUMB = 512


def fix_mojibake(s):
    """Repair cp1251 text that was stored as latin1 (common in old Russian ID3 tags)."""
    try:
        raw = s.encode("latin1")
    except UnicodeEncodeError:
        return s
    letters = [c for c in s if c.isalpha()]
    high = [c for c in letters if ord(c) >= 0xC0]
    if not letters or len(high) * 2 < len(letters):
        return s
    try:
        fixed = raw.decode("cp1251")
    except UnicodeDecodeError:
        return s
    cyr = sum(1 for c in fixed if "Ѐ" <= c <= "ӿ")
    return fixed if cyr * 2 >= len(letters) else s


def first(tags, key):
    if not tags:
        return None
    v = tags.get(key)
    if isinstance(v, list):
        v = v[0] if v else None
    if v is None:
        return None
    v = fix_mojibake(str(v).strip().replace("\x00", ""))
    return v or None


def genres(tags):
    """All genres of a track, "Rock; Indie" or several values of the tag; the app splits them again."""
    v = tags.get("genre") if tags else None
    vals = [fix_mojibake(str(x).replace("\x00", "")) for x in (v if isinstance(v, list) else [v] if v else [])]
    out = []
    for g in (g.strip() for x in vals for g in re.split(r"[|/,;]", x)):
        if g and g.lower() not in (o.lower() for o in out):
            out.append(g)
    return "; ".join(out) or None


def num(v):
    m = re.match(r"\s*(\d+)", v or "")
    return int(m.group(1)) if m else None


def read_tags(path):
    try:
        f = mutagen.File(path, easy=True)
    except Exception as e:
        print(f"warn: cannot read {path}: {e}", file=sys.stderr)
        return None
    if f is None:
        return None
    t = f.tags
    return {
        "title": first(t, "title"),
        "artist": first(t, "artist"),
        "albumartist": first(t, "albumartist"),
        "album": first(t, "album"),
        "track": num(first(t, "tracknumber")),
        "disc": num(first(t, "discnumber")),
        "year": num(first(t, "date") or first(t, "originaldate")),
        "genre": genres(t),
        "duration": round(f.info.length, 3) if f.info and f.info.length else 0,
    }


GENIUS_HEADER = re.compile(r"^\d+ Contributors?\n.*?Lyrics\n+", re.S)


def lyrics_of(path):
    """Lyrics from USLT / LYRICS / \xa9lyr tags or a sidecar .lrc file, or None."""
    lrc = os.path.splitext(path)[0] + ".lrc"
    if os.path.exists(lrc):
        return read_text(lrc).strip() or None
    try:
        f = mutagen.File(path)
    except Exception:
        return None
    tags = f.tags if f is not None else None
    if not tags:
        return None
    for k in list(tags.keys()):
        if k.startswith("USLT") or k.lower() in ("lyrics", "unsyncedlyrics") or k == "\xa9lyr":
            v = tags[k]
            v = v.text if hasattr(v, "text") else (v[0] if isinstance(v, list) and v else v)
            text = fix_mojibake(str(v)).replace("\r\n", "\n").replace("\r", "\n").strip()
            text = GENIUS_HEADER.sub("", text, count=1).strip()
            if len(text) >= 20:
                return text
    return None


def embedded_picture(path):
    try:
        f = mutagen.File(path)
    except Exception:
        return None
    if f is None:
        return None
    pics = getattr(f, "pictures", None)  # FLAC
    if pics:
        return pics[0].data
    tags = f.tags or {}
    for k in list(tags.keys()):
        if k.startswith("APIC"):  # ID3
            return tags[k].data
    covr = tags.get("covr") if hasattr(tags, "get") else None  # MP4
    if covr:
        return bytes(covr[0])
    return None


# ---------- CUE ----------

def read_text(path):
    raw = open(path, "rb").read()
    for enc in ("utf-8-sig", "cp1251"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            pass
    return raw.decode("latin1")


def cue_value(line):
    rest = line.split(None, 1)[1] if len(line.split(None, 1)) > 1 else ""
    rest = rest.strip()
    if rest.startswith('"'):
        return rest[1:rest.rfind('"')] if rest.rfind('"') > 0 else rest[1:]
    return rest


def parse_cue(path):
    """Return (album, performer, file, [ {track,title,performer,start} ]) or None."""
    album = performer = fname = None
    tracks = []
    cur = None
    for line in read_text(path).splitlines():
        s = line.strip()
        word = s.split(" ", 1)[0].upper()
        if word == "FILE":
            if fname is not None:
                return None  # multi-file cue: tracks are already separate files
            rest = s.split(None, 1)[1].strip() if " " in s else ""
            fname = cue_value(s) if rest.startswith('"') else rest.rsplit(" ", 1)[0]
        elif word == "TRACK":
            cur = {"track": num(s.split()[1]), "title": None, "performer": None, "start": None}
            tracks.append(cur)
        elif word == "TITLE":
            if cur is None:
                album = cue_value(s)
            else:
                cur["title"] = cue_value(s)
        elif word == "PERFORMER":
            if cur is None:
                performer = cue_value(s)
            else:
                cur["performer"] = cue_value(s)
        elif word == "INDEX" and cur is not None:
            parts = s.split()
            if len(parts) == 3 and parts[1] == "01":
                mm, ss, ff = (int(x) for x in parts[2].split(":"))
                cur["start"] = round(mm * 60 + ss + ff / 75, 3)
    tracks = [t for t in tracks if t["start"] is not None]
    if not fname or len(tracks) < 2:
        return None
    return album, performer, fname, tracks


# ---------- covers ----------

def find_cover_file(d, files, extra_dirs):
    imgs = [f for f in files if os.path.splitext(f)[1].lower() in IMAGE_EXT]
    for f in sorted(imgs):
        if os.path.splitext(f)[0].lower().startswith(COVER_NAMES):
            return os.path.join(d, f)
    for sub in extra_dirs:
        try:
            sub_files = sorted(os.listdir(sub))
        except OSError:
            continue
        for f in sub_files:
            if os.path.splitext(f)[1].lower() in IMAGE_EXT and os.path.splitext(f)[0].lower().startswith(COVER_NAMES):
                return os.path.join(sub, f)
    if imgs:
        return os.path.join(d, sorted(imgs)[0])
    # Scans in an "Artwork"-style subfolder without a "cover" file: prefer "1.jpg"/"01 …",
    # avoid disc and back scans.
    scans = []
    for sub in extra_dirs:
        try:
            scans += [os.path.join(sub, f) for f in os.listdir(sub) if os.path.splitext(f)[1].lower() in IMAGE_EXT]
        except OSError:
            pass
    def rank(path):
        name = os.path.splitext(os.path.basename(path))[0].lower()
        if re.match(r"0*1\b", name) or re.search(r"\b0*1\b", name):
            return (0, name)
        if re.match(r"(cd|disc|disk|back|inlay|tray)", name):
            return (2, name)
        return (1, name)
    return min(scans, key=rank) if scans else None


def make_thumb(src_bytes, dst):
    img = Image.open(io.BytesIO(src_bytes))
    img = img.convert("RGB")
    img.thumbnail((THUMB, THUMB))
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    img.save(dst, "JPEG", quality=85)


# ---------- main ----------

def common(values):
    vals = [v for v in values if v]
    if not vals:
        return None
    return collections.Counter(vals).most_common(1)[0][0]


def album_id(key):
    return hashlib.sha1(key.encode("utf-8", "surrogateescape")).hexdigest()[:16]


def walk(root, only):
    starts = [os.path.join(root, o) for o in only] if only else [root]
    for start in starts:
        for d, dirs, files in os.walk(start):
            dirs.sort()
            yield d, dirs, sorted(files)


# Tags and lyrics of every file read last time, by its size and mtime (and its .lrc), so a publish
# reads only new and changed files. Kept in --out as tags-cache.json.
tag_cache, new_tag_cache = {}, {}


def cached(kind, path, stamp, read):
    c = tag_cache.get(kind + path)
    v = c[1] if c and c[0] == stamp else read(path)
    new_tag_cache[kind + path] = [stamp, v]
    return v


def tags_cached(path, st):
    return cached("t:", path, [st.st_size, st.st_mtime_ns], read_tags)


def lyrics_cached(path, st):
    lrc = os.path.splitext(path)[0] + ".lrc"
    return cached("l:", path, [st.st_size, st.st_mtime_ns, os.stat(lrc).st_mtime_ns if os.path.exists(lrc) else 0], lyrics_of)


def favourite_index(fav_root):
    by_name_size, by_tag = set(), {}
    if not fav_root or not os.path.isdir(fav_root):
        return by_name_size, by_tag
    for d, _, files in os.walk(fav_root):
        for f in files:
            if os.path.splitext(f)[1].lower() not in AUDIO_EXT:
                continue
            p = os.path.join(d, f)
            st = os.stat(p)
            by_name_size.add((f, st.st_size))
            t = tags_cached(p, st) or {}
            if t.get("artist") and t.get("title"):
                by_tag[(t["artist"].lower(), t["title"].lower())] = os.path.relpath(p, fav_root)
    return by_name_size, by_tag


def write_lyrics(path, lyrics):
    """Writes only a changed file: a new mtime makes rclone copy every lyrics file to the bucket again."""
    text = json.dumps(lyrics, ensure_ascii=False)
    if os.path.exists(path):
        with open(path, encoding="utf-8") as fh:
            if fh.read() == text:
                return
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)


def merge_discs(albums, lyrics_dir):
    """Joins an album split into sibling folders such as "CD 1 - Jupiter" and "CD 2 - Mars"
    (same album tag and artist). The joined album keeps the id and cover of the first disc."""
    groups = collections.defaultdict(list)
    for al in albums:
        m = DISC_IN_NAME.search(os.path.basename(al["dir"]))
        if m:
            groups[(os.path.dirname(al["dir"]), al["title"], al["artist"])].append((int(m.group(1)), al))
    for (parent, _, _), parts in groups.items():
        if len(parts) < 2:
            continue
        parts.sort(key=lambda x: (x[0], x[1]["dir"]))
        first = parts[0][1]
        lyrics = {}
        for i, (_, al) in enumerate(parts):
            for t in al["tracks"]:
                t["disc"] = i + 1
            lyr_file = os.path.join(lyrics_dir, al["id"] + ".json")
            if os.path.exists(lyr_file):
                with open(lyr_file, encoding="utf-8") as fh:
                    lyrics.update(json.load(fh))
            if al is not first:
                first["tracks"] += al["tracks"]
                first["added"] = max(first["added"], al["added"])
                albums.remove(al)
        first["dir"] = parent
        if lyrics:
            write_lyrics(os.path.join(lyrics_dir, first["id"] + ".json"), lyrics)


def unify_artist_case(albums):
    """Spells an artist the same way everywhere ("Замай", not also "ЗАМАЙ"): the spelling of
    most albums wins, on a tie the one with fewer capitals."""
    counts = collections.Counter(al["artist"] for al in albums)
    best = {}
    for name, n in counts.items():
        b = best.get(name.casefold())
        if b is None or (n, -sum(c.isupper() for c in name)) > (counts[b], -sum(c.isupper() for c in b)):
            best[name.casefold()] = name
    for al in albums:
        al["artist"] = best[al["artist"].casefold()]
        for t in al["tracks"]:
            if "artist" in t:
                t["artist"] = best.get(t["artist"].casefold(), t["artist"])
                if t["artist"] == al["artist"]:
                    del t["artist"]


def keep_bucket_only(out_albums, root, previous, bucket_files, lyrics_dir, old_lyrics):
    """Add the tracks of the previous catalog whose file is no longer in the
    library but is still in the bucket."""
    with gzip.open(previous, "rt", encoding="utf-8") as fh:
        prev = json.load(fh)
    with open(bucket_files, encoding="utf-8") as fh:
        in_bucket = set(fh.read().splitlines())
    by_id = {al["id"]: al for al in out_albums}
    kept = 0
    for pal in prev["albums"]:
        tracks = [t for t in pal["tracks"]
                  if t["path"] in in_bucket and not os.path.exists(os.path.join(root, t["path"]))
                  and not conflict_copy(t["path"], in_bucket)]
        if not tracks:
            continue
        kept += len(tracks)
        al = by_id.get(pal["id"])
        if al is None:
            # the whole album is only in the bucket: its cover and lyrics are there from before
            out_albums.append({**pal, "tracks": tracks})
            continue
        al["tracks"] += tracks
        al["tracks"].sort(key=lambda x: (x.get("disc") or 1, x.get("track") or 9999, x.get("start") or 0, x["path"]))
        lyrics = {t["path"]: old_lyrics[al["id"]][t["path"]] for t in tracks
                  if t.get("ly") and t["path"] in old_lyrics.get(al["id"], {})}
        if lyrics:
            lyr_file = os.path.join(lyrics_dir, al["id"] + ".json")
            if os.path.exists(lyr_file):
                with open(lyr_file, encoding="utf-8") as fh:
                    lyrics.update(json.load(fh))
            write_lyrics(lyr_file, lyrics)
    print(f"kept from the bucket: {kept} tracks")


def fill_gaps(albums, path, covers_dir):
    """Fills the genre and year that the files' tags lack from a table of "album id<TAB>genre<TAB>year"
    lines (more columns are notes), and the cover of a bucket-only album from a thumbnail put in covers_dir."""
    table = {}
    if os.path.exists(path):
        with open(path, encoding="utf-8") as fh:
            table = {row[0]: row[1:3] for row in (line.rstrip("\n").split("\t") for line in fh) if len(row) >= 3}
    for al in albums:
        genre, year = table.get(al["id"], ("", ""))
        if genre and not al.get("genre"):
            al["genre"] = genre
        if year and not al.get("year"):
            al["year"] = int(year)
        if not al.get("cover") and os.path.exists(os.path.join(covers_dir, al["id"] + ".jpg")):
            al["cover"] = f"covers/{al['id']}.jpg"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--music", default=os.path.expanduser("~/Music"))
    ap.add_argument("--favourites", default=os.path.expanduser("~/Favourite Music"))
    ap.add_argument("--out", default=os.path.expanduser("~/.cache/b2-player"))
    ap.add_argument("--previous", help="the catalog.json.gz published before")
    ap.add_argument("--bucket-files", help="file list of music/ in the bucket (rclone lsf -R --files-only)")
    ap.add_argument("--album-tags", default=os.path.expanduser("~/.config/b2-player/album-tags.tsv"),
                    help="genres and years for albums whose files have none")
    ap.add_argument("only", nargs="*", help="limit to these subfolders of --music (for tests)")
    a = ap.parse_args()

    root = os.path.abspath(a.music)
    cache_file = os.path.join(a.out, "tags-cache.json")
    try:
        with open(cache_file, encoding="utf-8") as fh:
            tag_cache.update(json.load(fh))
    except (FileNotFoundError, ValueError):
        pass
    fav_ns, fav_tags = favourite_index(a.favourites)
    matched_fav_tags = set()

    def fav(artist, title):
        k = (artist or "").lower(), (title or "").lower()
        if all(k) and k in fav_tags:
            matched_fav_tags.add(k)
            return True
        return False

    albums = {}  # key -> dict
    bad_names = []

    for d, dirs, files in walk(root, a.only):
        audio = [f for f in files if os.path.splitext(f)[1].lower() in AUDIO_EXT and not conflict_copy(f, files)]
        if not audio:
            continue
        rel_dir = os.path.relpath(d, root)
        try:
            rel_dir.encode("utf-8")
        except UnicodeEncodeError:
            bad_names.append(rel_dir)
            continue
        group_dir = os.path.dirname(rel_dir) if DISC_DIR.match(os.path.basename(d)) else rel_dir
        cover_dirs = [os.path.join(d, x) for x in dirs] + ([os.path.dirname(d)] if group_dir != rel_dir else [])

        cue_tracks = {}
        cues = [f for f in files if f.lower().endswith(".cue")]
        if len(audio) == 1 and len(cues) >= 1:
            parsed = parse_cue(os.path.join(d, cues[0]))
            if parsed:
                cue_tracks[audio[0]] = parsed

        for f in audio:
            p = os.path.join(d, f)
            rel = os.path.relpath(p, root)
            try:
                rel.encode("utf-8")
            except UnicodeEncodeError:
                bad_names.append(rel)
                continue
            st = os.stat(p)
            t = tags_cached(p, st)
            if t is None:
                continue
            lyr = None if f in cue_tracks else lyrics_cached(p, st)
            # A favourite CUE image says nothing about which of its tracks were liked: match those by tags.
            liked = f not in cue_tracks and ((f, st.st_size) in fav_ns or fav(t["artist"], t["title"]))
            entries = []
            if f in cue_tracks:
                c_album, c_perf, _, ctr = cue_tracks[f]
                for i, ct in enumerate(ctr):
                    end = ctr[i + 1]["start"] if i + 1 < len(ctr) else t["duration"]
                    artist = ct["performer"] or c_perf or t["artist"]
                    entries.append({
                        "path": rel, "title": ct["title"] or f"Track {ct['track']}",
                        "artist": artist, "albumartist": c_perf or t["albumartist"],
                        "album": c_album or t["album"], "track": ct["track"], "disc": None, "year": t["year"], "genre": t["genre"],
                        "start": ct["start"], "duration": round(end - ct["start"], 3), "liked": fav(artist, ct["title"]),
                        "size": st.st_size, "mtime": int(st.st_mtime),
                    })
            else:
                entries.append({**t, "path": rel, "title": t["title"] or os.path.splitext(f)[0], "liked": liked,
                                "size": st.st_size, "mtime": int(st.st_mtime), "lyrics": lyr})

            for e in entries:
                key = group_dir + "\0" + (e["album"] or "")
                al = albums.get(key)
                if al is None:
                    al = albums[key] = {"key": key, "dir": group_dir, "abs": d, "files": files,
                                        "cover_dirs": cover_dirs, "tracks": []}
                al["tracks"].append(e)

    lyrics_dir = os.path.join(a.out, "lyrics")
    os.makedirs(lyrics_dir, exist_ok=True)
    covers_dir = os.path.join(a.out, "covers")
    os.makedirs(covers_dir, exist_ok=True)
    out_albums = []
    old_lyrics = {}
    for al in albums.values():
        tr = al["tracks"]
        aid = album_id(al["key"])
        artists = {x["artist"] for x in tr if x["artist"]}
        artist = common(x["albumartist"] for x in tr) or (common(x["artist"] for x in tr) if len(artists) <= 2 else "Various Artists")
        title = common(x["album"] for x in tr) or os.path.basename(al["dir"])
        tr.sort(key=lambda x: (x.get("disc") or 1, x.get("track") or 9999, x.get("start") or 0, x["path"]))

        thumb = os.path.join(covers_dir, aid + ".jpg")
        cover = None
        if os.path.exists(thumb):
            cover = f"covers/{aid}.jpg"
        else:
            src = find_cover_file(al["abs"], al["files"], al["cover_dirs"])
            data = open(src, "rb").read() if src else embedded_picture(os.path.join(root, tr[0]["path"]))
            if data:
                try:
                    make_thumb(data, thumb)
                    cover = f"covers/{aid}.jpg"
                except Exception as e:
                    print(f"warn: cover for {al['dir']}: {e}", file=sys.stderr)

        tracks = []
        lyrics = {}
        for x in tr:
            o = {"path": x["path"], "title": x["title"], "duration": x["duration"], "size": x["size"], "mtime": x["mtime"]}
            if x["artist"] and x["artist"] != artist:
                o["artist"] = x["artist"]
            for k in ("track", "disc", "start"):
                if x.get(k) is not None:
                    o[k] = x[k]
            if x["liked"]:
                o["liked"] = True
            if x.get("lyrics"):
                o["ly"] = True
                lyrics[x["path"]] = x["lyrics"]
            tracks.append(o)
        lyr_file = os.path.join(lyrics_dir, aid + ".json")
        if os.path.exists(lyr_file):
            with open(lyr_file, encoding="utf-8") as fh:
                old_lyrics[aid] = json.load(fh)
        if lyrics:
            write_lyrics(lyr_file, lyrics)
        elif os.path.exists(lyr_file):
            os.remove(lyr_file)
        o = {"id": aid, "dir": al["dir"], "title": title, "artist": artist or "Unknown",
             "year": common(x["year"] for x in tr), "cover": cover,
             "added": max(x["mtime"] for x in tr), "tracks": tracks}
        genre = common(x["genre"] for x in tr)
        if genre:
            o["genre"] = genre
        out_albums.append(o)

    if a.previous and a.bucket_files and not a.only:
        keep_bucket_only(out_albums, root, a.previous, a.bucket_files, lyrics_dir, old_lyrics)
    merge_discs(out_albums, lyrics_dir)
    fill_gaps(out_albums, a.album_tags, covers_dir)
    unify_artist_case(out_albums)
    out_albums.sort(key=lambda x: (x["artist"].lower(), x["year"] or 0, x["title"].lower()))
    catalog = {"version": 1, "generated": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
               "musicPrefix": "music/", "albums": out_albums}
    with gzip.open(os.path.join(a.out, "catalog.json.gz"), "wt", encoding="utf-8") as fh:
        json.dump(catalog, fh, ensure_ascii=False, separators=(",", ":"))
    # a run over some folders keeps the other entries; a full run drops those of deleted files
    with open(cache_file + ".tmp", "w", encoding="utf-8") as fh:
        json.dump({**tag_cache, **new_tag_cache} if a.only else new_tag_cache, fh, ensure_ascii=False)
    os.replace(cache_file + ".tmp", cache_file)

    unmatched = []
    if not a.only:
        liked_names = set()
        for al in out_albums:
            for t in al["tracks"]:
                if t.get("liked"):
                    liked_names.add(os.path.basename(t["path"]))
        for d, _, files in os.walk(a.favourites):
            for f in files:
                if os.path.splitext(f)[1].lower() in AUDIO_EXT and f not in liked_names:
                    unmatched.append(os.path.relpath(os.path.join(d, f), a.favourites))
        with open(os.path.join(a.out, "unmatched-favourites.txt"), "w") as fh:
            fh.write("\n".join(sorted(unmatched)) + "\n")

    n_tracks = sum(len(x["tracks"]) for x in out_albums)
    n_liked = sum(1 for x in out_albums for t in x["tracks"] if t.get("liked"))
    n_lyrics = sum(1 for x in out_albums for t in x["tracks"] if t.get("ly"))
    print(f"albums={len(out_albums)} tracks={n_tracks} liked={n_liked} lyrics={n_lyrics} "
          f"no_cover={sum(1 for x in out_albums if not x['cover'])} bad_names={len(bad_names)} "
          f"unmatched_favourites={len(unmatched) if not a.only else 'n/a'}")
    for b in bad_names[:20]:
        print("non-utf8 name skipped:", b.encode("utf-8", "surrogateescape"), file=sys.stderr)


if __name__ == "__main__":
    main()
