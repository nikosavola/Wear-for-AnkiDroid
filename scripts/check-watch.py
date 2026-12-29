#!/usr/bin/env python3
"""Walk the main watch tasks on an emulator and check where each one ends.

    scripts/check-watch.py <serial>

Covers what the JVM tests cannot: the launcher, the tile, the ongoing notification and the system
text size. Needs the wear debug app and its androidTest APK (`just check-watch` installs both).
Frames land in wear/build/device-check/.
"""

import sys
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

from watch import PKG, SETTLE_S, Watch

OUT = Path(__file__).resolve().parent.parent / "wear/build/device-check"
# The first start on a CI machine takes long.
WAIT_S = 40
# The largest size Wear OS offers.
LARGE_FONT = 1.24
PINCH_API = 37


class Check:
    def __init__(self, watch: Watch) -> None:
        self.watch = watch
        self.failures: list[str] = []
        OUT.mkdir(parents=True, exist_ok=True)
        for old in OUT.glob("*.png"):
            old.unlink()

    def expect(self, step: str, *labels: str) -> None:
        """Wait until something on screen starts with each label, then keep a frame."""
        missing = list(labels)
        deadline = time.monotonic() + WAIT_S
        while missing and time.monotonic() < deadline:
            seen = [text for text, _, _ in self.watch.elements()]
            missing = [label for label in labels if not any(s.startswith(label) for s in seen)]
        number = len(list(OUT.glob("*.png")))
        frame = OUT / f"{number:02d}-{step.replace(' ', '-')}.png"
        frame.write_bytes(self.watch.adb("exec-out", "screencap", "-p"))
        self.report(step, f"no {missing}" if missing else None)

    def expect_ongoing(self, step: str, showing: bool) -> None:
        active = PKG in self.watch.shell("cmd notification list")
        self.report(step, None if active == showing else f"notification showing: {active}")

    def report(self, step: str, problem: str | None) -> None:
        print(f"FAIL {step}: {problem}" if problem else f"ok   {step}")
        if problem:
            self.failures.append(step)

    def tap_middle(self) -> None:
        middle = self.watch.size() // 2
        # Above the centre, where neither the grades nor the hint are.
        self.watch.shell(f"input tap {middle} {middle * 9 // 10}")
        time.sleep(SETTLE_S)


@contextmanager
def font_scale(watch: Watch, scale: float) -> Iterator[None]:
    before = watch.shell("settings get system font_scale").strip()
    watch.shell(f"settings put system font_scale {scale}")
    try:
        yield
    finally:
        watch.shell(f"settings put system font_scale {before if before != 'null' else 1.0}")


def main() -> None:
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    watch = Watch(sys.argv[1])
    check = Check(watch)

    watch.require_emulator()
    # The charging screen opens over the app, and on a fresh emulator it already has.
    watch.shell("dumpsys battery unplug")
    watch.shell("input keyevent KEYCODE_WAKEUP; input keyevent KEYCODE_HOME")
    time.sleep(SETTLE_S)
    watch.seed()
    watch.launch()
    check.expect("deck list", "Decks", "Japanese")

    watch.press("Spanish")
    check.expect("first question", "0 of 4 done", "Tap to show answer")
    for done in range(1, 5):
        check.tap_middle()
        if done == 1:
            check.expect("answer", "Again", "Hard", "Good", "Easy")
        watch.press("Good")
        if done < 4:
            check.expect(f"question {done + 1}", f"{done} of 4 done")
    check.expect("finished", "Nice Job", "Next: ", "Undo last grade")
    check.expect_ongoing("no ongoing review when finished", showing=False)
    watch.press("Undo last grade")
    check.expect("last grade undone", "3 of 4 done")

    watch.back()
    check.expect("back to the decks", "Spanish")
    watch.press("Spanish")
    check.expect("review resumed", "3 of 4 done", "Undo")

    watch.shell("input keyevent KEYCODE_HOME")
    time.sleep(SETTLE_S)
    check.expect_ongoing("ongoing review on the watch face", showing=True)
    watch.tile()
    check.expect("tile", "Wear for AnkiDroid", "cards due today")
    # The deck with the most cards, not the review that is still open.
    watch.press("Kanji")
    check.expect("deck from the tile", "0 of 6 done", "Tap to show answer")

    # It is off the wrist and charging. Some system images don't let the shell override that.
    override = "cmd IWearGestureService override-constraints offbody-state"
    if int(watch.shell("getprop ro.build.version.sdk")) < PINCH_API:
        print("skip pinch: needs Wear OS 7")
    elif not watch.shell(f"{override} >/dev/null 2>&1 && echo done || true").strip():
        print("skip pinch: this system image doesn't allow it")
    else:
        watch.pinch()
        check.expect("answer by pinch", "Again", "Good")
        watch.pinch()
        check.expect("Good by pinch", "1 of 6 done")
        # From one question straight to another.
        watch.press("Undo")
        check.expect("undone", "0 of 6 done", "Tap to show answer")
        watch.pinch()
        check.expect("answer by pinch after undo", "Again", "Good")

    with font_scale(watch, LARGE_FONT):
        watch.launch()
        check.expect("large text decks", "Decks", "Japanese")
        watch.press("Spanish")
        check.expect("large text question", "Tap to show answer")
        check.tap_middle()
        check.expect("large text answer", "Again")

    print(f"frames: {OUT}")
    if check.failures:
        sys.exit(f"{len(check.failures)} failed: {', '.join(check.failures)}")


if __name__ == "__main__":
    main()
