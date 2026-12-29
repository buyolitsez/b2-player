"""The music of the tests: a catalog of three albums whose tracks are all the same three minutes: a tone, then silence."""
import gzip
import json
import subprocess

DURATION = 180
TONE = 30  # seconds of sound at the start; silence after it, so a test hears a track started from its beginning
LONG = [f"rock/Long/Long {i:03}.flac" for i in range(1, 251)]
FIRST = [f"rock/First/First {i:03}.flac" for i in range(1, 9)]
SECOND = [f"rock/Second/Second {i:03}.flac" for i in range(1, 9)]
LIKED = FIRST[::2] + SECOND[::2]


def title(track):
    return track.rsplit("/", 1)[-1].removesuffix(".flac")


def fill(bucket, folder):
    """Puts the music into the bucket and, as the mount of its music/ on the computers, into folder."""
    source = folder.parent / "track.flac"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", f"sine=220:duration={TONE},apad=whole_dur={DURATION}", "-ac", "2", source], check=True)
    data = source.read_bytes()
    albums = []
    for tracks in (FIRST, LONG, SECOND):
        d = tracks[0].rsplit("/", 1)[0]
        name = d.rsplit("/", 1)[1]
        (folder / d).mkdir(parents=True)
        for t in tracks:
            (folder / t).hardlink_to(source)
            bucket.put("music/" + t, data)
        albums.append({"id": name.lower(), "dir": d, "title": name, "artist": f"{name} Artist", "year": 2000, "cover": None, "added": 1, "genre": "Rock",
                       "tracks": [{"path": t, "title": title(t), "artist": f"{name} Artist", "track": i + 1, "disc": 1, "duration": DURATION,
                                   "size": len(data), "liked": t in LIKED, "mtime": 1} for i, t in enumerate(tracks)]})
    bucket.put("catalog.json.gz", gzip.compress(json.dumps({"musicPrefix": "music/", "albums": albums}).encode()))
    bucket.put("lyrics/none.json", b"{}")  # cmus-b2 syncs the folder, which must be there
