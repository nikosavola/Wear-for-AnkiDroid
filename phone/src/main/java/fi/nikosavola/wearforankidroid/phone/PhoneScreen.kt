package fi.nikosavola.wearforankidroid.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.SupportingPaneScaffold
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation.rememberSupportingPaneScaffoldNavigator
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass

/** Readable line length for single-column content on wide windows. */
private val MaxContentWidth = 600.dp
private val SupportingPaneWidth = 360.dp
private val PaneSpacer = 24.dp
private val PageGutter = 16.dp

// Leaves the last deck row clear of the floating Sync button.
private val FabClearance = 96.dp

const val SYNC_FAB_TAG = "sync_fab"
const val DECK_LIST_TAG = "deck_list"
const val SUPPORTING_PANE_TAG = "supporting_pane"

/**
 * The whole phone screen. Compact widths get a collapsing flexible top app bar over one scrolling
 * list (status and hero scroll away, search sticks, Sync floats); medium and wider windows
 * (tablets, phone landscape) put the deck tree beside a supporting pane with status, settings and
 * Sync.
 */
@Composable
fun PhoneScreen(vm: PhoneViewModel, actions: PhoneActions, modifier: Modifier = Modifier) {
  val sizeClass = currentWindowAdaptiveInfo().windowSizeClass
  val twoPane = sizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
  // Host in a Surface so LocalContentColor is onBackground everywhere; unstyled Text is otherwise
  // nearly invisible in dark mode.
  Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    if (twoPane) TwoPaneLayout(vm, actions) else CompactLayout(vm, actions)
  }
  PhoneDialogs(vm, actions)
}

internal fun PhoneViewModel.selectedCount(): Int = allDecks.count {
  deckSelection[it.first] ?: true
}

// Sum of due counts across the selected decks; null when AnkiDroid didn't expose counts at all.
internal fun PhoneViewModel.cardsDue(): Int? =
  if (deckCounts.isEmpty()) {
    null
  } else {
    dueTotal(allDecks.filter { deckSelection[it.first] ?: true }, deckCounts) ?: 0
  }

