package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log
import java.io.File
import java.io.IOException

/** Plays recordings one after another. Used from the main thread. */
internal interface SoundPlayer {
  /** Replaces what is playing. [onNothingPlayed] is called when none of [files] can be played. */
  fun play(files: List<File>, onNothingPlayed: () -> Unit)

  fun stop()
}

internal class MediaSoundPlayer(context: Context) : SoundPlayer {
  private val audio = context.getSystemService(AudioManager::class.java)
  private val attributes =
    AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_MEDIA)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
      .build()
  private val focus =
    AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
      .setAudioAttributes(attributes)
      // Such as a call. A card's recording is too short to go on with afterwards.
      .setOnAudioFocusChangeListener { change -> if (change < 0) stop() }
      .build()
  private var player: MediaPlayer? = null

  override fun play(files: List<File>, onNothingPlayed: () -> Unit) {
    stop()
    if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
    playNext(ArrayDeque(files), playedAny = false, onNothingPlayed)
  }

  private fun playNext(files: ArrayDeque<File>, playedAny: Boolean, onNothingPlayed: () -> Unit) {
    release()
    val file = files.removeFirstOrNull()
    if (file == null) {
      audio.abandonAudioFocusRequest(focus)
      if (!playedAny) onNothingPlayed()
      return
    }
    val next = MediaPlayer()
    player = next
    next.setAudioAttributes(attributes)
    next.setOnPreparedListener { it.start() }
    next.setOnCompletionListener { playNext(files, playedAny = true, onNothingPlayed) }
    next.setOnErrorListener { _, what, extra ->
      Log.w(TAG, "A recording can't be played: $what, $extra")
      playNext(files, playedAny, onNothingPlayed)
      true
    }
    try {
      next.setDataSource(file.path)
      next.prepareAsync()
    } catch (e: IOException) {
      Log.w(TAG, "A recording can't be read: ${e.message}")
      playNext(files, playedAny, onNothingPlayed)
    }
  }

  private fun release() {
    player?.release()
    player = null
  }

  override fun stop() {
    if (player == null) return
    release()
    audio.abandonAudioFocusRequest(focus)
  }

  private companion object {
    const val TAG = "SoundPlayer"
  }
}
