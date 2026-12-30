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
- The Android SDK and NDK are required: SDK platform 37.2, build-tools 37.x, and the pinned `ndk;30.0.16248370`. Install them with `sdkmanager`. The SDK lives at `~/Library/Android/sdk` on macOS and `~/Android/Sdk` on Linux.
- JDK 27 is the `JAVA_HOME` for Gradle, in CI too, and the apps compile to Java 27 bytecode. On macOS, `brew install openjdk@27` then `JAVA_HOME=/opt/homebrew/opt/openjdk@27`. The published `:ankidroid-provider` stays at Java 21, so that other projects can use it, and Gradle fetches that JDK by itself (foojay toolchain resolver).

### Compile the Rust libraries and generate bindings
To cross-compile the Rust `.so` libraries for Android (`arm64-v8a`, `x86_64`) and generate the Kotlin bindings in one command, run:
```bash
JAVA_HOME=<jdk27> ./gradlew generateBindings
```

You rarely need it by hand. Compiling Kotlin, the unit tests and lint run `generateKotlinBindings`, which only needs the host build, and packaging an APK cross-compiles the `.so` libraries (`compileRustAndroid*`).

### Check that everything compiles
To check that all Android subprojects compile, run:
```bash
JAVA_HOME=<jdk27> ./gradlew compileDebugKotlin
```

### Rust core unit tests
To run the offline unit tests for the SQLite cache, state-machine transitions and serializers, run:
```bash
cargo test --manifest-path core/Cargo.toml
```

### Kotlin unit tests (phone and wear)
These are host-JVM tests (JUnit, Robolectric, MockK and Compose under Robolectric). They need no emulator or device, and CI runs them on every push and PR alongside the Rust tests:
```bash
JAVA_HOME=<jdk27> ./gradlew :phone:testDebugUnitTest :wear:testDebugUnitTest
```
The full Rust FFI is callable from these tests. JNA loads the host-built `libwearos_core.so` (`compileRustHost` and `jna.library.path`), so serializers and the review session run for real, not mocked. Key suites and what they guard:
- `WriteBackIntegrationTest`: a real ContentResolver against a fake AnkiDroid scheduler provider. It covers the prime-then-answer contract, multi-deck drain and current-card gating. It is the heaviest slice of the sync that CI can run. The Data Layer hop itself needs Play services and two paired devices, so `FakeWearable` stands in for it below, and the real one is checked by hand.
- `AnswerSyncE2ETest` and `AnkiDroidBridgeTest`: wire round-trip fidelity, read-only mode, re-send dedupe (never double-apply) and settle-vs-retry semantics.
- `PhoneLinkTest` (watch) and `WatchLinkTest` (phone): the real sync services at their end of the link, against `FakeWearable` in `ui-testing/`, an in-memory Data Layer. They cover decks, deck lists, pictures, grades and confirmations, also cut short, garbled, repeated or out of reach. `WearLinkTest` (architecture) keeps the paths, keys and manifest filters of the two apps in step.
- `PhoneSyncJourneyTest` and `PhoneJourneyTest`: either app by touch, next to a device that answers, stays silent or is gone.
- `BackgroundSyncTest` and `GlanceableSurfacesTest`: the recurring and the foreground sync, and what the tile and the complication show.
- `RecordedDecksTest` and the core's `anki_oracle`: the phone's sync and the watch's scheduler against recordings of the real Anki (see §5).
- `ScreenSweepTest` (watch) and `PhoneScreenSweepTest` (phone): open every screen at several sizes, at normal and large text, and scroll it top to bottom. They fail on text that is cut, broken inside a word or closer than `SAFE_MARGIN` to the round edge, on controls under 48dp or without a label, and on elements that hide others from TalkBack. The frames land in `<module>/build/screen-sweep/`, so look at them after a UI change.
- `JourneyTest` (watch): does the main tasks by tapping what is visible, and fails when one needs more taps or swipes than its budget. A storyboard of each task lands in `wear/build/journeys/`, with the counts in `costs.csv`. CI uploads these folders as the `screens` artifact. Raise a budget only on purpose.
- Both use the shared harness in `ui-testing/` (`ScreenSweep`, `Journey`), which is compiled into the test sources of both apps.
- `GradeEdgeButtonsTest`, `FinishedScreenTest`, `DeckListItemsTest` and `HtmlTextTest`: Compose render and touch tests that drive the real composables under Robolectric (NATIVE graphics).

