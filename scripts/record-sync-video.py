#!/usr/bin/env python3
"""Record the Sync demo for the Play Console foreground service declaration.

Drives a real phone and a real paired watch over adb. The phone taps Sync and shows the SyncService
progress notification in the shade, then the watch opens the synced deck. Both screens are recorded
with scrcpy and composed side by side with ffmpeg.

The phone's notification shade lists every app's notifications, so the composed video never shows
the raw shade. While it is open only the rectangle of this app's own notification is kept and the
rest of the frame is black. The phone status bar is cropped out as well. Check the result by eye
before uploading it anywhere.

    scripts/record-sync-video.py <phone adb serial> <watch adb serial> [output.mp4]

The phone needs the phone app, AnkiDroid with a deck selected, and a paired watch with the watch
app. The watch flow only reads: it never grades a card.
"""

import argparse
import os
import pty
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "fi.nikosavola.wearforankidroid"
NOTIFICATION_TITLE = "Syncing cards to watch"
ROW_ID = "com.android.systemui:id/expandableNotificationRow"
STATUS_BAR_PX = 110
ROW_HOLD_S = 6.0
SYNC_TIMEOUT_S = 240
CANVAS = (1920, 1080)
BACKGROUND = "0x101418"
# The deck card speaks its counts, so its text is only in the content description.
START_REVIEW = r"(Start review|Continue \d+/\d+)"

ADB = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk")) / "platform-tools/adb"


def adb(serial: str, *args: str, check: bool = True) -> str:
    result = subprocess.run(
        [str(ADB), "-s", serial, *args], capture_output=True, text=True, check=check
    )
    return result.stdout


def shell(serial: str, command: str) -> str:
    return adb(serial, "shell", command)


def dump(serial: str) -> ET.Element:
    shell(serial, "uiautomator dump /sdcard/ui.xml >/dev/null 2>&1")
    return ET.fromstring(adb(serial, "exec-out", "cat", "/sdcard/ui.xml"))


def bounds(node: ET.Element) -> tuple[int, int, int, int]:
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "[0,0][0,0]")))
    return x1, y1, x2, y2


def center(box: tuple[int, int, int, int]) -> tuple[int, int]:
    return (box[0] + box[2]) // 2, (box[1] + box[3]) // 2


def tap(serial: str, x: int, y: int) -> None:
    shell(serial, f"input tap {x} {y}")


def wait_for_text(
    serial: str, pattern: str, seconds: float, attribute: str = "text"
) -> ET.Element | None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        root = dump(serial)
        for node in root.iter("node"):
            if re.match(pattern, node.get(attribute, "")):
                return node
        time.sleep(0.5)
    return None


def wait_for_sync_log(serial: str, since: str, seconds: float) -> str:
    """The service's final log line after `since`; the in-app status text disappears by itself."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        log = adb(serial, "logcat", "-d", "-T", since, "-s", "PhoneSyncService:I")
        for line in log.splitlines():
            match = re.search(r"PhoneSyncService: (Done.*|Sync .*)", line)
            if match:
                return match.group(1)
        time.sleep(0.5)
    return "timed out"


def sync_button(root: ET.Element) -> tuple[int, int, int, int]:
    """The extended FAB exposes no text; it is the last clickable drawn, above the deck rows."""
    boxes = [bounds(n) for n in root.iter("node") if n.get("clickable") == "true"]
    return boxes[-1]


def notification_row(root: ET.Element) -> tuple[int, int, int, int]:
    """Bounds of this app's notification row, found through its title."""
    for row in root.iter("node"):
        if row.get("resource-id") != ROW_ID:
            continue
        if any(n.get("text") == NOTIFICATION_TITLE for n in row.iter("node")):
            return bounds(row)
    raise RuntimeError("the sync notification is not in the shade")


def open_shade(serial: str) -> None:
    shell(serial, "cmd statusbar expand-notifications")


def close_shade(serial: str) -> None:
    shell(serial, "cmd statusbar collapse")


class Recorder:
    """A scrcpy recording of one device, with the host time scrcpy reported the recording began."""

    def __init__(self, serial: str, path: Path) -> None:
        self.path = path
        self._started = threading.Event()
        self.start = 0.0
        # A pty, because scrcpy block-buffers its log when piped and the start line arrives at exit.
        self._master, slave = pty.openpty()
        self.process = subprocess.Popen(
            [
                "scrcpy", "-s", serial, "--no-window", "--no-audio", "--no-control",
                "--max-fps", "30", "--video-bit-rate", "16M",
                "--record", str(path), "--record-format", "mkv",
            ],
            stdout=slave,
            stderr=slave,
        )
        os.close(slave)
        threading.Thread(target=self._watch_output, daemon=True).start()
        if not self._started.wait(30):
            raise RuntimeError("scrcpy did not start recording")

    def _watch_output(self) -> None:
        # The muxer buffers a static screen, so the file size cannot signal the start.
        seen = b""
        while True:
            try:
                chunk = os.read(self._master, 4096)
            except OSError:
                return
            if not chunk:
                return
            seen = (seen + chunk)[-512:]
            if b"Recording started" in seen and not self._started.is_set():
                self.start = time.monotonic()
                self._started.set()

    def stop(self) -> None:
        self.process.send_signal(signal.SIGINT)
        self.process.wait(timeout=30)
        os.close(self._master)


