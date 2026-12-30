package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.content.res.XmlResourceParser
import androidx.test.core.app.ApplicationProvider
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.wear.server.ServerAccountStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.xmlpull.v1.XmlPullParser

/** Only the settings may leave the watch in a backup, neither cards nor the key of an account. */
@RunWith(RobolectricTestRunner::class)
class BackupRulesTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()

  /** What each section of the rules leaves out, as "domain/path". */
  private fun excluded(rules: Int): List<Set<String>> {
    val parser: XmlResourceParser = context.resources.getXml(rules)
    val sections = mutableListOf<MutableSet<String>>()
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
      if (parser.eventType != XmlPullParser.START_TAG) continue
      if (parser.name == "exclude") {
        val domain = parser.getAttributeValue(null, "domain")
        sections.last() += "$domain/${parser.getAttributeValue(null, "path")}"
      } else {
        sections += mutableSetOf<String>()
      }
    }
    return sections.filter { it.isNotEmpty() }
  }

  @Test
  fun `cards and the account stay out of every backup`() {
    val url = (SyncServerUrl.parse("https://anki.example.org") as SyncServerUrl.Parsed.Valid).url
    ServerAccountStore(context).save(SyncAccount(url, "user", "key"))
    writeDecksCache(context.filesDir, ByteArray(1))
    CardImageCache.getImagePath(context, 1, "front").writeBytes(ByteArray(1))
    WatchSettings(context).ttsEnabled = true

    val files = context.filesDir.list().orEmpty().map { "file/$it" }
    val settings = File(context.dataDir, "shared_prefs").list().orEmpty().map { "sharedpref/$it" }
    val stored = (files + settings).toSet()

    val rules = excluded(R.xml.data_extraction_rules) + excluded(R.xml.backup_rules)
    assertEquals("backup, transfer and older versions", 3, rules.size)
    rules.forEach { assertEquals(setOf("sharedpref/watch_settings.xml"), stored - it) }
  }
}
