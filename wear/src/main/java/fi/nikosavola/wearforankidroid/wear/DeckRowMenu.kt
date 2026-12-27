package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.transformedHeight

/** What holding a deck or folder row opens. */
@Composable
internal fun DeckRowMenu(
  title: String,
  actions: List<MenuAction>,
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
    actions.forEachIndexed { index, action ->
      item(index) {
        Button(
          onClick = {
            onDismissRequest()
            action.run()
          },
          colors =
            if (action.destructive) {
              ButtonDefaults.filledTonalButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
              )
            } else {
              ButtonDefaults.filledTonalButtonColors()
            },
          transformation = SurfaceTransformation(transformSpec),
          modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
          label = { ButtonLabel(action.label) },
        )
      }
    }
  }
}

/** How many new cards of [deckId] to fetch. They open once the phone has sent them. */
@Composable
internal fun MainActivity.NewCardsMenu(deckId: Long, onDismiss: () -> Unit) {
  DeckRowMenu(
    title = stringResource(R.string.learn_new_cards),
    actions =
      listOf(5, 10, 20).map { count ->
        MenuAction(pluralStringResource(R.plurals.new_cards, count, count)) {
          learnNewCards(deckId, count)
        }
      },
    onDismissRequest = onDismiss,
  )
}

/** The menu that is open in the deck list, if any. */
@Composable
internal fun MainActivity.DeckPickerRowMenu(
  target: RowMenuTarget?,
  onChange: (RowMenuTarget?) -> Unit,
) {
  val onDismiss = { onChange(null) }
  when (target) {
    null -> Unit
    is RowMenuTarget.NewCards -> NewCardsMenu(target.id, onDismiss)
    is RowMenuTarget.Deck ->
      DeckRowMenu(
        title = target.name,
        actions =
          listOf(
              MenuAction(stringResource(R.string.learn_new_cards)) {
                onChange(RowMenuTarget.NewCards(target.id))
              },
              MenuAction("Refresh from phone") { requestDeckFromPhone(target.id) },
              MenuAction("Remove from watch", destructive = true) {
                removeDecksFromWatch(listOf(target.id))
              },
            )
            // The other two are about the phone's cards.
            .take(if (serverDecks.isActive) 1 else 3),
        onDismissRequest = onDismiss,
      )
    is RowMenuTarget.Folder ->
      DeckRowMenu(
        title = target.name,
        actions = folderActions(target.deckIds),
        onDismissRequest = onDismiss,
      )
  }
}

@Composable
private fun MainActivity.folderActions(deckIds: List<Long>): List<MenuAction> {
  val count = deckIds.size
  return listOf(
    MenuAction(pluralStringResource(R.plurals.refresh_decks, count, count)) {
      refreshDecksSilently(deckIds)
    },
    MenuAction(pluralStringResource(R.plurals.remove_decks, count, count), destructive = true) {
      removeDecksFromWatch(deckIds)
    },
  )
}
