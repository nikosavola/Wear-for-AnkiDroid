#!/usr/bin/env python3
"""Drive the watch app over adb by what is on screen instead of by coordinates.

    scripts/watch.py <serial> launch          start the app fresh
    scripts/watch.py <serial> seed            replace the decks with demo decks (emulators only)
    scripts/watch.py <serial> see             list what a screen reader would find
    scripts/watch.py <serial> tap <label>     scroll to a label and tap it
    scripts/watch.py <serial> hold <label>    scroll to a label and long-press it
    scripts/watch.py <serial> scroll [up]     scroll half a screen
    scripts/watch.py <serial> back            swipe back
    scripts/watch.py <serial> tile            show the tile (emulators only)
    scripts/watch.py <serial> font <scale>    set the system text size
    scripts/watch.py <serial> shot <file>     save a screenshot as PNG

A label matches the start of an element's text or content description.

TalkBack ignores `adb shell input`, and `see` and `tap` switch it off while they read the screen. Use
these on an emulator, look at the result with `shot`, and turn on "Display speech output" in
TalkBack's developer settings to see what it says:

    scripts/watch.py <serial> talkback on|off
    scripts/watch.py <serial> talkback next|previous     move the focus
    scripts/watch.py <serial> talkback focus <x> <y>     focus what is at a point, in pixels
    scripts/watch.py <serial> talkback activate          double-tap the focused element
"""

import os
import re
import socket
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "fi.nikosavola.wearforankidroid"
ADB = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk")) / "platform-tools/adb"
MAX_SCROLLS = 15
DUMP_TRIES = 5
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

    def share_of(self, color: bytes) -> float:
        """How much of the screen has exactly this RGB colour."""
        # A header, then four bytes for every pixel.
        pixels = self.adb("exec-out", "screencap")[-4 * self.size() ** 2 :]
        starts = range(0, len(pixels), 4)
        return sum(pixels[at : at + 3] == color for at in starts) / len(starts)

    def elements(self) -> list[tuple[str, bool, tuple[int, int, int, int]]]:
        """Label, whether it can be tapped, and bounds of everything labelled on screen."""
        # It writes no file while something on the screen keeps moving.
        dump = "rm -f {0}; uiautomator dump {0} >/dev/null 2>&1; cat {0} 2>/dev/null; true"
        for _ in range(DUMP_TRIES):
            if xml := self.adb("exec-out", dump.format("/sdcard/ui.xml")):
                break
        else:
            sys.exit("the screen never came to rest")
        found = []
        for node in ET.fromstring(xml).iter("node"):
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

    def press(self, label: str, millis: int = 60) -> None:
        size = self.size()
        previous = None
        for _ in range(MAX_SCROLLS):
            elements = self.elements()
            for text, _, (x1, y1, x2, y2) in elements:
                middle = (y1 + y2) // 2
                # Near the bottom edge a row may still be sliding under the bezel.
                if text.startswith(label) and (middle < size * 0.9 or elements == previous):
                    x = (x1 + x2) // 2
                    self.shell(f"input swipe {x} {middle} {x} {middle} {millis}")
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

    def back(self) -> None:
        size = self.size()
        before = self.elements()
        # A busy emulator sometimes drops the first one.
        for _ in range(2):
            self.shell(f"input swipe {size // 20} {size // 2} {size * 9 // 10} {size // 2} 500")
            time.sleep(SETTLE_S)
            if self.elements() != before:
                return

    def pinch(self) -> None:
        """Double pinch, which needs Wear OS 7."""
        self.shell("cmd IWearGestureService gesture DoublePinch")
        time.sleep(SETTLE_S)

    def require_emulator(self) -> None:
        if self.shell("getprop ro.kernel.qemu").strip() != "1":
            sys.exit(f"{self.serial} is not an emulator, leaving it alone")

    def tile(self) -> None:
        self.require_emulator()
        # Tiles only open from the watch face.
        self.shell("input keyevent KEYCODE_HOME")
        time.sleep(SETTLE_S)
        wearable = "am broadcast -a com.google.android.wearable.app"
        tile = f"{PKG}/{PKG}.wear.AnkiTileService"
        added = self.shell(f"{wearable}.DEBUG_SURFACE --es operation add-tile --ecn component {tile}")
        index = re.search(r"Index=\[(\d+)\]", added)
        if index is None:
            sys.exit(f"the tile was not added\n{added}")
        time.sleep(SETTLE_S)
        self.shell(f"{wearable}.DEBUG_SYSUI --es operation show-tile --ei index {index[1]}")
        time.sleep(2 * SETTLE_S)

    def seed(self) -> None:
        # Seeding clears the app's data.
        self.require_emulator()
        self.shell(f"pm clear {PKG}")
        self.shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        self.instrument("DemoDeckSeeder", seed="true")

    def instrument(self, name: str, **args: str) -> None:
        """Run a helper from wear/src/androidTest."""
        extras = " ".join(f"-e {key} {value}" for key, value in args.items())
        result = self.shell(
            f"am instrument -w {extras} -e class {PKG}.wear.{name} "
            f"{PKG}.test/androidx.test.runner.AndroidJUnitRunner"
        )
        if "OK (" not in result:
            sys.exit(f"{name} failed, is the wear androidTest APK installed?\n{result}")


