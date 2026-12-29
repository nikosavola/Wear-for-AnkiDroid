# /// script
# requires-python = ">=3.11"
# dependencies = ["anki==26.5"]
# ///
"""Another Anki client for the tests of :anki-collection, run by Anki's own library.

    anki-sync-client.py seed   <folder> <url>   make a collection and put it on an empty server
    anki-sync-client.py add    <folder> <url>   sync, add one note, sync again
    anki-sync-client.py hours  <folder> <url>   sync, make every learning step an hour, sync again
    anki-sync-client.py reset  <folder> <url>   change the note types, which forces a full sync
    anki-sync-client.py wipe   <folder> <url>   put an empty collection on the server
    anki-sync-client.py dump   <folder> <url>   download and print cards and reviews as JSON

The user is "user" and the password "pass".
"""

import json
import sys
import time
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


def main() -> None:
    command, folder, url = sys.argv[1:]
    Path(folder).mkdir(parents=True, exist_ok=True)
    col = Collection(str(Path(folder) / "collection.anki2"))
    auth = col.sync_login("user", "pass", url)
    if command == "seed":
        for i in range(1, 6):
            note(col, "Basic", "Languages::Japanese", f"front {i}", f"back {i}")
        note(col, "Cloze", "Science", "Water is {{c1::H2O}}")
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
            config["new"]["delays"] = [60.0, 60.0]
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
