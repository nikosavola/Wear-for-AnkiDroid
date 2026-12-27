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

/** What holding a deck or folder row opens: a row of big buttons, and wide ones below it. */
@Composable
internal fun DeckRowMenu(
  title: String,
  onDismissRequest: () -> Unit,
  quick: List<QuickAction> = emptyList(),
  actions: List<MenuAction> = emptyList(),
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
    if (quick.isNotEmpty()) {
      item("quick") {
        QuickActions(
          quick.map { action ->
            QuickAction(action.spoken, action.label, action.icon, action.number) {
              onDismissRequest()
              action.run()
            }
          },
          SurfaceTransformation(transformSpec),
          Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
        )
      }
    }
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

@Composable
internal fun newCardsAction(run: () -> Unit) =
  QuickAction(stringResource(R.string.learn_new_cards), "New cards", R.drawable.ic_add, run = run)

/** How many new cards of [deckId] to fetch. They open once the phone has sent them. */
@Composable
internal fun MainActivity.NewCardsMenu(deckId: Long, onDismiss: () -> Unit) {
  DeckRowMenu(
    title = stringResource(R.string.learn_new_cards),
    onDismissRequest = onDismiss,
    quick =
      listOf(5, 10, 20).map { count ->
        QuickAction(
          spoken = pluralStringResource(R.plurals.new_cards, count, count),
          label = null,
          number = "$count",
        ) {
          learnNewCards(deckId, count)
        }
      },
  )
}

/** The menu that is open in the deck list, if any. */
@Composable
internal fun MainActivity.DeckPickerRowMenu(
  target: RowMenuTarget?,
  onChange: (RowMenuTarget?) -> Unit,
) {
  val onDismiss = { onChange(null) }
  val hasPhoneCards = !serverDecks.isActive
  when (target) {
    null -> Unit
    is RowMenuTarget.NewCards -> NewCardsMenu(target.id, onDismiss)
    is RowMenuTarget.Deck ->
      DeckRowMenu(
        title = target.name,
        onDismissRequest = onDismiss,
        quick =
          listOf(
              newCardsAction { onChange(RowMenuTarget.NewCards(target.id)) },
              QuickAction("Refresh from phone", "Refresh", R.drawable.ic_refresh) {
                requestDeckFromPhone(target.id)
              },
            )
            .take(if (hasPhoneCards) 2 else 1),
        actions =
          listOf(
              MenuAction("Remove from watch", destructive = true) {
                removeDecksFromWatch(listOf(target.id))
              },
            )
            .filter { hasPhoneCards },
      )
    is RowMenuTarget.Folder ->
      DeckRowMenu(
        title = target.name,
        onDismissRequest = onDismiss,
        actions = folderActions(target.deckIds),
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
