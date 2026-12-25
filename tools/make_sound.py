#!/usr/bin/env python3
"""Describe how each track sounds, for "Similar tracks" in the app.

The whole track goes in 10 s pieces through two models that turn audio into a vector: CLAP and Discogs-EffNet,
taught to tell artists apart. The mean of the pieces is the track's vector, and tracks that sound alike have
vectors close to each other. The two together find more tracks of the same artist on other albums than either alone,
and more still when weighted by how much the library's own artists vary from album to album (see weights).
OUT/sound-full.bin holds them all: a line of JSON {"dim": N, "ids": [track ids as in the app]}, then N signed
bytes per track, CLAP's half first. OUT/sound.bin, the one for the app, is the same with the 64 numbers that say the most.

Tracks already in OUT/sound-full.bin are kept, ones gone from the catalog are dropped, so a
run after new albums does only those, and an interrupted run goes on where it stopped.

--source is the bucket's root, a folder or a URL. ffmpeg reads the lite copy when there is one.
publish-sound.sh runs this for new albums over rclone serve http; the whole library is faster
downloaded first (rclone copy, 72 GB).

Needs ffmpeg, the Python packages torch, transformers, onnxruntime and numpy, and as --effnet the file
https://essentia.upf.edu/models/feature-extractors/discogs-effnet/discogs_artist_embeddings-effnet-bs64-1.onnx
"""
import argparse
import collections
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
EFFNET_RATE = 16000
PIECE = 10  # seconds
HALF = 512  # numbers from each model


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


def shorter(vectors, dim, albums):
    """The vectors weighted for this library and turned so that their first [dim] numbers (principal components)
    keep nearly all of the closeness."""
    ids = list(vectors)
    v = np.stack([vectors[i] for i in ids]).astype(np.float32)
    # each model counts the same; without the mean of the library, which all tracks share, they differ more
    v = np.hstack([unit(half - half.mean(axis=0)) for half in (unit(v[:, :HALF]), unit(v[:, HALF:]))])
    v = unit(v @ weights(v, ids, albums))
    v -= v.mean(axis=0)
    v = v @ np.linalg.eigh(v.T @ v)[1][:, ::-1][:, :dim]
    return dict(zip(ids, as_bytes(v)))


def weights(v, ids, albums):
    """Turns vectors so that a direction in which albums of one artist differ (a recording, not a style) counts less."""
    at = {i: n for n, i in enumerate(ids)}
    artists = collections.defaultdict(list)
    for al in albums:
        rows = [at[i] for i in map(track_id, al["tracks"]) if i in at]
        if len(rows) >= 3 and not al["artist"].lower().startswith("various"):
            artists[al["artist"].strip().lower()].append(v[rows])
    spread = [np.zeros((v.shape[1], v.shape[1]), np.float32)]
    for own in artists.values():
        if len(own) >= 2:
            mean = np.mean([x.mean(axis=0) for x in own], axis=0)
            spread.append(sum((x - mean).T @ (x - mean) / len(x) for x in own) / (len(own) - 1))
    values, directions = np.linalg.eigh(np.mean(spread, axis=0))
    return directions / np.sqrt(values + 0.01 * values.max()) if len(spread) > 1 else np.eye(v.shape[1], dtype=np.float32)


def unit(v):
    return v / np.linalg.norm(v, axis=-1, keepdims=True)


def as_bytes(v):
    return np.round(v / np.abs(v).max(axis=-1, keepdims=True) * 127).astype(np.int8)


def ffmpeg(args, data=None):
    r = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", *args, "-ac", "1", "-f", "f32le", "-"],
                       input=data, capture_output=True, timeout=1800)
    x = np.frombuffer(r.stdout, np.float32)
    if len(x) < EFFNET_RATE:
        raise RuntimeError((r.stderr.decode(errors="replace").strip().splitlines() or ["no sound"])[-1])
    return x


def read(source, t):
    """The samples of a track; one shorter than a piece repeats."""
    path = f"lite/{t['path']}.mp4" if t.get("lite") else f"music/{t['path']}"
    url = f"{source}/{urllib.parse.quote(path) if '://' in source else path}"
    part = [] if t.get("start") is None else ["-ss", f"{t['start']:.3f}", "-t", f"{t['duration']:.3f}"]
    x = ffmpeg([*part, "-i", url, "-map", "0:a:0", "-ar", str(RATE)])
    return np.resize(x, max(len(x), (PIECE + 1) * RATE))


