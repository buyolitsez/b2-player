"""Likes, playlists, ratings and history: a change gets to the other devices at once, and two devices that write the same file of
state/ at once both get theirs in."""
import time

from conftest import NOW, changed, from_device, plays, until, written
from library import DURATION, FIRST, SECOND

LIKES, RATINGS, PLAYLISTS, HISTORY = (f"state/{n}" for n in ("likes.json", "ratings.json", "playlists.json", "history.tsv"))


def test_a_like_while_the_phone_likes_too(bucket, mac):
    bucket.meanwhile[LIKES] = lambda: bucket.put_json(LIKES, {"added": [FIRST[3]], "removed": [], "times": {FIRST[3]: 5}})
    mac.command(f"shell cmus-b2-like --like '{mac.home}/b2music/{FIRST[1]}'")
    until("both likes are there", lambda: bucket.get_json(LIKES)["added"] == [FIRST[1], FIRST[3]])
    assert bucket.get_json(LIKES)["times"][FIRST[3]] == 5


def test_a_rating_while_the_phone_rates_too(bucket, mac):
    bucket.meanwhile[RATINGS] = lambda: bucket.put_json(RATINGS, {"albums": {"second": {"rating": 9, "pending": True}}})
    mac.command(f"shell cmus-b2-rate 7 '{mac.home}/b2music/{FIRST[1]}'")
    until("both ratings are there", lambda: {k: v["rating"] for k, v in (bucket.get_json(RATINGS) or {"albums": {}})["albums"].items()} == {"first": 7, "second": 9})


def test_a_playlist_edited_while_the_phone_edits_too(bucket, mac):
    def playlists(*lists):
        return {"version": 1, "playlists": [{"id": n, "name": n, "tracks": t, "updated": 1} for n, t in lists]}
    bucket.put_json(PLAYLISTS, playlists(("one", FIRST[:2]), ("two", FIRST[:2])))
    mac.command("shell cmus-b2 --likes")
    until("the playlists are in cmus", lambda: (mac.home / ".config/cmus/playlists/two").exists() and (mac.home / ".cache/cmus-b2/playlists.json").exists())
    file = mac.home / ".config/cmus/playlists/one"
    file.write_text(file.read_text() + f"{mac.home}/b2music/{SECOND[0]}\n")
    mac.command("pl-reload one")
    bucket.meanwhile[PLAYLISTS] = lambda: bucket.put_json(PLAYLISTS, playlists(("one", FIRST[:2]), ("two", [*FIRST[:2], SECOND[5]])))
    mac.command("shell cmus-b2 --likes")
    until("both edits are there", lambda: {p["name"]: p["tracks"] for p in bucket.get_json(PLAYLISTS)["playlists"]}
          == {"one": [*FIRST[:2], SECOND[0]], "two": [*FIRST[:2], SECOND[5]]})


def test_a_seek_moves_the_session(bucket, mac):
    mac.play(FIRST[0])
    plays(mac, FIRST[0])
    written(bucket, "mac")
    mac.command("seek 100")
    until("the spot is written", lambda: bucket.get_json(NOW)["position_ms"] >= 100_000, 10)


def test_the_queue_edited_on_the_phone_while_the_computer_plays(bucket, mac):
    from_device(bucket, "phone", FIRST)
    mac.keys("R")
    plays(mac, FIRST[0], 60)
    written(bucket, "mac")
    queue = [FIRST[0], SECOND[4], *FIRST[1:5]]
    from_device(bucket, "phone", queue, to="mac", action="queue")
    until("the edited queue is written", lambda: (h := written(bucket, "mac"))["queue"] == queue, 10)
    playing, track, at = mac.state()
    assert playing and track == FIRST[0] and at >= 60  # whole seconds
    mac.command("player-next")
    plays(mac, SECOND[4])


def test_likes_and_playlists_from_elsewhere_are_in_cmus_at_once(bucket, mac):
    time.sleep(10)  # the watcher has connected and read all there was
    changed(bucket, LIKES, {"added": [FIRST[3]], "removed": [], "times": {FIRST[3]: 5}})
    until("the like is in cmus", lambda: FIRST[3] in (mac.home / ".cache/cmus-b2/likes").read_text(), 15)
    changed(bucket, PLAYLISTS, {"version": 1, "playlists": [{"id": "one", "name": "one", "tracks": FIRST[:2], "updated": 1}]})
    until("the playlist is in cmus", (mac.home / ".config/cmus/playlists/one").exists, 15)


def test_a_playlist_edited_in_cmus_goes_to_the_bucket(bucket, mac):
    changed(bucket, PLAYLISTS, {"version": 1, "playlists": [{"id": "one", "name": "one", "tracks": FIRST[:2], "updated": 1}]})
    file = mac.home / ".config/cmus/playlists/one"
    until("the playlist is in cmus", file.exists)
    time.sleep(5)
    file.write_text(file.read_text() + f"{mac.home}/b2music/{SECOND[0]}\n")
    mac.command("pl-reload one")
    until("the edit is in the bucket", lambda: bucket.get_json(PLAYLISTS)["playlists"][0]["tracks"] == [*FIRST[:2], SECOND[0]], 90)
