package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TextToggleButton
import androidx.wear.compose.material3.TextToggleButtonDefaults
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import kotlinx.coroutines.launch
import uniffi.wearos_core.*

@Composable
internal fun MainActivity.SettingsScreen() {
  val activity = this
  val listState = rememberTransformingLazyColumnState()
  val transformSpec = rememberEdgeMorphSpec()
  ScreenScaffold(
    scrollState = listState,
    timeText = clockAtTop(listState),
    edgeButton = {
      EdgeButton(
        onClick = { goBack() },
        buttonSize = EdgeButtonSize.Medium,
      ) {
        Icon(painter = painterResource(id = R.drawable.ic_check), contentDescription = "Done")
      }
    },
  ) { contentPadding ->
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      item { ListTitle("Settings") }
      item {
        SettingChoiceRow(
          label = "Text size",
          options = listOf(0.9f to "S", 1.0f to "M", 1.3f to "L", 1.6f to "XL", 1.8f to "2XL"),
          selected = fontScale,
          spokenNames = listOf("Small", "Medium", "Large", "Extra large", "Largest"),
          onSelect = { scale ->
            fontScale = scale
            WatchSettings.setFontScale(activity, scale)
            activity.scope.launch { sendTextScale(activity) }
          },
        )
      }
      item {
        // Live preview at the chosen size + font.
        val previewTypeface =
          when (cardFont) {
            WatchSettings.CardFont.SERIF -> androidx.compose.ui.text.font.FontFamily.Serif
            WatchSettings.CardFont.MONOSPACE -> androidx.compose.ui.text.font.FontFamily.Monospace
            WatchSettings.CardFont.DEFAULT -> androidx.compose.ui.text.font.FontFamily.Default
          }
        Text(
          text = "あア 漢字 Aa 12",
          style =
            MaterialTheme.typography.bodyMedium.copy(
              fontSize = (16 * fontScale).sp,
              lineHeight = TextUnit.Unspecified,
              fontFamily = previewTypeface,
            ),
          textAlign = TextAlign.Center,
          modifier = Modifier.padding(horizontal = roundTextInset()),
        )
      }
      item {
        SettingChoiceRow(
          label = "Card font",
          options =
            listOf(
              WatchSettings.CardFont.DEFAULT to "Sans",
              WatchSettings.CardFont.SERIF to "Serif",
              WatchSettings.CardFont.MONOSPACE to "Mono",
            ),
          selected = cardFont,
          onSelect = { font ->
            cardFont = font
            WatchSettings.setCardFont(activity, font)
          },
        )
      }
      settingSwitchItem(
        checked = ttsEnabled,
        label = "Read aloud",
        secondaryLabel = "Speaks each card",
        transformSpec = transformSpec,
      ) {
        setReadAloud(it)
      }
      if (ttsEnabled) {
        item {
          SettingChoiceRow(
            label = "Speech rate",
            options = listOf(0.7f to "Slow", 1.0f to "Normal", 1.4f to "Fast"),
            selected = speechRate,
            onSelect = { rate ->
              speechRate = rate
              WatchSettings.setSpeechRate(activity, rate)
              tts?.setSpeechRate(rate)
            },
          )
        }
      }
      settingSwitchItem(
        checked = keepScreenOn,
        label = "Keep screen on",
        secondaryLabel = "Uses battery",
        transformSpec = transformSpec,
      ) {
        keepScreenOn = it
        WatchSettings.setKeepScreenOn(activity, it)
      }
      appearanceToggles(activity, transformSpec)
      item {
        val account by serverDecks.account.collectAsStateWithLifecycle()
        Button(
          onClick = { pushScreen(WatchScreen.SyncServer) },
          colors = ButtonDefaults.filledTonalButtonColors(),
          transformation = SurfaceTransformation(transformSpec),
          modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
          label = { ButtonLabel(stringResource(R.string.sync_server)) },
          secondaryLabel = {
            Text(account?.username ?: stringResource(R.string.sync_server_hint), maxLines = 2)
          },
        )
      }
      item {
        Button(
          onClick = { pushScreen(WatchScreen.About) },
          colors = ButtonDefaults.filledTonalButtonColors(),
          transformation = SurfaceTransformation(transformSpec),
          modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
          label = { ButtonLabel("About") },
          secondaryLabel = { Text("Privacy and licences") },
        )
      }
    }
    ListEdgeFade()
  }
}

@Composable
internal fun MainActivity.AboutScreen() {
  val activity = this
  val listState = rememberTransformingLazyColumnState()
  val transformSpec = rememberEdgeMorphSpec()
  ScreenScaffold(scrollState = listState, timeText = clockAtTop(listState)) { contentPadding ->
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      aboutItems(activity, transformSpec)
    }
    ListEdgeFade()
  }
}

internal const val PRIVACY_POLICY_ADDRESS = "nikosavola.github.io/Wear-for-AnkiDroid/privacy.html"

