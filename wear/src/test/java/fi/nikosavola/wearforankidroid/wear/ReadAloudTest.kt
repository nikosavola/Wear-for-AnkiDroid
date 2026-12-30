package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
internal class ReadAloudTest {
  @get:Rule val folder = TemporaryFolder()

  private class FakePlayer : SoundPlayer {
    var playing: List<File> = emptyList()
    var onNothingPlayed: () -> Unit = {}

    override fun play(files: List<File>, onNothingPlayed: () -> Unit) {
      playing = files
      this.onNothingPlayed = onNothingPlayed
    }

    override fun stop() {
      playing = emptyList()
    }
  }

  private val context: Context = ApplicationProvider.getApplicationContext()
  private val settings = WatchSettings(context).apply { ttsEnabled = true }
  private val sounds by lazy { MediaFiles(folder.root) }
  private val player = FakePlayer()
  private val readAloud by lazy { ReadAloud(context, settings, sounds, player) }
  private val voice: ShadowTextToSpeech by lazy {
    readAloud
    shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
  }

  private fun voiceIsReady() = voice.onInitListener.onInit(TextToSpeech.SUCCESS)

  @Test
  fun `a card shown before the voice is ready is read once it is`() {
    readAloud.read("el gato")
    readAloud.read("el perro")
    voice.clearLastSpokenText()

    voiceIsReady()
    assertEquals("el perro", voice.lastSpokenText)

    voice.clearLastSpokenText()
    voiceIsReady()
    assertNull("not twice", voice.lastSpokenText)
  }

  @Test
  fun `turning it off before the voice is ready keeps it quiet`() {
    readAloud.read("el perro")
    readAloud.stop()

    voiceIsReady()

    assertNull(voice.lastSpokenText)
  }

  @Test
  fun `recordings are played in place of the voice, in their order`() {
    voiceIsReady()
    sounds.save("2.mp3", ByteArray(2))
    sounds.save("1.mp3", ByteArray(1))
    sounds.save("gone.mp3", ByteArray(0))

    readAloud.read("el gato", listOf("2.mp3", "gone.mp3", "1.mp3"))

    assertEquals(listOf(2L, 1L), player.playing.map(File::length))
    assertNull(voice.lastSpokenText)
  }

  @Test
  fun `the voice reads a side whose recording is missing or broken`() {
    voiceIsReady()
    readAloud.read("el gato", listOf("gone.mp3"))
    assertEquals("el gato", voice.lastSpokenText)

    sounds.save("broken.mp3", ByteArray(1))
    readAloud.read("el perro", listOf("broken.mp3"))
    assertEquals("el gato", voice.lastSpokenText)
    player.onNothingPlayed()
    assertEquals("el perro", voice.lastSpokenText)
  }

  @Test
  fun `the next side ends the recording, and nothing plays while it is off`() {
    voiceIsReady()
    sounds.save("1.mp3", ByteArray(1))
    readAloud.read("el gato", listOf("1.mp3"))
    readAloud.read("el perro")
    assertEquals(emptyList<File>(), player.playing)

    settings.ttsEnabled = false
    voice.clearLastSpokenText()
    readAloud.read("el gato", listOf("1.mp3"))
    assertEquals(emptyList<File>(), player.playing)
    assertNull(voice.lastSpokenText)
  }
}
