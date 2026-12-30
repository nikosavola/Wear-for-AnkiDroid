package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Reads cards aloud while the user has that on. A side with recordings in [sounds] plays those, as
 * Anki does, and any other is spoken.
 */
internal class ReadAloud(
  context: Context,
  private val settings: WatchSettings,
  private val sounds: MediaFiles,
  private val player: SoundPlayer = MediaSoundPlayer(context),
) {
  private var voiceReady = false
  // The side that came up while the voice was still starting, as when the tile opens a deck.
  private var unspoken: String? = null
  private val voice: TextToSpeech = TextToSpeech(context, ::onVoice)

  private fun onVoice(status: Int) {
    if (status != TextToSpeech.SUCCESS) {
      Log.e(TAG, "The voice couldn't start")
      return
    }
    voice.language = Locale.getDefault()
    voice.setSpeechRate(settings.speechRate)
    voiceReady = true
    unspoken?.let(::speak)
    unspoken = null
  }

  /** Reads a side with [text] and the recordings called [soundNames], in place of the last one. */
  fun read(text: String, soundNames: Collection<String> = emptyList()) {
    stop()
    if (!settings.ttsEnabled) return
    val recordings = soundNames.mapNotNull(sounds::find)
    if (recordings.isEmpty()) speak(text) else player.play(recordings) { speak(text) }
  }

  private fun speak(text: String) {
    if (voiceReady) {
      voice.speak(text, TextToSpeech.QUEUE_FLUSH, null, "card_tts")
    } else {
      unspoken = text
    }
  }

  fun setSpeechRate(rate: Float) {
    voice.setSpeechRate(rate)
  }

  fun stop() {
    unspoken = null
    player.stop()
    voice.stop()
  }

  fun close() {
    stop()
    voice.shutdown()
  }

  private companion object {
    const val TAG = "ReadAloud"
  }
}
