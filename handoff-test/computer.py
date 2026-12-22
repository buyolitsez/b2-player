"""A computer of the tests: a real cmus with the cmus-b2 scripts, set up as on the Mac and Arch, in a tmux window."""
import json
import os
import shutil
import subprocess

from fake_b2 import BUCKET

TMUX = ["tmux", "-L", "handoff-test"]


class Computer:
    def __init__(self, name, folder, cmus, music, port):
        """cmus is a clone of the cmus fork, built and installed into its ./installed."""
        self.name, self.home, self.cmus, self.music, self.port = name, folder / name, cmus, music, port
        self.env = {
            "HOME": str(self.home), "XDG_RUNTIME_DIR": str(self.home / "run"), "CMUS_B2_DEVICE": name, "TERM": "xterm-256color", "LANG": "C.UTF-8",
            "PATH": f"{cmus}/installed/bin:{cmus}/contrib:{os.environ['PATH']}", "PULSE_SERVER": f"unix:{folder}/pulse",
        }

    def start(self):
        self.stop()
        shutil.rmtree(self.home, ignore_errors=True)
        config, cache = self.home / ".config", self.home / ".cache/cmus-b2"
        for d in (config / "cmus", config / "rclone", cache, self.home / "run"):
            d.mkdir(parents=True)
        (self.home / "b2music").symlink_to(self.music)
        url = f"http://localhost:{self.port}"
        (config / "rclone/rclone.conf").write_text(f"[b2music]\ntype = b2\naccount = account\nkey = key\nendpoint = {url}\n")
        # cmus-b2-now signs in at the real B2, so it gets a sign-in to the test one
        (cache / "b2-auth.json").write_text(json.dumps({"url": url, "api": url, "token": "token", "bucket": "bucket"}))
        status = config / "cmus/status.sh"
        status.write_text('#!/bin/sh\ncmus-b2-now "$@" &\n')
        status.chmod(0o755)
        (config / "cmus/rc").write_text(
            f"set output_plugin=pulse\nset mpris=false\nset status_display_program={status}\nset bucket_dir={self.home}/b2music\nset download_dir={self.home}/Music\n"
            "bind -f common u shell cmus-b2\nbind -f common R shell cmus-b2-now --resume\nbind -f common W push shell cmus-b2-now --to \n")
        # Processes of its own: the scripts look for cmus by name.
        subprocess.run([*TMUX, "new-session", "-d", "-s", self.name, "-x", "150", "-y", "40",
                        "unshare", "-r", "--pid", "--fork", "--kill-child", "--mount-proc",
                        "env", "-i", *[f"{k}={v}" for k, v in self.env.items()], "cmus"], check=True)

    def stop(self):
        subprocess.run([*TMUX, "kill-session", "-t", f"={self.name}"], capture_output=True)

    def keys(self, *keys):
        subprocess.run([*TMUX, "send-keys", "-t", f"={self.name}:", *keys], check=True)

    def screen(self):
        return subprocess.run([*TMUX, "capture-pane", "-p", "-t", f"={self.name}:"], capture_output=True, text=True).stdout

    def remote(self, *args):
        return subprocess.run([f"{self.cmus}/installed/bin/cmus-remote", *args], env=self.env, capture_output=True, text=True).stdout

    def command(self, command):
        self.remote("-C", command)

    def play(self, track):
        self.command(f"player-play {self.home}/b2music/{track}")

    def pause(self):
        self.command("player-pause-playback")

    def resume(self):
        """Play on the paused cmus."""
        self.command("player-play")

    def play_on(self, device):
        """W, the first letter of the device and Enter."""
        self.keys("W", device[0], "Enter")

    def state(self):
        """(playing, track, position in seconds)"""
        q = dict(line.partition(" ")[::2] for line in self.remote("-Q").splitlines() if not line.startswith(("set ", "tag ")))
        track = q.get("file", "").removeprefix(f"{self.home}/b2music/")
        return q.get("status") == "playing", track, int(q.get("position", 0))

    def loaded(self):
        """cmus-b2 (u) is through: the library is there and the watcher runs."""
        return (self.home / ".cache/cmus-b2/library-catalog").exists()
