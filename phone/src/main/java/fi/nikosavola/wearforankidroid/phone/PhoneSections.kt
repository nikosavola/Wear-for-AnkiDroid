package fi.nikosavola.wearforankidroid.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BrandMark() {
  Surface(
    shape = MaterialShapes.Cookie9Sided.toShape(),
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.size(44.dp),
  ) {
    Box(contentAlignment = Alignment.Center) {
      // The monochrome launcher mark, tinted onPrimary, so the badge tracks the dynamic palette.
      Icon(
        painter = painterResource(id = R.drawable.ic_launcher_monochrome),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onPrimary,
        modifier = Modifier.size(30.dp),
      )
    }
  }
}

/** Branded header for the supporting pane: app mark, wordmark, and overflow menu. */
@Composable
internal fun BrandHeader(vm: PhoneViewModel, actions: PhoneActions, modifier: Modifier = Modifier) {
  Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth()) {
    BrandMark()
    Spacer(Modifier.width(12.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = "PHONE COMPANION",
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
      )
      Text(
        text = "Wear for AnkiDroid",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
    OverflowMenu(vm, actions)
  }
}

/** Three-dot overflow: sync, sync help, settings, a manual AnkiDroid re-query, permission. */
@Composable
internal fun OverflowMenu(vm: PhoneViewModel, actions: PhoneActions) {
  var expanded by remember { mutableStateOf(false) }

  fun pick(action: () -> Unit) {
    expanded = false
    action()
  }
  Box {
    IconButton(onClick = { expanded = true }, shapes = IconButtonDefaults.shapes()) {
      Icon(
        painter = painterResource(id = R.drawable.ic_more_vert),
        contentDescription = "More options",
      )
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      DropdownMenuItem(
        text = { Text("Sync to watch") },
        enabled = vm.syncEnabled,
        onClick = { pick(actions.onSync) },
      )
      DropdownMenuItem(
        text = { Text("How syncing works") },
        onClick = { pick { vm.openDialog(PhoneDialog.SYNC_HELP) } },
      )
      DropdownMenuItem(
        text = { Text("Settings") },
        onClick = { pick { vm.openDialog(PhoneDialog.SETTINGS) } },
      )
      DropdownMenuItem(
        text = { Text("Force sync with AnkiDroid") },
        onClick = { pick(actions.onRefreshDecks) },
      )
      DropdownMenuItem(
        text = { Text("Grant permissions") },
        onClick = { pick(actions.onRequestCardAccess) },
      )
      DropdownMenuItem(
        text = { Text("About") },
        onClick = { pick { vm.openDialog(PhoneDialog.ABOUT) } },
      )
    }
  }
}

/** Connection status as a rounded chip (colored dot + message); tapping opens the info dialog. */
@Composable
internal fun StatusChip(vm: PhoneViewModel, modifier: Modifier = Modifier) {
  // Roles over fixed colors so every tone tracks the dynamic palette. Tertiary stands in for the
  // success state, which M3 has no role for.
  val bg: Color
  val fg: Color
  when (vm.statusTone) {
    StatusTone.CONNECTED -> {
      bg = MaterialTheme.colorScheme.tertiaryContainer
      fg = MaterialTheme.colorScheme.onTertiaryContainer
    }
    StatusTone.ERROR -> {
      bg = MaterialTheme.colorScheme.errorContainer
      fg = MaterialTheme.colorScheme.onErrorContainer
    }
    StatusTone.NEUTRAL -> {
      bg = MaterialTheme.colorScheme.surfaceVariant
      fg = MaterialTheme.colorScheme.onSurfaceVariant
    }
  }
  Surface(shape = CircleShape, color = bg, modifier = modifier.fillMaxWidth()) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier =
        Modifier.clickable(onClickLabel = "Connection details", role = Role.Button) {
            vm.openDialog(PhoneDialog.CONNECTION_INFO)
          }
          .heightIn(min = 48.dp)
          .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
      Box(Modifier.size(9.dp).clip(CircleShape).background(fg))
      Spacer(Modifier.width(10.dp))
      Text(
        text = vm.statusMessage,
        color = fg,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Icon(
        painter = painterResource(id = R.drawable.ic_info),
        contentDescription = "Connection details",
        tint = fg,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

/** Explains the AnkiDroid permission and offers the next step that can grant it. */
@Composable
internal fun CardAccessCard(
  vm: PhoneViewModel,
  actions: PhoneActions,
  modifier: Modifier = Modifier,
) {
  val access = vm.cardAccess
  if (!access.needsAction()) return
  val (title, body) =
    when (access) {
      CardAccess.ANKIDROID_MISSING ->
        "AnkiDroid isn't installed" to
          "This companion syncs cards from AnkiDroid. Install AnkiDroid, then check again."
      CardAccess.BLOCKED ->
        "Card access is turned off" to
          "The companion reads your due cards from AnkiDroid and writes watch reviews back. " +
            "Android won't ask again, so allow \"AnkiDroid database\" access in app settings."
      else ->
        "Allow access to your AnkiDroid cards" to
          "The companion reads your due cards from AnkiDroid and writes watch reviews back. " +
            "Without access it can't sync anything to the watch."
    }
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    modifier = modifier.fillMaxWidth(),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
      Text(body, style = MaterialTheme.typography.bodyMedium)
      FilledTonalButton(
        onClick =
          if (access == CardAccess.BLOCKED) {
            actions.onOpenAppSettings
          } else {
            actions.onRequestCardAccess
          },
      ) {
        Text(
          when (access) {
            CardAccess.BLOCKED -> "Open app settings"
            CardAccess.ANKIDROID_MISSING -> "Check again"
            else -> "Allow access"
          },
        )
      }
    }
  }
}

/** The "cards due to sync" hero: the due total across selected decks on a primary-colored card. */
@Composable
internal fun DueHeroCard(vm: PhoneViewModel, modifier: Modifier = Modifier) {
  val cardsDue = vm.cardsDue()
  val selectedCount = vm.selectedCount()
  val onPrimary = MaterialTheme.colorScheme.onPrimary
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary),
    shape = MaterialTheme.shapes.extraLargeIncreased,
    modifier = modifier.fillMaxWidth(),
  ) {
    Column(modifier = Modifier.padding(20.dp)) {
      Text(
        text = "Cards due to sync",
        style = MaterialTheme.typography.titleMedium,
        color = onPrimary.copy(alpha = 0.9f),
      )
      Text(
        text = cardsDue?.toString() ?: "—",
        style = MaterialTheme.typography.displayMedium,
        fontWeight = FontWeight.Bold,
        color = onPrimary,
      )
      val decks = "$selectedCount selected deck" + if (selectedCount == 1) "" else "s"
      Text(
        text = if (cardsDue != null) "across $decks" else "$decks · counts unavailable",
        style = MaterialTheme.typography.bodyMedium,
        color = onPrimary.copy(alpha = 0.9f),
      )
    }
  }
}

