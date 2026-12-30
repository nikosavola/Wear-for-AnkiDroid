package fi.nikosavola.wearforankidroid.wear.server

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.wear.ButtonLabel
import fi.nikosavola.wearforankidroid.wear.ListEdgeFade
import fi.nikosavola.wearforankidroid.wear.ListTitle
import fi.nikosavola.wearforankidroid.wear.R
import fi.nikosavola.wearforankidroid.wear.clockAtTop
import fi.nikosavola.wearforankidroid.wear.lastButtonClearance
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
  // Outlasts the state, which a sync in the background changes.
  blocker: SyncOutcome? = (syncState as? ServerSyncState.Problem)?.outcome,
) {
  if (account == null) return SignInScreen(signingIn, onSignIn = actions.signIn)
  var signingInAgain by rememberSaveable { mutableStateOf(false) }
  if (signingInAgain && blocker.isSignedOut) {
    BackHandler { signingInAgain = false }
    return SignInScreen(signingIn, again = account, onSignIn = actions.signIn)
  }
  val listState = rememberTransformingLazyColumnState()
  val transformSpec = rememberEdgeMorphSpec()
  var askingToSignOut by remember { mutableStateOf(false) }
  var askingToReplace by remember { mutableStateOf(false) }
  // What went wrong is said above the button that was tapped.
  LaunchedEffect(syncState) { if (syncState is ServerSyncState.Problem) listState.scrollToItem(0) }
  ScreenScaffold(scrollState = listState, timeText = clockAtTop(listState)) { contentPadding ->
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      item { ListTitle(stringResource(R.string.sync_server)) }
      accountItems(
        account,
        syncState,
        blocker,
        lastSyncMillis,
        onSync = actions.sync,
        onUseServerCopy = { askingToReplace = true },
        onSignInAgain = { signingInAgain = true },
        transformSpec,
      )
      signOutItem(transformSpec) { askingToSignOut = true }
    }
    ListEdgeFade()
  }
  LossDialog(
    visible = askingToSignOut,
    question = stringResource(R.string.sign_out_question),
    warning = stringResource(R.string.sign_out_warning),
    yes = R.string.sign_out,
    no = R.string.stay_signed_in,
    onDismiss = { askingToSignOut = false },
    onConfirm = actions.signOut,
  )
  LossDialog(
    visible = askingToReplace,
    question = stringResource(R.string.use_server_copy_question),
    warning = stringResource(R.string.use_server_copy_warning),
    yes = R.string.use_server_copy,
    no = R.string.keep_waiting,
    onDismiss = { askingToReplace = false },
    onConfirm = actions.useServerCopy,
  )
}

/** Asks before something that loses reviews. */
@Composable
internal fun LossDialog(
  visible: Boolean,
  question: String,
  warning: String,
  @StringRes yes: Int,
  @StringRes no: Int,
  onDismiss: () -> Unit,
  onConfirm: () -> Unit,
) {
  AlertDialog(
    visible = visible,
    onDismissRequest = onDismiss,
    confirmButton = {
      AlertDialogDefaults.ConfirmButton(
        onClick = {
          onDismiss()
          onConfirm()
        },
        // A double pinch would confirm by default.
        gestureEnabled = false,
        colors =
          IconButtonDefaults.filledIconButtonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
          ),
      ) {
        Icon(painterResource(R.drawable.ic_check), stringResource(yes))
      }
    },
    dismissButton = {
      AlertDialogDefaults.DismissButton(onClick = onDismiss) {
        Icon(painterResource(R.drawable.ic_close), stringResource(no))
      }
    },
    title = { Text(question) },
    text = { Text(warning) },
  )
}

private val SyncOutcome?.isSignedOut: Boolean
  get() = (this as? SyncOutcome.Failed)?.reason == SyncOutcome.Reason.SIGNED_OUT

/** With zero-width spaces, or the address breaks in the middle of a word. */
internal fun SyncAccount.shownText(): String =
  username.replace("@", "@\u200B") +
    "\n" +
    server.value.substringAfter("://").trimEnd('/').replace(".", ".\u200B")

private fun TransformingLazyColumnScope.accountItems(
  account: SyncAccount,
  state: ServerSyncState,
  blocker: SyncOutcome?,
  lastSyncMillis: Long,
  onSync: () -> Unit,
  onUseServerCopy: () -> Unit,
  onSignInAgain: () -> Unit,
  transformSpec: TransformationSpec,
) {
  if (state !is ServerSyncState.Problem) {
    item {
      Text(
        text = account.shownText(),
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
    is ServerSyncState.Problem ->
      item { Note(stringResource(problemText(state.outcome)), isError = true) }
  }
  // "Sync" stays, for a proxy that only refuses for a while.
  if (blocker.isSignedOut) {
    buttonItem(R.string.sign_in_again, transformSpec, onClick = onSignInAgain)
  }
  if (blocker == SyncOutcome.NeedsServerCopy) {
    buttonItem(R.string.use_server_copy, transformSpec, onClick = onUseServerCopy)
  } else {
    buttonItem(
      R.string.sync,
      transformSpec,
      enabled = state != ServerSyncState.Syncing,
      isMain = !blocker.isSignedOut,
      onClick = onSync,
    )
  }
}

private fun TransformingLazyColumnScope.signOutItem(
  transformSpec: TransformationSpec,
  onClick: () -> Unit,
) {
  item {
    ActionButton(
      R.string.sign_out,
      SurfaceTransformation(transformSpec),
      ButtonDefaults.filledTonalButtonColors(),
      onClick,
      Modifier.transformedHeight(this, transformSpec)
        .minimumVerticalContentPadding(top = 0.dp, bottom = lastButtonClearance(BUTTON_WIDTH)),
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

@Composable
@StringRes
private fun problemText(outcome: SyncOutcome): Int {
  val message = outcome.message()
  return if (message == R.string.server_unreachable) {
    LocalContext.current.serverUnreachableText()
  } else {
    message
  }
}

@StringRes
internal fun SyncOutcome.message(): Int =
  when (this) {
    is SyncOutcome.Synced -> R.string.synced
    SyncOutcome.ServerEmpty -> R.string.server_empty
    SyncOutcome.NeedsServerCopy -> R.string.sync_conflict
    is SyncOutcome.Failed ->
      when (reason) {
        SyncOutcome.Reason.NETWORK,
        SyncOutcome.Reason.INTERRUPTED -> R.string.server_unreachable
        SyncOutcome.Reason.SIGNED_OUT -> R.string.server_signed_out
        SyncOutcome.Reason.OTHER -> R.string.sync_failed
      }
  }

private fun TransformingLazyColumnScope.noteItem(@StringRes text: Int) {
  item { Note(stringResource(text)) }
}

private fun TransformingLazyColumnScope.buttonItem(
  @StringRes label: Int,
  transformSpec: TransformationSpec,
  enabled: Boolean = true,
  isMain: Boolean = true,
  onClick: () -> Unit,
) {
  item {
    ActionButton(
      label,
      SurfaceTransformation(transformSpec),
      if (isMain) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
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
    label = { ButtonLabel(stringResource(label)) },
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