### Check a UI change
1. Run `just sweep` (about a minute, no emulator) and look at the frames and storyboards of the screens you touched.
2. Run `just check-watch <serial>` on a Wear emulator (about 90 seconds). It walks the main tasks, the tile and large text, checks where each step ends, and saves frames to `wear/build/device-check/`. CI does the same on emulators with API 33 and the newest Wear OS, and uploads the frames.
3. For anything else on the emulator, drive the app by label with `scripts/watch.py <serial>`: `seed`, `launch`, `see`, `tap <label>`, `hold <label>`, `scroll`, `back`, `tile`, `font <scale>` and `shot <file>`. `see` lists what a screen reader finds, so a missing label shows up there first.
4. Walk the matching file in `journeys/`. They use the [Android CLI journey format](https://developer.android.com/tools/agents/android-cli/journeys): plain steps and expectations that an agent or a person carries out.

For TalkBack, `adb shell input` bypasses its gestures, and reading the screen with `see` or `tap` switches it off for a moment. Use `scripts/watch.py <serial> talkback on`, then `next`, `focus <x> <y>` and `activate`, and look at the result with `shot`. "Display speech output" in TalkBack's developer settings shows what it says.

### Stop daemons after toolchain changes
Gradle and Kotlin each spawn a long-lived background daemon (`GradleDaemon`, `KotlinCompileDaemon`) for every distinct version they run. Bumping `gradle-wrapper.properties` or the Kotlin version leaves the old daemons running indefinitely, each holding `-Xmx2048m`. Run `./gradlew --stop` after a toolchain bump. It only stops daemons that match this project's wrapper version, so also check `ps aux | grep java` for stray daemons from versions you tried and reverted, and kill those directly.

---

## 5. Scheduling (offline, AnkiDroid still owns it)

The target is that the watch shows the same card, the same buttons and the same intervals as Anki would, for SM-2 and FSRS. AnkiDroid stays the authority and schedules every grade again on write-back.

- The math is Anki's own code. rslib's `scheduler/states` (all 13 files, load balancer included) and `scheduler/timespan.rs` are vendored verbatim from Anki 26.05 (`e64c6b1`, the rslib AnkiDroid 2.25.1 bundles) under `core/vendor/anki`, with Anki's AGPL `LICENSE` and an `UPSTREAM.toml` of sha256s. Never edit them. CI runs `scripts/vendor-rslib.sh --check`, and bumping Anki is `scripts/vendor-rslib.sh --update <commit> <tag>` plus a review of the diff. The `core/anki-states` crate (a path dependency, not a workspace member, so the vendored `#[cfg(test)]` modules never build) compiles them against small stand-ins for the rest of rslib.
- `sched.rs` is the adapter, ported from rslib `scheduler/answering`: card fields to `CardState`, FSRS outcomes, fuzz, and the chosen state back to card fields. FSRS uses the `fsrs` crate 6.6.2 (Burn-free), while Anki 26.05 pins 5.2.0. Hard on the same day differs between the two, and `same_day_hard_stability` puts 5.2.0's value back.
- `queue.rs` builds the day's queue as rslib does: limits per deck and subdeck, review orders, the mixes, and sibling burying.
- `balance.rs` feeds the load balancer, which is on by default in Anki. It picks the quietest day in the fuzz range, so it has to know how many cards of the preset are due on each of the next 99 days. The phone counts them (`CollectionFacts.forecast`), a week further than that so the watch can go on offline.

What the ContentProvider gives, checked in AnkiDroid 2.25.1's source and against the real app:

- `OPTIONS` is the deck's whole config dict. The FSRS keys are always in it, with empty weights for the defaults. Whether FSRS is on is a collection setting that isn't exposed. Anki keeps a memory state with every card it schedules under FSRS, so the phone checks whether most cards reviewed lately have one (`rated:30 prop:s>0`). A few can have one without FSRS, such as cards imported with their progress. A card's own `fsrs_desired_retention` and `fsrs_decay` win over the preset. A deck's own desired retention isn't exposed either, so it is taken from the deck's reviewed cards when they agree.
- `next_review_times` are plain lengths ("10m", "6h"). AnkiDroid's own buttons mark a step within the learn-ahead time ("<10m") and show one that passes the end of the day in days ("1d"). `as_on_ankidroids_buttons` turns one into the other. After a grade the watch works the labels out itself.
- The load balancer setting isn't exposed. `labels_show_load_balancer` compares AnkiDroid's labels with and without it, and the phone remembers the last answer for syncs whose labels don't tell.
- A card last reviewed in an old version has no review time. It is then taken from the due day and the interval, as Anki does.
- A search that asks for `_id` only is cheap. Any other column makes AnkiDroid render every card it returns (about 7 ms each on a Pixel 8 Pro).

### Checks against the real Anki

- `scripts/anki-oracle.py` drives the real engine (`pip install anki==26.5`, macOS) through a month of reviews and a week offline with random deck options, and records every queue, button and stored schedule in `core/src/tests/fixtures/anki-26.05.json`. `core/src/tests/anki_oracle.rs` replays the week on the watch's code and must agree on all of it.
- `RecordedDecksTest` (phone) syncs the same decks through the real `AnkiDroidBridge` against `FakeAnkiDroid`, which evaluates Anki's searches. With `ORACLE_BATCHES=<folder>` it saves what it would send, and the core test then replays the week on those batches. `ANKI_ORACLE=<file>` makes both read a larger recording. Pass `--rerun` to Gradle, which doesn't see these variables.
- After a change to scheduling, record a few hundred fresh decks (`--count 60 --seed <n>`) and run both. The fixture only has 16.
- `RealDeckPreviewAuditTest` compares labels on a device with AnkiDroid. It only reads.

### Known gaps

- AnkiDroid doesn't expose the rollover hour (ankidroid/Anki-Android#20773) or the learn-ahead time, so both sides use Anki's defaults, 4am and 20 minutes. With another rollover hour, cards reviewed or synced between the two hours count on the wrong day.
- Cards that tie in the review order. Anki breaks the tie with the time the card was last changed, which isn't exposed. The watch uses the last review.
- A card without a memory state in an FSRS deck, whose state Anki would rebuild from the review log.
- Filtered decks, limits set for one deck only on a subdeck, `newCardsIgnoreReviewLimit`, "apply all parent limits", and new cards gathered from the highest position or at random.
- Collections without any review yet, where the age that seeds the random orders can't be read, and FSRS turned on before anything was reviewed.
- A deck's own desired retention, until a card reviewed with it is in the pool.
- Review orders other than by due date with a backlog larger than the pool, which holds the most overdue cards.
- The balancer leaves out the suspended reviews of a preset that has more than 200 of them, and siblings in decks with another preset.

## 6. Card rendering (native, no WebView)
AnkiDroid's `CardContentProvider` compiles flashcard templates and outputs HTML. Wear OS devices frequently ship no WebView provider (for example the Galaxy Watch), so constructing a `WebView` throws `UnsupportedOperationException` and crashes the app. We render cards natively instead.
- Rust `clean_html`: sanitizes the card HTML for display and TTS. It strips tags, removes HTML comments (Anki hides fields like `{{Pitch Accent}}` inside them) and `[sound:...]` refs, and converts furigana `<ruby>base<rt>reading</rt></ruby>` to `base(reading)`.
- Compose rendering: the watch shows the display HTML as Compose text (`AnnotatedString.fromHtml`, no interop `TextView`) in a vertically scrolling `Column` (never a nested scrollable that passes infinite constraints). Grade buttons are opaque curved segments along the bottom bezel, all the same angular width. One handler maps a tap to the segment under it by angle and depth (`pillAt`), so a tap on the answer never grades, and it shares its gestures with the scrolling answer, so a swipe starting over the buttons still scrolls. Any text larger than the default (system font size or the app's own text size) swaps them for ordinary buttons below the answer (`usesLargeTextLayout`), because the curved ones would cover it.
- Round edge (`CardSides`): the progress ring opens at the top around the clock (`clockHalfSweep`, which follows the font size) and closes when the clock is hidden. `EdgeScrim` fades card text out before the ring, and the scroll indicator sits inside it. It also keeps the height of the curved show-answer hint clear, and the question's bottom padding matches so the last line can scroll above it.
- TalkBack in a review: each side sets its text as the `paneTitle`, which is what gets spoken when the card changes. Labelled overlays must be no bigger than what they label, because Android hides anything a later labelled element covers.
- Reviewer filters, as AnkiDroid applies them (phone side, `AnkiDroidBridge.sidesOf`): the provider leaves `{{type:Field}}` as a raw `[[type:Field]]` and sends no note type stylesheet. The bridge fills the placeholder from the note's field the way AnkiDroid does when nothing was typed (`core/src/typeanswer.rs`). It also writes the note type's simple class rules inline, night-mode rules first (`core/src/css.rs`), so the CSS-less watch renderer still shows cloze styling.
- Hidden parts of a question: elements that their own markup hides (`display: none`, as behind a `{{hint:}}`) are left out of the question (`question_html`) and shown with the answer, since nothing can be opened on the watch.
- Image occlusion: Anki draws the masks with a script, so `core/src/occlusion.rs` reads them from the `data-shape` elements and `OcclusionMasks.kt` draws them on the picture. That takes the picture, which only a sync server gives (§12). A question whose picture would show without its masks has a note in its place, because the picture gives the answer away. That goes for cards from the phone, for a mask that can't be read and for the add-on Image Occlusion Enhanced, whose masks are SVG pictures. A picture that was replaced under the same name isn't downloaded again (§12), so new masks can end up on the old one.
- Sized runs on the native path (`HtmlText`): card CSS sizes display text for a phone (a 125px kanji is about 30% of AnkiDroid's width), but the watch's body text is boosted, so the core's px/18 scale would make that glyph over half the screen. `cardTextFromHtml` keeps half of a size's step above the body text (`EMPHASIS_SLOPE`) and caps a run at 30% of the screen width (`MAX_RUN_WIDTH_FRACTION`). Any text with sized runs also drops the theme's fixed line height, which otherwise stacks larger lines on each other. Bitmap sides are not capped.
- Rich fidelity via phone-rendered bitmaps: images, inline SVG, CSS overlines and borders can't render natively. Cards that need them (`CardBitmapRenderer.needsRichRendering`) are rendered on the phone (which has a WebView) into a PNG, streamed to the watch as a per-card Data Layer asset, cached (`CardImageCache`), and shown by `CardSideContent` in place of the cleaned text. The native text path above remains the fallback when no bitmap is cached. The decision reads CSS declarations in the card HTML only (inline styles or a `<style>` block in a field; the provider does not send the note type's stylesheet). Never match a deck, note type or class name.
- Card images follow the watch's text size: the watch publishes system font scale times its own text size on `/text_scale`, and the phone renders with that as the WebView's `textZoom`. A change reaches the images at the next sync.
- The bitmap page matches AnkiDroid's card WebView: the body gets `card card{ord+1} nightMode night_mode` (the watch is always dark). The note type's CSS is not in the provider's card HTML, so the caller passes it to `syncBitmapsForBatch(batch, noteCss)`, and it is injected after the base styles as in AnkiDroid's card template. Its `.nightMode` overrides apply, while AnkiDroid's `body.night_mode` colors win over `.card`, on a transparent background. The note CSS never feeds the bitmap gate. Sides with Anki's MathJax delimiters (`\(..\)`, `\[..\]`, never `$`) go through the bitmap path and load the bundled MathJax 3 SVG build (`phone/src/main/assets/mathjax/`, no fonts needed). Capture waits until the `mathjax-needs-to-render` body class is removed after typesetting.

### Keeping it smooth
Compose already draws through the GPU (HWUI on the RenderThread). What costs frames on a watch is main-thread work and redrawing the same chrome every frame. The review screen follows these rules:
- No IO or decoding in composition. `CardBitmaps` decodes card PNGs on `Dispatchers.IO`, scaled to the screen width, straight into `Bitmap.Config.HARDWARE` (uploaded to a GPU texture on the decoding thread), and `PrefetchUpcoming` decodes those of the next cards in advance.
- Per-card text is parsed off the transition frame. The Rust HTML passes (answer split, display HTML, plain text) for upcoming cards run on a background dispatcher (`PrefetchUpcoming`, `ParsedCards`), so the frame that shows a card only swaps already-built strings. A cache miss parses inline, which is the first card of a session.
- Static chrome sits in one cached layer. The progress ring, curved labels and grade segments share a single `Modifier.cachedLayer()` (an offscreen `graphicsLayer`) per side, so scrolling the card composites a texture instead of re-rasterizing arcs and rotated glyphs. Keep it to one layer per screen, because each extra full-screen layer is another full-screen fill (check with `adb shell setprop debug.hwui.overdraw show`).
- No native calls in draw lambdas. Read session state once per grade (`remember(session, cardCompletedTrigger)`).
- Curved text without warping. `curvedLabelStyle` sets `WarpOffset.None`, so use it for every curved label. Warped curved text (the API 34+ default) builds a `Path` per glyph on the main thread and fills it with stencil-and-cover on the GPU. Plain curved text draws from the glyph cache and looks the same at our label sizes.
- No symbol glyphs in `Text`. A character the default font lacks (an arrow, say) loads a fallback font on the frame that first shows it, so use a vector drawable instead.

To profile, build `:wear:assembleBenchmark` (R8, not debuggable, debug-signed, `profileable`), seed
decks with `just seed-decks <serial>`, which installs the debug build, install the benchmark APK
over it, then compile with its baseline profile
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

- Pool (phone, `AnkiDroidBridge.fetchDuePool`): per deck, it holds AnkiDroid's own queue for today (the schedule query asked for the deck's whole `deck_count`, up to 250 cards, in AnkiDroid's order, each card marked `queued_day`), cards in learning, cards held back today by a limit or a sibling (`buried_until_day` for those AnkiDroid buried), reviews due in the next 7 days (`due_day`, an absolute Anki day), and new cards for a week in Anki's gather order within every deck's limit. The batch's `queue_day` says the queue for that day is complete (the counts vouch for it). `new.perDay` is the deck's effective limit. The provider only exposes the preset's, so when the limit binds it is read off today's queue as new cards queued plus `introduced:1`. The pool is capped at 400 cards and drops the furthest days first, and rich bitmaps are rendered only for near-term cards. Older AnkiDroid builds without the `cards` URI get today's batch only.
- Subdecks travel with their options and limits in the batch (`subdecks`), since each schedules and limits its own cards.
- Day model (`core/src/day.rs`): Anki day numbers with a rollover hour of 4am (see the known gaps in §5).
- Today's queue (`pool_today_batch`): on the `queue_day`, AnkiDroid's queued cards are the whole day, since it already applied every limit including deck-level overrides. On other days `queue.rs` builds the queue the way rslib v3 does. The limits count local grades per Anki day (`grade_log`). `ReviewSession.fromPool` builds the session. Grading advances the card with `sched.rs`, stores its next due day or due time and buries siblings as the deck's options say, and undo reverts all of it. As in Anki, a requeued learning card that isn't due yet waits behind the remaining new and review cards, and is shown early (learn-ahead) only once nothing else is left. A fresh pool from the phone replaces stored cards except those with answers still buffered, or graded and confirmed after the pool was read, because a pool can overtake the confirmation. A deck that arrives later gets a card graded elsewhere as graded.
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
  screen), `refreshDeck` (asks the phone for that deck's latest cards, or syncs with the server).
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
the first new and the most overdue cards, and `writeAnswers`, the confirmed write-back procedure) and
`DeckSelector` (keeps `(did:...)` last). `:phone`'s `AnkiDroidBridge` is a facade that maps it to
the `Wearos*` types and owns the pool, the new-limit inference and the `read_only` gate.
- No Rust, KSP or `../bindings` in the library. It must build on its own (JitPack builds only it).
- `.github/workflows/publish.yml` publishes it to GitHub Packages on `v*` tags (tests first; the
  registry never overwrites a version). `jitpack.yml` builds the same module.
- Check a release locally with `./gradlew :ankidroid-provider:publishToMavenLocal
  -PreleaseVersion=0.0.1-test` and inspect the POM and AAR. Delete it from `~/.m2` afterwards.

---

## 12. Collection on the watch (`:anki-collection`)
For using the watch without a phone, `AnkiCollection` keeps a whole Anki collection and syncs it with a self-hosted sync server. The engine is Anki's own, in the package AnkiDroid publishes (`anki-android-backend`), so scheduling, card templates, undo and the sync protocol are not reimplemented.
- Pinned to the version AnkiDroid ships, which is also the version of the vendored scheduler (§5). Newer packages have no native code in the AAR.
- Never upload a whole collection (`setUpload(true)`), because that replaces what is on the server. A server without cards is reported, and a conflict waits for the user to accept the server's copy.
- Always set the endpoint. The engine uses AnkiWeb when it is missing. `SyncServerUrl` refuses AnkiWeb addresses.
- From Android 17 on, a server on the home network needs `ACCESS_LOCAL_NETWORK`, which the system asks about as "nearby devices". Without it every connection to one just fails, 10.0.2.2 on an emulator included.
- `just test-sync` runs the sync tests. Each starts Anki's own server on a free port (`sync-testing/SyncServerRule`, shared by both modules) and checks the result as a second client (`scripts/anki-sync-client.py`). `AnkiCollectionSyncTest` covers the collection, and `SyncServerJourneyTest` the watch app by touch: signing in, reviewing, a server that is away, a conflict and signing out. The recipe installs `anki==26.5` for them. With plain Gradle, set `ANKI_PYTHON` to a Python that has it. They are skipped without it, except on CI.
- `just check-sync-server <serial>` does the main path on a Wear emulator, with the engine for Android, the network and the tile. It starts its own server and clears the app's data.
- On the watch, `ServerDecks` holds the account and the collection. While an account is signed in it is the only source of cards: `WearSyncService` ignores the phone, and no grades go to it. Otherwise one review could reach the server twice.
- `CollectionSession` puts the engine behind the interface of the core's `ReviewSession`, so the review screens are shared. Grades go straight into the collection.
- Deck counts are written to a file after every review and sync, because the tile, complication and widget must not open the collection. Cards also come due by themselves, so `ServerCountsWorker` counts again when the next learning card is due and when the day changes.
- The engine throws its own exceptions, for a damaged collection or a full disk. Wrap its use in `usingCollection`, which catches those and nothing else. A card with a broken template shows what is wrong with it, as in Anki.
- The engine's undo history also has the choice of a deck in it, which a sync can bring about. `canUndoAnswer` only counts answers, and `CollectionSession.answerCard` takes the id of the card on screen, so that a grade can't land on another one.
- The engine locks the collection during a sync. Run anything a review waits for in `ServerDecks.aheadOfSync`, which stops a sync that takes longer than two seconds. The background sync tries again.
- `ServerDecks.needsUser` puts "Reviews aren't syncing" on the deck list, after a day without a sync or at once when trying again can't help.
- Signing in forgets the phone's cards and takes back the reviews that wait for it in the Data Layer, or they would reach the server through AnkiDroid as well. Signing out asks the phone for its decks again. Both go on when the app is closed half-way. Grades that still wait for the phone are only dropped after the user agrees.
- When the server refuses the account, as after a new password, the user signs in again on the same collection. Signing out would delete reviews that aren't synced.
- The media as a whole isn't synced, since it can be gigabytes. After a sync, `ServerMedia` downloads the pictures of the cards for the next three days by name (`MediaDownload`, the form request of Anki's older clients, which a server gives at most 25 files and about 2.5 MB at a time and refuses when one is missing). One pass is bounded in requests and bytes, and the next goes on from there. A review asks for the pictures of its next cards in between. `PictureStore` keeps them at the size of the screen, up to 40 MB, and puts dark drawings without a background on white. With more than that, the cards due first come first, and the rest is not asked for. A picture that was replaced under the same name stays as it was.
- The core drops `<img>`, so `PictureMarks` puts a mark with the name in the text, and `HtmlText` draws the picture there. One that isn't on the watch shows as "[picture]", and it stays that way while the card is open. MathJax shows as its source.
- Sounds come the same way, but only while cards are read aloud, into a second store (`MediaFiles`). `SoundMarks` carries their names through the core, and `ParsedCards` takes them out again per side. `ReadAloud` plays a side's recordings in place of the voice, which reads it when none is on the watch or can be played. The first card with a missing recording waits up to three seconds for it, and later cards not at all while that download still hangs. A side with nothing but a recording shows "[sound]", and a video "[video]". Cards from the phone don't have recordings, because AnkiDroid's provider doesn't give out media.
- Android's own connections only reach a server without a certificate because of `usesCleartextTraffic`. The engine's never followed that setting.
- From Android 17 a server on the home network needs the `ACCESS_LOCAL_NETWORK` runtime permission.
- To try it by hand, `just sync-server` runs a server with sample cards and prints how to sign in. Add `--lan` for a real watch on the same network.

