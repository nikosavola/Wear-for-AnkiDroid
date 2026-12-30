# /// script
# requires-python = ">=3.11"
# dependencies = ["anki==26.5"]
# ///
"""Another Anki client for the tests of :anki-collection, run by Anki's own library.

    anki-sync-client.py seed   <folder> <url>   make a collection and put it on an empty server
    anki-sync-client.py media  <folder> <url>   like seed, with pictures and sounds on some cards
    anki-sync-client.py occlusion <folder> <url>   like seed, with an image occlusion note
    anki-sync-client.py template  <folder> <url>   like seed, with notes that only name a file
    anki-sync-client.py add    <folder> <url>   sync, add one note, sync again
    anki-sync-client.py hours  <folder> <url>   sync, learn new cards after an hour and a day, sync again
    anki-sync-client.py reset  <folder> <url>   change the note types, which forces a full sync
    anki-sync-client.py wipe   <folder> <url>   put an empty collection on the server
    anki-sync-client.py dump   <folder> <url>   download and print cards and reviews as JSON

The user is "user", and the password "pass" or the one in SYNC_PASSWORD.
"""

import io
import json
import os
import struct
import sys
import time
import wave
import zlib
from pathlib import Path

from anki.collection import Collection
from anki.sync_pb2 import SyncCollectionResponse


def note(col: Collection, kind: str, deck: str, *fields: str) -> None:
    new = col.new_note(col.models.by_name(kind))
    for i, text in enumerate(fields):
        new.fields[i] = text
    col.add_note(new, col.decks.id(deck))


def full(col: Collection, auth, *, upload: bool) -> None:
    col.close_for_full_sync()
    col.full_upload_or_download(auth=auth, server_usn=None, upload=upload)
    col.reopen(after_full_sync=True)


def sync(col: Collection, auth) -> None:
    result = col.sync_collection(auth, sync_media=False)
    if result.required == SyncCollectionResponse.FULL_DOWNLOAD:
        full(col, auth, upload=False)
    elif result.required != SyncCollectionResponse.NO_CHANGES:
        sys.exit(f"unexpected sync state {result.required}")


def png(width: int, height: int, *, noise: bool = False) -> bytes:
    """A picture in one colour, or one that doesn't compress."""

    def chunk(kind: bytes, data: bytes) -> bytes:
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body))

    row = b"\x30\x90\xe0" * width
    rows = b"".join(b"\0" + (os.urandom(3 * width) if noise else row) for _ in range(height))
    header = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    parts = chunk(b"IHDR", header), chunk(b"IDAT", zlib.compress(rows)), chunk(b"IEND", b"")
    return b"\x89PNG\r\n\x1a\n" + b"".join(parts)


