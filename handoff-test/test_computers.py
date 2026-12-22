"""Playback between the two computers."""
import random

import pytest

from conftest import DAY, NOW, from_device, plays, stops, until, written
from library import DURATION, FIRST, LIKED, LONG, SECOND


def test_play_on_the_other_computer(bucket, mac, arch):
    mac.play(FIRST[2])
    plays(mac, FIRST[2])
    mac.command("seek 60")
    mac.play_on("arch")
    plays(arch, FIRST[2], 65)
    stops(mac)
    h = written(bucket, "arch")
    assert h["past"] + h["queue"] == FIRST


def test_a_track_chosen_on_one_computer_stops_the_other(bucket, mac, arch):
    arch.play(FIRST[0])
    plays(arch, FIRST[0])
    written(bucket, "arch")
    mac.play(SECOND[3])
    plays(mac, SECOND[3])
    stops(arch)
    assert mac.state()[0]
    until("the session of arch is in Recently played",
          lambda: [s["track"] for s in (bucket.get_json("state/sessions.json") or {"sessions": []})["sessions"]] == [FIRST[0]])


def test_play_a_day_later_goes_on_with_the_session(bucket, mac, arch):
    arch.play(SECOND[0])
    plays(arch, SECOND[0])
    written(bucket, "arch")
    arch.pause()
    written(bucket, "arch", playing=False)
    from_device(bucket, "phone", FIRST[4:], FIRST[:4], position=90, age=DAY)
    arch.resume()
    plays(arch, FIRST[4], 90)


@pytest.mark.parametrize("how", ["plain", "liked filter", "shuffle"])
def test_a_long_queue_comes_whole(bucket, mac, how):
    """200 tracks in an order of their own, the end of the current track's album last, whatever cmus has on."""
    queue = random.Random(1).sample(LONG[:190], 190) + FIRST[-6:]
    if how == "liked filter":
        mac.command("filter lastfm_loved")
    if how == "shuffle":
        mac.command("set shuffle=tracks")
    from_device(bucket, "phone", [FIRST[1], *queue], SECOND)
    mac.keys("R")
    plays(mac, FIRST[1], 60)
    until("the whole queue is written", lambda: (h := bucket.get_json(NOW))["device"] == "mac" and h["past"] + h["queue"] == [*SECOND, FIRST[1], *queue])
    for track in queue[:3]:
        mac.command("player-next")
        plays(mac, track)
        until("it stays whole", lambda: (h := bucket.get_json(NOW))["track"] == track and h["past"] + h["queue"] == [*SECOND, FIRST[1], *queue])


def test_a_queue_ends_where_it_ended_on_the_phone(bucket, mac):
    """With the phone's filter on: cmus does not go on with the tracks of the album that it left out."""
    queue = [t for t in FIRST if t in LIKED]
    from_device(bucket, "phone", queue)
    mac.keys("R")
    plays(mac, queue[0], 60)
    for track in queue[1:]:
        mac.command("player-next")
        plays(mac, track)
        until("the queue stays as it was", lambda: (h := bucket.get_json(NOW))["track"] == track and h["past"] + h["queue"] == queue)
    mac.command(f"seek {DURATION - 3}")
    stops(mac)
    # a track chosen here goes on with its album again
    mac.play(SECOND[0])
    plays(mac, SECOND[0])
    until("the album is the queue", lambda: bucket.get_json(NOW)["queue"] == SECOND)
    mac.command(f"seek {DURATION - 3}")
    plays(mac, SECOND[1])


def test_the_next_track_keeps_the_session(bucket, mac, arch):
    """A track that ends by itself while the other computer waits."""
    mac.play(FIRST[0])
    plays(mac, FIRST[0])
    mac.command(f"seek {DURATION - 4}")
    plays(mac, FIRST[1])
    until("the next track is written", lambda: bucket.get_json(NOW)["track"] == FIRST[1])
    assert not arch.state()[0]