@Composable
internal fun DecksTitle(vm: PhoneViewModel) {
  Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        text = "Decks to sync",
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.weight(1f),
      )
      Text(
        text = "${vm.selectedCount()} / ${vm.allDecks.size}",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Text(
      text = vm.lastSyncLabel,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

/** Search plus bulk selection; pinned as the list's sticky header so it stays reachable. */
@Composable
internal fun SearchBar(vm: PhoneViewModel, showProgress: Boolean, modifier: Modifier = Modifier) {
  val focusManager = LocalFocusManager.current
  Column(
    modifier.fillMaxWidth().padding(vertical = 6.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    OutlinedTextField(
      value = vm.deckFilter,
      onValueChange = vm::updateDeckFilter,
      label = { Text("Search decks") },
      leadingIcon = {
        Icon(painter = painterResource(id = R.drawable.ic_search), contentDescription = null)
      },
      singleLine = true,
      shape = MaterialTheme.shapes.extraLarge,
      modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { escapeClears(it, vm, focusManager) },
    )
    // Connected group: the two bulk-selection actions read as one control.
    ButtonGroup(
      overflowIndicator = { ButtonGroupDefaults.OverflowIndicator(it) },
      horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
      clickableItem(onClick = { vm.setAllDecksSelected(true) }, label = "Select all")
      clickableItem(onClick = { vm.setAllDecksSelected(false) }, label = "Select none")
    }
    if (showProgress) SyncProgress(vm)
  }
}

private fun escapeClears(
  event: androidx.compose.ui.input.key.KeyEvent,
  vm: PhoneViewModel,
  focusManager: FocusManager,
): Boolean {
  if (event.key != Key.Escape || event.type != KeyEventType.KeyDown) return false
  if (vm.deckFilter.isNotEmpty()) vm.updateDeckFilter("") else focusManager.clearFocus()
  return true
}

@Composable
@Suppress("MultipleEmitters") // Emits straight into the caller's Column, which owns the spacing.
internal fun SyncProgress(vm: PhoneViewModel) {
  vm.syncStatusMessage?.let {
    Text(
      text = it,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
      softWrap = false,
      overflow = TextOverflow.Ellipsis,
    )
  }
  if (vm.progressVisible) {
    if (vm.progressIndeterminate) {
      LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
    } else {
      LinearWavyProgressIndicator(
        progress = { vm.progressFraction },
        modifier = Modifier.fillMaxWidth(),
      )
    }
  }
}

/** Read-only summary of the saved settings, with a shortcut into the Settings dialog. */
@Composable
internal fun SettingsSummaryCard(vm: PhoneViewModel) {
  val s = vm.settings ?: return
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text("Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
      val lines =
        listOf(
          "Auto-sync: " + if (s.autoSync) "every ${s.intervalHours}h" else "off",
          "Pre-push: ${s.prePushCap} decks per sync",
          "Read-only mode: " + if (s.readOnly) "on" else "off",
          "Mock mode: " + if (s.forceMock) "on" else "off",
        )
      lines.forEach {
        Text(
          it,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      TextButton(onClick = { vm.openDialog(PhoneDialog.SETTINGS) }) { Text("Edit settings") }
    }
  }
}
