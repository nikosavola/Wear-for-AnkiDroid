package fi.nikosavola.wearforankidroid.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Shows whichever dialog [PhoneViewModel.activeDialog] names; that state survives rotation. */
@Composable
fun PhoneDialogs(vm: PhoneViewModel, actions: PhoneActions) {
  when (vm.activeDialog) {
    PhoneDialog.SYNC_HELP -> SyncHelpDialog(vm::closeDialog)
    PhoneDialog.SETTINGS -> SettingsDialog(vm)
    PhoneDialog.CONNECTION_INFO -> ConnectionInfoDialog(vm, actions)
    PhoneDialog.ABOUT -> AboutDialog(vm::closeDialog)
    PhoneDialog.NONE -> {}
  }
}

/**
 * Trademark and licence notice. Both names are descriptive of what the app interoperates with, so
 * this states plainly that the app is not theirs, and points at the source the AGPL asks us to
 * offer alongside the APK.
 */
@Composable
private fun AboutDialog(onDismiss: () -> Unit) {
  val context = LocalContext.current
  val open = { url: String ->
    try {
      context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
      Toast.makeText(context, "No browser found for $url", Toast.LENGTH_LONG).show()
    }
  }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Wear for AnkiDroid") },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text("Version ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium)
        Text(
          "Anki and the Anki logo are trademarks of Anki Software, LLC. AnkiDroid is a trademark " +
            "of the AnkiDroid Open Source Team. This app is an unofficial third-party companion " +
            "and is not affiliated with or endorsed by either.",
        )
        Text(
          "Licensed under the AGPL-3.0-or-later. Bundles Anki's rslib scheduler code " +
            "(AGPL-3.0, Copyright Ankitects Pty Ltd and contributors) and MathJax " +
            "(Apache-2.0). The ankidroid-provider library is LGPL-3.0-or-later.",
        )
        TextButton(
          onClick = { open("https://nikosavola.github.io/Wear-for-AnkiDroid/privacy.html") },
        ) {
          Text("Privacy policy")
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = { open("https://github.com/nikosavola/Wear-for-AnkiDroid") },
      ) {
        Text("Source code")
      }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
  )
}

/**
 * Explains the sync model: what's pushed to the watch and how watch reviews return to AnkiDroid.
 * Bold section headings, hanging-indented bullets, and a little italic emphasis on two phrases.
 */
@Composable
private fun SyncHelpDialog(onDismiss: () -> Unit) {
  val italic = SpanStyle(fontStyle = FontStyle.Italic)

  // Bullet, with an optional phrase italicized in place.
  fun bullet(text: String, emphasize: String? = null): AnnotatedString = buildAnnotatedString {
    append(text)
    if (emphasize != null) {
      val i = text.indexOf(emphasize)
      if (i >= 0) addStyle(italic, i, i + emphasize.length)
    }
  }
  val sections =
    listOf(
      "Phone to watch" to
        listOf(
          bullet(
            "The phone reads your due cards from AnkiDroid and sends the selected decks to the " +
              "watch, compressed, over Bluetooth. Decks you leave unchecked are not synced.",
          ),
          bullet(
            "A sync runs when you tap \"Sync to watch\", when the watch asks for a deck, and " +
              "in the background if auto-sync is on.",
          ),
        ),
      "Reviewing on the watch" to
        listOf(
          bullet(
            "You review offline on the watch. Grades are stored on the watch and sent in a " +
              "batch, not one card at a time.",
          ),
          bullet(
            "Within a session the watch follows Anki's rules. A card graded onto a learning step, " +
              "meaning an interval under a day, goes back into the queue so you see it again " +
              "before the deck is done. Again always does this, and Hard and Good do it while " +
              "the card is still in learning. An interval of a day or more graduates the card. " +
              "Progress counts only graduated cards, so you cannot finish while lapses remain.",
            emphasize = "you cannot finish while lapses remain",
          ),
          bullet(
            "AnkiDroid computes the real schedule from the grades you send. The repeats during a " +
              "session are only a local approximation for offline use.",
            emphasize = "only a local approximation for offline use",
          ),
        ),
      "Watch to phone to AnkiDroid" to
        listOf(
          bullet(
            "The watch sends stored grades to the phone when a session finishes, when you tap " +
              "\"Sync N Reviews\", and on the next background sync.",
          ),
          bullet(
            "The phone writes them into AnkiDroid's scheduler, as if you had answered in " +
              "AnkiDroid, then tells the watch to clear its stored grades.",
          ),
        ),
      "Read-only mode" to
        listOf(
          bullet(
            "When this is on in Settings, the phone accepts the watch's reviews and clears the " +
              "watch's stored grades but leaves AnkiDroid unchanged. Use it to test without " +
              "affecting your schedule.",
          ),
        ),
    )

  AlertDialog(
    onDismissRequest = onDismiss,
    confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
    title = { Text("How syncing works") },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        sections.forEach { (heading, bullets) ->
          Text(
            text = heading,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 6.dp),
          )
          bullets.forEach { b ->
            Row {
              Text("•  ", style = MaterialTheme.typography.bodyMedium)
              Text(text = b, style = MaterialTheme.typography.bodyMedium)
            }
          }
        }
      }
    },
  )
}

