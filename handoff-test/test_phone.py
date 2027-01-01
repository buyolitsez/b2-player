"""Playback between the phone and the computers."""
import re
import time

import pytest

from conftest import DAY, NOW, changed, from_device, plays, stops, until, written
from library import FIRST, LIKED, LONG, SECOND
from phone import DATA


def shows(phone, text):
    until(f"the phone shows {text}", lambda: phone.ui(textContains=text).exists)


def only_liked(phone):
    """The queue filter on the album First: returns what it leaves."""
    phone.now_playing()
    phone.ui(text="Next").click()
    phone.ui(text="Liked").click()
    liked = [t for t in FIRST if t in LIKED]
    until("only the liked tracks are left", lambda: phone.ui(textContains=f"1 of {len(liked)}").exists)
    phone.ui.press("back")
    return liked


def test_play_here_stops_the_computer(bucket, mac, arch, phone):
    arch.play(FIRST[2])
    plays(arch, FIRST[2])
    arch.command("seek 60")
    arch.pause()  # a seek alone is not written
    arch.resume()
    shows(phone, "Playing on Arch")
    phone.play_on("This phone")
    plays(phone, FIRST[2], 65)
    stops(arch)
    h = written(bucket, "phone")
    assert h["past"] + h["queue"] == FIRST


def test_play_on_a_computer_and_on_the_other(bucket, mac, arch, phone):
    phone.play_album("Second")
    plays(phone, SECOND[0])
    phone.play_on("Arch")
    plays(arch, SECOND[0])
    stops(phone)
    phone.play_on("Mac")
    plays(mac, SECOND[0])
    stops(arch)
    h = written(bucket, "mac")
    assert h["past"] + h["queue"] == SECOND


