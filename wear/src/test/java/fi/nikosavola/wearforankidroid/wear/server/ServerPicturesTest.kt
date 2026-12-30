package fi.nikosavola.wearforankidroid.wear.server

import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl.Parsed
import fi.nikosavola.wearforankidroid.wear.PictureStore
import fi.nikosavola.wearforankidroid.wear.pngOf
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** What Anki's own server does is in SyncServerJourneyTest. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerPicturesTest {
  @get:Rule val folder = TemporaryFolder()

  private val directory by lazy { File(folder.root, "pictures") }
  private val store by lazy { PictureStore(directory, maxWidth = 450) }
  private val server = (SyncServerUrl.parse("http://10.0.2.2:8080") as Parsed.Valid).url
  private val account =
    MutableStateFlow<SyncAccount?>(
      SyncAccount(server, "user", "key"),
    )
  private val requests = mutableListOf<List<String>>()

  private fun pictures(answer: suspend (List<String>) -> Map<String, ByteArray>?) =
    ServerPictures(account, store) { _, names ->
      synchronized(requests) { requests += names }
      runBlocking { answer(names) }
    }

  private fun names(count: Int) = List(count) { "$it.png" }.toSet()

  @Test
  fun `a server without any media isn't asked for each picture at once`() = runBlocking {
    val names = names(500)
    val pictures = pictures { null }

    assertFalse(pictures.fetch(names))
    val first = requests.size
    assertTrue("$first", first <= 50)

    // It goes on with others, and in the end it knows about all of them.
    repeat(50) { if (names.any(store::lacks)) pictures.fetch(names) }
    assertEquals(emptyList<String>(), names.filter(store::lacks))
    assertTrue(pictures.fetch(names))
  }

  @Test
  fun `pictures that were missing are asked for after the new ones`() = runBlocking {
    store.save("old.png", ByteArray(0))
    directory.listFiles()!!.single().setLastModified(1)
    val pictures = pictures { names -> names.take(1).associateWith { pngOf(5, 5) } }

    assertTrue(pictures.fetch(setOf("old.png", "new.png")))

    assertEquals(listOf(listOf("new.png", "old.png"), listOf("old.png")), requests)
  }

  @Test
  fun `an answer with other files ends the download`() = runBlocking {
    val pictures = pictures { mapOf("another.png" to ByteArray(0)) }

    assertFalse(pictures.fetch(names(3)))
    assertEquals(1, requests.size)
    assertTrue(store.lacks("another.png"))
  }

  @Test
  fun `after a failure it waits, but not after a sync`() = runBlocking {
    val pictures = pictures { throw IOException("away") }

    repeat(3) { assertFalse(pictures.fetch(names(1))) }
    assertEquals(1, requests.size)
    assertFalse(pictures.fetchUpcoming(names(1)))
    assertEquals(2, requests.size)
  }

  @Test
  fun `nothing is stored once the account is signed out`() = runBlocking {
    val pictures = pictures { names ->
      account.value = null
      store.clear()
      names.associateWith { pngOf(5, 5) }
    }

    pictures.fetch(names(3))

    assertEquals(emptyList<File>(), directory.listFiles().orEmpty().toList())
  }

  @Test
  fun `the next cards don't wait for all that a sync brings`() = runBlocking {
    val asked = CompletableDeferred<Unit>()
    val pictures = pictures { names ->
      asked.complete(Unit)
      delay(200)
      names.associateWith { pngOf(5, 5) }
    }
    val all = async { pictures.fetch(names(100)) }
    asked.await()
    val next = async { pictures.fetch(setOf("next.png")) }

    assertTrue(all.await() && next.await())
    assertTrue("$requests", requests.indexOf(listOf("next.png")) < requests.lastIndex)
  }
}
