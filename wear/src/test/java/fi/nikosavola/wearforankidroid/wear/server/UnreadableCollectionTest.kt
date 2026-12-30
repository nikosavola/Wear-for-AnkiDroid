package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import fi.nikosavola.wearforankidroid.collection.AnkiCollection
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * A damaged collection still opens, but the engine fails as soon as it looks for the cards. Runs in
 * the same mode as the other tests that load the engine as the app does, which only works once.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnreadableCollectionTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val folder = File(context.noBackupFilesDir, "collection")

  @Before
  fun damageTheCollection() {
    AnkiCollection.open(folder).close()
    val file = File(folder, "collection.anki2").path
    SQLiteDatabase.openDatabase(file, null, SQLiteDatabase.OPEN_READWRITE).use {
      it.execSQL("DROP TABLE cards")
    }
    // Nothing listens there.
    val url = (SyncServerUrl.parse("http://127.0.0.1:1") as SyncServerUrl.Parsed.Valid).url
    ServerAccountStore(context).save(SyncAccount(url, "user", "key"))
  }

  @Test
  fun `the app goes on and the user can sign out`() = runBlocking {
    val decks = ServerDecks(context)

    decks.updateCounts()
    val outcome = decks.sync()

    assertTrue("$outcome", outcome is SyncOutcome.Failed)
    assertNotEquals(ServerSyncState.Syncing, decks.state.value)
    assertTrue(decks.upcomingMedia(days = 3, withSounds = true).pictures.isEmpty())
    decks.signOut()
    assertNull(ServerAccountStore(context).load())
    assertFalse(folder.exists())
  }
}