class TalkBack:
    """Touches through the emulator console, which TalkBack takes for a finger."""

    SERVICE = "com.google.android.marvin.talkback/.TalkBackService"

    def __init__(self, watch: Watch) -> None:
        watch.require_emulator()
        self.watch = watch

    def switch(self, on: bool) -> None:
        put = "settings put secure"
        self.watch.shell(f"{put} enabled_accessibility_services '{self.SERVICE if on else ''}'")
        self.watch.shell(f"{put} accessibility_enabled {int(on)}")
        time.sleep(4 * SETTLE_S)

    def touch(self, points: list[tuple[int, int]], times: int = 1) -> None:
        port = int(self.watch.serial.removeprefix("emulator-"))
        token = (Path.home() / ".emulator_console_auth_token").read_text().strip()
        with socket.create_connection(("localhost", port), timeout=5) as console:
            console.recv(4096)
            console.sendall(f"auth {token}\n".encode())
            time.sleep(0.3)
            for _ in range(times):
                for x, y in points:
                    console.sendall(f"event mouse {x} {y} 0 1\n".encode())
                    time.sleep(0.01)
                time.sleep(0.04)
                x, y = points[-1]
                console.sendall(f"event mouse {x} {y} 0 0\n".encode())
                time.sleep(0.09)
        time.sleep(SETTLE_S)

    def move(self, forward: bool) -> None:
        size = self.watch.size()
        path = [(size * (6 + step) // 22, size // 2) for step in range(11)]
        self.touch(path if forward else path[::-1])

    def activate(self) -> None:
        middle = self.watch.size() // 2
        self.touch([(middle, middle)], times=2)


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
            watch.press(label)
        case "hold", [label]:
            watch.press(label, millis=900)
        case "back", []:
            watch.back()
        case "tile", []:
            watch.tile()
        case "font", [scale]:
            watch.shell(f"settings put system font_scale {float(scale)}")
            time.sleep(2 * SETTLE_S)
        case "talkback", ["on" | "off" as state]:
            TalkBack(watch).switch(on=state == "on")
        case "talkback", ["next" | "previous" as way]:
            TalkBack(watch).move(forward=way == "next")
        case "talkback", ["focus", x, y]:
            TalkBack(watch).touch([(int(x), int(y))])
        case "talkback", ["activate"]:
            TalkBack(watch).activate()
        case "scroll", [] | ["up"]:
            watch.scroll(up=bool(args))
        case "shot", [file]:
            Path(file).write_bytes(watch.adb("exec-out", "screencap", "-p"))
        case _:
            sys.exit(__doc__)


if __name__ == "__main__":
    main()
