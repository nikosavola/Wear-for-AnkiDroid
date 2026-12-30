package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import uniffi.wearos_core.*

private const val STALE_REVIEW_SECS = 86_400L

/** The cards ready in the folder at [path], or null when none of its decks is on the watch. */
internal fun cardsReadyUnder(pooled: List<PoolDeckSummary>, path: String): Int? =
  pooled
    .filter { it.name == path || it.name.startsWith("$path::") }
    .takeIf { it.isNotEmpty() }
    ?.topmost()
    ?.sumOf { it.dueNow }

private fun cardsReady(node: DeckNodeInfo, pooled: List<PoolDeckSummary>): Int? =
  if (node.isFolder) {
    cardsReadyUnder(pooled, node.path)
  } else {
    pooled.find { it.deckId == node.id }?.dueNow
  }

/**
 * A deck row's long-press, or null when its pool isn't on the watch: an unpooled deck's tap already
 * downloads it, so a long-press would have nothing else to offer.
 */
private fun deckLongPress(
  id: Long,
  dueNow: Int?,
  name: String,
  open: (RowMenuTarget) -> Unit,
): (() -> Unit)? = dueNow?.let { { open(RowMenuTarget.Deck(id, name)) } }

/**
 * The own-deck row ("Study ...", since Anki parent decks are real decks) and this level's folder
 * and deck children. Every pooled row long-presses into the menu; a folder's menu covers the pooled
 * decks nested under it.
 */
private fun TransformingLazyColumnScope.deckLevelRows(
  level: DeckLevel,
  pooled: List<PoolDeckSummary>,
  transformSpec: TransformationSpec,
  selectDeck: (Long) -> Unit,
  openFolder: (String) -> Unit,
  // Null where folders have none.
  openFolderMenu: ((RowMenuTarget) -> Unit)?,
  openMenu: (RowMenuTarget) -> Unit,
) {
  level.ownDeck?.let { own ->
    val dueNow = pooled.find { it.deckId == own.id }?.dueNow
    item {
      DeckCard(
        label = "Study ${own.name}",
        dueNow = dueNow,
        transformation = SurfaceTransformation(transformSpec),
        modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
        onClick = { selectDeck(own.id) },
        onLongClick = deckLongPress(own.id, dueNow, own.name, openMenu),
      )
    }
  }

  // Within each half the usual order, so rows only move when a deck is finished. No item keys: the
  // list would follow a finished deck down.
  val children =
    level.children
      .map { it to cardsReady(it, pooled) }
      .sortedBy { (_, ready) -> ready == null || ready == 0 }
  items(children) { (node, dueNow) ->
    val transformation = SurfaceTransformation(transformSpec)
    val cardModifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec)
    if (node.isFolder) {
      val below =
        remember(pooled, node.path) {
          pooled.filter { it.name.startsWith("${node.path}::") }.map { it.deckId }
        }
      FolderCard(
        name = node.name,
        dueNow = dueNow,
        transformation = transformation,
        modifier = cardModifier,
        onClick = { openFolder(node.path) },
        // An unpooled folder has nothing to refresh or remove, so no menu.
        onLongClick =
          openFolderMenu
            ?.takeIf { below.isNotEmpty() }
            ?.let { open -> { open(RowMenuTarget.Folder(node.name, below)) } },
      )
    } else {
      DeckCard(
        label = node.name,
        dueNow = dueNow,
        transformation = transformation,
        modifier = cardModifier,
        onClick = { selectDeck(node.id) },
        onLongClick = deckLongPress(node.id, dueNow, node.name, openMenu),
      )
    }
  }
}

/**
 * Empty deck list: how to sync, or the install prompt when the phone companion is known missing.
 */
private fun TransformingLazyColumnScope.emptyDeckPrompt(
  companionPresent: Boolean?,
  transformSpec: TransformationSpec,
  onInstall: () -> Unit,
  onSync: () -> Unit,
  onTryDemo: () -> Unit,
  onUseServer: () -> Unit,
) {
  val installed = companionPresent != false
  item {
    Text(
      text =
        stringResource(
          if (installed) R.string.choose_decks_on_phone else R.string.no_phone_companion,
        ),
      style = MaterialTheme.typography.bodyMedium,
      modifier = Modifier.padding(horizontal = roundTextInset(), vertical = 4.dp),
      textAlign = TextAlign.Center,
    )
  }
  item {
    Button(
      onClick = if (installed) onSync else onInstall,
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
      label = {
        Text(
          stringResource(if (installed) R.string.sync else R.string.no_phone_companion_action),
        )
      },
    )
  }
  item {
    Button(
      onClick = onTryDemo,
      colors = ButtonDefaults.filledTonalButtonColors(),
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
      label = { ButtonLabel(stringResource(R.string.try_demo_deck)) },
    )
  }
  item {
    Button(
      onClick = onUseServer,
      colors = ButtonDefaults.filledTonalButtonColors(),
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
      label = { ButtonLabel(stringResource(R.string.sync_server)) },
      secondaryLabel = { Text(stringResource(R.string.sync_server_hint)) },
    )
  }
}

