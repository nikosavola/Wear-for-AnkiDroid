package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
internal class MediaSoundPlayerTest {
  private val context: Context = ApplicationProvider.getApplicationContext()
  private val audio = shadowOf(context.getSystemService(AudioManager::class.java))
  private val player = MediaSoundPlayer(context)
  private val players = mutableListOf<ShadowMediaPlayer>()
  private var nothingPlayed = 0

  private val started
    get() = players.filter { it.isReallyPlaying }.map { it.dataSource }

  @Before
  fun setUp() {
    ShadowMediaPlayer.setMediaInfoProvider { source ->
      ShadowMediaPlayer.MediaInfo(1_000, 0).also {
        if (source == sourceOf("/broken")) it.setErrorOnPrepare()
      }
    }
    ShadowMediaPlayer.setCreateListener { _, shadow -> players += shadow }
  }

  private fun ShadowMediaPlayer.MediaInfo.setErrorOnPrepare() {
    scheduleErrorAtOffset(1, 1, 0)
  }

  private fun sourceOf(path: String) = DataSource.toDataSource(path)

  private fun play(vararg names: String) = player.play(names.map(::File)) { nothingPlayed++ }

  private fun after(millis: Long) = ShadowLooper.idleMainLooper(millis, TimeUnit.MILLISECONDS)

  @Test
  fun `recordings play one after another and give the sound back`() {
    play("/a", "/b")
    after(10)
    assertEquals(listOf(sourceOf("/a")), started)
    assertEquals(
      AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
      audio.lastAudioFocusRequest.audioFocusRequest.focusGain,
    )

    after(1_100)
    assertEquals(listOf(sourceOf("/b")), started)
    assertNull(audio.lastAbandonedAudioFocusRequest)
    after(1_100)
    assertEquals(emptyList<DataSource>(), started)
    assertEquals(
      audio.lastAudioFocusRequest.audioFocusRequest,
      audio.lastAbandonedAudioFocusRequest,
    )
    assertEquals(0, nothingPlayed)
  }

  @Test
  fun `a broken one is passed over, and only when all are it says so`() {
    play("/broken", "/b")
    after(10)
    assertEquals(listOf(sourceOf("/b")), started)
    after(1_100)
    assertEquals(0, nothingPlayed)

    play("/broken")
    after(10)
    assertEquals(1, nothingPlayed)
  }

  @Test
  fun `a call ends it, and none starts during one`() {
    play("/a")
    after(10)
    audio.lastAudioFocusRequest.listener.onAudioFocusChange(
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
    )
    assertTrue(started.isEmpty())
    val before = players.size

    audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
    play("/a")
    after(10)
    assertEquals(before, players.size)
    assertFalse(nothingPlayed > 0)
  }
}
