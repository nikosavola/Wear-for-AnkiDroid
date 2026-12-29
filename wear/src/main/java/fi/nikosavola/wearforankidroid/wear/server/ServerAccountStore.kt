package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import androidx.core.content.edit
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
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

  /** When the oldest review was given that no sync has taken along yet, or 0. */
  var unsyncedSinceMillis: Long
    get() = prefs.getLong(KEY_UNSYNCED_SINCE, 0L)
    set(value) = prefs.edit { putLong(KEY_UNSYNCED_SINCE, value) }

  /** What keeps every sync from working until the user does something about it. */
  var blocker: SyncOutcome?
    get() = blockers[prefs.getString(KEY_BLOCKER, null)]
    set(value) = prefs.edit {
      putString(KEY_BLOCKER, blockers.entries.firstOrNull { it.value == value }?.key)
    }

  private companion object {
    val blockers =
      mapOf(
        "conflict" to SyncOutcome.NeedsServerCopy,
        "server_empty" to SyncOutcome.ServerEmpty,
        "signed_out" to SyncOutcome.Failed(SyncOutcome.Reason.SIGNED_OUT, null),
      )

    const val KEY_UNSYNCED_SINCE = "unsynced_since"
    const val KEY_BLOCKER = "blocker"
    const val KEY_URL = "url"
    const val KEY_USERNAME = "username"
    const val KEY_KEY = "key"
    const val KEY_LAST_SYNC = "last_sync"
  }
}
