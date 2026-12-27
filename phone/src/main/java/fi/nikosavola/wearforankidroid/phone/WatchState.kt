package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

private const val TAG = "WatchState"

/** Advertised by the watch app. Versions before 1.2 don't, so it also tells an old one. */
private const val WATCH_APP_CAPABILITY = "anki_wear_watch"

/** What the phone can tell about the watch. */
sealed interface WatchState {
  data object Unknown : WatchState

  data object OutOfReach : WatchState

  data class WithoutApp(val name: String, val nodeId: String) : WatchState

  data class Ready(val name: String) : WatchState
}

suspend fun watchState(context: Context): WatchState =
  try {
    val connected = Wearable.getNodeClient(context).connectedNodes.await()
    val withApp =
      Wearable.getCapabilityClient(context)
        .getCapability(WATCH_APP_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
        .await()
        .nodes
    val ready = withApp.nearest()
    val other = connected.nearest()
    when {
      ready != null -> WatchState.Ready(ready.displayName)
      other != null -> WatchState.WithoutApp(other.displayName, other.id)
      else -> WatchState.OutOfReach
    }
  } catch (cancellation: CancellationException) {
    throw cancellation
  } catch (e: Exception) {
    // A phone without Play services or without the Wear OS app refuses every call.
    Log.w(TAG, "Couldn't look for a watch: ${e.message}")
    WatchState.OutOfReach
  }

private fun Collection<Node>.nearest(): Node? = firstOrNull { it.isNearby } ?: firstOrNull()

/** Opens this app's Play Store page on the watch, to install or update it there. */
fun openStoreOnWatch(context: Context, watch: WatchState.WithoutApp) {
  val store =
    Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${context.packageName}"))
      .addCategory(Intent.CATEGORY_BROWSABLE)
  RemoteActivityHelper(context, ContextCompat.getMainExecutor(context))
    .startRemoteActivity(store, watch.nodeId)
}
