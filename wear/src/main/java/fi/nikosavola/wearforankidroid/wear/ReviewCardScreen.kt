package fi.nikosavola.wearforankidroid.wear

import android.view.ViewConfiguration
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import uniffi.wearos_core.*

// Turns the scroll bar up around the round edge, off the Easy button.
private const val ABOVE_GRADES_DEG = -16f

private val DOUBLE_TAP_MILLIS =
  ViewConfiguration.getDoubleTapTimeout() + ViewConfiguration.getTapTimeout()

@Composable
internal fun MainActivity.ReviewCardScreen(session: ReviewSessionInterface, card: WearosCard) {
  val cardStartTime = remember { System.currentTimeMillis() }
  var isRevealed by remember { mutableStateOf(session.isRevealed()) }
  var isAnswering by remember { mutableStateOf(false) }
  val mayGrade by rememberMayGrade(isRevealed)
  val scrollState = rememberScrollState()
  val haptics = LocalHapticFeedback.current

  val labelStyle = MaterialTheme.typography.labelSmall
  val curvedStyle = remember(labelStyle) { curvedLabelStyle(labelStyle.copy(fontSize = 12.sp)) }

  // Anki answers embed the question followed by <hr id=answer>; the Rust core returns just the
  // part after it so the answer view doesn't duplicate the front. Without a marker it is the whole
  // back, and shown without the front.
  // All the HTML passes for a card parse once in the background (ParsedCards prefetches the
  // upcoming ones), so the card-transition frame swaps already-built strings.
  val parsed = remember { ParsedCards.parsed(card) }
  val answerBack = parsed.answerBack

  // A {{type:Field}} card: the phone filled the back's typeans element with the expected answer,
  // which is both what the user should type against and the proof this card wants typing at all.
  val typeExpected = parsed.typeExpected
  var typed by remember { mutableStateOf("") }

  // What the user typed, diffed against the expected answer by the core once revealed. Nothing
  // typed keeps the plain expected answer AnkiDroid shows.
  val typedDiff =
    remember(answerBack, typed, isRevealed) {
      if (!isRevealed || typed.isEmpty()) null else compareTypedAnswer(answerBack, typed)
    }

  // Rich HTML for display; plain text for TTS.
  val displayFront = parsed.displayFront
  val displayBack =
    remember(typedDiff) { if (typedDiff != null) htmlForDisplay(typedDiff) else parsed.displayBack }
  val cleanFront = parsed.cleanFront
  val cleanBack = parsed.cleanBack

  LaunchedEffect(isRevealed, settings.ttsEnabled) {
    if (isRevealed) {
      readSide(cleanBack, parsed.backSounds)
    } else {
      readSide(cleanFront, parsed.frontSounds)
    }
  }
  DisposableEffect(Unit) { onDispose { readAloud.stop() } }

  // Optionally hold the screen on for the duration of the review (opt-in; battery cost). The flag
  // is cleared when we leave the review screen.
  if (settings.keepScreenOn) {
    DisposableEffect(Unit) {
      window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      onDispose { window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
  }

  // The field recreates unfocused per card; without this a stale focused flag would keep the
  // swipe/back gesture off for the next card's front.
  DisposableEffect(Unit) { onDispose { typeAnswerFocused = false } }

  val canUndo = canUndo(session)
  val showClock = !settings.hideClock && atTop(scrollState)
  PrefetchUpcoming(session, card, withSounds = settings.ttsEnabled)
  val progress: @Composable () -> Unit = {
    if (!settings.hideProgress) {
      ReviewProgress(session, curvedStyle, scrollState, clockShown = !settings.hideClock)
    }
  }
  ScreenScaffold(
    scrollState = scrollState,
    timeText = { if (showClock) TimeText() },
    scrollIndicator = {
      ReviewScrollIndicator(
        scrollState,
        aboveGrades = isRevealed && !usesLargeTextLayout(settings.fontScale),
        insideRing = !settings.hideProgress,
      )
    },
  ) {
    if (!isRevealed) {
      ReviewFront(
        card,
        displayFront,
        cleanFront,
        curvedStyle,
        scrollState,
        fontScale = settings.fontScale,
        cardFont = settings.cardFont,
        progress = progress,
        onUndo = { undoLastAnswer(session) }.takeIf { canUndo },
        typeExpected = typeExpected,
        typed = typed,
        onTypeChange = { typed = it },
        onTypeFocusChange = { typeAnswerFocused = it },
      ) {
        session.revealAnswer()
        isRevealed = true
      }
    } else {
      ReviewAnswer(
        card,
        parsed.displayFrontOpen,
        displayBack,
        parsed.cleanFrontOpen,
        cleanBack,
        scrollState,
        gradeEnabled = !isAnswering,
        fontScale = settings.fontScale,
        cardFont = settings.cardFont,
        coloredButtons = settings.coloredGradeButtons,
        progress = progress,
        // The back bitmap shows the nothing-typed answer; a diff must not sit under it.
        suppressBackImage = typedDiff != null,
      ) { ease ->
        if (mayGrade && !isAnswering) {
          isAnswering = true
          // A short haptic tick confirms the grade without looking.
          haptics.performHapticFeedback(HapticFeedbackType.LongPress)
          val duration = System.currentTimeMillis() - cardStartTime
          answerCardSafely(session, card, ease, duration) { isAnswering = false }
        }
      }
    }
    // Mirrors the undo button on the other side of the N/M label.
    if (atTop(scrollState)) {
      ReadAloudButton(
        on = settings.ttsEnabled,
        onToggle = { on ->
          setReadAloud(on)
          toast(if (on) "Read aloud on" else "Read aloud off")
        },
        modifier =
          Modifier.align(Alignment.TopCenter)
            .offset(x = 36.dp + clockGrowth() / 2, y = 6.dp + labelGrowth()),
      )
    }
  }
}

/** The grades appear where the question was tapped, and the tap may be a double and a slow one. */
@Composable
private fun rememberMayGrade(isRevealed: Boolean): State<Boolean> =
  produceState(initialValue = false, isRevealed) {
    val shown = withFrameMillis { it }
    while (withFrameMillis { it } - shown < DOUBLE_TAP_MILLIS) Unit
    value = isRevealed
  }

/** Asked again when the phone confirms answers and after a sync, which both end the undo. */
@Composable
internal fun MainActivity.canUndo(session: ReviewSessionInterface): Boolean =
  remember(session, cardCompletedTrigger, outstandingAnswersCount, sessionReloads) {
    session.canUndo()
  }

@Composable
private fun ReviewScrollIndicator(
  scrollState: ScrollState,
  aboveGrades: Boolean,
  insideRing: Boolean,
) {
  Box(
    Modifier.fillMaxSize().graphicsLayer { rotationZ = if (aboveGrades) ABOVE_GRADES_DEG else 0f },
  ) {
    ScrollIndicator(
      scrollState,
      Modifier.align(Alignment.CenterEnd).padding(end = if (insideRing) 6.dp else 0.dp),
    )
  }
}

/**
 * The type-in answer field. Wear's Material has no text input component, so this is a plain
 * [BasicTextField] whose focus opens the system IME (voice or keyboard); it consumes its own taps,
 * so typing never triggers the surrounding tap-to-reveal. The placeholder clears on focus.
 */
@Composable
internal fun TypeAnswerField(
  value: String,
  onValueChange: (String) -> Unit,
  modifier: Modifier = Modifier,
  onFocusChange: (Boolean) -> Unit = {},
) {
  var focused by remember { mutableStateOf(false) }
  val style = MaterialTheme.typography.bodyMedium
  BasicTextField(
    value = value,
    onValueChange = onValueChange,
    singleLine = true,
    textStyle =
      style.copy(color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center),
    cursorBrush =
      Brush.verticalGradient(
        0f to MaterialTheme.colorScheme.primary,
        1f to MaterialTheme.colorScheme.primary,
      ),
    decorationBox = { inner ->
      Box(
        contentAlignment = Alignment.Center,
        modifier =
          Modifier.border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.large)
            .padding(horizontal = 16.dp, vertical = 8.dp),
      ) {
        if (value.isEmpty() && !focused) {
          Text(
            text = "Type answer",
            style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          inner()
        }
      }
    },
    modifier =
      modifier.fillMaxWidth(0.9f).heightIn(min = 48.dp).onFocusChanged {
        focused = it.isFocused
        onFocusChange(it.isFocused)
      },
  )
}

/** Fits beside the N/M label inside the ring; the touch target around it is a full 48dp. */
@Composable
private fun topGlyphSize(): Dp = 20.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.3f)

/** Undo the previous grade. */
@Composable
internal fun UndoButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
  Box(
    modifier =
      modifier.size(48.dp).clickable(onClickLabel = "Undo last grade", role = Role.Button) {
        onClick()
      },
    contentAlignment = Alignment.Center,
  ) {
    Icon(
      painter = painterResource(R.drawable.ic_undo),
      contentDescription = "Undo",
      tint = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.size(topGlyphSize()),
    )
  }
}

/** Turns reading cards aloud on or off without leaving the card. */
@Composable
internal fun ReadAloudButton(
  on: Boolean,
  onToggle: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier.size(48.dp).toggleable(on, role = Role.Switch, onValueChange = onToggle),
    contentAlignment = Alignment.Center,
  ) {
    Icon(
      painter = painterResource(if (on) R.drawable.ic_volume_up else R.drawable.ic_volume_off),
      contentDescription = "Read aloud",
      tint =
        if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(topGlyphSize()),
    )
  }
}

/** One card side: the phone-rendered image read out as [spokenText], else the HTML fallback. */
@Composable
internal fun CardSide(
  image: SideImage,
  fallbackHtml: String,
  spokenText: String,
  fontScale: Float,
  cardFont: CardFont,
  modifier: Modifier = Modifier,
) {
  when (image) {
    is SideImage.Ready ->
      Image(
        bitmap = image.bitmap,
        contentDescription = spokenText,
        modifier = modifier.fillMaxWidth(),
        contentScale = ContentScale.Fit,
      )
    SideImage.None ->
      HtmlText(html = fallbackHtml, fontScale = fontScale, cardFont = cardFont, modifier = modifier)
    SideImage.Loading -> Unit
  }
}
