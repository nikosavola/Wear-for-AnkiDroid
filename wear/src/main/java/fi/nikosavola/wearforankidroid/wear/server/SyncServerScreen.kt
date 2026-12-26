package fi.nikosavola.wearforankidroid.wear.server

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.wear.ListEdgeFade
import fi.nikosavola.wearforankidroid.wear.ListTitle
import fi.nikosavola.wearforankidroid.wear.R
import fi.nikosavola.wearforankidroid.wear.clockAtTop
import fi.nikosavola.wearforankidroid.wear.rememberEdgeMorphSpec
import fi.nikosavola.wearforankidroid.wear.rotaryScroll
import fi.nikosavola.wearforankidroid.wear.roundTextInset

@Composable
internal fun SyncServerScreen(
  account: SyncAccount?,
  syncState: ServerSyncState,
  lastSyncMillis: Long,
  signingIn: Boolean,
  actions: SyncServerActions,
) {
  if (account == null) return SignInScreen(signingIn, actions.signIn)
  val listState = rememberTransformingLazyColumnState()
  val transformSpec = rememberEdgeMorphSpec()
  var confirmingSignOut by remember { mutableStateOf(false) }
  ScreenScaffold(scrollState = listState, timeText = clockAtTop(listState)) { contentPadding ->
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      item { ListTitle(stringResource(R.string.sync_server)) }
      if (confirmingSignOut) {
        noteItem(R.string.sign_out_warning, isError = true)
        signOutItem(R.string.sign_out_confirm, transformSpec, actions.signOut)
      } else {
        accountItems(account, syncState, lastSyncMillis, actions, transformSpec)
        signOutItem(R.string.sign_out, transformSpec) { confirmingSignOut = true }
      }
    }
    ListEdgeFade()
  }
}

private fun TransformingLazyColumnScope.accountItems(
  account: SyncAccount,
  state: ServerSyncState,
  lastSyncMillis: Long,
  actions: SyncServerActions,
  transformSpec: TransformationSpec,
) {
  if (state !is ServerSyncState.Problem) {
    item {
      Text(
        // Zero-width spaces, or the address breaks in the middle of a word.
        text =
          account.username.replace("@", "@\u200B") +
            "\n" +
            account.server.value.substringAfter("://").trimEnd('/').replace(".", ".\u200B"),
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = roundTextInset()),
      )
    }
  }
  when (state) {
    ServerSyncState.Idle ->
      if (lastSyncMillis > 0) {
        item { Note(lastSyncText(lastSyncMillis)) }
      }
    ServerSyncState.Syncing -> noteItem(R.string.syncing)
    is ServerSyncState.Problem -> noteItem(state.outcome.message(), isError = true)
  }
  if ((state as? ServerSyncState.Problem)?.outcome == SyncOutcome.NeedsServerCopy) {
    buttonItem(R.string.use_server_copy, transformSpec, onClick = actions.useServerCopy)
  } else {
    buttonItem(
      R.string.sync,
      transformSpec,
      enabled = state != ServerSyncState.Syncing,
      onClick = actions.sync,
    )
  }
}

private fun TransformingLazyColumnScope.signOutItem(
  @StringRes label: Int,
  transformSpec: TransformationSpec,
  onClick: () -> Unit,
) {
  item {
    ActionButton(
      label,
      SurfaceTransformation(transformSpec),
      ButtonDefaults.filledTonalButtonColors(),
      onClick,
      Modifier.transformedHeight(this, transformSpec),
    )
  }
}

@Composable
private fun lastSyncText(atMillis: Long): String {
  val now = System.currentTimeMillis()
  if (now - atMillis < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.synced)
  val ago = DateUtils.getRelativeTimeSpanString(atMillis, now, DateUtils.MINUTE_IN_MILLIS)
  return stringResource(R.string.last_synced, ago.toString())
}

@StringRes
internal fun SyncOutcome.message(): Int =
  when (this) {
    is SyncOutcome.Synced -> R.string.synced
    SyncOutcome.ServerEmpty -> R.string.server_empty
    SyncOutcome.NeedsServerCopy -> R.string.sync_conflict
    is SyncOutcome.Failed ->
      when (reason) {
        SyncOutcome.Reason.NETWORK -> R.string.server_unreachable
        SyncOutcome.Reason.SIGNED_OUT -> R.string.server_signed_out
        SyncOutcome.Reason.OTHER -> R.string.sync_failed
      }
  }

private fun TransformingLazyColumnScope.noteItem(@StringRes text: Int, isError: Boolean = false) {
  item { Note(stringResource(text), isError) }
}

private fun TransformingLazyColumnScope.buttonItem(
  @StringRes label: Int,
  transformSpec: TransformationSpec,
  enabled: Boolean = true,
  onClick: () -> Unit,
) {
  item {
    ActionButton(
      label,
      SurfaceTransformation(transformSpec),
      ButtonDefaults.buttonColors(),
      onClick,
      Modifier.transformedHeight(this, transformSpec),
      enabled,
    )
  }
}

@Composable
private fun ActionButton(
  @StringRes label: Int,
  transformation: SurfaceTransformation,
  colors: ButtonColors,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  Button(
    onClick = onClick,
    enabled = enabled,
    colors = colors,
    transformation = transformation,
    modifier = modifier.fillMaxWidth(BUTTON_WIDTH),
    label = { Text(stringResource(label)) },
  )
}

@Composable
internal fun Note(text: String, isError: Boolean = false) {
  Text(
    text = text,
    style = MaterialTheme.typography.bodySmall,
    color =
      if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
    modifier = Modifier.padding(horizontal = roundTextInset()),
  )
}

internal const val BUTTON_WIDTH = 0.9f
