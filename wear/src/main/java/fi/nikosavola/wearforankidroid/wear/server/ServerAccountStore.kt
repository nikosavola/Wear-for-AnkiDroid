package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import androidx.core.content.edit
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl

/** The signed-in sync server account. Kept out of backups, see the backup rules. */
internal class ServerAccountStore(context: Context) {
  private val prefs = context.getSharedPreferences("sync_server", Context.MODE_PRIVATE)

  fun load(): SyncAccount? {
    val url = prefs.getString(KEY_URL, null)?.let(SyncServerUrl::parse)
    val username = prefs.getString(KEY_USERNAME, null)
    val key = prefs.getString(KEY_KEY, null)
    return if (url is SyncServerUrl.Parsed.Valid && username != null && key != null) {
      SyncAccount(url.url, username, key)
    } else {
      null
    }
  }

  fun save(account: SyncAccount) = prefs.edit {
    putString(KEY_URL, account.server.value)
    putString(KEY_USERNAME, account.username)
    putString(KEY_KEY, account.key)
  }

  fun clear() = prefs.edit { clear() }

  var lastSyncMillis: Long
    get() = prefs.getLong(KEY_LAST_SYNC, 0L)
    set(value) = prefs.edit { putLong(KEY_LAST_SYNC, value) }

  private companion object {
    const val KEY_URL = "url"
    const val KEY_USERNAME = "username"
    const val KEY_KEY = "key"
    const val KEY_LAST_SYNC = "last_sync"
  }
}
