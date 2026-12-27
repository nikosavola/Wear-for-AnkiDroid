package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.edit
import kotlin.reflect.KProperty

/** Serif and Mono draw Chinese and Japanese characters larger. */
enum class CardFont(val label: String, val family: FontFamily) {
  DEFAULT("Sans", FontFamily.Default),
  SERIF("Serif", FontFamily.Serif),
  MONOSPACE("Mono", FontFamily.Monospace),
}

/** The user's settings. Composables follow the changes, and setting one saves it. */
internal class WatchSettings(context: Context) {
  private val prefs = context.getSharedPreferences("watch_settings", Context.MODE_PRIVATE)

  /** Multiplies the size of the card's text. */
  var fontScale by Saved(prefs.getFloat("font_scale", 1f)) { putFloat("font_scale", it) }
  var cardFont by
    Saved(
      CardFont.entries.find { it.name == prefs.getString("card_font", null) } ?: CardFont.DEFAULT,
    ) {
      putString("card_font", it.name)
    }
  var keepScreenOn by switch("keep_screen_on")
  var ttsEnabled by switch("tts_enabled")
  var speechRate by Saved(prefs.getFloat("speech_rate", 1f)) { putFloat("speech_rate", it) }
  var hideClock by switch("hide_clock")
  var hideProgress by switch("hide_progress")
  var coloredGradeButtons by switch("colored_grade_buttons", default = true)

  private fun switch(key: String, default: Boolean = false) =
    Saved(prefs.getBoolean(key, default)) { putBoolean(key, it) }

  private inner class Saved<T>(
    initial: T,
    private val put: SharedPreferences.Editor.(T) -> Unit,
  ) {
    private val state = mutableStateOf(initial)

    operator fun getValue(settings: WatchSettings, property: KProperty<*>): T = state.value

    operator fun setValue(settings: WatchSettings, property: KProperty<*>, value: T) {
      state.value = value
      prefs.edit { put(value) }
    }
  }
}