def wav(millis: int) -> bytes:
    """A quiet hum."""
    rate = 8000
    file = io.BytesIO()
    with wave.open(file, "wb") as sound:
        sound.setnchannels(1)
        sound.setsampwidth(1)
        sound.setframerate(rate)
        sound.writeframes(bytes(128 + i // 20 % 2 * 8 for i in range(rate * millis // 1000)))
    return file.getvalue()


def add_media(col: Collection, auth) -> None:
    col.media.write_data("map.png", png(300, 200))
    col.media.write_data("iso k\u00e4rki & 50%.png", png(1200, 900))
    for i in range(3):
        col.media.write_data(f"photo {i}.png", png(700, 700, noise=True))
    note(col, "Basic", "Geography", '<img src="map.png">', "Finland")
    note(col, "Basic", "Geography", "The tip", 'Here:<br><img src="iso k\u00e4rki &amp; 50%.png">')
    note(col, "Basic", "Geography", "Gone", '<img src="gone.png"> and <img src="map.png">')
    for i in range(3):
        note(col, "Basic", "Geography", f"Photo {i}", f"<img src='photo {i}.png'>")
    col.media.write_data("cat & dog.wav", wav(400))
    col.media.write_data("100%25.wav", wav(300))
    note(col, "Basic", "Listening", "[sound:cat &amp; dog.wav]", "cat, dog [sound:100%25.wav]")
    note(col, "Basic", "Listening", "Silent [sound:gone.mp3]", "[sound:clip.mp4]")
    sync_media(col, auth)


def add_occlusion(col: Collection, auth) -> None:
    col.add_image_occlusion_notetype()
    col.media.write_data("heart.png", png(300, 200))
    covers = [
        "{{c1::image-occlusion:rect:left=.1:top=.1:width=.35:height=.8:oi=1}}",
        "{{c2::image-occlusion:rect:left=.55:top=.1:width=.35:height=.8:oi=1}}",
    ]
    picture = '<img src="heart.png">'
    note(col, "Image Occlusion", "Anatomy", "".join(covers), picture, "The heart", "Chambers")
    sync_media(col, auth)


def add_template_media(col: Collection) -> None:
    fronts = {
        "Picture": '{{#File_1}}<img src="{{File_1}}">{{/File_1}}',
        "Sound": r"[sound:{{edit:My \file*}}]",
        "Logo": '<img src="_logo.png">',
    }
    for name, front in fronts.items():
        model = col.models.new(name)
        for field in ("Word", r"My \file*" if name == "Sound" else "File_1"):
            col.models.add_field(model, col.models.new_field(field))
        template = col.models.new_template("Card 1")
        template["qfmt"] = "{{Word}}" + front
        template["afmt"] = "{{FrontSide}}<hr id=answer>Answer"
        col.models.add_template(model, template)
        col.models.add_dict(model)
    note(col, "Picture", "Geography", "Finland", "map.png")
    note(col, "Picture", "Geography", "Atlantis", "")
    note(col, "Sound", "Listening", "Dog", "dog.wav")
    note(col, "Logo", "Listening", "Cat", "cat.wav")


def sync_media(col: Collection, auth) -> None:
    col.sync_media(auth)
    while col.media_sync_status().active:
        time.sleep(0.05)


def main() -> None:
    command, folder, url = sys.argv[1:]
    Path(folder).mkdir(parents=True, exist_ok=True)
    col = Collection(str(Path(folder) / "collection.anki2"))
    auth = col.sync_login("user", os.environ.get("SYNC_PASSWORD", "pass"), url)
    if command in ("seed", "media", "occlusion", "template"):
        for i in range(1, 6):
            note(col, "Basic", "Languages::Japanese", f"front {i}", f"back {i}")
        note(col, "Cloze", "Science", "Water is {{c1::H2O}}")
        if command == "media":
            add_media(col, auth)
        elif command == "occlusion":
            add_occlusion(col, auth)
        elif command == "template":
            add_template_media(col)
        full(col, auth, upload=True)
    elif command == "wipe":
        full(col, auth, upload=True)
    elif command == "add":
        sync(col, auth)
        # Anki sees no change in one made in the same millisecond as the sync.
        time.sleep(0.01)
        note(col, "Basic", "Languages::Japanese", "front added", "back added")
        sync(col, auth)
    elif command == "hours":
        sync(col, auth)
        time.sleep(0.01)
        for config in col.decks.all_config():
            config["new"]["delays"] = [60.0, 1440.0]
            col.decks.update_config(config)
        sync(col, auth)
    elif command == "reset":
        sync(col, auth)
        model = col.models.by_name("Basic")
        col.models.add_field(model, col.models.new_field("Extra"))
        col.models.update_dict(model)
        full(col, auth, upload=True)
    elif command == "dump":
        full(col, auth, upload=False)
        cards = col.db.all("select id, type, queue, reps, ivl from cards order by id")
        reviews = col.db.all("select id, cid, ease, time from revlog order by id")
        print(json.dumps({"cards": cards, "reviews": reviews}))
    else:
        sys.exit(__doc__)
    col.close()


if __name__ == "__main__":
    main()
