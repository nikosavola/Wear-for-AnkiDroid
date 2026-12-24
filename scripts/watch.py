#!/usr/bin/env python3
"""Drive the watch app over adb by what is on screen instead of by coordinates.

    scripts/watch.py <serial> launch          start the app fresh
    scripts/watch.py <serial> seed            replace the decks with demo decks (emulators only)
    scripts/watch.py <serial> see             list what a screen reader would find
    scripts/watch.py <serial> tap <label>     scroll to a label and tap it
    scripts/watch.py <serial> scroll [up]     scroll half a screen
    scripts/watch.py <serial> shot <file>     save a screenshot as PNG

A label matches the start of an element's text or content description.
"""

import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "fi.nikosavola.wearforankidroid"
ADB = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk")) / "platform-tools/adb"
MAX_SCROLLS = 15
SETTLE_S = 1.2


class Watch:
    def __init__(self, serial: str) -> None:
        self.serial = serial

    def adb(self, *args: str) -> bytes:
        result = subprocess.run([str(ADB), "-s", self.serial, *args], capture_output=True, check=True)
        return result.stdout

    def shell(self, command: str) -> str:
        return self.adb("shell", command).decode()

    def size(self) -> int:
        # An override set with `wm size` comes last.
        return int(re.findall(r"(\d+)x\d+", self.shell("wm size"))[-1])

    def elements(self) -> list[tuple[str, bool, tuple[int, int, int, int]]]:
        """Label, whether it can be tapped, and bounds of everything labelled on screen."""
        self.shell("uiautomator dump /sdcard/ui.xml >/dev/null 2>&1")
        found = []
        for node in ET.fromstring(self.adb("exec-out", "cat", "/sdcard/ui.xml")).iter("node"):
            label = node.get("content-desc") or node.get("text")
            if label:
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "")))
                found.append((label, node.get("clickable") == "true", (x1, y1, x2, y2)))
        return found

    def scroll(self, up: bool = False) -> None:
        size = self.size()
        start, end = (size * 7 // 10, size * 3 // 10)[:: -1 if up else 1]
        # Slow enough not to fling past rows.
        self.shell(f"input swipe {size // 2} {start} {size // 2} {end} 700")
        time.sleep(SETTLE_S)

    def tap(self, label: str) -> None:
        size = self.size()
        previous = None
        for _ in range(MAX_SCROLLS):
            elements = self.elements()
            for text, _, (x1, y1, x2, y2) in elements:
                middle = (y1 + y2) // 2
                # Near the bottom edge a row may still be sliding under the bezel.
                if text.startswith(label) and (middle < size * 0.9 or elements == previous):
                    self.shell(f"input tap {(x1 + x2) // 2} {middle}")
                    time.sleep(SETTLE_S)
                    return
            if elements == previous:
                break
            previous = elements
            self.scroll()
        sys.exit(f"nothing on this screen starts with {label!r}")

    def launch(self) -> None:
        self.shell(f"am force-stop {PKG}")
        self.shell(f"am start -W -n {PKG}/{PKG}.wear.MainActivity")
        time.sleep(SETTLE_S)

    def seed(self) -> None:
        # Seeding clears the app's data, so it must never reach a watch someone uses.
        if self.shell("getprop ro.kernel.qemu").strip() != "1":
            sys.exit(f"{self.serial} is not an emulator, not touching its decks")
        self.shell(f"pm clear {PKG}")
        self.shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        result = self.shell(
            f"am instrument -w -e seed true -e class {PKG}.wear.DemoDeckSeeder "
            f"{PKG}.test/androidx.test.runner.AndroidJUnitRunner"
        )
        if "OK (" not in result:
            sys.exit(f"seeding failed, is the wear androidTest APK installed?\n{result}")


def main() -> None:
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    watch, command, args = Watch(sys.argv[1]), sys.argv[2], sys.argv[3:]
    match command, args:
        case "launch", []:
            watch.launch()
        case "seed", []:
            watch.seed()
        case "see", []:
            for label, clickable, box in watch.elements():
                print("tap " if clickable else "    ", box, repr(label))
        case "tap", [label]:
            watch.tap(label)
        case "scroll", [] | ["up"]:
            watch.scroll(up=bool(args))
        case "shot", [file]:
            Path(file).write_bytes(watch.adb("exec-out", "screencap", "-p"))
        case _:
            sys.exit(__doc__)


if __name__ == "__main__":
    main()
