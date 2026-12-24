package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.wear.phone.interactions.PhoneTypeHelper
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/** Advertised by the phone companion, so the watch can tell whether it is installed. */
internal const val PHONE_COMPANION_CAPABILITY = "anki_wear_phone"

private const val OPEN_TIMEOUT_MS = 10_000L

/**
 * Whether the connected phone has the companion app. Null when no phone is connected: the watch
 * cannot see what is installed on a phone that is out of range, and must not claim it is missing.
 */
internal suspend fun phoneCompanionInstalled(context: Context): Boolean? =
  try {
    if (Wearable.getNodeClient(context).connectedNodes.await().isEmpty()) {
      null
    } else {
      Wearable.getCapabilityClient(context)
        .getCapability(PHONE_COMPANION_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
        .await()
        .nodes
        .isNotEmpty()
    }
  } catch (cancellation: CancellationException) {
    throw cancellation
  } catch (e: Exception) {
    // Wearable is a platform boundary; any failure means "unknown", never a false missing prompt.
    null
  }

/** This app's Play Store page. */
internal fun playStoreUrl(context: Context): String = "market://details?id=${context.packageName}"

/** Open [url] on the phone. Returns false for an iPhone or a phone that is out of reach. */
internal suspend fun openOnPhone(context: Context, url: String): Boolean {
  if (PhoneTypeHelper.getPhoneDeviceType(context) != PhoneTypeHelper.DEVICE_TYPE_ANDROID) {
    return false
  }
  val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
  val executor = ContextCompat.getMainExecutor(context)
  val opened = RemoteActivityHelper(context, executor).startRemoteActivity(intent)
  return withTimeoutOrNull(OPEN_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
      opened.addListener(
        { continuation.resume(runCatching { opened.get() }.isSuccess) },
        executor,
      )
    }
  } ?: false
}