private val ABOUT_NOTES =
  listOf(
    "Unofficial third-party companion, not affiliated with or endorsed by Anki or AnkiDroid.",
    "Anki and the Anki logo are trademarks of Anki Software, LLC. AnkiDroid is a trademark of " +
      "the AnkiDroid Open Source Team.",
    "Licensed under the AGPL, version 3.0 or later. Bundles Anki's rslib scheduler code " +
      "(AGPL 3.0, Copyright Ankitects Pty Ltd and contributors).",
    // Zero-width spaces, or the address breaks in the middle of a word.
    "Source and licence texts: github.com/\u200Bnikosavola/\u200BWear-for-\u200BAnkiDroid",
  )

/**
 * Trademark and licence notice. Both names describe what the app talks to, so this states plainly
 * that the app is not theirs, and names the source the AGPL asks us to offer with the APK.
 */
private fun TransformingLazyColumnScope.aboutItems(
  activity: MainActivity,
  transformSpec: TransformationSpec,
) {
  item { ListTitle("About") }
  item {
    Text(
      text = "Wear for AnkiDroid ${activity.appVersionName()}",
      style = MaterialTheme.typography.bodyMedium,
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(horizontal = roundTextInset()),
    )
  }
  item {
    var showAddress by remember { mutableStateOf(false) }
    Button(
      onClick = { activity.openPrivacyPolicy(onUnreachable = { showAddress = true }) },
      colors = ButtonDefaults.filledTonalButtonColors(),
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
      label = { ButtonLabel("Privacy policy") },
      secondaryLabel = {
        // Zero-width spaces, as in the source address above.
        val address = PRIVACY_POLICY_ADDRESS.replace("/", "/\u200B")
        Text(
          text =
            if (showAddress) "Can't reach your phone. Visit $address" else "Opens on your phone",
          maxLines = 6,
        )
      },
    )
  }
  items(ABOUT_NOTES) { note ->
    Text(
      text = note,
      style = MaterialTheme.typography.labelSmall,
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(horizontal = roundTextInset(), vertical = 4.dp),
    )
  }
}

/**
 * Version shown in the about block; the watch app has no BuildConfig, so ask the package manager.
 */
private fun MainActivity.appVersionName(): String = runCatching {
  packageManager.getPackageInfo(packageName, 0).versionName
}
  .getOrNull()
  .orEmpty()

/**
 * A labelled group of mutually-exclusive [TextToggleButton]s; the selected one is checked and
 * morphs. Each button is as wide as its label so the text follows the system font size without
 * clipping, and the group wraps onto extra rows when the buttons fill the watch's width.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> SettingChoiceRow(
  label: String,
  options: List<Pair<T, String>>,
  selected: T,
  onSelect: (T) -> Unit,
  modifier: Modifier = Modifier,
  spokenNames: List<String> = options.map { it.second },
) {
  val labelStyle = MaterialTheme.typography.labelSmall
  val measurer = rememberTextMeasurer()
  val density = LocalDensity.current
  Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(bottom = 2.dp),
    )
    FlowRow(
      modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
      horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      options.forEachIndexed { index, (value, text) ->
        val textWidth =
          with(density) { measurer.measure(text, labelStyle, maxLines = 1).size.width.toDp() }
        TextToggleButton(
          checked = value == selected,
          onCheckedChange = { onSelect(value) },
          shapes = TextToggleButtonDefaults.variantAnimatedShapes(),
          modifier =
            Modifier.width(maxOf(52.dp, textWidth + 16.dp)).semantics {
              contentDescription = spokenNames[index]
              role = Role.RadioButton
            },
        ) {
          // Or TalkBack reads it after the spoken name.
          Text(
            text,
            maxLines = 1,
            style = labelStyle,
            modifier = Modifier.clearAndSetSemantics {},
          )
        }
      }
    }
  }
}

/** A full-width settings toggle row that morphs with the edge-hugging list like the other items. */
internal fun TransformingLazyColumnScope.settingSwitchItem(
  checked: Boolean,
  label: String,
  secondaryLabel: String,
  transformSpec: TransformationSpec,
  onCheckedChange: (Boolean) -> Unit,
) {
  item {
    SwitchButton(
      checked = checked,
      onCheckedChange = onCheckedChange,
      label = { ButtonLabel(label) },
      secondaryLabel = { Text(secondaryLabel) },
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
    )
  }
}

/** What a review shows around the card. */
internal fun TransformingLazyColumnScope.appearanceToggles(
  activity: MainActivity,
  transformSpec: TransformationSpec,
) {
  settingSwitchItem(
    checked = activity.coloredGradeButtons,
    label = "Grade colors",
    secondaryLabel = "On the buttons",
    transformSpec = transformSpec,
  ) {
    activity.coloredGradeButtons = it
    WatchSettings.setColoredGradeButtons(activity, it)
  }
  settingSwitchItem(
    checked = !activity.hideProgress,
    label = "Progress",
    secondaryLabel = "Ring and card count",
    transformSpec = transformSpec,
  ) {
    activity.hideProgress = !it
    WatchSettings.setHideProgress(activity, !it)
  }
  settingSwitchItem(
    checked = !activity.hideClock,
    label = "Clock",
    secondaryLabel = "During a review",
    transformSpec = transformSpec,
  ) {
    activity.hideClock = !it
    WatchSettings.setHideClock(activity, !it)
  }
}
