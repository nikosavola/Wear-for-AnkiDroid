package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlin.math.roundToInt
import kotlinx.coroutines.tasks.await

private const val TAG = "TextScaleSync"
private const val PATH_TEXT_SCALE = "/text_scale"
private const val KEY_PERCENT = "percent"

/** The system font size and the app's own text size combined, as a percentage of the default. */
internal fun textScalePercent(context: Context): Int =
  (context.resources.configuration.fontScale * WatchSettings.fontScale(context) * 100).roundToInt()

/**
 * Tell the phone how large text is on this watch, since it draws the card images. The Data Layer
 * drops a put that changes nothing, so this is safe to call on every start.
 */
internal suspend fun sendTextScale(context: Context) {
  val request =
    PutDataMapRequest.create(PATH_TEXT_SCALE)
      .apply { dataMap.putInt(KEY_PERCENT, textScalePercent(context)) }
      .asPutDataRequest()
  try {
    Wearable.getDataClient(context).putDataItem(request).await()
  } catch (e: ApiException) {
    Log.w(TAG, "Could not share the text size: ${e.message}")
  }
}