class Effnet:
    """Discogs-EffNet on the processor. Its input is made as by Essentia's TensorflowInputMusiCNN."""
    def __init__(self, path):
        import onnxruntime
        from transformers.audio_utils import mel_filter_bank
        options = onnxruntime.SessionOptions()
        options.intra_op_num_threads = 1  # a process for each track instead
        self.model = onnxruntime.InferenceSession(path, options, providers=["CPUExecutionProvider"])
        self.mel = mel_filter_bank(257, 96, 0, 8000, EFFNET_RATE, norm="slaney", mel_scale="slaney").astype(np.float32)
        self.window = np.hanning(513)[:-1].astype(np.float32)

    def __call__(self, x):
        frames = np.lib.stride_tricks.sliding_window_view(x, 512)[::256]
        bands = [np.abs(np.fft.rfft(frames[i:i + 4096] * self.window)) ** 2 @ self.mel for i in range(0, len(frames), 4096)]
        x = np.log10(1 + 10000 * np.concatenate(bands)).astype(np.float32)
        n = len(x) // 128
        x = np.concatenate([x[:n * 128].reshape(n, 128, 96), np.zeros((-n % 64, 128, 96), np.float32)])  # it takes 64 at once
        return unit(np.concatenate([self.model.run(None, {"melspectrogram": x[i:i + 64]})[0] for i in range(0, len(x), 64)])[:n]).mean(axis=0)


def start_worker(effnet):
    global effnet_model, clap_input
    from transformers import AutoProcessor
    effnet_model, clap_input = Effnet(effnet), AutoProcessor.from_pretrained(MODEL).feature_extractor


def prepare(source, t):
    """What the processor does for a track: CLAP's input, a row for each piece, and Discogs-EffNet's vector."""
    x = read(source, t)
    vector = effnet_model(ffmpeg(["-f", "f32le", "-ar", str(RATE), "-ac", "1", "-i", "-", "-ar", str(EFFNET_RATE)], x.tobytes()))
    pieces = x[:len(x) // (PIECE * RATE) * PIECE * RATE].reshape(-1, PIECE * RATE)
    return clap_input(list(pieces), sampling_rate=RATE, return_tensors="np")["input_features"], vector


class Clap:
    def __init__(self):
        import torch
        from transformers import ClapModel
        self.torch = torch
        self.device = "mps" if torch.backends.mps.is_available() else "cuda" if torch.cuda.is_available() else "cpu"
        self.model = ClapModel.from_pretrained(MODEL).to(self.device).eval()

    def __call__(self, x):
        out = []
        with self.torch.no_grad():
            for i in range(0, len(x), 32):
                v = self.model.get_audio_features(input_features=self.torch.from_numpy(x[i:i + 32]).to(self.device))
                out.append(getattr(v, "pooler_output", v).float().cpu().numpy())  # transformers 5 returns an output object
        if self.device == "mps":
            self.torch.mps.empty_cache()  # grows to gigabytes on tracks of different lengths
        return unit(np.concatenate(out)).mean(axis=0)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", required=True, help="the bucket's root, a folder or a URL")
    ap.add_argument("--catalog", default=os.path.expanduser("~/.cache/b2-player/catalog.json.gz"))
    ap.add_argument("--out", default=os.path.expanduser("~/.cache/b2-player"))
    ap.add_argument("--effnet", required=True, help="the .onnx file of Discogs-EffNet")
    ap.add_argument("-j", "--jobs", type=int, default=4, help="tracks prepared at once, each on a core")
    ap.add_argument("--limit", type=int, help="stop after this many tracks (tests)")
    a = ap.parse_args()

    with gzip.open(a.catalog, "rt", encoding="utf-8") as fh:
        albums = json.load(fh)["albums"]
    tracks = {track_id(t): t for al in albums for t in al["tracks"]}
    out = os.path.join(a.out, "sound-full.bin")
    vectors = {i: v for i, v in load(out).items() if i in tracks}
    todo = [i for i in tracks if i not in vectors and tracks[i]["duration"] >= 5][:a.limit]
    print(f"in the catalog: {len(tracks)}, done: {len(vectors)}, to do: {len(todo)}", flush=True)
    if todo:
        analyze(todo, tracks, vectors, a, out)
    if vectors:
        save(out, vectors)
        save(os.path.join(a.out, "sound.bin"), shorter(vectors, 64, albums))


def analyze(todo, tracks, vectors, a, out):
    """Adds the vectors of [todo], saving them to [out] on the way."""
    model, failed, started, rest = Clap(), 0, time.time(), iter(todo)
    with concurrent.futures.ProcessPoolExecutor(a.jobs, initializer=start_worker, initargs=(a.effnet,)) as pool:
        submit = lambda ids: [(i, pool.submit(prepare, a.source, tracks[i])) for i in ids]
        jobs = collections.deque(submit(itertools.islice(rest, a.jobs * 2)))  # a few ahead: the input of a long track is big
        for done in range(1, len(todo) + 1):
            i, job = jobs.popleft()
            jobs.extend(submit(itertools.islice(rest, 1)))
            try:
                pieces, effnet = job.result()
                vectors[i] = np.concatenate([as_bytes(model(pieces)), as_bytes(effnet)])
            except concurrent.futures.BrokenExecutor:
                raise
            except Exception as e:
                failed += 1
                print(f"failed: {i}: {e}", file=sys.stderr, flush=True)
            if done % 320 == 0 or done == len(todo):
                if vectors:
                    save(out, vectors)
                left = (time.time() - started) / done * (len(todo) - done)
                print(f"{done}/{len(todo)}, {left / 60:.0f} min left", flush=True)
    print(f"done {len(todo) - failed}, failed {failed}")


if __name__ == "__main__":
    main()
