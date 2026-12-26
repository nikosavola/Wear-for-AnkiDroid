package fi.nikosavola.wearforankidroid.wear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.wear.compose.material3.ConfirmationDialog
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.Text

/**
 * Transient Wear M3 failure feedback for an unreachable phone or sync server. [message] drives
 * visibility: it auto-dismisses after the dialog's own timeout and swallows a swipe, both of which
 * clear it through [onDismissRequest].
 */
@Composable
internal fun FailureDialog(message: String?, isPhone: Boolean, onDismissRequest: () -> Unit) {
  if (message == null) return
  val haptics = LocalHapticFeedback.current
  LaunchedEffect(message) { haptics.performHapticFeedback(HapticFeedbackType.Reject) }
  // Not FailureConfirmationDialog: its curved text drops words at large font sizes.
  ConfirmationDialog(
    visible = true,
    onDismissRequest = onDismissRequest,
    text = { Text(message) },
    colors = ConfirmationDialogDefaults.failureColors(),
  ) {
    if (isPhone) {
      ConfirmationDialogDefaults.ConnectionFailureIcon()
    } else {
      ConfirmationDialogDefaults.FailureIcon()
    }
  }
}
