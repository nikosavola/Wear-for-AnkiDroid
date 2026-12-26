"""What the emulator checks share."""

import sys
import time
from pathlib import Path

from watch import PKG, SETTLE_S, Watch

# The first start on a CI machine takes long.
WAIT_S = 40


class Check:
    """Compares screens with what they should show. The frames land in wear/build/<folder>/."""

    def __init__(self, watch: Watch, folder: str) -> None:
        self.watch = watch
        watch.require_emulator()
        # The charging screen opens over the app, and on a fresh emulator it already has.
        watch.shell("dumpsys battery unplug")
        watch.shell("input keyevent KEYCODE_WAKEUP; input keyevent KEYCODE_HOME")
        time.sleep(SETTLE_S)
        # A run that was cut short leaves it large.
        watch.shell("settings put system font_scale 1.0")
        self.out = Path(__file__).resolve().parent.parent / "wear/build" / folder
        self.failures: list[str] = []
        self.out.mkdir(parents=True, exist_ok=True)
        for old in self.out.glob("*.png"):
            old.unlink()

    def expect(self, step: str, *labels: str) -> None:
        """Wait until something on screen starts with each label, then keep a frame."""
        missing = list(labels)
        deadline = time.monotonic() + WAIT_S
        while missing and time.monotonic() < deadline:
            seen = [text for text, _, _ in self.watch.elements()]
            missing = [label for label in labels if not any(s.startswith(label) for s in seen)]
        number = len(list(self.out.glob("*.png")))
        frame = self.out / f"{number:02d}-{step.replace(' ', '-')}.png"
        frame.write_bytes(self.watch.adb("exec-out", "screencap", "-p"))
        self.report(step, f"no {missing}" if missing else None)

    def expect_ongoing(self, step: str, showing: bool) -> None:
        active = PKG in self.watch.shell("cmd notification list")
        self.report(step, None if active == showing else f"notification showing: {active}")

    def report(self, step: str, problem: str | None) -> None:
        print(f"FAIL {step}: {problem}" if problem else f"ok   {step}", flush=True)
        if problem:
            self.failures.append(step)

    def tap_middle(self) -> None:
        middle = self.watch.size() // 2
        # Above the centre, where neither the grades nor the hint are.
        self.watch.shell(f"input tap {middle} {middle * 9 // 10}")
        time.sleep(SETTLE_S)

    def finish(self) -> None:
        print(f"frames: {self.out}")
        if self.failures:
            sys.exit(f"{len(self.failures)} failed: {', '.join(self.failures)}")
