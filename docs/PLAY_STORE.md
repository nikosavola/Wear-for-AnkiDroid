# Play Store submission

The listing publishes both form factors from one package, `fi.nikosavola.wearforankidroid`: the
phone companion and the Wear OS app. Both bundles must carry the same upload key. This is the
order Play Console asks for things, with the answers for this app.

## Before creating the app

- Build the signed bundles and back up the upload key, as described in [RELEASING.md](RELEASING.md).
- Register the package name and the upload key's SHA-256 fingerprint for Android developer
  verification. The current upload key fingerprint is
  `04:92:A7:BE:3B:C1:21:1B:60:5C:D0:0F:19:DD:FC:6D:F2:84:D4:71:9A:72:09:9F:91:23:9B:DD:B4:DB:63:03`.
- The privacy policy is at
  <https://nikosavola.github.io/Wear-for-AnkiDroid/privacy.html>.

## Create the app and upload

1. Play Console: Create app. Name `Wear for AnkiDroid`, default language English (United States),
   type App, free. Accept the developer program policies and US export declarations.
2. Set the package name `fi.nikosavola.wearforankidroid`.
3. Under Form factors, add Wear OS. Phone is already present.
4. Create a release on the Internal testing track and upload both bundles. The version
   codes differ by design, see [RELEASING.md](RELEASING.md). Opt in to Play App Signing when prompted.
5. Fill the store listing and app content from the sections below, then promote the release.

## Store listing

| Field | Source |
| --- | --- |
| App name | `fastlane/metadata/android/en-US/title.txt` |
| Short description | `fastlane/metadata/android/en-US/short_description.txt` |
| Full description | `fastlane/metadata/android/en-US/full_description.txt` |
| App icon, 512 x 512 | `fastlane/metadata/android/en-US/images/icon.png` |
| Feature graphic, 1024 x 500 | `fastlane/metadata/android/en-US/images/featureGraphic.png` |
| Wear screenshots | `fastlane/metadata/android/en-US/images/wearScreenshots/` |
| Phone screenshots | `fastlane/metadata/android/en-US/images/phoneScreenshots/` |

Play requires at least two screenshots per form factor. The Wear ones are square, which Play asks
for on watches, and `scripts/capture-screenshots.sh` regenerates them. The phone ones are 1080 x 2160 JPEGs, regenerated with
`scripts/capture-phone-screenshots.sh` on a Pixel 7 emulator. Play caps screenshots at a 2:1 aspect
ratio and wants 24-bit images with no alpha channel.

## App content answers

- Category: Education. Tags: flashcards, study, languages.
- Privacy policy: the GitHub Pages URL above.
- Ads: No.
- Advertising ID: No.
- In-app purchases: No.
- App access: everything works without a login, and there is no paywall. The sign-in to a sync server
  is optional and for a server that the user runs, so say that in the instructions. The app needs the
  free AnkiDroid app, so tell reviewers to install AnkiDroid, complete its first-run setup, import the demo deck from
  <https://nikosavola.github.io/Wear-for-AnkiDroid/demo/wear-for-ankidroid-demo.apkg>, open Wear for
  AnkiDroid, grant the database permission, and tap Sync.
- Target audience: 13 and older. Flashcards are suitable for all ages, but selecting children
  would put the app under the Families policy for no benefit.
- Data safety: nothing goes to the developer, and there are no analytics or ads. With the phone,
  cards and grades only move between the user's phone and watch through the Wear OS Data Layer. Since
  1.2.0 the watch can also sign in to a sync server that the user runs, and sends the username, the
  password and the reviews there. Google calls any data that leaves the device collected, also when
  the developer never gets it. So decide on one answer before the release, and use it everywhere:
  - Collected, optional, for app functionality and not shared: user IDs, and other user-generated
    content for the reviews. This follows Google's definition to the letter.
  - Nothing collected. Many apps for self-hosted servers answer this, because no company receives
    the data.
  Don't claim "encrypted in transit", since a server at home can use plain http.
- Content rating: Utility, Productivity, Communication or Other. Answer No to violence, sexuality,
  language, controlled substances, gambling, user-generated content, ads and purchases. Expect an
  Everyone or PEGI 3 rating.
- Foreground service types: Data sync. The phone app's `SyncService` runs only while it reads the
  due cards from AnkiDroid and pushes them to the watch, posts a progress notification, and stops
  when the sync finishes. This declaration is required for the `dataSync` type on the App content
  page. The declaration form wants a video link: record one with
  `scripts/record-sync-video.py <phone serial> <watch serial>` against a real phone and paired
  watch over adb, then upload it to YouTube as unlisted. The script masks the notification shade
  down to this app's own row, but check the file before uploading. A phone emulator cannot run the
  sync because it has no Wear OS companion.
- Government app, financial features, health features, news app: No.
- Data deletion: not applicable, since there are no accounts. Clearing app storage or uninstalling
  removes buffered cards and grades, and the privacy policy says so.

## Review notes

- The watch app needs either the phone companion on the paired phone and AnkiDroid 2.24 or newer with
  a collection, or an account on a self-hosted Anki sync server.
- The phone app reads AnkiDroid through its public `ContentProvider` with the
  `com.ichi2.anki.permission.READ_WRITE_DATABASE` permission. It can't use the internet. Only the
  watch app has that permission, for a sync server.
- Every screen is dark. The watch app has a tile, a complication and, on Wear OS 7, a home-screen
  widget, so reviewers can check those surfaces without a phone.
- The description and the in-app About dialog both state that the app is unofficial and not
  affiliated with Anki Software, LLC or the AnkiDroid Open Source Team.

## After the first upload

Play notifies the account once the bundles pass the pre-publish checks. Reviews for a Wear OS app
check the watch build on a paired device, so the internal testing track should include a watch
tester. A production release needs the store listing, app content and data safety forms complete on
every form factor.
