#!/usr/bin/env python3
# /// script
# requires-python = ">=3.11"
# dependencies = ["anki==26.5"]
# ///
"""Run Anki's own sync server with a few sample cards, to try the watch app against.

    uv run scripts/anki_server.py [--lan] [--port 8080]

An emulator reaches it at http://10.0.2.2:<port>. With --lan, watches on the same network reach it
too. The user is "user" and the password "pass". Everything is gone once it stops.
"""

import argparse
import json
import os
import signal
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import Self

CLIENT = Path(__file__).resolve().parent / "anki-sync-client.py"
START_S = 15


class AnkiServer:
    def __init__(self, port: int, *, lan: bool = False) -> None:
        self.port = port
        self.host = "0.0.0.0" if lan else "127.0.0.1"
        self.url = f"http://127.0.0.1:{port}/"
        self.temp = tempfile.TemporaryDirectory(prefix="anki-server-")
        self.folder = Path(self.temp.name)
        self.process: subprocess.Popen[bytes] | None = None

    def __enter__(self) -> Self:
        with socket.socket() as probe:
            if probe.connect_ex(("127.0.0.1", self.port)) == 0:
                sys.exit(f"port {self.port} is in use, pick another with --port")
        # Otherwise the server outlives a script that is told to stop.
        signal.signal(signal.SIGTERM, lambda *_: sys.exit())
        self.process = subprocess.Popen(
            [sys.executable, "-m", "anki.syncserver"],
            env=os.environ
            | {
                "SYNC_USER1": "user:pass",
                "SYNC_BASE": str(self.folder / "server"),
                "SYNC_HOST": self.host,
                "SYNC_PORT": str(self.port),
            },
        )
        deadline = time.monotonic() + START_S
        while time.monotonic() < deadline and self.process.poll() is None:
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", self.port)) == 0:
                    return self
            time.sleep(0.1)
        self.__exit__()
        sys.exit("the sync server did not start")

    def __exit__(self, *_: object) -> None:
        if self.process:
            self.process.kill()
            self.process.wait()
        self.temp.cleanup()

    def client(self, command: str, name: str = "desktop") -> str:
        """Run a command of anki-sync-client.py as the client that lives in `name`."""
        args = [sys.executable, str(CLIENT), command, str(self.folder / name), self.url]
        return subprocess.run(args, capture_output=True, text=True, check=True).stdout

    def dump(self) -> dict[str, list[list[int]]]:
        """What a client that starts from nothing gets."""
        output = self.client("dump", f"fresh-{time.monotonic_ns()}")
        return json.loads(next(line for line in output.splitlines() if line.startswith("{")))


def lan_address() -> str:
    # Connecting a datagram socket sends nothing. It only picks the network.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.connect(("192.0.2.1", 9))
        return probe.getsockname()[0]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--lan", action="store_true", help="also serve the local network")
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    with AnkiServer(args.port, lan=args.lan) as server:
        server.client("media")
        host = lan_address() if args.lan else "10.0.2.2"
        print(f"\nServer address: {host}:{args.port}\nUsername: user\nPassword: pass")
        print("\nEnter shows the reviews it has. Ctrl-C stops it.", flush=True)
        try:
            for _ in sys.stdin:
                print(f"{len(server.dump()['reviews'])} reviews", flush=True)
            server.process.wait()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