---

## 13. Watch surfaces and app quality
- Surfaces: a tile (`AnkiTileService`, Material3TileService), a complication (`AnkiComplicationService`: short text, long text, ranged progress) and a Wear OS 7 widget (`DueCardsWidget`, alpha Glance Wear + Remote Compose; small and large containers). `WearSurfaceUpdater` updates all three after a phone sync (`refresh`, which waits for the widget push since the listener's process can die once it returns) and when the app stops (`requestRefresh`; grades change the counts). The carousel picker only lists `BIND_TILE_PROVIDER` services, so the widget service declares that action too and is enabled from API 37 only (`values-v37/bools.xml`), keeping older watches to the one tile. The widget API has no timed refresh, so it shows absolute times ("at 14:35"), never countdowns. Add it on an emulator with `adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile --ecn component fi.nikosavola.wearforankidroid/fi.nikosavola.wearforankidroid.wear.DueCardsWidgetService --ei type 1` (2 for small).
- Emulator decks without a phone: emulators can't pair without the Play Store Wear OS app, and GMS won't deliver a data item back to the node that wrote it. Seed demo decks with the instrumentation helper `DemoDeckSeeder` instead (`./gradlew :wear:installDebug :wear:installDebugAndroidTest`, then `adb shell am instrument -w -e seed true -e class fi.nikosavola.wearforankidroid.wear.DemoDeckSeeder fi.nikosavola.wearforankidroid.test/androidx.test.runner.AndroidJUnitRunner`). It does nothing without `-e seed true`. Never pass that to a real watch, because it replaces the deck list.
- Ongoing review: `ReviewOngoing` posts an OngoingActivity notification while a session has cards left (no foreground service; the session is foreground UI only), so the watch face links back into the review.
- State: the screen stack and the session live in `WatchViewModel`. After process death the session is rebuilt from the pool, and buffered answers are never lost.
- Round edge on lists: start with `ListTitle`, give free text `roundTextInset()`, and draw `ListEdgeFade()` over the list. The fade only covers `SAFE_MARGIN`, so it can't hide text that sits too close.
- Cards that do nothing on tap use `StaticCard`, or TalkBack announces them as buttons.
- ABIs: both apps package only the ABIs the Rust core is built for (`abiFilters`). Dependencies ship more, and a device picking one of those would crash without the core.
- Clock: list screens pass `clockAtTop` as `timeText`. `ScreenScaffold`'s own clock comes back over scrolled content when scrolling stops. The scaffold also draws the scroll indicator, so don't add another.
- Review flow: tapping a deck, or the tile, opens its first card with no screen in between. Decks with cards due come first. The hold menu on a deck row has "Learn new cards", refresh and remove. The finished screen leads to the next deck with cards ready.
- Pinch (`Pinch.kt`): the system's one-handed gesture (Wear OS 7, a double pinch on a Pixel Watch) shows the answer, grades Good and goes to the next deck. The system decides when a hint shows, about 2.5 seconds after the screen opens and never again once the gesture was used. On an API 37 emulator, `cmd IWearGestureService gesture DoublePinch` pinches and `cmd IWearGestureService hint clear <pkg>` brings the hints back.
- Leaving a review keeps its session for a while (`WatchViewModel.leaveReview`), so opening the deck again after a stray back swipe continues it, undo included.
- Undo is offered only while the phone hasn't applied the grade, and also on the finished screen.
- The finished screen ignores taps until it has faded in, because the last grade button sits where "Next" appears.
- Release resources: Play services reads `android_wear_capabilities` by name, so `phone/src/main/res/raw/keep.xml` keeps it through shrinking. Check with `aapt2 dump resources` on a release APK, since debug builds always have it.
- Theme: always black backgrounds (Wear guideline), and phone-rendered card images are white-on-transparent, so there is no light theme.
- Phone set-up: `SetupCard` replaces the status chip until AnkiDroid access, a watch with the app and a first sync are there. The watch is found through the capability `anki_wear_watch`, which only versions with this card advertise. Without access to the cards, nothing else shows.
- Phone sync: `SyncService.state` holds the one state of a sync the user started, for the screen and the notification.
- Phone: one lazy list on compact windows (Sync is a FAB), and `SupportingPaneScaffold` from 600dp. The pane scaffold's auto-focus is off (`shouldAutoFocusCurrentDestination = false`, set through the primary constructor because `copy()` resets it). Otherwise the search field grabs focus and the keyboard opens on every launch.
