#!/usr/bin/env python3
"""Describe how each track sounds, for "Similar tracks" in the app.

Three 10 s pieces of a track (at 25, 50 and 75 %) go through CLAP, a model that turns
audio into a vector; the mean of the three is the track's vector, and tracks that sound
alike have vectors close to each other. OUT/sound-full.bin holds them all: a line of JSON
{"dim": N, "ids": [track ids as in the app]}, then N signed bytes per track.
OUT/sound.bin, the one for the app, is the same with the 64 numbers that say the most.

Tracks already in OUT/sound-full.bin are kept, ones gone from the catalog are dropped, so a
run after new albums does only those, and an interrupted run goes on where it stopped.

--source is the bucket's root, a folder or a URL. ffmpeg reads only the pieces it needs, from the
lite copy when there is one. publish-sound.sh runs this for new albums over rclone serve http; the
whole library is four times faster downloaded first (rclone copy, 77 GB).

Needs ffmpeg and the Python packages torch, transformers and numpy.
"""
import argparse
import concurrent.futures
import gzip
import itertools
import json
import os
import subprocess
import sys
import time
import urllib.parse

import numpy as np

MODEL = "laion/larger_clap_music_and_speech"
RATE = 48000
PIECE = 10  # seconds


def track_id(t):
    """As Track.id in the app: tracks of a CUE image share the path."""
    return t["path"] if t.get("start") is None else f"{t['path']}#{float(t['start'])}"


def load(path):
    """id -> vector of a sound.bin."""
    if not os.path.exists(path):
        return {}
    with open(path, "rb") as fh:
        head = json.loads(fh.readline())
        data = np.frombuffer(fh.read(), np.int8).reshape(-1, head["dim"])
    return dict(zip(head["ids"], data))


def save(path, vectors):
    ids = sorted(vectors)
    data = np.stack([vectors[i] for i in ids])
    with open(path + ".tmp", "wb") as fh:
        fh.write(json.dumps({"dim": data.shape[1], "ids": ids}, ensure_ascii=False).encode() + b"\n")
        fh.write(data.tobytes())
    os.replace(path + ".tmp", path)


def shorter(vectors, dim):
    """The vectors turned so that their first [dim] numbers (principal components) keep nearly all of the closeness."""
    ids = list(vectors)
    v = np.stack([vectors[i] for i in ids]).astype(np.float32)
    v /= np.linalg.norm(v, axis=1, keepdims=True)
    v = v @ np.linalg.eigh(v.T @ v)[1][:, ::-1][:, :dim]
    return dict(zip(ids, as_bytes(v)))


def as_bytes(v):
    return np.round(v / np.abs(v).max(axis=1, keepdims=True) * 127).astype(np.int8)


def pieces(source, t):
    """The three pieces of a track as an array of samples; shorter tracks repeat."""
    path = f"lite/{t['path']}.mp4" if t.get("lite") else f"music/{t['path']}"
    url = f"{source}/{urllib.parse.quote(path) if '://' in source else path}"
    out = []
    for at in (0.25, 0.5, 0.75):
        start = (t.get("start") or 0) + max(0, t["duration"] * at - PIECE / 2)
        length = min(PIECE, t["duration"])
        r = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-ss", f"{start:.3f}", "-i", url, "-t", f"{length:.3f}",
                            "-map", "0:a:0", "-ac", "1", "-ar", str(RATE), "-f", "f32le", "-"], capture_output=True, timeout=300)
        x = np.frombuffer(r.stdout, np.float32)
        if len(x) < RATE:
            raise RuntimeError((r.stderr.decode(errors="replace").strip().splitlines() or ["no sound"])[-1])
        out.append(np.resize(x, PIECE * RATE))
    return np.stack(out)


class Clap:
    def __init__(self):
        import torch
        from transformers import AutoProcessor, ClapModel
        self.torch = torch
        self.device = "mps" if torch.backends.mps.is_available() else "cuda" if torch.cuda.is_available() else "cpu"
        self.model = ClapModel.from_pretrained(MODEL).to(self.device).eval()
        self.processor = AutoProcessor.from_pretrained(MODEL)

    def __call__(self, tracks):
        """One vector per track, as signed bytes."""
        x = self.processor.feature_extractor(list(np.concatenate(tracks)), sampling_rate=RATE, return_tensors="pt")
        with self.torch.no_grad():
            v = self.model.get_audio_features(**{k: t.to(self.device) for k, t in x.items()})
        v = getattr(v, "pooler_output", v)  # transformers 5 returns an output object
        v = v.float().cpu().numpy()
        v /= np.linalg.norm(v, axis=1, keepdims=True)
        v = v.reshape(len(tracks), 3, -1).mean(axis=1)
        return as_bytes(v)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", required=True, help="the bucket's root, a folder or a URL")
    ap.add_argument("--catalog", default=os.path.expanduser("~/.cache/b2-player/catalog.json.gz"))
    ap.add_argument("--out", default=os.path.expanduser("~/.cache/b2-player"))
    ap.add_argument("-j", "--jobs", type=int, default=8, help="tracks read at once")
    ap.add_argument("--limit", type=int, help="stop after this many tracks (tests)")
    a = ap.parse_args()

    with gzip.open(a.catalog, "rt", encoding="utf-8") as fh:
        tracks = {track_id(t): t for al in json.load(fh)["albums"] for t in al["tracks"]}
    out = os.path.join(a.out, "sound-full.bin")
    vectors = {i: v for i, v in load(out).items() if i in tracks}
    todo = [i for i in tracks if i not in vectors and tracks[i]["duration"] >= 5][:a.limit]
    print(f"in the catalog: {len(tracks)}, done: {len(vectors)}, to do: {len(todo)}", flush=True)
    if todo:
        analyze(todo, tracks, vectors, a, out)
    if vectors:
        save(out, vectors)
        save(os.path.join(a.out, "sound.bin"), shorter(vectors, 64))


def analyze(todo, tracks, vectors, a, out):
    """Adds the vectors of [todo], saving them to [out] on the way."""
    model, failed, done, started = Clap(), 0, 0, time.time()
    with concurrent.futures.ThreadPoolExecutor(a.jobs) as pool:
        for batch in itertools.batched(todo, 32):
            jobs = {i: pool.submit(pieces, a.source, tracks[i]) for i in batch}
            read = {}
            for i, job in jobs.items():
                try:
                    read[i] = job.result()
                except Exception as e:
                    failed += 1
                    print(f"failed: {i}: {e}", file=sys.stderr, flush=True)
            if read:
                vectors.update(zip(read, model(list(read.values()))))
            done += len(batch)
            if done % 320 == 0 or done == len(todo):
                save(out, vectors)
                left = (time.time() - started) / done * (len(todo) - done)
                print(f"{done}/{len(todo)}, {left / 60:.0f} min left", flush=True)
    print(f"done {len(todo) - failed}, failed {failed}")


if __name__ == "__main__":
    main()
