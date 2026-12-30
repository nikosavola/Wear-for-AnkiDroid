#!/usr/bin/env python3
# /// script
# requires-python = ">=3.11"
# dependencies = ["anki==26.5"]
# ///
"""Use the watch app without a phone on an emulator, against a sync server on this computer.

    uv run scripts/check-sync-server.py <serial>

Covers what the JVM tests cannot: Anki's engine for Android, the network, the tile and the app being
closed in between. Needs the wear debug app and its androidTest APK (`just check-sync-server`
installs both). Clears the app's data. Frames land in wear/build/sync-server-check/.
"""

import re
import sys
import time

from anki_server import AnkiServer
from device_check import WAIT_S, Check
from watch import PKG, Watch

PORT = 27701
GOOD, EASY = 3, 4
# Of map.png from anki-sync-client.py.
MAP_COLOR = bytes((0x30, 0x90, 0xE0))


def grade(check: Check, label: str) -> None:
    check.tap_middle()
    check.watch.press(label)


def main() -> None:
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    watch = Watch(sys.argv[1])
    check = Check(watch, "sync-server-check")
    with AnkiServer(PORT) as server:
        server.client("media")
        watch.shell(f"pm clear {PKG}")
        watch.shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        watch.instrument("SyncServerSignIn", server=f"10.0.2.2:{PORT}")

        watch.launch()
        check.expect("decks from the server", "Languages", "Science")
        watch.press("Languages")
        watch.press("Japanese")
        check.expect("first question", "front 1", "0 of 5 done")
        grade(check, "Easy")
        grade(check, "Good")
        watch.press("Undo")
        grade(check, "Easy")
        check.expect("two cards done", "2 of 5 done")

        server.client("add")
        # Closed right after a grade, so the sync starts from what was saved.
        watch.launch()
        watch.press("Sync")
        reviews = wait_for_reviews(server, 2)
        check.report("reviews on the server", None if reviews == [EASY, EASY] else str(reviews))
        watch.launch()
        # Three of the first five and the one added elsewhere.
        check.expect("card from another client", "4 cards ready")
        watch.tile()
        check.expect("tile", "Wear for AnkiDroid", "cards due today")
        watch.launch()
        watch.press("Listening")
        check.expect("card with only a sound", "[sound]", "0 of 2 done")
        watch.press("Read aloud")
        played = wait_for_playback(watch)
        check.report("the sound is played", None if played else "no player started")
    # The server is gone now, so the picture has to be on the watch already.
    watch.launch()
    watch.press("Geography")
    check.expect("card with a picture", "0 of 6 done")
    share = watch.share_of(MAP_COLOR)
    check.report("the picture is drawn", None if share > 0.1 else f"{share:.0%} of the screen")
    check.finish()


def wait_for_reviews(server: AnkiServer, count: int) -> list[int]:
    """The grades on the server, oldest first, once there are `count` of them."""
    deadline = time.monotonic() + WAIT_S
    while True:
        reviews = [ease for _, _, ease, _ in server.dump()["reviews"]]
        if len(reviews) >= count or time.monotonic() > deadline:
            return reviews


def wait_for_playback(watch: Watch) -> bool:
    """Whether the app starts one of Android's media players, which the voice doesn't use."""
    deadline = time.monotonic() + WAIT_S
    while time.monotonic() < deadline:
        audio = watch.shell("dumpsys audio")
        ours = re.findall(rf"new player piid:(\d+) .*package:{PKG} type:\S+MediaPlayer", audio)
        if any(f"player piid:{player} event:started" in audio for player in ours):
            return True
        time.sleep(0.5)
    return False


if __name__ == "__main__":
    main()
