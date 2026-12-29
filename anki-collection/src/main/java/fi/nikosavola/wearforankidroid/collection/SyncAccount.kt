package fi.nikosavola.wearforankidroid.collection

/** A signed-in account. The key stands in for the password, which is never kept. */
data class SyncAccount(val server: SyncServerUrl, val username: String, val key: String) {
  override fun toString(): String = "SyncAccount(${server.value})"
}

sealed interface SyncOutcome {
  /** Both sides now hold the same collection. */
  data class Synced(val downloadedAll: Boolean) : SyncOutcome

  /** The two can't be merged. [AnkiCollection.replaceWithServerCopy] drops the watch's changes. */
  data object NeedsServerCopy : SyncOutcome

  /** The server has no cards yet. Another app has to upload the collection first. */
  data object ServerEmpty : SyncOutcome

  data class Failed(val reason: Reason, val detail: String?) : SyncOutcome

  enum class Reason {
    SIGNED_OUT,
    NETWORK,
    /** By [AnkiCollection.abortSync]. */
    INTERRUPTED,
    OTHER,
  }
}

sealed interface SignInOutcome {
  data class SignedIn(val account: SyncAccount) : SignInOutcome

  data object WrongPassword : SignInOutcome

  data class Failed(val reason: SyncOutcome.Reason, val detail: String?) : SignInOutcome
}
