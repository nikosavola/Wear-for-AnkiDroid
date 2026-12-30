package fi.nikosavola.wearforankidroid.collection

import android.graphics.BitmapFactory
import fi.nikosavola.wearforankidroid.synctest.SyncServerRule
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import net.ankiweb.rsdroid.testing.RustBackendLoader
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private const val TIP = "iso k\u00e4rki & 50%.png"
private const val ANIMALS = "cat & dog.wav"
private const val PERCENT = "100%25.wav"
private val PHOTOS = List(3) { "photo $it.png" }

/** Files from Anki's own server, put there by another client. */
@RunWith(RobolectricTestRunner::class)
class MediaDownloadTest {
  private val folder = TemporaryFolder()
  private val server = SyncServerRule { folder.root }

  @get:Rule val rules: RuleChain = RuleChain.outerRule(folder).around(server)

  private fun withCollection(seed: String = "media", test: (AnkiCollection, SyncAccount) -> Unit) {
    server.client(seed)
    AnkiCollection.open(File(folder.root, "watch"), RustBackendLoader::ensureSetup).use {
      val account = (it.signIn(server.url, "user", "pass") as SignInOutcome.SignedIn).account
      assertEquals(SyncOutcome.Synced(downloadedAll = true), it.sync(account))
      test(it, account)
    }
  }

  @Test
  fun `the pictures of the next days are found and downloaded by name`() =
    withCollection { collection, account ->
      val cards = collection.cardsWithMedia(days = 3, withSounds = false)
      val names = cards.flatMap { collection.mediaOf(it).pictures }.toSet()
      val download = MediaDownload(account)

      assertEquals(setOf("map.png", TIP, "gone.png") + PHOTOS, names)
      val files = checkNotNull(download.fetch(listOf("map.png", TIP)))
      assertEquals(setOf("map.png", TIP), files.keys)
      val map = checkNotNull(files["map.png"])
      assertEquals(300, BitmapFactory.decodeByteArray(map, 0, map.size).width)
    }

  @Test
  fun `sounds are found and downloaded by name too`() = withCollection { collection, account ->
    val pictures = collection.cardsWithMedia(days = 3, withSounds = false)
    val cards = collection.cardsWithMedia(days = 3, withSounds = true)
    val names = cards.flatMap { collection.mediaOf(it).sounds }.toSet()

    assertEquals(2, (cards - pictures.toSet()).size)
    assertEquals(setOf(ANIMALS, PERCENT, "gone.mp3"), names)
    val files = checkNotNull(MediaDownload(account).fetch(listOf(ANIMALS, PERCENT)))
    assertEquals(setOf(ANIMALS, PERCENT), files.keys)
    assertEquals("RIFF", files[ANIMALS]?.decodeToString(0, 4))
  }

  @Test
  fun `media that a template puts around a field is found`() =
    withCollection("template") { collection, _ ->
      val pictures = collection.cardsWithMedia(days = 3, withSounds = false)
      val all = collection.cardsWithMedia(days = 3, withSounds = true)

      assertEquals(CardMedia(setOf("map.png")), collection.mediaOf(pictures.single()))
      assertEquals(2, all.size)
      val media = all.map(collection::mediaOf).reduce(CardMedia::plus)
      assertEquals(CardMedia(setOf("map.png"), setOf("dog.wav")), media)
    }

  @Test
  fun `a file that the server doesn't have fails the request`() = withCollection { _, account ->
    assertNull(MediaDownload(account).fetch(listOf("map.png", "gone.png")))
  }

  @Test
  fun `large files come in several answers`() = withCollection { _, account ->
    val files = checkNotNull(MediaDownload(account).fetch(PHOTOS))

    assertTrue("${files.keys}", files.size in 1 until PHOTOS.size)
    assertEquals(PHOTOS.take(files.size).toSet(), files.keys)
  }

  // Zeros, which take no space in the zip.
  private fun answerWith(vararg sizes: Int): InputStream {
    val bytes = ByteArrayOutputStream()
    ZipOutputStream(bytes).use { zip ->
      sizes.forEachIndexed { number, size ->
        zip.putNextEntry(ZipEntry("$number"))
        zip.write(ByteArray(size))
      }
      zip.putNextEntry(ZipEntry("_meta"))
      zip.write(
        JSONObject(sizes.indices.associate { "$it" to "$it.png" }).toString().encodeToByteArray(),
      )
    }
    return bytes.toByteArray().inputStream()
  }

  @Test
  fun `a large file after small ones is taken, a huge one is left out`() {
    val download = MediaDownload(SyncAccount(server.url, "user", "key"))
    val large = 16 * 1024 * 1024 - 1

    val answer = download.unzip(answerWith(2_000_000, large))
    assertEquals(
      listOf(2_000_000, large),
      listOf("0.png", "1.png").map { answer.getValue(it)?.size },
    )

    assertEquals(mapOf("0.png" to null), download.unzip(answerWith(2 * large)))
    assertThrows(IOException::class.java) { download.unzip(answerWith(large, large, large)) }
    val huge = List(3) { large + 2 }.toIntArray()
    assertThrows(IOException::class.java) { download.unzip(answerWith(*huge)) }
  }

  @Test
  fun `an answer with an unreadable name is a failed request`() {
    val download = MediaDownload(SyncAccount(server.url, "user", "key"))
    val answer = answerWith(1).readBytes()
    // The name of the first entry follows its header of 30 bytes, and isn't UTF-8 any more.
    answer[30] = 0xFF.toByte()

    assertThrows(IOException::class.java) { download.unzip(answer.inputStream()) }
  }

  @Test
  fun `another key gets nothing`() = withCollection { _, account ->
    assertThrows(IOException::class.java) {
      MediaDownload(account.copy(key = "0".repeat(32))).fetch(listOf("map.png"))
    }
  }

  @Test
  fun `looking for files leaves the current deck and its queue alone`() =
    withCollection { collection, _ ->
      val deck = collection.decks(System.currentTimeMillis() / 1000).first { it.name == "Science" }
      val card = collection.queue(deck.id, 1).cards.single()

      collection.cardsWithMedia(days = 3, withSounds = true).forEach(collection::mediaOf)

      assertTrue(collection.answer(card, Grade.GOOD, System.currentTimeMillis(), 1_000))
      assertTrue(collection.canUndoAnswer())
    }
}
