package fi.nikosavola.wearforankidroid.wear

import android.speech.tts.TextToSpeech
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
internal class ReadAloudTest {
  @Before
  fun setUp() {
    WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext())
  }

  private fun onWatch(check: MainActivity.(voice: ShadowTextToSpeech) -> Unit) {
    ActivityScenario.launch(MainActivity::class.java).use { app ->
      app.onActivity { it.check(shadowOf(requireNotNull(it.tts))) }
    }
  }

  private fun ShadowTextToSpeech.isReady() = onInitListener.onInit(TextToSpeech.SUCCESS)

  @Test
  fun `a card shown before the voice is ready is read once it is`() = onWatch { voice ->
    setReadAloud(true)
    speak("el gato")
    speak("el perro")
    voice.clearLastSpokenText()

    voice.isReady()
    assertEquals("el perro", voice.lastSpokenText)

    voice.clearLastSpokenText()
    voice.isReady()
    assertNull("not twice", voice.lastSpokenText)
  }

  @Test
  fun `turning it off before the voice is ready keeps it quiet`() = onWatch { voice ->
    setReadAloud(true)
    speak("el perro")
    voice.clearLastSpokenText()
    setReadAloud(false)

    voice.isReady()

    assertNull(voice.lastSpokenText)
  }
}
