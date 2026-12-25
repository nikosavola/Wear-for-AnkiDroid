# Releasing

Two things can ship from this repository: the `ankidroid-provider` library and the two app APKs.

## Provider library

`.github/workflows/publish.yml` publishes `fi.nikosavola:ankidroid-provider` to this repository's
GitHub Packages registry on any `v*` tag. It runs the library's unit tests before publishing, and
takes the artifact version from the tag without the leading `v`. The tag comes from publishing a
release, see [Cutting a release](#cutting-a-release).

GitHub Packages never allows an existing version to be overwritten. If a publish fails halfway,
delete that version from the package page, then run the workflow manually with the `version` input
set to the same tag.

The same tag builds on [JitPack](https://jitpack.io) on demand, without a token, now that the
repository is public. The README's dependency snippet shows the coordinates.

No `v*` tag has been pushed yet, so the version in the README is still the next one to cut.

## App bundles

Both apps ship in one Play listing with two form factors, share the application id, and are signed
with one upload key. The key is local-only: `wearforankidroid-upload.jks` at the repository root,
with its passwords in `keystore.properties`. `.gitignore` excludes both. `signingConfigs` in each
module reads that file when it exists and leaves release builds unsigned otherwise, which is why CI
still builds unsigned APKs as an R8 check.

1. Generate the key once, if it does not exist yet:

   ```bash
   keytool -genkeypair -keystore wearforankidroid-upload.jks -alias wearforankidroid \
     -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Write `keystore.properties`:

   ```properties
   storeFile=wearforankidroid-upload.jks
   storePassword=<password>
   keyAlias=wearforankidroid
   keyPassword=<password>
   ```

3. Back up the keystore and its password somewhere outside this machine. Play App Signing lets you
   reset a lost upload key, but the backup saves the support round-trip.

4. Build and sign both bundles:

   ```bash
   ./gradlew :phone:bundleRelease :wear:bundleRelease
   ```

   Outputs are `phone/build/outputs/bundle/release/phone-release.aab` and
   `wear/build/outputs/bundle/release/wear-release.aab`.

5. Check that both bundles carry the same certificate, which Play requires for one listing:

   ```bash
   keytool -printcert -jarfile phone/build/outputs/bundle/release/phone-release.aab | grep SHA256
   keytool -printcert -jarfile wear/build/outputs/bundle/release/wear-release.aab | grep SHA256
   ```

6. For the first upload, add both bundles in Play Console by hand and opt in to Play App Signing.
   Play's API only takes over after that.
   The upload key's SHA-256 fingerprint is needed for Android developer verification as well as
   Play App Signing. Registering the application id and fingerprint does not require a public
   listing.

`.github/workflows/release.yml` does all of this for a release, see below. It also checks that both
apps have the same `versionName`, that the version codes follow the `release * 10 + form factor`
scheme, and that all four artifacts carry the same certificate.

The workflow reads the upload key from repository secrets:

- `ANDROID_KEYSTORE_BASE64`, the base64 of the `.jks`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

Set or rotate them with `gh secret set NAME < file`, which keeps the values out of shell history.

## Cutting a release

Every channel gets the release at one moment, when the GitHub Release is published. Until then only
internal testers have it.

1. Bump both `versionCode`s and `versionName`s, see [Version numbers](#version-numbers).
2. Write what's new, at most 500 characters, in
   `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`, one file per app. Play, F-Droid
   and the GitHub Release all show these.
3. Merge that, then run the "Release" workflow. It builds and signs both apps, puts the bundles in
   Play's internal testing, and attaches the APKs to a draft GitHub Release. A draft has no tag yet.
4. Install the update from Play as an internal tester and try it. For another try, fix it, bump the
   version codes and run the workflow again. The version name can stay.
5. Publish the draft on GitHub. That creates the tag, and each channel takes it from there:

| Channel | What happens |
| --- | --- |
| GitHub Release | The APKs are public. Apps such as Obtainium find them there. |
| Google Play | `google-play.yml` promotes the tested bundles to production. Google reviews them first. |
| F-Droid | Its bot finds the new tag, builds the app from source and signs it with its own key. This takes a few days and needs nothing from here. |
| GitHub Packages | `publish.yml` publishes the provider library. |

Don't push a `v*` tag by hand, since F-Droid and the library publish react to any of them.

This app is not on F-Droid. It needs Google Play services to talk between the phone and the watch,
which F-Droid doesn't accept, and Wear OS has no free replacement for that.

The three copies of an app are signed with different keys. Play and F-Droid use their own, and the
APKs on GitHub have the upload key. One can't update another without uninstalling first.

## Google Play

The phone app goes to the `internal` and `production` tracks and the watch app to `wear:internal`
and `wear:production`. Both go in one Play edit, so Play never gets only one of them.

When a Play job fails, run the "Google Play" workflow by hand first. It changes nothing and prints
what is on each track. If the release isn't there, "Re-run failed jobs" tries again with the same
bundles. Two failures need something first:

- A review is still under way. The job stops because Play would otherwise cancel that review. Wait
  for it to finish, or withdraw it in Play Console.
- The last release was rejected, and Play asks for `changesNotSentForReview`. Set the repository
  variable `PLAY_HOLD_FOR_REVIEW` to `true`, re-run, and send the changes for review in Play
  Console. Remove the variable afterwards, since Play refuses it when nothing was rejected.

The store texts and screenshots are not uploaded. Change those in Play Console.

### One-time setup

GitHub signs in to Google with Workload Identity Federation, so there is no key to store or rotate.
Only release tags and the main branch can do that.

1. Pick or create a Google Cloud project, and run this in its
   [Cloud Shell](https://shell.cloud.google.com):

   ```bash
   curl -fsSLO https://raw.githubusercontent.com/nikosavola/Wear-for-AnkiDroid/main/.github/actions/play-publish/setup.sh
   bash setup.sh <project-id> nikosavola/Wear-for-AnkiDroid
   ```

2. In Play Console, open Users and permissions and invite the service account it prints, with the
   two permissions it names, for this app only.
3. Add yourself as a tester of the internal testing track, for the phone and for Wear OS.
4. Run the two `gh variable set` commands it prints. Without these variables the Play jobs are
   skipped.
5. Run the "Google Play" workflow by hand. It should list `wear:internal` among the tracks.

### Other apps

The action works from any repository. Run `setup.sh` again with the same project and the new
repository, invite the service account to that app too, and call the action from a job that has
`id-token: write`:

```yaml
- uses: nikosavola/Wear-for-AnkiDroid/.github/actions/play-publish@<commit sha>
  with:
    package-name: <application id>
    version: <version name>
    upload: |
      internal=<phone bundle>
      wear:internal=<watch bundle>
    workload-identity-provider: ${{ vars.PLAY_IDENTITY_PROVIDER }}
    service-account: ${{ vars.PLAY_SERVICE_ACCOUNT }}
```

`release.yml` and `google-play.yml` here show both steps. An app without Google Play services in one
of its flavors can be on F-Droid too. Its recipe in fdroiddata needs `UpdateCheckMode: Tags` and
`AutoUpdateMode: Version`, and then every published release reaches F-Droid without any CI here.

## Version numbers

- Application id: `fi.nikosavola.wearforankidroid`, shared by both apps.
- `versionCode` is `release * 10 + form factor`, where the phone is 0 and the watch is 1. Bump the
  release number in both build files at the same time.
- `versionName` is an independent literal in each app module. Bump both by hand.
- The release workflow fails if the `versionName`s differ, or if that version is already released.
