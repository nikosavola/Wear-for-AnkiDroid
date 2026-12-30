<p align="center">
  <img src="docs/branding/icon.svg" width="120" alt="Wear for AnkiDroid">
</p>

# Wear for AnkiDroid

[![CI](https://github.com/nikosavola/Wear-for-AnkiDroid/actions/workflows/ci.yml/badge.svg)](https://github.com/nikosavola/Wear-for-AnkiDroid/actions/workflows/ci.yml)
[![CodeQL](https://github.com/nikosavola/Wear-for-AnkiDroid/actions/workflows/codeql.yml/badge.svg)](https://github.com/nikosavola/Wear-for-AnkiDroid/actions/workflows/codeql.yml)
[![License](https://img.shields.io/github/license/nikosavola/Wear-for-AnkiDroid)](LICENSE)

Review your [AnkiDroid](https://github.com/ankidroid/Anki-Android) decks on a Wear OS watch, also
when the phone is out of reach. Your grades go back into AnkiDroid, which keeps the schedule.

[![Get it on Google Play](https://img.shields.io/badge/Google_Play-Get_it_now-34A853?style=for-the-badge&logo=googleplay&logoColor=white)](https://play.google.com/store/apps/details?id=fi.nikosavola.wearforankidroid)

| Decks | Question | Answer and grades | Session end | Settings |
| --- | --- | --- | --- | --- |
| ![Deck list on the watch](docs/screenshots/decks.webp) | ![A question](docs/screenshots/question.webp) | ![An answer with four grade buttons](docs/screenshots/answer.webp) | ![The recap after a deck](docs/screenshots/finished.webp) | ![Settings on the watch](docs/screenshots/settings.webp) |

This is an unofficial companion, not affiliated with or endorsed by Anki Software, LLC or the
AnkiDroid Open Source Team. Anki and the Anki logo are trademarks of Anki Software, LLC. AnkiDroid
is a trademark of the AnkiDroid Open Source Team.

## Features

- About a week of reviews without the phone. The watch gets the cards of the coming days and builds
  each day's queue itself.
- The intervals you know from Anki, for both FSRS and SM-2. The watch schedules with Anki's own
  code and your decks' options, and is checked against recordings of the real Anki.
- Undo, typed answers, cloze, furigana, and cards read aloud.
- Review with one hand on watches with hand gestures and Wear OS 7, such as the Pixel Watch 3. A
  double pinch shows the answer, and a second one grades it Good.
- Pictures, MathJax and styled cards. The phone draws those, because watches have no browser
  engine. With a sync server the watch shows pictures by itself, image occlusion too, and plays the
  recordings on your cards when they are read aloud.
- No phone needed with your own
  [Anki sync server](https://docs.ankiweb.net/manual/sync-server): sign in on the watch, and it keeps
  the whole collection and syncs it with the server.
- A tile, a watch face complication and, from Wear OS 7 on, a widget with the cards due.
- Large text and TalkBack.

## Getting started

You need:

- a watch with Wear OS 3 or newer
- an Android phone paired with it, with Android 8 or newer and [AnkiDroid](https://ankidroid.org) 2.24
  or newer. With your own sync server, the watch needs no phone.

Then:

1. Install [Wear for AnkiDroid](https://play.google.com/store/apps/details?id=fi.nikosavola.wearforankidroid)
   on the phone and open it. It leads you through the rest: access to your AnkiDroid cards, the app
   on the watch and the first sync.
2. Open the app on the watch and tap a deck.

Without a phone, open the watch app's settings and sign in to your sync server instead. AnkiWeb only
allows the official apps.

After that, decks sync by themselves every few hours, and your grades go back soon after you stop
reviewing. To try the app without changing anything in AnkiDroid, turn on read-only mode in the
phone app's settings.

## Privacy

Your cards and grades only travel between your own phone and watch, or between the watch and your own
Anki sync server if you sign in to one. The apps have no analytics and send nothing to the developer.
AnkiDroid's own sync with AnkiWeb is separate and set up there. See the [privacy policy](https://nikosavola.github.io/Wear-for-AnkiDroid/privacy.html).

## Structure

```mermaid
flowchart LR
    subgraph Phone
        AD["AnkiDroid"] <-->|ContentProvider| Bridge["phone/"]
    end
    subgraph Watch
        UI["wear/"] <--> Core["core/<br>queue, scheduling, SQLite"]
    end
    Bridge <-->|"Wear OS Data Layer<br>cards, pictures, grades"| UI
```

| Folder | Contents |
| --- | --- |
| `core/` | Rust library in both apps: the review session, the day's queue, scheduling, the offline database, card HTML and the messages between phone and watch. Kotlin calls it through UniFFI. |
| `core/vendor/anki/` | The scheduler files of Anki, unchanged. |
| `phone/` | Phone app: reads cards from AnkiDroid, draws the ones the watch can't, writes grades back. |
| `wear/` | Watch app: screens, tile, complication and widget, in Compose. |
| `ankidroid-provider/` | Kotlin library for AnkiDroid's ContentProvider, also [for other apps](#library-for-other-apps). |
| `anki-collection/` | A whole Anki collection on the watch, with Anki's own engine. |
| `ui-testing/` | Screen checks and task tests for both apps. |
| `sync-testing/` | Anki's own sync server for the unit tests of `wear/` and `anki-collection/`. |
| `architecture/` | Tests that keep the two apps and their layers in step. |

[AGENTS.md](AGENTS.md) describes the design in depth, for people as well as agents.

## Development

You need JDK 27, the Android SDK with NDK 30, and Rust with the Android targets.
[CONTRIBUTING.md](.github/CONTRIBUTING.md) has the exact versions and the set-up of the emulators.
[`just`](https://just.systems) lists the common tasks:

```bash
just assemble   # both debug APKs
just test       # the unit tests of the apps, on the computer
just rust-test  # the tests of the core
just sweep      # every screen, checked and saved as pictures
just lint       # formatting and static analysis
```

[docs/RELEASING.md](docs/RELEASING.md) covers releases and
[docs/PLAY_STORE.md](docs/PLAY_STORE.md) the store listing. Please report security problems as
described in [SECURITY.md](.github/SECURITY.md) and not in a public issue.

## Library for other apps

`ankidroid-provider` gives an app access to AnkiDroid: decks with their due counts and options,
AnkiDroid's review queue, card searches and scheduler states, and a way to answer cards that checks
whether each answer was taken. It only depends on the Kotlin standard library. Its calls block, so
make them off the main thread. Your app also needs the permission
`com.ichi2.anki.permission.READ_WRITE_DATABASE`.

Each `vX.Y.Z` tag publishes `fi.nikosavola:ankidroid-provider:X.Y.Z` to GitHub Packages. Reading
from GitHub Packages needs a classic personal access token with `read:packages`, even for public
packages:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
  repositories {
    maven {
      url = uri("https://maven.pkg.github.com/nikosavola/Wear-for-AnkiDroid")
      credentials {
        username = System.getenv("GITHUB_ACTOR")
        password = System.getenv("GITHUB_TOKEN")
      }
    }
  }
}

// build.gradle.kts
dependencies { implementation("fi.nikosavola:ankidroid-provider:X.Y.Z") }
```

The same tags also build on [JitPack](https://jitpack.io), which needs no token: add
`maven("https://jitpack.io")` and depend on
`com.github.nikosavola.Wear-for-AnkiDroid:ankidroid-provider:vX.Y.Z`.

## License

AGPL-3.0-or-later, as Anki itself, see [LICENSE](LICENSE). Two parts differ:

- `ankidroid-provider/` is LGPL-3.0-or-later, as AnkiDroid's own API library, so apps of any license
  can use it. See [COPYING.LESSER](ankidroid-provider/COPYING.LESSER).
- The phone app contains [MathJax](https://www.mathjax.org/) 3.2.2 under Apache-2.0, see
  [its license](phone/src/main/assets/mathjax/LICENSE).

`core/vendor/anki/` holds files from Anki's `rslib`, Copyright Ankitects Pty Ltd and contributors.
The launcher icon is original artwork.
