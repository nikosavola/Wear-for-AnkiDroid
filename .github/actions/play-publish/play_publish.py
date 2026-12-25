#!/usr/bin/env python3
"""Release app bundles on Google Play, or promote released ones to another track.

    export PLAY_ACCESS_TOKEN=<token with the androidpublisher scope>
    play_publish.py --package <id> --name 1.2.0 internal=phone.aab wear:internal=wear.aab
    play_publish.py --package <id> --name 1.2.0 --promote internal=production wear:internal=wear:production

Everything goes into one edit, which Play applies as a whole. Release notes come from
<metadata>/<locale>/changelogs/<versionCode>.txt.
"""

import argparse
import json
import os
import sys
from collections.abc import Iterator
from contextlib import contextmanager, suppress
from dataclasses import dataclass
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

HOST = "https://androidpublisher.googleapis.com"
MAX_NOTES = 500
# Play answers a bundle upload only after processing it.
TIMEOUT_S = 600


class PlayError(Exception):
    pass


@dataclass(slots=True, kw_only=True)
class Play:
    package: str
    token: str
    host: str = HOST

    def call(
        self,
        method: str,
        path: str,
        *,
        body: dict | None = None,
        bundle: Path | None = None,
        **query: str,
    ) -> dict:
        prefix = "/upload" if bundle else ""
        url = f"{self.host}{prefix}/androidpublisher/v3/applications/{self.package}/{path}"
        if query:
            url += f"?{urlencode(query)}"
        if bundle:
            data, content_type = bundle.read_bytes(), "application/octet-stream"
        else:
            data = None if body is None else json.dumps(body).encode()
            content_type = "application/json"
        request = Request(url, data=data, method=method)
        request.add_header("Authorization", f"Bearer {self.token}")
        request.add_header("Content-Type", content_type)
        if data is None and method == "POST":
            request.add_header("Content-Length", "0")
        try:
            with urlopen(request, timeout=TIMEOUT_S) as response:
                return json.loads(response.read() or b"{}")
        except HTTPError as error:
            raise PlayError(f"{method} {path}: {error.code} {_message(error)}") from error
        except (URLError, TimeoutError) as error:
            raise PlayError(f"{method} {path}: {error}") from error

    @contextmanager
    def edit(self) -> Iterator[str]:
        """An edit that is discarded unless it was committed."""
        edit = f"edits/{self.call('POST', 'edits', body={})['id']}"
        try:
            yield edit
        finally:
            # Play has already dropped a committed edit, and an abandoned one expires by itself.
            with suppress(PlayError):
                self.call("DELETE", edit)


def _message(error: HTTPError) -> str:
    with error:
        text = error.read().decode(errors="replace")
    try:
        return json.loads(text)["error"]["message"]
    except (ValueError, KeyError, TypeError):
        return text[:500]


def release_notes(metadata: Path, version_code: int) -> list[dict[str, str]]:
    notes = []
    for file in sorted(metadata.glob(f"*/changelogs/{version_code}.txt")):
        text = file.read_text(encoding="utf-8").strip()
        if not text or len(text) > MAX_NOTES:
            raise PlayError(f"{file} has {len(text)} characters, Play takes 1 to {MAX_NOTES}")
        notes.append({"language": file.parent.parent.name, "text": text})
    if not notes:
        raise PlayError(f"no release notes at {metadata}/<locale>/changelogs/{version_code}.txt")
    return notes


def print_tracks(play: Play, edit: str) -> None:
    print("On Play now:")
    for track in play.call("GET", f"{edit}/tracks").get("tracks", []):
        releases = [
            f"{release.get('name', 'unnamed')} ({', '.join(release.get('versionCodes', []))}) "
            f"{release['status']}"
            for release in track.get("releases", [])
        ]
        print(f"  {track['track']}: {'; '.join(releases) or 'empty'}")


def upload(play: Play, edit: str, bundle: Path, metadata: Path) -> dict:
    uploaded = play.call("POST", f"{edit}/bundles", bundle=bundle, uploadType="media")
    code = uploaded["versionCode"]
    return {"versionCodes": [str(code)], "releaseNotes": release_notes(metadata, code)}


def released(play: Play, edit: str, track: str, name: str) -> dict:
    """What to put on another track to promote the release called name from this one."""
    for release in play.call("GET", f"{edit}/{_track(track)}").get("releases", []):
        if release.get("name") == name and release["status"] == "completed":
            return {key: release[key] for key in ("versionCodes", "releaseNotes") if key in release}
    raise PlayError(f"{track} has no finished release called {name}")


def _track(track: str) -> str:
    return f"tracks/{quote(track, safe='')}"


def publish(
    play: Play,
    name: str,
    pairs: list[tuple[str, str]],
    metadata: Path,
    *,
    promote: bool = False,
    dry_run: bool = False,
    hold_for_review: bool = False,
) -> None:
    """Each pair is a track and a bundle for it, or with promote the tracks to go from and to."""
    if not pairs and not dry_run:
        raise PlayError("nothing to release")
    with play.edit() as edit:
        print_tracks(play, edit)
        for left, right in pairs:
            if promote:
                track, release = right, released(play, edit, left, name)
            else:
                track, release = left, upload(play, edit, Path(right), metadata)
            release |= {"name": name, "status": "completed"}
            play.call(
                "PUT", f"{edit}/{_track(track)}", body={"track": track, "releases": [release]}
            )
            print(
                f"{track}: {name} ({', '.join(release['versionCodes'])}) from {left if promote else right}"
            )
        if dry_run:
            if pairs:
                play.call("POST", f"{edit}:validate")
            print("Dry run passed, nothing was published")
            return
        # Play would otherwise cancel a review that is under way and start over.
        query = {"changesInReviewBehavior": "ERROR_IF_IN_REVIEW"}
        if hold_for_review:
            query["changesNotSentForReview"] = "true"
        play.call("POST", f"{edit}:commit", **query)
    print("Held in Play Console" if hold_for_review else "Handed to Google Play")


def pair(text: str) -> tuple[str, str]:
    left, separator, right = text.strip().partition("=")
    if not (left and separator and right):
        raise argparse.ArgumentTypeError(f"'{text}' is not of the form a=b")
    return left, right


def main() -> int:
    parser = argparse.ArgumentParser(description="Release or promote bundles on Google Play.")
    parser.add_argument("pairs", nargs="*", type=pair, metavar="track=bundle.aab")
    parser.add_argument("--package", required=True)
    parser.add_argument("--name", default="", help="release name, the version")
    parser.add_argument("--promote", action="store_true", help="the pairs are from-track=to-track")
    parser.add_argument("--metadata", type=Path, default=Path("fastlane/metadata/android"))
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--hold-for-review", action="store_true")
    args = parser.parse_args()
    try:
        if not (token := os.environ.get("PLAY_ACCESS_TOKEN")):
            raise PlayError("PLAY_ACCESS_TOKEN is not set")
        publish(
            Play(package=args.package, token=token),
            args.name,
            args.pairs,
            args.metadata,
            promote=args.promote,
            dry_run=args.dry_run,
            hold_for_review=args.hold_for_review,
        )
    except PlayError as error:
        prefix = "::error::" if "GITHUB_ACTIONS" in os.environ else "error: "
        print(f"{prefix}{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