def keep_awake(serial: str, stop: threading.Event) -> None:
    """The watch sleeps within seconds; wake it from the side while it is being recorded."""
    while not stop.wait(3):
        shell(serial, "input keyevent KEYCODE_WAKEUP")


def watch_walk(watch: str) -> None:
    """Open the first deck, show its counts, then start the review to show the first card.

    Only reads: no card is graded, so nothing is written back to AnkiDroid.
    """
    for _ in range(4):
        root = dump(watch)
        if any(re.match(START_REVIEW, n.get("content-desc", "")) for n in root.iter("node")):
            break
        rows = [
            n for n in root.iter("node")
            if n.get("clickable") == "true"
            and not any(
                c.get("text") in {"Up", "Settings", "Learn new cards"} for c in n.iter("node")
            )
            and bounds(n)[3] - bounds(n)[1] > 60
        ]
        rows = [r for r in rows if 100 < bounds(r)[1] < 400] or rows
        if not rows:
            break
        tap(watch, *center(bounds(rows[0])))
        time.sleep(2.5)
    time.sleep(3)
    start = wait_for_text(watch, START_REVIEW, 5, attribute="content-desc")
    if start is not None:
        time.sleep(1.5)
        tap(watch, *center(bounds(start)))
    time.sleep(5)


def mask_filter(width: int, height: int, windows: list[dict]) -> str:
    """Phone filter chain: crop the status bar, black out the shade except this app's row."""
    visible_h = height - STATUS_BAR_PX
    raws = "".join(f"[raw{i}]" for i in range(len(windows)))
    chain = [
        f"[pin]split={1 + len(windows)}[full]{raws}",
        f"[full]crop={width}:{visible_h}:0:{STATUS_BAR_PX}[bar]",
    ]
    hide = "+".join(f"between(t,{w['hide'][0]:.2f},{w['hide'][1]:.2f})" for w in windows) or "0"
    chain.append(f"color=c=black:s={width}x{visible_h}:r=30[black]")
    chain.append(f"[black][bar]overlay=enable='not({hide})':shortest=1[base]")
    last = "base"
    for i, w in enumerate(windows):
        x1, y1, x2, y2 = w["row"]
        # The row is cropped from the raw frame, so it sits where it did on screen.
        chain.append(f"[raw{i}]crop={x2 - x1}:{y2 - y1}:{x1}:{y1}[row{i}]")
        chain.append(
            f"[{last}][row{i}]overlay={x1}:{y1 - STATUS_BAR_PX}:"
            f"enable='between(t,{w['show'][0]:.2f},{w['show'][1]:.2f})'[ov{i}]"
        )
        last = f"ov{i}"
    chain.append(f"[{last}]null[phone]")
    return ";".join(chain)


def probe_size(path: Path) -> tuple[int, int]:
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
         "stream=width,height", "-of", "csv=p=0", str(path)],
        capture_output=True, text=True, check=True,
    ).stdout.strip()
    w, h = out.split(",")
    return int(w), int(h)


def cut_filter(cuts: list[tuple[float, float]]) -> str:
    if not cuts:
        return ""
    drop = "+".join(f"between(t,{a:.2f},{b:.2f})" for a, b in cuts)
    return f"select='not({drop})',setpts=N/(30*TB),"