private fun PhoneViewModel.syncLabel(): String {
  if (sync is SyncState.Running) return "Syncing…"
  val due = cardsDue()
  return if (due != null && due > 0) "Sync $due cards to watch" else "Sync due cards to watch"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactLayout(vm: PhoneViewModel, actions: PhoneActions) {
  val listState = rememberLazyListState()
  val imeVisible = WindowInsets.isImeVisible
  val fabExpanded by remember {
    derivedStateOf { !listState.canScrollBackward || listState.lastScrolledBackward }
  }
  // Collapses to the small bar as the list scrolls, so brand and overflow stay reachable.
  val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
  Scaffold(
    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    contentWindowInsets = WindowInsets.safeDrawing,
    containerColor = MaterialTheme.colorScheme.background,
    topBar = {
      MediumFlexibleTopAppBar(
        title = { Text("Wear for AnkiDroid") },
        subtitle = { Text("Phone companion") },
        navigationIcon = { BrandMark() },
        actions = { OverflowMenu(vm, actions) },
        scrollBehavior = scrollBehavior,
      )
    },
    floatingActionButton = {
      if (vm.cardAccess == CardAccess.GRANTED && vm.allDecks.isNotEmpty()) {
        SyncFab(vm, actions, expanded = fabExpanded && !imeVisible)
      }
    },
  ) { inner ->
    val dir = LocalLayoutDirection.current
    ReloadableDecks(
      vm,
      actions,
      Modifier.padding(
        top = inner.calculateTopPadding(),
        start = inner.calculateStartPadding(dir),
        end = inner.calculateEndPadding(dir),
      ),
    ) {
      LazyColumn(
        state = listState,
        modifier = Modifier.widthIn(max = MaxContentWidth).fillMaxSize().testTag(DECK_LIST_TAG),
        contentPadding =
          PaddingValues(
            start = PageGutter,
            end = PageGutter,
            bottom = inner.calculateBottomPadding() + FabClearance,
          ),
      ) {
        // One row for both, because the list would leave a row that is added above the first one
        // out of sight.
        item(key = "status") { ConnectionStatus(vm, actions, Modifier.padding(bottom = 10.dp)) }
        if (vm.cardAccess != CardAccess.GRANTED) return@LazyColumn
        if (noDecksItem(vm, actions)) return@LazyColumn
        item(key = "hero") { DueHeroCard(vm, Modifier.padding(bottom = 12.dp)) }
        item(key = "title") { DecksTitle(vm) }
        stickyHeader(key = "search") {
          SearchBar(
            vm,
            showProgress = true,
            modifier = Modifier.background(MaterialTheme.colorScheme.background),
          )
        }
        deckItems(vm, actions)
      }
    }
  }
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun TwoPaneLayout(vm: PhoneViewModel, actions: PhoneActions) {
  val adaptiveInfo = currentWindowAdaptiveInfo()
  // The stock directive gives medium widths (tablet portrait) one partition; this screen has room
  // for both panes from 600dp up.
  val directive =
    calculatePaneScaffoldDirective(adaptiveInfo).let {
      // Auto-focus lands on the search field and opens the keyboard on every launch. Only the
      // primary constructor takes the flag; copy() quietly resets it to true.
      PaneScaffoldDirective(
        maxHorizontalPartitions = 2,
        // The stock medium directive has one partition, so its spacer is 0dp and the panes touch.
        horizontalPartitionSpacerSize = PaneSpacer,
        maxVerticalPartitions = it.maxVerticalPartitions,
        verticalPartitionSpacerSize = it.verticalPartitionSpacerSize,
        defaultPanePreferredWidth = it.defaultPanePreferredWidth,
        defaultPanePreferredHeight = it.defaultPanePreferredHeight,
        excludedBounds = it.excludedBounds,
        shouldAutoFocusCurrentDestination = false,
      )
    }
  val navigator = rememberSupportingPaneScaffoldNavigator<Nothing>(scaffoldDirective = directive)
  SupportingPaneScaffold(
    directive = navigator.scaffoldDirective,
    value = navigator.scaffoldValue,
    modifier = Modifier.safeDrawingPadding().padding(horizontal = PageGutter),
    mainPane = { AnimatedPane { DeckPane(vm, actions) } },
    supportingPane = {
      AnimatedPane(modifier = Modifier.preferredWidth(SupportingPaneWidth)) {
        SupportingPane(vm, actions)
      }
    },
  )
}

/**
 * Main pane on wide windows: title, sticky search and the deck tree, capped to a readable width.
 */
@Composable
private fun DeckPane(vm: PhoneViewModel, actions: PhoneActions) {
  ReloadableDecks(vm, actions) {
    LazyColumn(
      modifier = Modifier.widthIn(max = MaxContentWidth).fillMaxSize().testTag(DECK_LIST_TAG),
      contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
    ) {
      if (vm.cardAccess != CardAccess.GRANTED) {
        item(key = "waiting") { ListNote("Your decks show here once this app may read them.") }
        return@LazyColumn
      }
      if (noDecksItem(vm, actions)) return@LazyColumn
      item(key = "title") { DecksTitle(vm) }
      stickyHeader(key = "search") {
        SearchBar(
          vm,
          showProgress = false,
          modifier = Modifier.background(MaterialTheme.colorScheme.background),
        )
      }
      deckItems(vm, actions)
    }
  }
}

/** Supporting pane: status, hero and settings scroll; the Sync action stays pinned below them. */
@Composable
private fun SupportingPane(vm: PhoneViewModel, actions: PhoneActions) {
  Column(Modifier.fillMaxSize().testTag(SUPPORTING_PANE_TAG)) {
    Column(
      modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 8.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      BrandHeader(vm, actions)
      ConnectionStatus(vm, actions)
      if (vm.cardAccess == CardAccess.GRANTED) DueHeroCard(vm)
      SettingsSummaryCard(vm)
    }
    Column(
      modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      SyncProgress(vm)
      Button(
        onClick = actions.onSync,
        shapes = ButtonDefaults.shapes(),
        enabled = vm.canSync && vm.allDecks.isNotEmpty(),
        contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
        modifier = Modifier.fillMaxWidth().testTag(SYNC_FAB_TAG),
      ) {
        SyncIcon(running = vm.sync is SyncState.Running, name = null)
        Spacer(Modifier.width(8.dp))
        Text(
          vm.syncLabel(),
          style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight),
        )
      }
    }
  }
}

/** The deck list, which asks AnkiDroid again when it is pulled down. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ReloadableDecks(
  vm: PhoneViewModel,
  actions: PhoneActions,
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit,
) {
  val state = rememberPullToRefreshState()
  PullToRefreshBox(
    isRefreshing = vm.isLoadingDecks,
    onRefresh = actions.onRefreshDecks,
    state = state,
    enabled = vm.cardAccess == CardAccess.GRANTED,
    indicator = {
      PullToRefreshDefaults.LoadingIndicator(
        state = state,
        isRefreshing = vm.isLoadingDecks,
        modifier = Modifier.align(Alignment.TopCenter),
      )
    },
    contentAlignment = Alignment.TopCenter,
    modifier = modifier.fillMaxSize(),
    content = content,
  )
}

/** Turns while a sync runs. [name] is for buttons that don't speak their text. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SyncIcon(running: Boolean, name: String?) {
  if (running) {
    // The indicator is an element of its own for screen readers, and would leave the button
    // unnamed.
    Box(Modifier.size(24.dp).semantics { name?.let { contentDescription = it } }) {
      LoadingIndicator(Modifier.clearAndSetSemantics {}, color = LocalContentColor.current)
    }
  } else {
    Icon(painterResource(R.drawable.ic_sync), contentDescription = name)
  }
}

/** Above this, a phone-width row has no room for a name next to a count. */
@Composable internal fun usesLargeText(): Boolean = LocalDensity.current.fontScale >= 1.5f

@Composable
private fun SyncFab(vm: PhoneViewModel, actions: PhoneActions, expanded: Boolean) {
  val label = vm.syncLabel()
  ExtendedFloatingActionButton(
    text = { Text(if (vm.canSync && usesLargeText()) "Sync" else label) },
    // The button hides its text from screen readers, so the icon carries the name.
    icon = { SyncIcon(running = vm.sync is SyncState.Running, name = label) },
    // FABs have no disabled state, so a tap mid-sync is ignored here.
    onClick = { if (vm.canSync) actions.onSync() },
    expanded = expanded,
    modifier = Modifier.testTag(SYNC_FAB_TAG),
  )
}

@Composable
private fun ConnectionStatus(
  vm: PhoneViewModel,
  actions: PhoneActions,
  modifier: Modifier = Modifier,
) {
  if (vm.needsSetup()) SetupCard(vm, actions, modifier) else StatusChip(vm, modifier)
}

/** Says why the list is empty, if it is, and returns whether it is. */
private fun LazyListScope.noDecksItem(vm: PhoneViewModel, actions: PhoneActions): Boolean {
  if (vm.allDecks.isNotEmpty()) return false
  val reason = vm.noDecksReason ?: return true
  item(key = "no-decks") {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      ListNote(reason)
      Button(actions.onRefreshDecks, shapes = ButtonDefaults.shapes()) { Text("Try again") }
    }
  }
  return true
}

