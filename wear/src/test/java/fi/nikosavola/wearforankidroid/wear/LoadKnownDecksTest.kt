package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.serializeDecks

@RunWith(RobolectricTestRunner::class)
class LoadKnownDecksTest {
  private val filesDir = ApplicationProvider.getApplicationContext<Context>().filesDir

  @Test
  fun `the latest list counts`() {
    assertTrue(loadKnownDecks(filesDir).isEmpty())

    assertTrue(writeDecksCache(filesDir, serializeDecks(listOf(DeckInfo(1, "Old")))))
    assertTrue(writeDecksCache(filesDir, serializeDecks(listOf(DeckInfo(2, "New")))))

    assertEquals(listOf(DeckInfo(2, "New")), loadKnownDecks(filesDir))
  }

  @Test
  fun `a list that can't be read counts as none`() {
    writeDecksCache(filesDir, byteArrayOf(0x7, 0x2, 0x1))

    assertTrue(loadKnownDecks(filesDir).isEmpty())
  }
}
