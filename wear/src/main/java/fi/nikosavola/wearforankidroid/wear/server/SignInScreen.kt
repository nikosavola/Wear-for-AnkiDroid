package fi.nikosavola.wearforankidroid.wear.server

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.wear.ListEdgeFade
import fi.nikosavola.wearforankidroid.wear.ListTitle
import fi.nikosavola.wearforankidroid.wear.R
import fi.nikosavola.wearforankidroid.wear.atTop
import fi.nikosavola.wearforankidroid.wear.rotaryScroll

/** Signing in to a sync server. Back closes the keyboard before it leaves the screen. */
@Composable
internal fun SignInScreen(
  signingIn: Boolean,
  onSignIn: (server: SyncServerUrl, username: String, password: String) -> Unit,
) {
  val scrollState = rememberScrollState()
  val form = rememberSignInForm(onSignIn)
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
          .padding(contentPadding),
    ) {
      ListTitle(stringResource(R.string.sync_server))
      Note(stringResource(R.string.sync_server_intro))
      SignInFields(form)
      val server = (form.server as? SyncServerUrl.Parsed.Valid)?.url
      Button(
        onClick = { server?.let(form.submit) },
        enabled =
          server != null && form.username.isNotBlank() && form.password.isNotEmpty() && !signingIn,
        modifier = Modifier.fillMaxWidth(BUTTON_WIDTH),
        label = { Text(stringResource(if (signingIn) R.string.signing_in else R.string.sign_in)) },
      )
    }
    ListEdgeFade()
  }
}

@Composable
private fun ColumnScope.SignInFields(form: SignInForm) {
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
  InputField(
    stringResource(R.string.password),
    form.password,
    form.onPassword,
    KeyboardType.Password,
  )
}

/** What was typed, and [submit] to sign in with it. */
private class SignInForm(
  val address: String,
  val username: String,
  val password: String,
  val onAddress: (String) -> Unit,
  val onUsername: (String) -> Unit,
  val onPassword: (String) -> Unit,
  val submit: (SyncServerUrl) -> Unit,
) {
  val server: SyncServerUrl.Parsed = SyncServerUrl.parse(address)
}

@Composable
private fun rememberSignInForm(
  signIn: (SyncServerUrl, String, String) -> Unit,
): SignInForm {
  val context = LocalContext.current
  var address by rememberSaveable { mutableStateOf("") }
  var username by rememberSaveable { mutableStateOf("") }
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
      val allowed =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
          ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
      if (allowed) {
        signIn(server, username, password)
      } else {
        waiting = server
        askForNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
      }
    },
  )
}

/** A text field with its label above. The system offers the watch keyboard, or the phone's. */
@Composable
private fun InputField(
  label: String,
  value: String,
  onValueChange: (String) -> Unit,
  keyboardType: KeyboardType,
) {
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
        ),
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
