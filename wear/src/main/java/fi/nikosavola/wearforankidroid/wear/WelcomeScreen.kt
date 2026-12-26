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

/**
 * The cards ready in the folder at [path], or null when none of its decks is on the watch. A parent
 * deck's cards already include its subdecks', so only the topmost pooled decks count.
 */
internal fun cardsReadyUnder(entries: List<DeckEntry>, path: String): Int? {
  val pooled = entries.filter {
    it.dueNow != null && (it.name == path || it.name.startsWith("$path::"))
  }
  val topmost = pooled.filter { deck -> pooled.none { deck.name.startsWith("${it.name}::") } }
  return topmost.takeIf { it.isNotEmpty() }?.sumOf { it.dueNow ?: 0 }
}

private fun cardsReady(
  node: DeckNodeInfo,
  entries: List<DeckEntry>,
  countById: Map<Long, Int?>,
): Int = (if (node.isFolder) cardsReadyUnder(entries, node.path) else countById[node.id]) ?: 0

/** The deck ids pooled below [path], for folder menu actions. */
private fun pooledDecksUnder(entries: List<DeckEntry>, path: String): List<Long> =
  entries
    .filter { it.dueNow != null && (path.isEmpty() || it.name.startsWith("$path::")) }
    .map { it.id }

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
  entries: List<DeckEntry>,
  countById: Map<Long, Int?>,
  transformSpec: TransformationSpec,
  selectDeck: (Long) -> Unit,
  openFolder: (String) -> Unit,
  openMenu: (RowMenuTarget) -> Unit,
) {
  level.ownDeck?.let { own ->
    item {
      DeckCard(
        label = "Study ${own.name}",
        dueNow = countById[own.id],
        transformation = SurfaceTransformation(transformSpec),
        modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
        onClick = { selectDeck(own.id) },
        onLongClick = deckLongPress(own.id, countById[own.id], own.name, openMenu),
      )
    }
  }

  // Within each half the usual order, so rows only move when a deck is finished. No item keys: the
  // list would follow a finished deck down.
  val children = level.children.sortedBy { cardsReady(it, entries, countById) == 0 }
  items(children) { node ->
    val transformation = SurfaceTransformation(transformSpec)
    val cardModifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec)
    if (node.isFolder) {
      val pooledUnder = remember(entries, node.path) { pooledDecksUnder(entries, node.path) }
      FolderCard(
        name = node.name,
        dueNow = remember(entries, node.path) { cardsReadyUnder(entries, node.path) },
        transformation = transformation,
        modifier = cardModifier,
        onClick = { openFolder(node.path) },
        // An unpooled folder has nothing to refresh or remove, so no menu.
        onLongClick =
          pooledUnder
            .takeIf { it.isNotEmpty() }
            ?.let { decks -> { openMenu(RowMenuTarget.Folder(node.name, decks)) } },
      )
    } else {
      DeckCard(
        label = node.name,
        dueNow = countById[node.id],
        transformation = transformation,
        modifier = cardModifier,
        onClick = { selectDeck(node.id) },
        onLongClick = deckLongPress(node.id, countById[node.id], node.name, openMenu),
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

/** The deck picker for one level of the `::` hierarchy; [folderPath] is "" at the root. */
@Composable
internal fun MainActivity.WelcomeScreen(folderPath: String) {
  val transformSpec = rememberEdgeMorphSpec()
  // Memoize on the underlying deck state, not on the built list: vm.deckEntries() returns a new
  // List each call, so keying on it would re-run the deckChildren FFI and the maps on every
  // recomposition. This way they recompute only when the decks or folder change.
  val entries = remember(vm.cachedDecks, vm.knownDecks) { vm.deckEntries() }
  val countById = remember(entries) { entries.associate { it.id to it.dueNow } }
  // The empty prompt has a state of its own, or the decks that replace it open scrolled.
  val listState = key(entries.isEmpty()) { rememberTransformingLazyColumnState() }
  // Resolve one folder level from the flat deck list in Rust; card counts stay a UI concern here.
  val level =
    remember(entries, folderPath) {
      deckChildren(entries.map { DeckInfo(it.id, it.name) }, folderPath)
    }

  var rowMenu by remember { mutableStateOf<RowMenuTarget?>(null) }

  val title =
    when {
      folderPath.isNotEmpty() -> deckLeafName(folderPath)
      entries.isEmpty() -> "No decks yet"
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

      if (entries.isEmpty() && server) {
        serverEmptyPrompt(transformSpec) { pushScreen(WatchScreen.SyncServer) }
      } else if (entries.isEmpty()) {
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

        // Studying the folder itself, then its children; pooled rows long-press into the menu.
        deckLevelRows(
          level = level,
          entries = entries,
          countById = countById,
          transformSpec = transformSpec,
          selectDeck = ::selectDeck,
          openFolder = { pushScreen(WatchScreen.Decks(it)) },
          openMenu = { target -> if (!server || target is RowMenuTarget.Deck) rowMenu = target },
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
    DeckPickerRowMenu(
      target = rowMenu,
      onDismiss = { rowMenu = null },
      onLearnNewCards = { rowMenu = RowMenuTarget.NewCards(it) },
      onRefreshDeck = { requestDeckFromPhone(it) },
      onRefreshDecks = { refreshDecksSilently(it) },
      onRemoveDecks = { removeDecksFromWatch(it) },
    )
  }
}