/** A label + trailing Material switch, filling the dialog row width. */
@Composable
private fun SettingSwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
  Row(
    verticalAlignment = Alignment.CenterVertically,
    modifier =
      Modifier.fillMaxWidth()
        .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
        .heightIn(min = 48.dp)
        .padding(vertical = 2.dp),
  ) {
    Text(text = label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
    Switch(checked = checked, onCheckedChange = null)
  }
}

/**
 * Settings dialog opened from the overflow menu: read-only/auto-sync + interval and cap. Edits live
 * in [PhoneViewModel.settingsDraft] until Done, so rotating mid-edit keeps them.
 */
@Composable
private fun SettingsDialog(vm: PhoneViewModel) {
  LaunchedEffect(Unit) { vm.ensureSettingsDraft() }
  val draft = vm.settingsDraft ?: return

  fun edit(change: PhoneSettings.() -> PhoneSettings) {
    vm.settingsDraft = vm.settingsDraft?.change()
  }
  val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)

  AlertDialog(
    onDismissRequest = vm::closeDialog,
    title = { Text("Settings") },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        SettingSwitchRow("Read-only mode (don't write reviews back)", draft.readOnly) {
          edit { copy(readOnly = it) }
        }
        SettingSwitchRow("Auto-sync decks in background", draft.autoSync) {
          edit { copy(autoSync = it) }
        }
        Text(
          text = "Auto-sync every: ${draft.intervalHours}h",
          style = MaterialTheme.typography.bodyMedium,
          color = if (draft.autoSync) MaterialTheme.colorScheme.onSurface else dim,
          modifier = Modifier.padding(top = 4.dp),
        )
        val intervalState =
          rememberSliderState(
            value = draft.intervalHours.toFloat(),
            steps =
              (AutoSync.MAX_INTERVAL_HOURS - AutoSync.MIN_INTERVAL_HOURS - 1).coerceAtLeast(0),
            trackRange =
              AutoSync.MIN_INTERVAL_HOURS.toFloat()..AutoSync.MAX_INTERVAL_HOURS.toFloat(),
          )
        Slider(
          state = intervalState,
          onValueChange = {
            intervalState.value = it
            edit { copy(intervalHours = it.roundToInt()) }
          },
          enabled = draft.autoSync,
          modifier =
            Modifier.semantics {
              contentDescription = "Auto-sync interval"
              stateDescription = "${draft.intervalHours} hours"
            },
        )
        Text(
          text = "Send up to ${draft.prePushCap} decks at a time",
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.padding(top = 8.dp),
        )
        Text(
          text = "The watch downloads the others when you open them.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val capState =
          rememberSliderState(
            value = draft.prePushCap.toFloat(),
            steps =
              ((PhoneSettings.PREPUSH_MAX - PhoneSettings.PREPUSH_MIN) / 5 - 1).coerceAtLeast(0),
            trackRange = PhoneSettings.PREPUSH_MIN.toFloat()..PhoneSettings.PREPUSH_MAX.toFloat(),
          )
        Slider(
          state = capState,
          onValueChange = {
            capState.value = it
            edit { copy(prePushCap = (it / 5).roundToInt() * 5) }
          },
          modifier =
            Modifier.semantics {
              contentDescription = "Decks to send at a time"
              stateDescription = "${draft.prePushCap} decks"
            },
        )
      }
    },
    confirmButton = {
      TextButton(
        onClick = {
          vm.saveSettings(draft)
          vm.closeDialog()
        },
      ) {
        Text("Done")
      }
    },
    dismissButton = { TextButton(onClick = vm::closeDialog) { Text("Cancel") } },
  )
}

/**
 * Debug info about the app, the AnkiDroid connection, the current settings, and the watch link,
 * shown when the status chip is tapped. Built off the main thread by the ViewModel, and copyable
 * for bug reports.
 */
@Composable
private fun ConnectionInfoDialog(vm: PhoneViewModel, actions: PhoneActions) {
  var report by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(Unit) { report = vm.connectionReport() }

  AlertDialog(
    onDismissRequest = vm::closeDialog,
    title = { Text("Connection info") },
    text = {
      Text(
        text = report ?: "Checking…",
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier.verticalScroll(rememberScrollState()),
      )
    },
    confirmButton = { TextButton(onClick = vm::closeDialog) { Text("Close") } },
    dismissButton = {
      TextButton(onClick = { report?.let(actions.onCopyReport) }, enabled = report != null) {
        Text("Copy")
      }
    },
  )
}
