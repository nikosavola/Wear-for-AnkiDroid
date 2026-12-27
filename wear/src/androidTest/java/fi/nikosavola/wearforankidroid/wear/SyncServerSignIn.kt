package fi.nikosavola.wearforankidroid.wear

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Signs in to a sync server through the app's own screen, for scripts/check-sync-server.py. `adb
 * shell input text` can't, because it goes around the watch keyboard. Skipped without `-e server
 * <address>`, so running the instrumented suite never changes the account on a watch.
 */
@RunWith(AndroidJUnit4::class)
class SyncServerSignIn {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  @Test
  fun signIn() {
    val server = InstrumentationRegistry.getArguments().getString("server")
    assumeTrue("pass -e server <address> to sign in", server != null)
    instrumentation.startActivitySync(
      Intent(instrumentation.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    press("Sync server")
    fill("Server address", server.orEmpty())
    fill("Username", "user")
    fill("Password", "pass")
    press("Sign in")
    if (instrumentation.targetContext.asksForHomeNetwork()) press("Allow")
    find("Synced")
  }

  private fun Context.asksForHomeNetwork(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
      checkSelfPermission(ACCESS_LOCAL_NETWORK) != PERMISSION_GRANTED

  private fun fill(label: String, text: String) {
    val value = Bundle()
    value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    act(label, AccessibilityNodeInfo.ACTION_SET_TEXT, value)
  }

  private fun press(label: String) = act(label, AccessibilityNodeInfo.ACTION_CLICK)

  // Something that is still moving under a scroll refuses, so it is looked up again.
  private fun act(label: String, action: Int, arguments: Bundle? = null) {
    val done =
      (1..TRIES).any {
        find(label) { node -> node.isEnabled && node.actionList.any { it.id == action } }
          .performAction(action, arguments)
          .also { SystemClock.sleep(POLL_MILLIS) }
      }
    check(done) { "$label can't be used" }
  }

  /** Scrolls down, and up again from the end, until something that starts with [label] is there. */
  private fun find(
    label: String,
    matches: (AccessibilityNodeInfo) -> Boolean = { true },
  ): AccessibilityNodeInfo {
    var scroll = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
    val deadline = SystemClock.uptimeMillis() + WAIT_MILLIS
    while (SystemClock.uptimeMillis() < deadline) {
      // The cache lags behind a scroll, and what it still shows can't be used.
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        instrumentation.uiAutomation.clearCache()
      }
      val nodes = instrumentation.uiAutomation.rootInActiveWindow?.tree().orEmpty()
      nodes
        .firstOrNull { matches(it) && it.spokenLabel().startsWith(label) }
        ?.let {
          return it
        }
      if (nodes.firstOrNull { it.isScrollable }?.performAction(scroll) == false) {
        scroll =
          AccessibilityNodeInfo.ACTION_SCROLL_FORWARD +
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD - scroll
      }
      SystemClock.sleep(POLL_MILLIS)
    }
    val shown = instrumentation.uiAutomation.rootInActiveWindow?.tree().orEmpty()
    error(
      "nothing starts with $label in ${shown.map { it.spokenLabel() }.filter(String::isNotEmpty)}",
    )
  }

  private fun AccessibilityNodeInfo.tree(): List<AccessibilityNodeInfo> =
    listOf(this) + (0 until childCount).mapNotNull(::getChild).flatMap { it.tree() }

  // A button's text and an empty field's label are in a child.
  private fun AccessibilityNodeInfo.spokenLabel(): String =
    (listOf(this) + (0 until childCount).mapNotNull(::getChild))
      .flatMap { listOf(it.contentDescription, it.text) }
      .firstOrNull { !it.isNullOrEmpty() }
      ?.toString()
      .orEmpty()

  private companion object {
    const val WAIT_MILLIS = 20_000L
    const val POLL_MILLIS = 400L
    const val TRIES = 5
  }
}
