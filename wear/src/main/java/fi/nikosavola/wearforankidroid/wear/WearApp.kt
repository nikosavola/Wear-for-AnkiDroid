package fi.nikosavola.wearforankidroid.wear

import android.app.Application
import android.util.Log
import fi.nikosavola.wearforankidroid.wear.server.ServerDecks
import fi.nikosavola.wearforankidroid.wear.server.ServerMedia
import java.io.File
import uniffi.wearos_core.initDatabase

internal const val BUFFER_DB_NAME = "wearos_buffer.db"

/**
 * Process entry point: initialises the Rust core's SQLite database once, because the tile, the
 * complication and the sync service may run without the Activity.
 */
class WearApp : Application() {
  companion object {
    private const val TAG = "WearApp"
  }

  internal val serverDecks by lazy {
    ServerDecks(
      this,
      clearMedia = {
        pictures.clear()
        sounds.clear()
      },
    )
  }

  internal val pictures by lazy {
    PictureStore(File(noBackupFilesDir, "pictures"), resources.displayMetrics.widthPixels)
  }

  internal val sounds by lazy { MediaFiles(File(noBackupFilesDir, "sounds")) }

  internal val serverPictures by lazy { ServerMedia(serverDecks.account, pictures) }

  internal val serverSounds by lazy { ServerMedia(serverDecks.account, sounds) }

  override fun onCreate() {
    super.onCreate()
    try {
      initDatabase(File(filesDir, BUFFER_DB_NAME).absolutePath)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to initialize Rust database: ${e.message}", e)
    }
  }
}
