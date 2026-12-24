# Wear for AnkiDroid: developer and architecture guide

Architecture conventions, tech stack choices and build steps for Wear for AnkiDroid.

---

## 1. Architectural principles
- Rust first: put all logic, state machines, offline database caching and sync protocols in the shared `core` Rust crate.
- Kotlin for the platform only: the Kotlin subprojects (`:phone` and `:wear`) handle UI (Jetpack Compose), GMS Wearable interactions and native Android IPC (like the ContentProvider client), and nothing else.
- Offline durability: the watch app must stay fully functional offline. Card reviews are buffered in the local SQLite database managed by the Rust core before they are pushed back to the companion phone app.

---

## 2. Multi-language binding contract (UniFFI and JNA)
We use UniFFI and JNA to generate safe Kotlin interfaces from the Rust core:
- CamelCase conversion: Rust's snake_case property and method names become camelCase in Kotlin. Your Kotlin code targets `deckName`, `buttonCount`, `revealAnswer()` and `answerCard()`.
- Direct ByteArray mapping: UniFFI maps Rust `Vec<u8>` straight to `ByteArray` in Kotlin, with no translation overhead.
- Error handling: native Rust errors compile to subclasses of Kotlin's `Throwable`. Rust `CoreError` variants use `{ error_message: String }` instead of `{ message: String }` so they do not collide with Kotlin's built-in `Throwable.message` getter.

---

