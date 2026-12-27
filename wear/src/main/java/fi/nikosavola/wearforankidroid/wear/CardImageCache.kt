package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.tasks.await

object CardImageCache {
  private const val TAG = "CardImageCache"
  private const val DIR_NAME = "card_images"

  /** Where the phone keeps the images: /card_image/<card id>/<side>. */
  const val PATH = "/card_image/"

  /** The card and the side of an image at [path], or null when it isn't one. */
  fun targetOf(path: String?): Pair<Long, String>? {
    val parts = path?.takeIf { it.startsWith(PATH) }?.removePrefix(PATH)?.split("/") ?: return null
    val cardId = parts[0].toLongOrNull() ?: return null
    return parts.getOrNull(1)?.let { cardId to it }
  }

  /** The image in [item], if it still has one. */
  fun assetOf(item: DataItem): Asset? =
    DataMapItem.fromDataItem(item).dataMap.getAsset("image_asset")

  private fun getImagesDir(context: Context): File {
    val dir = File(context.filesDir, DIR_NAME)
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return dir
  }

  fun getImagePath(context: Context, cardId: Long, side: String): File =
    File(getImagesDir(context), "img_${cardId}_$side.png")

  fun hasImage(context: Context, cardId: Long, side: String): Boolean =
    getImagePath(context, cardId, side).exists()

  suspend fun saveImage(context: Context, cardId: Long, side: String, asset: Asset) {
    try {
      val dataClient = Wearable.getDataClient(context)
      val fdResult = dataClient.getFdForAsset(asset).await()
      val inputStream = fdResult.inputStream
      val outputFile = getImagePath(context, cardId, side)

      // A copy cut short must not pass for the image, since the phone won't send it again.
      val partial = File(outputFile.path + ".part")
      inputStream.use { input -> partial.outputStream().use { input.copyTo(it) } }
      if (!partial.renameTo(outputFile)) throw IOException("Couldn't replace $outputFile")
      CardBitmaps.evict(cardId, side)
      Log.i(TAG, "Successfully cached image locally on watch: img_${cardId}_$side.png")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to cache image asset for card $cardId ($side): ${e.message}", e)
    }
  }

  /**
   * Drop a cached side image the phone has withdrawn because the side no longer needs rich
   * rendering. Otherwise the watch would show the stale PNG forever, since the phone only re-sends
   * changed images.
   */
  fun deleteImage(context: Context, cardId: Long, side: String) {
    try {
      CardBitmaps.evict(cardId, side)
      if (getImagePath(context, cardId, side).delete()) {
        Log.i(TAG, "Deleted phone-withdrawn card image: img_${cardId}_$side.png")
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to delete card image for card $cardId ($side): ${e.message}", e)
    }
  }

  /** Keeps the images of the cards in [cardIds] only, and gets back those that are missing. */
  suspend fun syncWith(context: Context, cardIds: Set<Long>) {
    pruneImages(context, cardIds)
    restoreMissingImages(context, cardIds)
  }

  fun pruneImages(context: Context, validCardIds: Set<Long>) {
    CardBitmaps.clear()
    try {
      getImagesDir(context).listFiles()?.forEach { f ->
        val id = f.name.removePrefix("img_").substringBefore('_').toLongOrNull()
        if (id != null && id !in validCardIds) {
          f.delete()
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to prune stale card images: ${e.message}", e)
    }
  }

  /** The phone doesn't send an unchanged image again, but the Data Layer still holds it. */
  private suspend fun restoreMissingImages(context: Context, cardIds: Set<Long>) {
    var restored = 0
    try {
      val dataClient = Wearable.getDataClient(context)
      val uri = Uri.Builder().scheme("wear").path(PATH).build()
      val buffer = dataClient.getDataItems(uri, DataClient.FILTER_PREFIX).await()
      try {
        for (item in buffer) {
          val (id, side) = targetOf(item.uri.path) ?: continue
          if (id !in cardIds || hasImage(context, id, side)) continue
          val asset = assetOf(item) ?: continue
          saveImage(context, id, side, asset)
          restored++
        }
      } finally {
        buffer.release()
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to restore card images from the Data Layer: ${e.message}", e)
    }
    if (restored > 0) {
      Log.i(TAG, "Restored $restored missing card image(s) from the Data Layer.")
    }
  }
}
