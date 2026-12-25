"""Runs the publisher against a stand-in for the Play Developer API."""

import contextlib
import io
import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import unquote

from play_publish import Play, PlayError, publish

APP = "/androidpublisher/v3/applications/app.id/edits"


class FakePlay(BaseHTTPRequestHandler):
    def answer(self) -> None:
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        path = unquote(self.path)
        self.server.calls.append((self.command, path, body))
        status, reply = 200, {}
        if self.headers["Authorization"] != "Bearer token":
            status, reply = 401, {"error": {"message": "bad token"}}
        elif self.server.refuse and self.server.refuse in path:
            status, reply = 400, {"error": {"message": "refused by Play"}}
        elif path == APP:
            reply = {"id": "7"}
        elif path.endswith("/bundles?uploadType=media"):
            reply = {"versionCode": int(body)}
        elif path.endswith("/tracks"):
            reply = {"tracks": [{"track": t, "releases": r} for t, r in self.server.tracks.items()]}
        elif self.command == "GET":
            reply = {"releases": self.server.tracks[path.rpartition("/")[2]]}
        self.send_response(status)
        self.end_headers()
        self.wfile.write(json.dumps(reply).encode())

    do_GET = do_POST = do_PUT = do_DELETE = answer

    def log_message(self, *_: object) -> None:
        pass


class PublishTest(unittest.TestCase):
    def setUp(self) -> None:
        self.server = HTTPServer(("127.0.0.1", 0), FakePlay)
        self.server.calls, self.server.refuse = [], None
        self.server.tracks = {
            track: [
                {
                    "name": "1.2.0",
                    "versionCodes": [code],
                    "status": "completed",
                    "releaseNotes": [{"language": "en-US", "text": f"News in {code}"}],
                }
            ]
            for track, code in (("internal", "90"), ("wear:internal", "91"))
        } | {"production": []}
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.play = Play(
            package="app.id", token="token", host=f"http://127.0.0.1:{self.server.server_port}"
        )
        # The stand-in reads the version code from the bundle's content.
        self.bundles = []
        for track, code in (("internal", 90), ("wear:internal", 91)):
            bundle = self.root / f"{code}.aab"
            bundle.write_text(str(code))
            self.bundles.append((track, str(bundle)))
            self.write_notes(code, f"News in {code}")

    def write_notes(self, code: int, text: str) -> None:
        file = self.root / f"en-US/changelogs/{code}.txt"
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def publish(self, pairs: list[tuple[str, str]] | None = None, **options: bool) -> str:
        with contextlib.redirect_stdout(io.StringIO()) as output:
            pairs = self.bundles if pairs is None else pairs
            publish(self.play, "1.2.0", pairs, self.root, **options)
        return output.getvalue()

    def promote(self) -> str:
        return self.publish(
            [("internal", "production"), ("wear:internal", "wear:production")], promote=True
        )

    def paths(self, method: str) -> list[str]:
        return [path for verb, path, _ in self.server.calls if verb == method]

    def commits(self) -> list[str]:
        return [path for path in self.paths("POST") if ":commit" in path]

    def assert_released(self, *tracks: str) -> None:
        """Each track got its version in one commit that leaves a running review alone."""
        updates = [json.loads(body) for verb, _, body in self.server.calls if verb == "PUT"]
        expected = [
            {
                "track": track,
                "releases": [
                    {
                        "name": "1.2.0",
                        "versionCodes": [code],
                        "status": "completed",
                        "releaseNotes": [{"language": "en-US", "text": f"News in {code}"}],
                    }
                ],
            }
            for track, code in zip(tracks, ("90", "91"), strict=True)
        ]
        self.assertEqual(expected, updates)
        self.assertEqual(
            [f"{APP}/7:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW"], self.commits()
        )

    def test_both_bundles_go_out_in_one_commit(self) -> None:
        self.publish()
        self.assert_released("internal", "wear:internal")

    def test_promoting_reuses_the_tested_bundles(self) -> None:
        self.promote()
        self.assert_released("production", "wear:production")
        self.assertEqual([], [path for path in self.paths("POST") if "/bundles" in path])

    def test_only_the_named_and_finished_release_is_promoted(self) -> None:
        good = self.server.tracks["wear:internal"][0]
        for releases in ([], [good | {"name": "1.1.0"}], [good | {"status": "draft"}]):
            with self.subTest(releases):
                self.server.tracks["wear:internal"] = releases
                with self.assertRaisesRegex(PlayError, "wear:internal has no finished release"):
                    self.promote()
        self.assertEqual([], self.commits())

    def test_a_dry_run_is_validated_and_discarded(self) -> None:
        self.publish(dry_run=True)
        self.assertIn(f"{APP}/7:validate", self.paths("POST"))
        self.assertEqual([], self.commits())
        self.assertEqual([f"{APP}/7"], self.paths("DELETE"))

    def test_a_dry_run_without_bundles_shows_what_is_live(self) -> None:
        output = self.publish([], dry_run=True)
        self.assertIn("wear:internal: 1.2.0 (91) completed", output)
        self.assertIn("production: empty", output)
        self.assertEqual([APP], self.paths("POST"))

    def test_releasing_nothing_is_an_error(self) -> None:
        with self.assertRaisesRegex(PlayError, "nothing to release"):
            self.publish([])

    def test_missing_or_long_notes_stop_the_release(self) -> None:
        self.write_notes(91, "x" * 501)
        with self.assertRaisesRegex(PlayError, "501 characters"):
            self.publish()
        (self.root / "en-US/changelogs/91.txt").unlink()
        with self.assertRaisesRegex(PlayError, "no release notes"):
            self.publish()
        self.assertEqual([], self.commits())

    def test_a_refused_commit_reports_the_reason_and_drops_the_edit(self) -> None:
        self.server.refuse = ":commit"
        with self.assertRaisesRegex(PlayError, "400 refused by Play"):
            self.publish()
        self.assertEqual([f"{APP}/7"], self.paths("DELETE"))

    def test_held_changes_are_not_sent_for_review(self) -> None:
        self.publish(hold_for_review=True)
        self.assertIn("changesNotSentForReview=true", self.commits()[0])


if __name__ == "__main__":
    unittest.main()
