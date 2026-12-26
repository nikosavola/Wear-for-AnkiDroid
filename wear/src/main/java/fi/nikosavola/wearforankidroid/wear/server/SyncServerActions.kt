package fi.nikosavola.wearforankidroid.wear.server

import fi.nikosavola.wearforankidroid.collection.SyncServerUrl

/** What the sync server screen can ask for. */
internal class SyncServerActions(
  val signIn: (server: SyncServerUrl, username: String, password: String) -> Unit,
  val sync: () -> Unit,
  val useServerCopy: () -> Unit,
  val signOut: () -> Unit,
)