@Composable
private fun ListNote(text: String) = Text(text, Modifier.fillMaxWidth().padding(top = 8.dp))

private fun LazyListScope.deckItems(vm: PhoneViewModel, actions: PhoneActions) {
  val filtered = vm.filteredDecks()
  if (filtered.isEmpty()) {
    item(key = "empty") {
      ListNote("No decks match \"${vm.deckFilter.trim()}\".")
    }
    return
  }
  val searching = vm.deckFilter.isNotBlank()
  val rows = flattenDeckTree(buildDeckTree(filtered), vm.expandedFolders, expandAll = searching)
  deckTreeItems(
    rows = rows,
    isExpanded = { searching || it in vm.expandedFolders },
    onToggleFolder = { if (!searching) vm.toggleFolder(it) },
    checkedOf = { vm.deckSelection[it] ?: true },
    onDeckCheckedChange = { id, checked -> vm.setDeckSelected(id, checked) },
    onFolderCheckedChange = { row, checked ->
      row.deckIds.forEach { vm.setDeckSelected(it, checked) }
    },
    dueCountOf = { row -> dueTotal(vm.allDecks.filter { it.first in row.deckIds }, vm.deckCounts) },
    menu =
      DeckRowMenu(
        onStudy = actions.onStudyDeck,
        onBrowse = actions.onBrowseDeck,
        onSyncOnly = { vm.syncOnly(it.deckIds) },
        allExpanded =
          if (searching) null else { row -> row.folderPaths().all { it in vm.expandedFolders } },
        onExpandAll = { row, expand -> vm.setFoldersExpanded(row.folderPaths(), expand) },
      ),
    itemModifier = Modifier.padding(bottom = ListItemDefaults.SegmentedGap),
  )
}

/** Dynamic-colored app mark on a primary chip. */