## 3. Passive background sync
- Companion sync service (`:phone`): a passive background `WearSyncService` intercepts watch grades on the `/answers` data layer path, writes them back to AnkiDroid (see §7), and replies with `/clear_answers` (ids that settled) and `/unplaced_answers` (ids it examined but couldn't place). Only unplaced reports count toward the watch's orphan prune (8 reports and at least 3 days old). Launches and offline sends never do.
- Watch sync service (`:wear`): intercepts incoming `/due_batch` pools from the phone, validates and deserializes them in Rust, and stores them in the on-watch SQLite card pool (`core/src/pool.rs`), so several decks stay reviewable offline for days.
- Answer upload (`:wear`): the `answer-upload` WorkManager job hands grades to the Data Layer 20s after the last grade, and immediately when the app stops. The Data Layer queues the item until the phone is reachable.

---

## 4. Build and compilation

### Prerequisites
- The Android SDK and NDK are required: SDK platform 37.2, build-tools 37.x, and the pinned `ndk;27.0.12077973`. Install them with `sdkmanager`. The SDK lives at `~/Library/Android/sdk` on macOS and `~/Android/Sdk` on Linux.
- JDK 21 is the default `JAVA_HOME` for Gradle. CI uses it, and it matches the apps' `VERSION_21` bytecode target. On macOS, `brew install openjdk@21` then `JAVA_HOME=/opt/homebrew/opt/openjdk@21`. On Linux, `/usr/lib/jvm/java-21-openjdk-amd64`. Any JDK 17-26 also works as the launcher JVM, because Gradle 9.4 supports Java up to 26 and the foojay toolchain resolver (1.0.0+) auto-provisions the toolchain. The apps still compile to Java 21 bytecode.

### Compile the Rust libraries and generate bindings
To cross-compile the Rust `.so` libraries for Android (`arm64-v8a`, `x86_64`) and generate the Kotlin bindings in one command, run:
```bash
JAVA_HOME=<jdk21> ./gradlew generateBindings
```

You rarely need it by hand. Compiling Kotlin, the unit tests and lint run `generateKotlinBindings`, which only needs the host build, and packaging an APK cross-compiles the `.so` libraries (`compileRustAndroid*`).

### Check that everything compiles
To check that all Android subprojects compile, run:
```bash
JAVA_HOME=<jdk21> ./gradlew compileDebugKotlin
```

### Rust core unit tests
To run the offline unit tests for the SQLite cache, state-machine transitions and serializers, run:
```bash
cargo test --manifest-path core/Cargo.toml
```

### Kotlin unit tests (phone and wear)
These are host-JVM tests (JUnit, Robolectric, MockK and Compose under Robolectric). They need no emulator or device, and CI runs them on every push and PR alongside the Rust tests:
```bash
JAVA_HOME=<jdk21> ./gradlew :phone:testDebugUnitTest :wear:testDebugUnitTest
```
The full Rust FFI is callable from these tests. JNA loads the host-built `libwearos_core.so` (`compileRustHost` and `jna.library.path`), so serializers and the review session run for real, not mocked. Key suites and what they guard:
- `WriteBackIntegrationTest`: a real ContentResolver against a fake AnkiDroid scheduler provider. It covers the prime-then-answer contract, multi-deck drain and current-card gating. It is the heaviest slice of the sync that CI can run. The watch-to-phone GMS Data Layer hop itself cannot run headless (it needs Play Services and two paired devices) and is verified manually on hardware.
- `AnswerSyncE2ETest` and `AnkiDroidBridgeTest`: wire round-trip fidelity, read-only mode, re-send dedupe (never double-apply) and settle-vs-retry semantics.
- `WearSyncServiceTest`: never send clear_answers for grades that didn't settle.
- `ScreenSweepTest` (watch) and `PhoneScreenSweepTest` (phone): open every screen at several sizes, at normal and large text, and scroll it top to bottom. They fail on text that is cut, broken inside a word or closer than `SAFE_MARGIN` to the round edge, on controls under 48dp or without a label, and on elements that hide others from TalkBack. The frames land in `<module>/build/screen-sweep/`, so look at them after a UI change.
- `JourneyTest` (watch): does the main tasks by tapping what is visible, and fails when one needs more taps or swipes than its budget. A storyboard of each task lands in `wear/build/journeys/`, with the counts in `costs.csv`. CI uploads these folders as the `screens` artifact. Raise a budget only on purpose.
- Both use the shared harness in `ui-testing/` (`ScreenSweep`, `Journey`), which is compiled into the test sources of both apps.
- `GradeEdgeButtonsTest`, `FinishedScreenTest`, `DeckListItemsTest` and `HtmlTextTest`: Compose render and touch tests that drive the real composables under Robolectric (NATIVE graphics).

### Check a UI change
1. Run `just sweep` (about a minute, no emulator) and look at the frames and storyboards of the screens you touched.
2. Run `just check-watch <serial>` on a Wear emulator (about 90 seconds). It walks the main tasks, the tile and large text, checks where each step ends, and saves frames to `wear/build/device-check/`.
3. For anything else on the emulator, drive the app by label with `scripts/watch.py <serial>`: `seed`, `launch`, `see`, `tap <label>`, `hold <label>`, `scroll`, `back`, `tile`, `font <scale>` and `shot <file>`. `see` lists what a screen reader finds, so a missing label shows up there first.
4. Walk the matching file in `journeys/`. They use the [Android CLI journey format](https://developer.android.com/tools/agents/android-cli/journeys): plain steps and expectations that an agent or a person carries out.

For TalkBack, `adb shell input` bypasses its gestures, and reading the screen with `see` or `tap` switches it off for a moment. Use `scripts/watch.py <serial> talkback on`, then `next`, `focus <x> <y>` and `activate`, and look at the result with `shot`. "Display speech output" in TalkBack's developer settings shows what it says.

### Stop daemons after toolchain changes
Gradle and Kotlin each spawn a long-lived background daemon (`GradleDaemon`, `KotlinCompileDaemon`) for every distinct version they run. Bumping `gradle-wrapper.properties` or the Kotlin version leaves the old daemons running indefinitely, each holding `-Xmx2048m`. Run `./gradlew --stop` after a toolchain bump. It only stops daemons that match this project's wrapper version, so also check `ps aux | grep java` for stray daemons from versions you tried and reverted, and kill those directly.

---

## 5. Interval previews (offline, AnkiDroid still owns scheduling)

AnkiDroid computes the real schedule (rslib: SM-2 or FSRS) and ships per-button interval labels with each due batch. Those labels are exact, and the watch uses them first. They go stale the moment a card is graded and requeued inside a session: the requeued card keeps the labels fetched before the grade, so a card that advanced a learning step or graduated would still show pre-grade numbers.

`core/src/sched.rs` recomputes them offline from what the deck exposes through the ContentProvider:

- Config comes from the deck's `OPTIONS` payload (`FlashCardsContract.Deck`): `new.delays` and `lapse.delays` (learning steps, stored in minutes), `new.ints` (graduating and easy days), `rev.*` factors, and the FSRS keys (`fsrsParams6`, `desiredRetention`). AnkiDroid 2.25.1 sends these in camelCase, and the parser also accepts snake_case. Check a real payload before touching it.
- Per-card state comes from `FlashCardsContract.Card`: `queue`, `interval`, `left` (`left % 1000` is the reps before graduation, which gives the learning-step index), `fsrs_stability`, `fsrs_difficulty` and `last_review_time_secs`.
- The math is Anki's own code. rslib's `scheduler/states` (all 13 files) and `scheduler/timespan.rs` are vendored verbatim from Anki 26.05 (`e64c6b1`, the rslib AnkiDroid 2.25.1 bundles) under `core/vendor/anki`, with Anki's AGPL `LICENSE` and an `UPSTREAM.toml` of sha256s. Never edit them. CI runs `scripts/vendor-rslib.sh --check`, and bumping Anki is `scripts/vendor-rslib.sh --update
  <commit> <tag>` plus a review of the diff. The `core/anki-states` crate (a path dependency, not a
  workspace member, so the vendored `#[cfg(test)]` modules never build) compiles them against
  type-check-only stand-ins for the rest of rslib. Its collection and load-balancer stubs are
  `unreachable!()`. `sched.rs` is the adapter, ported from rslib `scheduler/answering`: card fields
  to `CardState` (`current.rs`), FSRS outcomes, short-term flag and fuzz factor (`mod.rs`), and the
  chosen state back to card fields (`learning.rs`, `review.rs`, `relearning.rs`). Labels come from
  `timespan.rs` (a month is 365/12 days, and hours, months and years keep one decimal). FSRS uses the
  `fsrs` crate 6.6.2 (Burn-free; Anki 26.05 pins 5.2.0, same `NextStates` API).
- Session use: `ReviewSession` advances the card's state on each grade and recomputes the requeued copy's labels, so a card worked through its ladder shows the numbers for the state it is actually in. Without a config (older phone build, mock cards) the shipped labels are left alone.
- FSRS without deck weights: AnkiDroid 2.25 schedules FSRS but ships no FSRS keys in the deck `OPTIONS` payload. A no-weights deck whose card carries a stored memory state (`fsrs_stability` > 0) is therefore scheduled with the `fsrs` crate's default weights, and the card's own `fsrs_desired_retention` and `fsrs_decay` columns override the default retention and decay. A card with no memory state in such a deck keeps SM-2 labels.

AnkiDroid remains the authority: previews are advisory, and AnkiDroid reconciles every grade on write-back. Fuzz is reproduced: the phone ships rslib's seed (`fuzz_seed`, card id + reps) and `sched.rs` makes rslib's `get_fuzz_factor` draw with the same `rand` 0.9. Known gaps:
- The load balancer. It is on by default, and for intervals up to 90 days it picks the least busy day in the fuzz window from other cards' due dates, which the watch doesn't have.
- The rollover conversion of day-long learning steps.
- A memory state Anki would rebuild from the revlog.
- `left`, which the phone ships as a step index (`sched.rs` turns it back into steps remaining).

`AnkiDroidProviderLiveTest` (shadow mode) checks agreement on-device. It inserts a real card and compares every button label against AnkiDroid's own, which is what caught the new-card step bug and Hard's first-step rule. Only due cards expose labels, so unit tests cover the graduated and relearning states instead of that walk. Nothing in the modelled subset is knowingly unmatched today. The live test allows exactly that fuzz window plus the label's rounding, and it counts elapsed time in Anki day numbers (a card reviewed late yesterday is one day old), which is what a late SM-2 review's Good and Easy depend on.

## 6. Card rendering (native, no WebView)
AnkiDroid's `CardContentProvider` compiles flashcard templates and outputs HTML. Wear OS devices frequently ship no WebView provider (for example the Galaxy Watch), so constructing a `WebView` throws `UnsupportedOperationException` and crashes the app. We render cards natively instead.
- Rust `clean_html`: sanitizes the card HTML for display and TTS. It strips tags, removes HTML comments (Anki hides fields like `{{Pitch Accent}}` inside them) and `[sound:...]` refs, and converts furigana `<ruby>base<rt>reading</rt></ruby>` to `base(reading)`.
- Compose rendering: the watch shows the display HTML as Compose text (`AnnotatedString.fromHtml`, no interop `TextView`) in a vertically scrolling `Column` (never a nested scrollable that passes infinite constraints). Grade buttons are opaque curved segments along the bottom bezel, all the same angular width. One handler maps a tap to the segment under it by angle and depth (`pillAt`), so a tap on the answer never grades, and it shares its gestures with the scrolling answer, so a swipe starting over the buttons still scrolls. Any text larger than the default (system font size or the app's own text size) swaps them for ordinary buttons below the answer (`usesLargeTextLayout`), because the curved ones would cover it.
- Round edge (`CardSides`): the progress ring opens at the top around the clock (`clockHalfSweep`, which follows the font size) and closes when the clock is hidden. `EdgeScrim` fades card text out before the ring, and the scroll indicator sits inside it. It also keeps the height of the curved show-answer hint clear, and the question's bottom padding matches so the last line can scroll above it.
- TalkBack in a review: each side sets its text as the `paneTitle`, which is what gets spoken when the card changes. Labelled overlays must be no bigger than what they label, because Android hides anything a later labelled element covers.
- Reviewer filters, as AnkiDroid applies them (phone side, `AnkiDroidBridge.sidesOf`): the provider leaves `{{type:Field}}` as a raw `[[type:Field]]` and sends no note type stylesheet. The bridge fills the placeholder from the note's field the way AnkiDroid does when nothing was typed (`core/src/typeanswer.rs`). It also writes the note type's simple class rules inline, night-mode rules first (`core/src/css.rs`), so the CSS-less watch renderer still shows cloze styling.
- Sized runs on the native path (`HtmlText`): card CSS sizes display text for a phone (a 125px kanji is about 30% of AnkiDroid's width), but the watch's body text is boosted, so the core's px/18 scale would make that glyph over half the screen. `cardTextFromHtml` keeps half of a size's step above the body text (`EMPHASIS_SLOPE`) and caps a run at 30% of the screen width (`MAX_RUN_WIDTH_FRACTION`). Any text with sized runs also drops the theme's fixed line height, which otherwise stacks larger lines on each other. Bitmap sides are not capped.
- Rich fidelity via phone-rendered bitmaps: images, inline SVG, CSS overlines and borders can't render natively. Cards that need them (`CardBitmapRenderer.needsRichRendering`) are rendered on the phone (which has a WebView) into a PNG, streamed to the watch as a per-card Data Layer asset, cached (`CardImageCache`), and shown by `CardSideContent` in place of the cleaned text. The native text path above remains the fallback when no bitmap is cached. The decision reads CSS declarations in the card HTML only (inline styles or a `<style>` block in a field; the provider does not send the note type's stylesheet). Never match a deck, note type or class name.
- Card images follow the watch's text size: the watch publishes system font scale times its own text size on `/text_scale`, and the phone renders with that as the WebView's `textZoom`. A change reaches the images at the next sync.
- The bitmap page matches AnkiDroid's card WebView: the body gets `card card{ord+1} nightMode night_mode` (the watch is always dark). The note type's CSS is not in the provider's card HTML, so the caller passes it to `syncBitmapsForBatch(batch, noteCss)`, and it is injected after the base styles as in AnkiDroid's card template. Its `.nightMode` overrides apply, while AnkiDroid's `body.night_mode` colors win over `.card`, on a transparent background. The note CSS never feeds the bitmap gate. Sides with Anki's MathJax delimiters (`\(..\)`, `\[..\]`, never `$`) go through the bitmap path and load the bundled MathJax 3 SVG build (`phone/src/main/assets/mathjax/`, no fonts needed). Capture waits until the `mathjax-needs-to-render` body class is removed after typesetting.

### Keeping it smooth
Compose already draws through the GPU (HWUI on the RenderThread). What costs frames on a watch is main-thread work and redrawing the same chrome every frame. The review screen follows these rules:
- No IO or decoding in composition. `CardBitmaps` decodes card PNGs on `Dispatchers.IO`, scaled to the screen width, straight into `Bitmap.Config.HARDWARE` (uploaded to a GPU texture on the decoding thread), and prefetches the next cards via `ReviewSession.upcomingCardIds`.
- Per-card text is parsed off the transition frame. The Rust HTML passes (answer split, display HTML, plain text) for upcoming cards run on a background dispatcher via `ReviewSession.upcomingCards` (`ParsedCards`), so the frame that shows a card only swaps already-built strings. A cache miss parses inline, which is the first card of a session.
- Static chrome sits in one cached layer. The progress ring, curved labels and grade segments share a single `Modifier.cachedLayer()` (an offscreen `graphicsLayer`) per side, so scrolling the card composites a texture instead of re-rasterizing arcs and rotated glyphs. Keep it to one layer per screen, because each extra full-screen layer is another full-screen fill (check with `adb shell setprop debug.hwui.overdraw show`).
- No native calls in draw lambdas. Read session state once per grade (`remember(session, cardCompletedTrigger)`).
- Curved text without warping. `WearApp` turns off `WearComposeFoundationFlags.isWarpingCurvedTextEnabled`. Warped curved text (the API 34+ default) builds a `Path` per glyph on the main thread and fills it with stencil-and-cover on the GPU. Plain curved text draws from the glyph cache and looks the same at our label sizes.
- No symbol glyphs in `Text`. A character the default font lacks (an arrow, say) loads a fallback font on the frame that first shows it, so use a vector drawable instead.

To profile, build `:wear:assembleBenchmark` (R8, not debuggable, debug-signed, `profileable`), seed
a deck with `cargo run --example mock_deck` pushed as `files/deck_<id>.json` from the debug build
(`run-as`), install the benchmark APK over it, then compile with its baseline profile
(`am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE <pkg>/androidx.profileinstaller.ProfileInstallReceiver`
and `cmd package compile -f -m speed-profile <pkg>`). Read `dumpsys gfxinfo <pkg>` and a perfetto
trace (`gfx view input sched`). On the emulator, `dequeueBuffer` waits are the host compositor, not
the app. Debug builds are far too slow to profile meaningfully.

On a real watch (Galaxy Watch8: 60 Hz, Mali GPU, HWUI on Vulkan) the card transition is the one
frame that still runs long (recompose plus the first draw of the new card), while scrolling holds
vsync. Two harness gotchas there. A swipe that starts near the top edge opens the system panel and
later taps land on system UI, so start swipes well inside the screen and check
`dumpsys window | grep mCurrentFocus` between steps. And `simpleperf record --app <pkg> -g` works on
the profileable build (de-obfuscate with `stackcollapse.py --proguard-mapping-file` and the
benchmark `mapping.txt`). Card image fixtures should be 8-bit sRGB PNGs like the phone's
`Bitmap.compress` output, because a 16-bit or cHRM-tagged PNG adds a per-pixel color conversion that
real cards never pay.

---

## 7. Offline multi-day reviewing (watch-owned queue, AnkiDroid reconciles)

The watch is meant to work for days without the phone. Under the current API it owns *what is due
when*, while AnkiDroid still owns the real schedule and re-derives it on write-back.

- Pool (phone, `AnkiDroidBridge.fetchDuePool`): per deck, it holds AnkiDroid's own queue for today (the schedule query asked for the deck's whole `deck_count`, up to 200 cards, in AnkiDroid's order with its exact labels, each card marked `queued_day`), intraday learning cards (`due_at_secs`), cards from `prop:due=k` searches on the `cards` URI for k = 1..7 (`due_day`, an absolute Anki day), and `new.perDay * 7` new cards in position order. The batch's `queue_day` says the queue for that day is complete (the counts vouch for it). `new.perDay` is the deck's effective limit. The provider only exposes the preset's, so when the limit binds it is read off today's queue as new cards queued plus `introduced:1`. The pool is capped at 400 cards, and rich bitmaps are rendered only for near-term cards. Older AnkiDroid builds without the `cards` URI get today's batch only.
- Day model (`core/src/day.rs`): Anki day numbers with a rollover hour. AnkiDroid doesn't expose the collection's rollover yet (ankidroid/Anki-Android#20773), so both sides use Anki's default 4am.
- Today's queue (`pool_today_batch`): learning cards within Anki's 20-minute learn-ahead, then AnkiDroid's queued cards. On the `queue_day` that queue is the whole day, since AnkiDroid already applied every limit including deck-level overrides. On other days the watch builds the main queue the way rslib v3 does. Interday learning (gathered first) and reviews share `rev.perDay`, new cards get `new.perDay`, and both are merged into the reviews per `interdayLearningMix` and `newMix` with rslib's interspersing. The limits count local grades per Anki day (`grade_log`). Not modelled: sibling burying (`new.bury` and `rev.bury`, off by default) and `newCardsIgnoreReviewLimit` (a collection setting the provider doesn't expose; new cards are never capped by the review limit). `ReviewSession.fromPool` builds the session. Grading advances the card with `sched.rs` and stores its next due day or due time, and undo reverts it. As in Anki, a requeued learning card that isn't due yet waits behind the remaining new and review cards, and is shown early (learn-ahead) only once nothing else is left. A fresh pool from the phone replaces stored cards except those with answers still buffered.
- Write-back timing: AnkiDroid's `ReviewInfo` update applies each answer as of sync time (`answeredAtMillis = now`), and there is no way to pass the real review time. Reviews synced days later are therefore rescheduled from the sync day (FSRS-6 defaults, S=10, Good: due on day 32 per the watch, day 39 in AnkiDroid when synced 3 days later). The early upload above keeps that gap small. Issue #32 tracks the upstream `answered_at` fix.
- Write-back order: rslib only rejects a non-head answer ("not at top of queue") while its study queues are built. The provider swallows that error, still reports one row, and spends seconds filing a crash report. Selecting another deck and then the original one drops the queues, after which answers apply by (note_id, ord) in any order, learning chains included. `writeAnswersBack` does that toggle once, answers oldest-first, confirms each by re-reading the card's `reps`, re-toggles and retries once if the queues were rebuilt, and restores the selected deck. A single-deck collection falls back to head-gated draining. Verified on AnkiDroid 2.25.1.

---

## 8. Stand-alone refresh handshake and selective sync
- Refresh handshake (`/request_decks`): to support independent Wear OS operation, the watch can broadcast a `/request_decks` refresh message over Bluetooth. The phone background service intercepts it, queries the available decks, applies the user-selected filters, and asynchronously pushes back a filtered `/decks` dataset.
- Selective sync configuration: the phone companion app shows a scrollable checkbox list of all available AnkiDroid decks. Checkbox preferences are persisted in `SharedPreferences`, and both background and manual syncs skip unchecked decks, so the watch's deck list only holds the chosen decks.

---

## 9. Code formatting and linting
- Kotlin tooling: the project standardizes on `ktfmt` (Facebook/Google style) as the sole formatter and `ktlint` as the code-quality linter. Style conflicts (such as the `function-signature` and `parameter-list-wrapping` rules) are resolved in custom `.editorconfig` rules, and `ktfmt` has the final say on formatting.
- Pre-commit runner (`prek`): `.pre-commit-config.yaml` configures the local format and lint tasks, which run concurrently by priority key (formatting at `priority: 10`, linting at `priority: 20`). Run them with:
```bash
uv run prek run --all-files
```

---

## 10. AppFunctions (assistant-callable actions, Android 16+)
Both apps expose [AppFunctions](https://developer.android.com/ai/appfunctions) on the alpha
`androidx.appfunctions` line (KSP compiler, `aggregateAppFunctions=true`). Each app has one
`@AppFunctionServiceEntryPoint` base class (`phone/.../appfunctions/PhoneAppFunctions.kt`,
`wear/.../appfunctions/WatchAppFunctions.kt`). KSP generates the concrete service, which the manifest
declares with `android:enabled="@bool/enablePlatformAppFunctionService"` so it only runs on API 36+.
- Phone: `listDecks`, `setDeckSyncedToWatch`, `syncWatchNow` (enqueues the sync worker).
- Watch: `listCachedDecks`, `startReview` (returns a per-deck `PendingIntent` into the deck
  screen), `refreshDeck` (asks the phone for that deck's latest cards).
- Only deck names and counts leave the apps, and nothing grades cards or writes to AnkiDroid. Function
  descriptions come from KDoc, so those KDocs follow the AppFunctions skill's style rather than the
  sparse-comment rule.
- Alpha drift: alpha13 renamed `@AppFunction` to `@AppFunctionDeclaration` and alpha12 removed
  `AppFunctionContext`. Google's guide and skill still show the old names.
- Verify with `adb shell cmd app_function list-app-functions --package fi.nikosavola.wearforankidroid` and
  `execute-app-function --function '<BaseClass FQN>#<fn>' --parameters '{...}' --brief-yaml`. API
  36.0 images have the service but no shell command, and the Wear OS 7 (API 37) emulator has both. A
  returned `PendingIntent` is launched with
  `--pending-intent-path property/androidAppfunctionsReturnValue`.
- `ksp*Kotlin` tasks depend on `:generateKotlinBindings` like the compile tasks, or a clean build fails.

---

## 11. Published library (`:ankidroid-provider`)
The generic AnkiDroid ContentProvider client lives in the Android library module
`ankidroid-provider` (package `fi.nikosavola.ankidroid.provider`). It holds `AnkiDroidContract` (URIs and
columns), `AnkiDroidProvider` (decks, counts, options, the schedule queue, card reads and searches,
`prop:pos` new-card windows, and `writeAnswers`, the confirmed write-back procedure) and
`DeckSelector` (keeps `(did:...)` last). `:phone`'s `AnkiDroidBridge` is a facade that maps it to
the `Wearos*` types and owns the pool, the new-limit inference and the `read_only` gate.
- No Rust, KSP or `../bindings` in the library. It must build on its own (JitPack builds only it).
- `.github/workflows/publish.yml` publishes it to GitHub Packages on `v*` tags (tests first; the
  registry never overwrites a version). `jitpack.yml` builds the same module.
- Check a release locally with `./gradlew :ankidroid-provider:publishToMavenLocal
  -PreleaseVersion=0.0.1-test` and inspect the POM and AAR. Delete it from `~/.m2` afterwards.

---

## 12. Watch surfaces and app quality
- Surfaces: a tile (`AnkiTileService`, Material3TileService), a complication (`AnkiComplicationService`: short text, long text, ranged progress) and a Wear OS 7 widget (`DueCardsWidget`, alpha Glance Wear + Remote Compose; small and large containers). `WearSurfaceUpdater` updates all three after a phone sync (`refresh`, which waits for the widget push since the listener's process can die once it returns) and when the app stops (`requestRefresh`; grades change the counts). The carousel picker only lists `BIND_TILE_PROVIDER` services, so the widget service declares that action too and is enabled from API 37 only (`values-v37/bools.xml`), keeping older watches to the one tile. The widget API has no timed refresh, so it shows absolute times ("at 14:35"), never countdowns. Add it on an emulator with `adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile --ecn component fi.nikosavola.wearforankidroid/fi.nikosavola.wearforankidroid.wear.DueCardsWidgetService --ei type 1` (2 for small).
- Emulator decks without a phone: emulators can't pair without the Play Store Wear OS app, and GMS won't deliver a data item back to the node that wrote it. Seed demo decks with the instrumentation helper `DemoDeckSeeder` instead (`./gradlew :wear:installDebug :wear:installDebugAndroidTest`, then `adb shell am instrument -w -e seed true -e class fi.nikosavola.wearforankidroid.wear.DemoDeckSeeder fi.nikosavola.wearforankidroid.test/androidx.test.runner.AndroidJUnitRunner`). It does nothing without `-e seed true`. Never pass that to a real watch, because it replaces the deck list.
- Ongoing review: `ReviewOngoing` posts an OngoingActivity notification while a session has cards left (no foreground service; the session is foreground UI only), so the watch face links back into the review.
- State: the screen stack and the session live in `WatchViewModel`. After process death the session is rebuilt from the pool, and buffered answers are never lost.
- Round edge on lists: start with `ListTitle`, give free text `roundTextInset()`, and draw `ListEdgeFade()` over the list. The fade only covers `SAFE_MARGIN`, so it can't hide text that sits too close.
- Cards that do nothing on tap use `StaticCard`, or TalkBack announces them as buttons.
- ABIs: both apps package only the ABIs the Rust core is built for (`abiFilters`). Dependencies ship more, and a device picking one of those would crash without the core.
- Clock: list screens pass `clockAtTop` as `timeText`. `ScreenScaffold`'s own clock comes back over scrolled content when scrolling stops. The scaffold also draws the scroll indicator, so don't add another.
- Review flow: tapping a deck, or the tile, opens its first card with no screen in between. Decks with cards due come first. The hold menu on a deck row has "Learn new cards", refresh and remove. The finished screen leads to the next deck with cards ready.
- Leaving a review keeps its session for a while (`WatchViewModel.leaveReview`), so opening the deck again after a stray back swipe continues it, undo included.
- Undo is offered only while the phone hasn't applied the grade, and also on the finished screen.
- The finished screen ignores taps until it has faded in, because the last grade button sits where "Next" appears.
- Release resources: Play services reads `android_wear_capabilities` by name, so `phone/src/main/res/raw/keep.xml` keeps it through shrinking. Check with `aapt2 dump resources` on a release APK, since debug builds always have it.
- Theme: always black backgrounds (Wear guideline), and phone-rendered card images are white-on-transparent, so there is no light theme.
- Phone: one lazy list on compact windows (Sync is a FAB, also in the overflow menu), and `SupportingPaneScaffold` from 600dp. The pane scaffold's auto-focus is off (`shouldAutoFocusCurrentDestination = false`, set through the primary constructor because `copy()` resets it). Otherwise the search field grabs focus and the keyboard opens on every launch.
