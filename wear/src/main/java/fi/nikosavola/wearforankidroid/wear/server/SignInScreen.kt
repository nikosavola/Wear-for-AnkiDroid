package fi.nikosavola.wearforankidroid.wear.server

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.wear.ButtonLabel
import fi.nikosavola.wearforankidroid.wear.ListEdgeFade
import fi.nikosavola.wearforankidroid.wear.ListTitle
import fi.nikosavola.wearforankidroid.wear.R
import fi.nikosavola.wearforankidroid.wear.atTop
import fi.nikosavola.wearforankidroid.wear.lastButtonClearance
import fi.nikosavola.wearforankidroid.wear.rotaryScroll

/**
 * Signing in to a sync server, or [again] to the same account, which only needs the password. Back
 * closes the keyboard before it leaves the screen.
 */
@Composable
internal fun SignInScreen(
  signingIn: Boolean,
  again: SyncAccount? = null,
  onSignIn: (server: SyncServerUrl, username: String, password: String) -> Unit,
) {
  val scrollState = rememberScrollState()
  val form = rememberSignInForm(onSignIn, again)
  val focus = LocalFocusManager.current
  var typing by remember { mutableStateOf(false) }
  BackHandler(enabled = typing) { focus.clearFocus() }
  ScreenScaffold(
    scrollState = scrollState,
    timeText = { if (atTop(scrollState)) TimeText() },
  ) { contentPadding ->
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
      modifier =
        Modifier.fillMaxSize()
          .onFocusChanged { typing = it.hasFocus }
          .rotaryScroll(scrollState)
          .verticalScroll(scrollState)
          .padding(contentPadding)
          // The button at the end has to clear the round edge.
          .padding(bottom = lastRowClearance(contentPadding)),
    ) {
      ListTitle(stringResource(R.string.sync_server))
      val canSignIn = form.isComplete && !signingIn
      val onDone = { if (canSignIn) form.submit() }
      if (again == null) {
        Note(stringResource(R.string.sync_server_intro))
        ServerFields(form)
      } else {
        Note(again.shownText())
        if (again.server.isUnencrypted) Note(stringResource(R.string.server_unencrypted))
      }
      PasswordField(form, onDone)
      if (!LocalContext.current.mayUseHomeNetwork()) {
        Note(stringResource(R.string.nearby_devices_reason))
      }
      Button(
        onClick = form.submit,
        enabled = canSignIn,
        modifier = Modifier.fillMaxWidth(BUTTON_WIDTH),
        label = {
          ButtonLabel(stringResource(if (signingIn) R.string.signing_in else R.string.sign_in))
        },
      )
    }
    ListEdgeFade()
  }
}

@Composable
private fun ColumnScope.ServerFields(form: SignInForm) {
  InputField(
    stringResource(R.string.server_address),
    form.address,
    form.onAddress,
    KeyboardType.Uri,
  )
  val server = form.server
  if (server is SyncServerUrl.Parsed.AnkiWeb) {
    Note(stringResource(R.string.ankiweb_unsupported), isError = true)
  }
  if (server is SyncServerUrl.Parsed.Valid && server.url.isUnencrypted) {
    Note(stringResource(R.string.server_unencrypted))
  }
  InputField(
    stringResource(R.string.username),
    form.username,
    form.onUsername,
    KeyboardType.Email,
  )
}

@Composable
private fun PasswordField(form: SignInForm, onDone: () -> Unit) {
  InputField(
    stringResource(R.string.password),
    form.password,
    form.onPassword,
    KeyboardType.Password,
    onDone,
  )
}

@Composable
private fun lastRowClearance(scaffold: PaddingValues): Dp =
  (lastButtonClearance(BUTTON_WIDTH) - scaffold.calculateBottomPadding()).coerceAtLeast(0.dp)

/** What was typed, and [submit] to sign in with it. */
private class SignInForm(
  val address: String,
  val username: String,
  val password: String,
  val onAddress: (String) -> Unit,
  val onUsername: (String) -> Unit,
  val onPassword: (String) -> Unit,
  submit: (SyncServerUrl) -> Unit,
) {
  val server: SyncServerUrl.Parsed = SyncServerUrl.parse(address)
  private val url = (server as? SyncServerUrl.Parsed.Valid)?.url
  val isComplete = url != null && username.isNotBlank() && password.isNotEmpty()
  val submit: () -> Unit = { url?.let(submit) }
}

@Composable
private fun rememberSignInForm(
  signIn: (SyncServerUrl, String, String) -> Unit,
  again: SyncAccount?,
): SignInForm {
  val context = LocalContext.current
  var address by rememberSaveable { mutableStateOf(again?.server?.value.orEmpty()) }
  var username by rememberSaveable { mutableStateOf(again?.username.orEmpty()) }
  var password by remember { mutableStateOf("") }
  var waiting by remember { mutableStateOf<SyncServerUrl?>(null) }
  // A refusal still tries: only servers on the home network need the permission.
  val askForNetwork =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      waiting?.let { signIn(it, username, password) }
      waiting = null
    }
  return SignInForm(
    address,
    username,
    password,
    onAddress = { address = it },
    onUsername = { username = it },
    onPassword = { password = it },
    submit = { server ->
      if (context.mayUseHomeNetwork()) {
        signIn(server, username, password)
      } else {
        waiting = server
        askForNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
      }
    },
  )
}

/**
 * A text field with its label above. The system offers the watch keyboard, or the phone's. There is
 * no "next" button on it: Gboard for Wear OS keeps typing into the field that it left.
 */
@Composable
private fun InputField(
  label: String,
  value: String,
  onValueChange: (String) -> Unit,
  keyboardType: KeyboardType,
  onDone: () -> Unit = {},
) {
  val focus = LocalFocusManager.current
  val isPassword = keyboardType == KeyboardType.Password
  Column(
    modifier = Modifier.fillMaxWidth(BUTTON_WIDTH),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
      // The field carries it for screen readers.
      modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    )
    BasicTextField(
      value = value,
      onValueChange = onValueChange,
      singleLine = true,
      textStyle =
        MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
      cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
      visualTransformation =
        if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
      keyboardOptions =
        KeyboardOptions(
          capitalization = KeyboardCapitalization.None,
          autoCorrectEnabled = false,
          keyboardType = keyboardType,
          imeAction = ImeAction.Done,
        ),
      keyboardActions =
        KeyboardActions {
          focus.clearFocus()
          onDone()
        },
      modifier =
        Modifier.fillMaxWidth().semantics {
          contentDescription = label
          if (isPassword) password()
        },
      decorationBox = { field ->
        Box(
          contentAlignment = Alignment.CenterStart,
          modifier =
            Modifier.heightIn(min = 48.dp)
              .background(
                MaterialTheme.colorScheme.surfaceContainerHigh,
                MaterialTheme.shapes.large,
              )
              .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.large)
              .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
          field()
        }
      },
    )
  }
}
