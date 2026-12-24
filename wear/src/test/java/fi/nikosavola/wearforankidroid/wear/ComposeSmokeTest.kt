package fi.nikosavola.wearforankidroid.wear

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.wear.compose.material3.Text
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Proves Compose UI testing runs under Robolectric (createComposeRule + NATIVE graphics). When this
 * fails with the others, the setup is broken and not the app.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposeSmokeTest {
  @get:Rule val composeRule = createComposeRule()

  @Test
  fun rendersAndFindsText() {
    composeRule.setContent { Text("AnkiDroid Wear") }
    composeRule.onNodeWithText("AnkiDroid Wear").assertIsDisplayed()
  }
}
