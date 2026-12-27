package fi.nikosavola.wearforankidroid.phone

/** Where the sync the user started stands. */
sealed interface SyncState {
  data object Idle : SyncState

  /** [percent] is null while there is nothing to measure yet. */
  data class Running(val step: String, val percent: Int? = null) : SyncState

  sealed interface Ended : SyncState {
    val message: String
  }

  data class Done(override val message: String) : Ended

  data class Failed(override val message: String) : Ended
}