/** No decks from the sync server: its screen says why. */
private fun TransformingLazyColumnScope.serverEmptyPrompt(
  transformSpec: TransformationSpec,
  onOpenServer: () -> Unit,
) {
  item {
    Button(
      onClick = onOpenServer,
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
      label = { ButtonLabel(stringResource(R.string.sync_server)) },
    )
  }
}

/** Reviews normally leave on their own, so ones that waited this long need the user. */
private fun TransformingLazyColumnScope.staleReviewsItem(
  count: Int,
  oldestSecs: Long,
  transformSpec: TransformationSpec,
  onSync: () -> Unit,
) {
  item {
    Button(
      onClick = onSync,
      colors = ButtonDefaults.filledTonalButtonColors(),
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
      secondaryLabel = {
        Text(
          "From ${humanAge(oldestSecs)} ago",
          color = MaterialTheme.colorScheme.error,
        )
      },
      label = { ButtonLabel(pluralStringResource(R.plurals.sync_reviews, count, count)) },
    )
  }
}

/** Background syncs fail without a word, so the reviews they leave behind are told of here. */
private fun TransformingLazyColumnScope.unsyncedServerItem(
  transformSpec: TransformationSpec,
  onOpenServer: () -> Unit,
) {
  item {
    Button(
      onClick = onOpenServer,
      colors = ButtonDefaults.filledTonalButtonColors(),
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
      secondaryLabel = {
        Text(stringResource(R.string.see_why), color = MaterialTheme.colorScheme.error)
      },
      label = { ButtonLabel(stringResource(R.string.reviews_not_syncing)) },
    )
  }
}

/** The deck picker for one level of the `::` hierarchy; [folderPath] is "" at the root. */
@Composable
internal fun MainActivity.WelcomeScreen(folderPath: String) {
  val transformSpec = rememberEdgeMorphSpec()
  val decks = remember(vm.cachedDecks, vm.knownDecks) { vm.allDecks() }
  // The empty prompt has a state of its own, or the decks that replace it open scrolled.
  val listState = key(decks.isEmpty()) { rememberTransformingLazyColumnState() }
  val level = remember(decks, folderPath) { deckChildren(decks, folderPath) }

  var rowMenu by remember { mutableStateOf<RowMenuTarget?>(null) }

  val title =
    when {
      folderPath.isNotEmpty() -> deckLeafName(folderPath)
      decks.isEmpty() -> "No decks yet"
      else -> "Decks"
    }
  val server = serverDecks.account.collectAsStateWithLifecycle().value != null
  val haptics = LocalHapticFeedback.current
  val sync = {
    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    if (server) {
      toast(getString(R.string.syncing))
      syncWithServer()
    } else {
      syncWithPhone()
    }
    vm.loadDecks()
  }

  ScreenScaffold(
    scrollState = listState,
    timeText = clockAtTop(listState),
    edgeButton = {
      EdgeButton(onClick = sync, buttonSize = EdgeButtonSize.Medium) {
        Icon(
          painter = painterResource(id = R.drawable.ic_refresh),
          contentDescription = if (server) "Sync" else "Sync with phone",
        )
      }
    },
  ) { contentPadding ->
    // M3 Expressive edge-hugging list: TransformingLazyColumn morphs each item container toward the
    // round bezel, so deck cards visibly widen and round as they approach the vertical center and
    // shrink at the top/bottom edges. SurfaceTransformation + transformedHeight drive the morph.
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      item { ListTitle(title) }

      if (decks.isEmpty() && server) {
        serverEmptyPrompt(transformSpec) { pushScreen(WatchScreen.SyncServer) }
      } else if (decks.isEmpty()) {
        emptyDeckPrompt(
          companionPresent = phoneCompanionPresent,
          transformSpec = transformSpec,
          onInstall = ::installPhoneCompanion,
          onSync = sync,
          onTryDemo = ::loadDemoDeck,
          onUseServer = { pushScreen(WatchScreen.SyncServer) },
        )
      } else {
        if (outstandingAnswersCount > 0 && outstandingOldestSecs >= STALE_REVIEW_SECS) {
          staleReviewsItem(outstandingAnswersCount, outstandingOldestSecs, transformSpec, sync)
        }
        if (vm.serverNeedsUser) {
          unsyncedServerItem(transformSpec) { pushScreen(WatchScreen.SyncServer) }
        }

        // Studying the folder itself, then its children; pooled rows long-press into the menu.
        deckLevelRows(
          level = level,
          pooled = vm.cachedDecks,
          transformSpec = transformSpec,
          selectDeck = ::selectDeck,
          openFolder = { pushScreen(WatchScreen.Decks(it)) },
          // Its entries refresh from the phone and remove what the phone sent.
          openFolderMenu = { target: RowMenuTarget -> rowMenu = target }.takeIf { !server },
          openMenu = { target -> rowMenu = target },
        )
      }

      item {
        Button(
          onClick = { pushScreen(WatchScreen.Settings) },
          colors = ButtonDefaults.filledTonalButtonColors(),
          icon = { Icon(painterResource(R.drawable.ic_settings), contentDescription = null) },
          modifier = Modifier.fillMaxWidth(0.9f),
          label = { ButtonLabel("Settings") },
        )
      }
    }
    ListEdgeFade()
    DeckPickerRowMenu(rowMenu, onChange = { rowMenu = it })
  }
}
