package fi.nikosavola.wearforankidroid.wear.server

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.content.pm.PackageManager.PERMISSION_DENIED
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** From Android 17 on, an app has to ask before it can reach a server on the home network. */
@RunWith(RobolectricTestRunner::class)
@Config(
  sdk = [Build.VERSION_CODES.CINNAMON_BUN],
  qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi",
)
class HomeNetworkPermissionTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private val signedIn = mutableListOf<String>()

  private fun signIn() {
    rule.setContent {
      SignInScreen(signingIn = false) { server, username, password ->
        signedIn += "${server.value} $username $password"
      }
    }
    listOf("nas:8080", "me", "secret").forEachIndexed { field, text ->
      rule.onAllNodes(hasSetTextAction())[field].performScrollTo().performTextInput(text)
    }
    rule.onNode(hasText("Sign in") and hasClickAction()).performScrollTo().performClick()
    rule.waitForIdle()
  }

  private fun answer(result: Int) {
    rule.onNodeWithText("The watch will ask", substring = true).assertExists()
    val request = shadowOf(rule.activity).lastRequestedPermission
    assertEquals(listOf(ACCESS_LOCAL_NETWORK), request.requestedPermissions.toList())
    assertEquals("signed in before the answer", emptyList<String>(), signedIn)
    rule.runOnUiThread {
      rule.activity.onRequestPermissionsResult(
        request.requestCode,
        request.requestedPermissions,
        intArrayOf(result),
      )
    }
    rule.waitForIdle()
  }

  @Test
  fun `the watch asks first and signs in once it is allowed`() {
    signIn()
    answer(PERMISSION_GRANTED)
    assertEquals(listOf("http://nas:8080/ me secret"), signedIn)
  }

  @Test
  fun `a refusal still tries, for servers on the internet`() {
    signIn()
    answer(PERMISSION_DENIED)
    assertEquals(listOf("http://nas:8080/ me secret"), signedIn)
  }

  @Test
  fun `the watch doesn't ask again once it is allowed`() {
    shadowOf(rule.activity.application).grantPermissions(ACCESS_LOCAL_NETWORK)
    signIn()
    assertNull(shadowOf(rule.activity).lastRequestedPermission)
    assertEquals(listOf("http://nas:8080/ me secret"), signedIn)
  }

  private fun showUnreachable() = rule.setContent {
    val server = SyncServerUrl.parse("nas") as SyncServerUrl.Parsed.Valid
    val failure = SyncOutcome.Failed(SyncOutcome.Reason.NETWORK, "no route")
    SyncServerScreen(
      account = SyncAccount(server.url, "me", "key"),
      syncState = ServerSyncState.Problem(failure),
      lastSyncMillis = 0,
      signingIn = false,
      actions = SyncServerActions({ _, _, _ -> }, {}, {}, {}),
    )
  }

  @Test
  fun `an unreachable server at home is explained by the missing permission`() {
    showUnreachable()
    rule.onNodeWithText("allow Nearby devices", substring = true).assertExists()
  }

  @Test
  fun `the permission isn't blamed once it is given`() {
    shadowOf(rule.activity.application).grantPermissions(ACCESS_LOCAL_NETWORK)
    showUnreachable()
    rule.onNodeWithText("Can't reach the server.").assertExists()
  }
}