def test_buttons_act_on_the_computer(bucket, mac, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.play_on("Mac")
    plays(mac, FIRST[0])
    stops(phone)
    phone.tap("Next track")
    plays(mac, FIRST[1])
    phone.tap("Pause")
    stops(mac)
    phone.tap("Play")
    plays(mac, FIRST[1])
    assert not phone.state()[0]


def test_play_on_the_phone_a_day_later(bucket, mac, phone):
    from_device(bucket, "mac", FIRST[3:], FIRST[:3], position=100, age=DAY)
    shows(phone, "First 004")
    phone.tap("Play")
    plays(phone, FIRST[3], 100)
    assert not mac.state()[0]


def test_play_on_the_computer_what_the_phone_paused(bucket, mac, phone):
    mac.play(SECOND[0])
    plays(mac, SECOND[0])
    written(bucket, "mac")
    mac.pause()
    written(bucket, "mac", playing=False)
    # while the phone still has the computer playing, an album plays there
    until("the phone takes the pause over", lambda: re.search(r"Take over \d+ tracks from mac at 0$", phone.log(), re.M))
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.tap("Pause")
    written(bucket, "phone", playing=False)
    mac.resume()
    plays(mac, FIRST[0])


def test_a_long_shuffled_queue_goes_whole(bucket, mac, phone):
    phone.play_album("Long", "Shuffle")
    h = written(bucket, "phone")
    assert len(h["queue"]) == 200 and h["queue"] != LONG[:200]
    phone.play_on("Mac")
    plays(mac, h["track"])
    stops(phone)
    until("the whole queue is written", lambda: (m := bucket.get_json(NOW))["device"] == "mac" and m["queue"] == h["queue"] and m["shuffle"])
    mac.command("player-next")
    plays(mac, h["queue"][1])


def test_a_filtered_queue_goes_whole(bucket, mac, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    liked = only_liked(phone)
    phone.play_on("Mac")
    plays(mac, FIRST[0])
    stops(phone)
    assert written(bucket, "mac")["queue"] == liked
    mac.command("player-next")
    plays(mac, liked[1])


def test_play_from_the_shade_stops_the_computer(bucket, arch, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.tap("Pause")
    written(bucket, "phone", playing=False)
    phone.home()
    arch.keys("R")
    plays(arch, FIRST[0])
    phone.play_from_shade()
    plays(phone, FIRST[0])
    stops(arch)
    assert phone.state()[0]


@pytest.mark.parametrize("signals", [True, pytest.param(False, marks=pytest.mark.without_signals)])
def test_the_phone_in_the_background_stops_for_the_computer(bucket, mac, phone, signals):
    phone.play_album("First")
    plays(phone, FIRST[0])
    written(bucket, "phone")
    phone.home()
    mac.play(SECOND[2])
    plays(mac, SECOND[2])
    stops(phone)
    assert mac.state()[0]


def test_back_on_the_computer_at_once_the_phone_stops(bucket, mac, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.play_on("Mac")
    plays(mac, FIRST[0])
    stops(phone)
    phone.play_on("This phone")
    plays(phone, FIRST[0])
    stops(mac)
    phone.home()
    until("cmus shows the phone", lambda: "Phone ▶" in mac.screen())
    mac.resume()
    plays(mac, FIRST[0])
    stops(phone)
    assert mac.state()[0]


def test_opened_twice_the_phone_leaves_the_computer_alone(bucket, mac, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.tap("Pause")
    written(bucket, "phone", playing=False)
    phone.home()
    phone.glance()
    phone.open()
    mac.play(SECOND[2])
    plays(mac, SECOND[2])
    shows(phone, "Second 003")
    time.sleep(3)
    assert "Play on mac" not in phone.log(), "the phone sent its old queue"
    plays(mac, SECOND[2])


def test_a_seek_and_an_edited_queue_are_written(bucket, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    written(bucket, "phone")
    phone.now_playing()
    phone.ui(className="android.widget.SeekBar").click()
    until("the spot is written", lambda: 80_000 < bucket.get_json(NOW)["position_ms"] < 100_000, 10)
    liked = only_liked(phone)
    until("the queue is written", lambda: bucket.get_json(NOW)["queue"] == liked, 10)


def test_the_queue_edited_while_the_computer_plays(bucket, mac, phone):
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.play_on("Mac")
    plays(mac, FIRST[0])
    stops(phone)
    written(bucket, "mac")
    mac.command("seek 60")
    plays(mac, FIRST[0], 60)
    liked = only_liked(phone)
    until("the computer has the queue", lambda: (h := bucket.get_json(NOW))["device"] == "mac" and h["queue"] == liked, 15)
    assert mac.state()[2] > 60, "the track started again"
    phone.tap("Next track")
    plays(mac, liked[1])


def test_likes_while_the_computer_likes_too(bucket, mac, phone):
    likes = "state/likes.json"
    phone.play_album("First")
    plays(phone, FIRST[0])
    phone.tap("Next track")
    plays(phone, FIRST[1])
    bucket.meanwhile[likes] = lambda: bucket.put_json(likes, {"added": [SECOND[1]], "removed": []})
    phone.like_from_shade()
    until("both likes are there", lambda: bucket.get_json(likes)["added"] == [FIRST[1], SECOND[1]])
    until("both likes are in cmus", lambda: all(t in (mac.home / ".cache/cmus-b2/likes").read_text() for t in (FIRST[1], SECOND[1])), 15)


def test_a_playlist_from_a_computer_is_on_the_phone_at_once(bucket, phone):
    time.sleep(10)  # the phone has connected and read all there was
    changed(bucket, "state/playlists.json", {"version": 1, "playlists": [{"id": "one", "name": "From cmus", "tracks": FIRST[:2], "updated": 1}]})
    until("the playlist is on the phone", lambda: "From cmus" in phone.shell(f"cat {DATA}/shared_prefs/playlists.xml || true"), 15)


def test_a_track_stays_held_while_the_queue_changes(bucket, phone):
    from_device(bucket, "mac", LONG[:100], playing=True)
    shows(phone, "Playing on Mac")
    phone.now_playing()
    phone.ui(text="Next").click()
    row = phone.ui(text="Long 003")
    assert row.wait(timeout=15)
    x, y = 50, row.center()[1]  # its handle
    bottom = phone.ui.window_size()[1] - 150
    phone.ui.touch.down(x, y)
    for i in range(1, 21):
        phone.ui.touch.move(x, y + (bottom - y) * i // 20)
    # The next track on the computer, whose queue is written only so far ahead: one more track at the end.
    from_device(bucket, "mac", LONG[1:101], past=LONG[:1], playing=True)
    until("the phone has the new queue", lambda: "Take over 101 tracks" in phone.log())
    # A finger never holds quite still; the list must not take a sideways move for a scroll of its own.
    for i in range(40):
        phone.ui.touch.move(x + i % 2 * 8, bottom)
        time.sleep(0.1)
    phone.ui.touch.up(x, bottom)

    def moved():
        h = bucket.get_json(NOW)
        return h["past"] + h["queue"] != LONG[:101] and (h["past"] + h["queue"]).index(LONG[2])
    assert until("the moved track is written", moved, 10) > 40, "it was let go early"


def test_tracks_that_do_not_load_are_skipped(bucket, phone):
    phone.play_album("First")  # the player caches the album
    plays(phone, FIRST[0])
    time.sleep(5)
    phone.tap("Pause")
    written(bucket, "phone", playing=False)
    bucket.unreachable = ["music/" + t for t in SECOND[1:3]]
    from_device(bucket, "mac", [*SECOND[:3], FIRST[1]], position=170, age=-1000)
    until("the phone has the queue", lambda: "Take over 4 tracks" in phone.log())
    phone.tap("Play")
    plays(phone, SECOND[0], 170)
    plays(phone, FIRST[1], 0)


def test_offline_the_queue_goes_on_to_a_downloaded_track(bucket, phone):
    with phone.offline():
        phone.play_album("Second")
        # after the queue was made, which has the track streamed
        phone.put_download(SECOND[2], bucket.current("music/" + SECOND[2])["data"])
        plays(phone, SECOND[2], 0)


def test_offline_with_nothing_on_the_phone_the_player_waits(bucket, phone):
    with phone.offline():
        phone.play_album("Second")
        time.sleep(12)
        assert "Offline: from" not in phone.log()
        assert not phone.state()[0]
    plays(phone, SECOND[0], 0)
