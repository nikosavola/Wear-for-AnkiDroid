package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.transformedHeight

/**
 * The long-press menu for a deck or folder row: [title] over one full-width button per action, in
 * the app's standard Wear M3 dialog. Presentational (actions passed in) so the picker wiring stays
 * in WelcomeScreen and the menu itself renders under a Robolectric test.
 */
@Composable
fun DeckRowMenu(
  title: String,
  actions: List<Pair<String, () -> Unit>>,
  onDismissRequest: () -> Unit,
) {
  val transformSpec = rememberEdgeMorphSpec()
  AlertDialog(
    visible = true,
    onDismissRequest = onDismissRequest,
    edgeButton = {
      AlertDialogDefaults.EdgeButton(
        onClick = onDismissRequest,
        colors = ButtonDefaults.filledTonalButtonColors(),
      ) {
        Icon(painterResource(R.drawable.ic_close), contentDescription = "Close")
      }
    },
    transformationSpec = transformSpec,
    title = { Text(title, style = MaterialTheme.typography.titleMedium) },
  ) {
    actions.forEachIndexed { index, (label, action) ->
      item(index) {
        Button(
          onClick = action,
          colors =
            if (label.startsWith("Remove")) {
              ButtonDefaults.filledVariantButtonColors()
            } else {
              ButtonDefaults.filledTonalButtonColors()
            },
          transformation = SurfaceTransformation(transformSpec),
          modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
          label = { Text(label) },
        )
      }
    }
  }
}

/**
 * The picker's open long-press menu, wired to the Activity's pool actions. Null [target] means no
 * menu is showing; every action dismisses first through [onDismiss].
 */
@Composable
internal fun MainActivity.DeckPickerRowMenu(
  target: RowMenuTarget?,
  onDismiss: () -> Unit,
  onRefreshDeck: (Long) -> Unit,
  onRefreshDecks: (List<Long>) -> Unit,
  onRemoveDecks: (List<Long>) -> Unit,
) {
  when (target) {
    null -> Unit
    is RowMenuTarget.Deck ->
      DeckRowMenu(
        title = target.name,
        actions =
          listOf(
            "Refresh from phone" to
              {
                onDismiss()
                onRefreshDeck(target.id)
              },
            "Remove from watch" to
              {
                onDismiss()
                onRemoveDecks(listOf(target.id))
              },
          ),
        onDismissRequest = onDismiss,
      )
    is RowMenuTarget.Folder ->
      DeckRowMenu(
        title = target.name,
        actions =
          listOf(
            pluralStringResource(
              R.plurals.refresh_decks,
              target.deckIds.size,
              target.deckIds.size,
            ) to
              {
                onDismiss()
                onRefreshDecks(target.deckIds)
              },
            pluralStringResource(
              R.plurals.remove_decks,
              target.deckIds.size,
              target.deckIds.size,
            ) to
              {
                onDismiss()
                onRemoveDecks(target.deckIds)
              },
          ),
        onDismissRequest = onDismiss,
      )
  }
}
