package fi.nikosavola.wearforankidroid.phone

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val WATCH_CHECK_MS = 5_000L

class MainActivity : ComponentActivity() {
  // UI state + light orchestration live in the ViewModel (survives config changes); this Activity
  // is just the framework boundary (permissions, service start, clipboard).
  internal val vm: PhoneViewModel by viewModels()

  private val cardAccessRequest =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) {
        // onResume may already have picked the grant up.
        if (vm.cardAccess != CardAccess.GRANTED) onCardAccessGranted()
      } else {
        // rationale=false right after a denial means "don't ask again" (or no such permission).
        vm.cardAccess =
          when {
            !ankiDroidPermissionDefined() -> CardAccess.ANKIDROID_MISSING
            shouldShowRequestPermissionRationale(ANKIDROID_PERMISSION) -> CardAccess.DENIED
            else -> CardAccess.BLOCKED
          }
      }
    }

  // Sync still runs without it; the request only matters for the progress notification.
  private val notificationRequest =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

  private val actions by lazy {
    PhoneActions(
      onSync = ::triggerSyncToWatch,
      onRequestCardAccess = ::requestCardAccess,
      onGetAnkiDroid = ::getAnkiDroid,
      onOpenAppSettings = ::openAppSettings,
      onOpenStoreOnWatch = ::openWatchStore,
      onRefreshDecks = ::forceSyncWithAnkiDroid,
      onCopyReport = ::copyDebugInfo,
      onStudyDeck = ::studyInAnkiDroid,
      onBrowseDeck = ::browseInAnkiDroid,
    )
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent { AnkiPhoneTheme { PhoneScreen(vm, actions) } }

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.RESUMED) {
        while (true) {
          vm.refreshWatch()
          delay(WATCH_CHECK_MS)
        }
      }
    }

    // A recreated Activity keeps the VM's access state; only a fresh launch prompts.
    if (savedInstanceState == null || vm.cardAccess == CardAccess.UNKNOWN) {
      requestCardAccess()
      // Schedule (or cancel) the recurring background sync per the saved preference. WorkManager
      // keeps an already-running schedule (KEEP), so this is safe on every launch.
      lifecycleScope.launch(Dispatchers.IO) { AutoSync.applyFromSettings(applicationContext) }
    }
  }

  override fun onResume() {
    super.onResume()
    // A background auto-sync may have run while we were away; refresh the relative time.
    vm.updateLastSyncLabel()
    if (vm.cardAccess == CardAccess.GRANTED) return
    if (hasCardAccess()) {
      // Back from the app's system settings page.
      onCardAccessGranted()
    } else if (vm.cardAccess == CardAccess.ANKIDROID_MISSING && ankiDroidPermissionDefined()) {
      // Back from the store with AnkiDroid installed.
      requestCardAccess()
    }
  }

  private fun hasCardAccess() =
    checkSelfPermission(ANKIDROID_PERMISSION) == PackageManager.PERMISSION_GRANTED

  private fun ankiDroidPermissionDefined(): Boolean =
    try {
      packageManager.getPermissionInfo(ANKIDROID_PERMISSION, 0)
      true
    } catch (_: PackageManager.NameNotFoundException) {
      false
    }

  private fun onCardAccessGranted() {
    vm.cardAccess = CardAccess.GRANTED
    vm.loadDecks()
  }

  private fun requestCardAccess() {
    when {
      hasCardAccess() -> {
        onCardAccessGranted()
      }
      !ankiDroidPermissionDefined() -> {
        vm.cardAccess = CardAccess.ANKIDROID_MISSING
      }
      vm.cardAccess == CardAccess.BLOCKED -> {
        openAppSettings()
      }
      else -> {
        cardAccessRequest.launch(ANKIDROID_PERMISSION)
      }
    }
  }

  private fun getAnkiDroid() {
    val id = "details?id=$ANKIDROID_PACKAGE"
    for (page in listOf("market://$id", "https://play.google.com/store/apps/$id")) {
      try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)))
        return
      } catch (_: ActivityNotFoundException) {
        // The next address may have an app that opens it.
      }
    }
  }

  private fun openWatchStore(watch: WatchState.WithoutApp) {
    openStoreOnWatch(this, watch)
    Toast.makeText(this, "Look at your watch", Toast.LENGTH_SHORT).show()
  }

  private fun openAppSettings() {
    startActivity(
      Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null),
      ),
    )
  }

  // AnkiDroid's own home-screen deck shortcut: selects the deck and opens its reviewer.
  private fun studyInAnkiDroid(deckId: DeckId) =
    openInAnkiDroid(
      Intent()
        .setClassName(ANKIDROID_PACKAGE, "com.ichi2.anki.IntentHandler")
        .putExtra("EXTRA_DECK_ID", deckId.value),
    )

  private fun browseInAnkiDroid(deckName: String) =
    openInAnkiDroid(
      Intent(
          Intent.ACTION_VIEW,
          Uri.Builder()
            .scheme("anki")
            .authority("x-callback-url")
            .path("/browser")
            .appendQueryParameter("search", deckSearch(deckName))
            .build(),
        )
        .setPackage(ANKIDROID_PACKAGE),
    )

  private fun openInAnkiDroid(intent: Intent) {
    try {
      startActivity(intent)
    } catch (e: ActivityNotFoundException) {
      Toast.makeText(this, "This AnkiDroid version can't open that", Toast.LENGTH_SHORT).show()
    }
  }

  /**
   * Re-query the deck list from AnkiDroid's ContentProvider and redraw. Note: AnkiDroid caches its
   * collection in-process, so a brand-new deck may only appear here after AnkiDroid itself reloads.
   */
  private fun forceSyncWithAnkiDroid() {
    if (!hasCardAccess()) {
      requestCardAccess()
      return
    }
    vm.loadDecks(asked = true) { answered ->
      val reader = getSystemService(AccessibilityManager::class.java)
      if (!answered) {
        Toast.makeText(this, PhoneViewModel.NO_ANSWER, Toast.LENGTH_LONG).show()
      } else if (reader.isTouchExplorationEnabled) {
        // Others see the indicator go.
        Toast.makeText(this, "Decks reloaded", Toast.LENGTH_SHORT).show()
      }
    }
  }

  /** Sync in [SyncService], which goes on when the app is left. */
  private fun triggerSyncToWatch() {
    if (!vm.canSync) return
    // Notification permission is runtime-gated on API 33+; ask so the background progress shows.
    if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
          PackageManager.PERMISSION_GRANTED
    ) {
      notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    SyncService.start(this)
  }

  /** Copy the debug report to the clipboard so it can be pasted into a bug report. */
  private fun copyDebugInfo(text: String) {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Wear for AnkiDroid debug info", text))
    Toast.makeText(this, "Copied debug info", Toast.LENGTH_SHORT).show()
  }
}
