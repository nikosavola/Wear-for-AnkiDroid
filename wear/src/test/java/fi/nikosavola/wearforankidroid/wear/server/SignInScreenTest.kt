package fi.nikosavola.wearforankidroid.wear.server

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
class SignInScreenTest {
  @get:Rule val rule = createComposeRule()

  private val signedIn = mutableListOf<String>()

  private fun show() = rule.setContent {
    SignInScreen(signingIn = false) { server, username, password ->
      signedIn += "${server.value} $username $password"
    }
  }

  private fun type(field: Int, text: String) {
    rule.onAllNodes(hasSetTextAction())[field].performScrollTo().performTextInput(text)
  }

  private val signIn
    get() = rule.onNode(hasText("Sign in") and hasClickAction()).performScrollTo()

  @Test
  fun `what was typed is used to sign in`() {
    show()
    signIn.assertIsNotEnabled()

    type(0, "nas:8080")
    type(1, "me")
    type(2, "secret")

    rule.onNodeWithText("Not encrypted", substring = true).assertExists()
    signIn.assertIsEnabled().performClick()
    assertEquals(listOf("http://nas:8080/ me secret"), signedIn)
  }

  @Test
  fun `the keyboard signs in after the password`() {
    show()
    val fields = rule.onAllNodes(hasSetTextAction())
    listOf("nas", "me").forEachIndexed { index, text ->
      type(index, text)
      fields[index].performImeAction()
    }
    assertEquals(emptyList<String>(), signedIn)

    type(2, "secret")
    fields[2].performImeAction()

    assertEquals(listOf("http://nas/ me secret"), signedIn)
  }

  @Test
  fun `the keyboard doesn't sign in with a field missing`() {
    show()
    type(2, "secret")
    rule.onAllNodes(hasSetTextAction())[2].performImeAction()

    assertEquals(emptyList<String>(), signedIn)
  }

  @Test
  fun `AnkiWeb is refused before signing in`() {
    show()
    type(0, "ankiweb.net")
    type(1, "me")
    type(2, "secret")

    rule.onNodeWithText("AnkiWeb only allows", substring = true).assertExists()
    signIn.assertIsNotEnabled()
  }
}
