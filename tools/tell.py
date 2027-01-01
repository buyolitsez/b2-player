#!/usr/bin/env python3
"""Tells the players that a file of the bucket changed, over the ntfy server of state/signal.json (see README): tell.py FILE"""
import json
import os
import subprocess
import sys
import urllib.request

remote = os.environ.get("B2_PLAYER_REMOTE", "b2music:buyolitsez-music")
found = subprocess.run(["rclone", "cat", f"{remote}/state/signal.json"], capture_output=True).stdout
if found:  # without a server the players look in the bucket from time to time
    s = json.loads(found)
    message = json.dumps({"by": "tools", "file": sys.argv[1]}).encode()
    try:
        urllib.request.urlopen(urllib.request.Request(f"{s['url']}/{s['topic']}", message, {"Authorization": f"Bearer {s['token']}"}), timeout=10).close()
    except OSError as e:
        print(f"The players were not told: {e}", file=sys.stderr)