def compose(phone: Path, watch: Path, out: Path, offsets: tuple[float, float], windows: list[dict],
            length: float, cuts: list[tuple[float, float]]) -> None:
    pw, ph = probe_size(phone)
    visible_h = ph - STATUS_BAR_PX
    phone_h = 980
    watch_px = 640
    phone_w = round(pw * phone_h / visible_h)
    phone_x = 340
    watch_x = phone_x + phone_w + 140
    graph = ";".join(
        [
            # A static screen emits no frames, so seeking with -ss would drop the held picture.
            # Fill to a constant rate first and trim after.
            f"[0:v]fps=30,trim=start={offsets[0]:.3f},setpts=PTS-STARTPTS[pin]",
            mask_filter(pw, ph, windows),
            f"[phone]scale={phone_w}:{phone_h}[ps]",
            f"[1:v]fps=30,trim=start={offsets[1]:.3f},setpts=PTS-STARTPTS,"
            f"scale={watch_px}:{watch_px}:flags=lanczos[ws]",
            f"color=c={BACKGROUND}:s={CANVAS[0]}x{CANVAS[1]}:r=30[bg]",
            f"[bg][ps]overlay={phone_x}:{(CANVAS[1] - phone_h) // 2}:shortest=0[a]",
            f"[a][ws]overlay={watch_x}:{(CANVAS[1] - watch_px) // 2}:shortest=0[joined]",
            # Dead time while the shade is scrolled and dumped; the watch is idle then too.
            f"[joined]{cut_filter(cuts)}format=yuv420p[v]",
        ]
    )
    subprocess.run(
        ["ffmpeg", "-y", "-loglevel", "error",
         "-i", str(phone), "-i", str(watch),
         "-filter_complex", graph, "-map", "[v]", "-t", f"{length:.2f}",
         "-c:v", "libx264", "-preset", "slow", "-crf", "18", "-movflags", "+faststart", "-an",
         str(out)],
        check=True,
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("phone")
    parser.add_argument("watch")
    parser.add_argument("output", nargs="?", default="build/video/sync-demo.mp4")
    parser.add_argument(
        "--keep-raw", action="store_true",
        help="keep the unmasked recordings, which include the full notification shade",
    )
    args = parser.parse_args()
    phone, watch = args.phone, args.watch
    out = Path(args.output)
    out.parent.mkdir(parents=True, exist_ok=True)

    for tool in ("scrcpy", "ffmpeg", "ffprobe"):
        if subprocess.run(["which", tool], capture_output=True).returncode != 0:
            sys.exit(f"error: {tool} is not installed")

    work = Path(tempfile.mkdtemp(prefix="wfa-sync-video-"))
    stop_awake = threading.Event()
    recorders: list[Recorder] = []
    try:
        for serial in (phone, watch):
            shell(serial, "input keyevent KEYCODE_WAKEUP")
        shell(phone, f"am force-stop {PKG}")
        shell(phone, f"am start -n {PKG}/.phone.MainActivity")
        shell(watch, f"am force-stop {PKG}")
        shell(watch, f"am start -n {PKG}/{PKG}.wear.MainActivity")
        if wait_for_text(phone, r"Decks to sync", 30) is None:
            sys.exit("error: the phone deck list did not appear")
        threading.Thread(target=keep_awake, args=(watch, stop_awake), daemon=True).start()
        time.sleep(3)

        phone_rec = Recorder(phone, work / "phone.mkv")
        watch_rec = Recorder(watch, work / "watch.mkv")
        recorders = [phone_rec, watch_rec]
        origin = max(phone_rec.start, watch_rec.start)

        def now() -> float:
            return time.monotonic() - origin

        time.sleep(4)
        button = center(sync_button(dump(phone)))
        since = shell(phone, "date '+%m-%d %H:%M:%S.000'").strip()
        tap(phone, *button)
        outcome = wait_for_sync_log(phone, since, SYNC_TIMEOUT_S)
        if not outcome.startswith("Done"):
            raise RuntimeError(f"the sync did not finish cleanly: {outcome}")
        time.sleep(2)

        opened = now()
        open_shade(phone)
        time.sleep(1.0)
        row = None
        for _ in range(4):
            # The shade lists other apps first, so scroll until this app's row is on screen.
            shell(phone, "input swipe 500 1900 500 300 250")
            time.sleep(1.0)
            try:
                row = notification_row(dump(phone))
                break
            except RuntimeError:
                continue
        if row is None:
            raise RuntimeError("the sync notification never came into view")
        found = now()
        time.sleep(ROW_HOLD_S)
        closed = now()
        close_shade(phone)
        time.sleep(1.5)
        windows = [{
            "hide": (opened - 1.0, closed + 1.5),
            "show": (found, closed - 0.3),
            "row": row,
        }]

        time.sleep(1)
        watch_walk(watch)
        time.sleep(2)
        end = now()

        for rec in recorders:
            rec.stop()
        recorders = []
        offsets = (origin - phone_rec.start, origin - watch_rec.start)
        cuts = [
            (w["hide"][0] + 1.8, w["show"][0] - 0.8)
            for w in windows
            if w["show"][0] - 0.8 > w["hide"][0] + 1.8
        ]
        print(f"offsets {offsets}, windows {windows}, cuts {cuts}, end {end:.1f}")
        compose(phone_rec.path, watch_rec.path, out, offsets, windows, end, cuts)
        print(f"wrote {out} ({end:.0f} s)")
        return 0
    finally:
        if not args.keep_raw:
            shutil.rmtree(work, ignore_errors=True)
        stop_awake.set()
        for rec in recorders:
            rec.process.send_signal(signal.SIGINT)
        shell(watch, f"am force-stop {PKG}")
        shell(watch, f"am start -n {PKG}/{PKG}.wear.MainActivity")
        close_shade(phone)


if __name__ == "__main__":
    sys.exit(main())
