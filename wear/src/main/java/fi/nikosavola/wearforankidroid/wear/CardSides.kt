package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.AnchorType
import androidx.wear.compose.foundation.CurvedDirection
import androidx.wear.compose.foundation.CurvedLayout
import androidx.wear.compose.foundation.CurvedModifier
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.CircularProgressIndicatorDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeTextDefaults
import androidx.wear.compose.material3.curvedText
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import uniffi.wearos_core.ReviewSessionInterface
import uniffi.wearos_core.WearosCard

// Share of the screen width.
private const val ROUND_SIDE_INSET = 0.15f
private const val HINT_MAX_SWEEP_DEG = 150f
private const val TOP_SLACK_PX = 12
// The curved hint's ends sit this far above the bottom, higher for the longer type-in hint.
private val HINT_HEIGHT = 34.dp
private val TYPE_HINT_HEIGHT = 44.dp
private val HINT_FADE = 14.dp

// Ring inset plus stroke.
private val RING_WIDTH = 6.dp
private val EDGE_FADE = 18.dp
private const val CLOCK_SIDE_GAP_DEG = 5f

/**
 * Fades card text out before the round edge, so scrolled lines never run under the progress ring or
 * the bezel labels. [topFade] and [hintHeight] are the heights kept clear for those labels.
 */
@Composable
private fun EdgeScrim(topFade: Dp, modifier: Modifier = Modifier, hintHeight: Dp = 0.dp) {
  val background = MaterialTheme.colorScheme.background
  val round = LocalConfiguration.current.isScreenRound
  Canvas(modifier.fillMaxSize()) {
    if (round) drawRoundFade(background, RING_WIDTH, EDGE_FADE)
    val top = topFade.toPx()
    if (top > 0f) {
      drawRect(
        Brush.verticalGradient(0.5f to background, 1f to Color.Transparent, endY = top),
        size = size.copy(height = top),
      )
    }
    if (hintHeight > 0.dp) {
      val solid = size.height - hintHeight.toPx()
      val start = solid - HINT_FADE.toPx()
      drawRect(
        Brush.verticalGradient(listOf(Color.Transparent, background), startY = start, endY = solid),
        topLeft = Offset(0f, start),
      )
    }
  }
}

/** Half the arc the clock covers at the top of the ring, which grows with the system font size. */
@Composable
private fun clockHalfSweep(): Float {
  val style = TimeTextDefaults.timeTextStyle()
  val measurer = rememberTextMeasurer()
  val widthPx =
    remember(measurer, style) {
      // The widest time in either format.
      val text = TextStyle(fontSize = style.fontSize, fontWeight = style.fontWeight)
      measurer.measure("00:00", text).size.width
    }
  val widthDp = with(LocalDensity.current) { widthPx.toDp().value }
  val radiusDp = LocalConfiguration.current.screenWidthDp / 2f - RING_WIDTH.value
  val sweep = Math.toDegrees((widthDp / radiusDp).toDouble()).toFloat()
  return minOf(sweep, TimeTextDefaults.MaxSweepAngle) / 2 + CLOCK_SIDE_GAP_DEG
}

/**
 * Session progress: a determinate ring hugging the round edge, filling clockwise in proportion to
 * cards graduated this session, with the N/M label curved along the top. Callers draw it inside
 * their single cached overlay layer, above the card body so an opaque card image can't cover it.
 * [progressTrigger] is the Activity's grade counter, so answering or undoing refreshes the ring.
 * With [clockShown] the ring starts and ends on either side of the clock.
 */
@Composable
@Suppress(
  "MultipleEmitters",
) // Layered into the caller's Box, so the emitters share its bounds.
internal fun ReviewProgress(
  session: ReviewSessionInterface,
  progressTrigger: Int,
  style: CurvedTextStyle,
  scrollState: ScrollState,
  clockShown: Boolean,
) {
  // Native calls once per grade, not on every draw of the ring.
  val fraction = remember(session, progressTrigger) { session.getProgressFraction() }
  val label = remember(session, progressTrigger) { session.getProgressString() }
  // The label leaves with the clock once the card scrolls, or it would sit on top of the text.
  val resting = atTop(scrollState)
  val clockGap = if (clockShown) clockHalfSweep() else 0f
  CircularProgressIndicator(
    progress = { fraction },
    modifier = Modifier.fillMaxSize().padding(2.dp),
    startAngle = CircularProgressIndicatorDefaults.StartAngle + clockGap,
    endAngle = CircularProgressIndicatorDefaults.StartAngle - clockGap,
    // The default stroke takes too much of the width card text needs.
    strokeWidth = 4.dp,
  )
  if (resting) TopCurvedProgress(label, style)
}

/**
 * The N/M session progress as curved text hugging the top arc (matching the curved answer hint +
 * grade buttons), inset radially so it clears the ScreenScaffold clock at the very top.
 */
@Composable
private fun TopCurvedProgress(text: String, style: CurvedTextStyle) {
  val color = MaterialTheme.colorScheme.onSurfaceVariant
  // TalkBack otherwise reads the bare "N/M".
  val spoken = text.replace("/", " of ") + " done"
  val outer = 22.dp + clockGrowth()
  Box(modifier = Modifier.fillMaxSize()) {
    CurvedLayout(
      modifier = Modifier.fillMaxSize().clearAndSetSemantics {},
      anchor = 270f,
      anchorType = AnchorType.Center,
    ) {
      curvedText(
        text = text,
        style = style,
        color = color,
        modifier = CurvedModifier.padding(outer = outer, inner = 0.dp, before = 0.dp, after = 0.dp),
      )
    }
    // Only as big as the label: a full-screen one would hide the card from TalkBack.
    Box(
      Modifier.align(Alignment.TopCenter)
        .padding(top = outer)
        .size(width = 48.dp, height = 16.dp)
        .semantics { contentDescription = spoken },
    )
  }
}

/**
 * Side inset for card text. A round display narrows towards the top, where the first line rests, so
 * the inset scales with the screen to keep that line inside the progress ring. Square screens have
 * flat edges and keep the width.
 */
@Composable
private fun cardSidePadding(): Dp {
  val screen = LocalConfiguration.current
  return if (screen.isScreenRound) (screen.screenWidthDp * ROUND_SIDE_INSET).dp else 14.dp
}

/** Whether the card still rests at the top; recomposes only when that flips. */
@Composable
internal fun atTop(scrollState: ScrollState): Boolean {
  val resting by remember(scrollState) { derivedStateOf { scrollState.value < TOP_SLACK_PX } }
  return resting
}

/** Height of the fade under the clock and the N/M label; both leave once the card scrolls. */
@Composable
private fun topFade(scrollState: ScrollState): Dp =
  if (atTop(scrollState)) 44.dp + labelGrowth() else 0.dp

/** Extra top space for the clock and the N/M label under it, which both grow with the font. */
@Composable
internal fun labelGrowth(): Dp =
  clockGrowth() + ((LocalDensity.current.fontScale - 1f).coerceAtLeast(0f) * 14f).dp

/**
 * Front of a review card: progress, an optional undo, the tappable card body, an optional type-in
 * field, and a reveal hint.
 */
@Composable
internal fun BoxScope.ReviewFront(
  session: ReviewSessionInterface,
  card: WearosCard,
  displayFront: String,
  spokenFront: String,
  curvedStyle: CurvedTextStyle,
  scrollState: ScrollState,
  fontScale: Float,
  cardFont: WatchSettings.CardFont,
  showProgress: Boolean,
  clockShown: Boolean,
  progressTrigger: Int,
  onUndo: (() -> Unit)?,
  typeExpected: String?,
  typed: String,
  onTypeChange: (String) -> Unit,
  onTypeFocusChange: (Boolean) -> Unit,
  onReveal: () -> Unit,
) {
  val largeText = usesLargeTextLayout(fontScale)
  val hint = if (typeExpected != null) "Type, then tap to check" else "Tap to show answer"
  val hintHeight = if (typeExpected != null) TYPE_HINT_HEIGHT else HINT_HEIGHT
  val pinch = rememberPinch("show_answer")
  Column(
    modifier =
      Modifier.fillMaxSize()
        .onPinch(pinch, "show answer", action = onReveal)
        .verticalScroll(scrollState)
        .rotaryScroll(scrollState)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
          onClickLabel = "Show answer",
          role = Role.Button,
        ) {
          onReveal()
        }
        // Announced when it appears. TalkBack's focus lands on this button, which has no label of
        // its own because text in a scrolling area is a separate item.
        .semantics { paneTitle = spokenFront }
        .padding(
          start = cardSidePadding(),
          end = cardSidePadding(),
          top = 40.dp + labelGrowth(),
          bottom = if (largeText) 34.dp else hintHeight + HINT_FADE,
        ),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    CardSideContent(
      cardId = card.id,
      side = "front",
      fallbackHtml = displayFront,
      spokenText = spokenFront,
      fontScale = fontScale,
      cardFont = cardFont,
      modifier = Modifier.fillMaxWidth(),
    )
    if (typeExpected != null) {
      Spacer(modifier = Modifier.height(10.dp))
      TypeAnswerField(
        value = typed,
        onValueChange = onTypeChange,
        onFocusChange = onTypeFocusChange,
      )
    }
    if (largeText) {
      Text(
        text = hint,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 10.dp),
      )
    }
  }
  val hintColor = MaterialTheme.colorScheme.onSurfaceVariant
  Box(modifier = Modifier.fillMaxSize().cachedLayer()) {
    EdgeScrim(topFade = topFade(scrollState), hintHeight = if (largeText) 0.dp else hintHeight)
    if (showProgress) {
      ReviewProgress(session, progressTrigger, curvedStyle, scrollState, clockShown)
    }
    if (!largeText) {
      CurvedLayout(
        modifier = Modifier.fillMaxSize(),
        anchor = 90f,
        anchorType = AnchorType.Center,
        angularDirection = CurvedDirection.Angular.Reversed,
      ) {
        curvedText(
          text = hint,
          style = curvedStyle,
          color = hintColor,
          // Clear of the progress ring.
          modifier =
            CurvedModifier.padding(outer = 8.dp, inner = 0.dp, before = 0.dp, after = 0.dp),
          // The default arc is too short for these hints on small watches and clips them.
          maxSweepAngle = HINT_MAX_SWEEP_DEG,
        )
      }
    }
  }
  PinchHint(pinch, Modifier.align(Alignment.BottomCenter).padding(bottom = hintHeight))
  // Undo the previous grade, tucked just left of the progress text at the top. Drawn LAST so it
  // sits above the full-screen reveal-clickable Column, which would otherwise eat the tap.
  if (onUndo != null && atTop(scrollState)) {
    UndoButton(
      onClick = onUndo,
      modifier =
        Modifier.align(Alignment.TopCenter)
          .offset(x = (-36).dp - clockGrowth() / 2, y = 6.dp + labelGrowth()),
    )
  }
}

/**
 * Scrolls a just revealed answer into view when it ends below [clearHeight], at most until it
 * starts where the question did. [bounds] is where the answer lies in the scrolled content, below
 * its top padding.
 */
@Composable
private fun BringAnswerIntoView(
  scrollState: ScrollState,
  bounds: () -> IntRange,
  clearHeight: () -> Int,
) {
  val currentBounds by rememberUpdatedState(bounds)
  val currentClearHeight by rememberUpdatedState(clearHeight)
  LaunchedEffect(scrollState) {
    // Runs again when an image loads and changes the layout.
    snapshotFlow {
      val answer = currentBounds()
      minOf(answer.first, answer.last - currentClearHeight(), scrollState.maxValue)
    }
      .collectLatest { if (it > scrollState.value) scrollState.animateScrollTo(it) }
  }
}

/**
 * Revealed card: front + answer scrolling under the curved grade buttons, or above a list of them
 * at large font sizes.
 */
@Composable
internal fun BoxScope.ReviewAnswer(
  session: ReviewSessionInterface,
  card: WearosCard,
  displayFront: String,
  displayBack: String,
  spokenFront: String,
  spokenBack: String,
  scrollState: ScrollState,
  cardStartTime: Long,
  gradeEnabled: Boolean,
  fontScale: Float,
  cardFont: WatchSettings.CardFont,
  curvedStyle: CurvedTextStyle,
  suppressBackImage: Boolean,
  coloredButtons: Boolean,
  showProgress: Boolean,
  clockShown: Boolean,
  progressTrigger: Int,
  onGrade: (ease: Int, durationMs: Long) -> Unit,
) {
  val largeText = usesLargeTextLayout(fontScale)
  val grade = { ease: Int -> onGrade(ease, System.currentTimeMillis() - cardStartTime) }
  val chrome: @Composable () -> Unit = {
    EdgeScrim(topFade = topFade(scrollState))
    if (showProgress) {
      ReviewProgress(session, progressTrigger, curvedStyle, scrollState, clockShown)
    }
  }
  // Clears the curved N/M progress label, which ends about 36dp down.
  val topPadding = 40.dp + labelGrowth()
  // Lets every line scroll clear of the overlay buttons.
  val bottomPadding = if (largeText) 48.dp else 96.dp
  var answerBounds by remember { mutableStateOf(IntRange.EMPTY) }
  val paddingPx = with(LocalDensity.current) { (topPadding + bottomPadding).roundToPx() }
  BringAnswerIntoView(
    scrollState,
    bounds = { answerBounds },
    clearHeight = { scrollState.viewportSize - paddingPx },
  )
  val pinch = rememberPinch("grade_good")
  Column(
    modifier =
      Modifier.fillMaxSize()
        // Goes on as the space bar does in Anki.
        .onPinch(pinch, "grade Good") { if (gradeEnabled) grade(EASE_GOOD) }
        .verticalScroll(scrollState)
        .rotaryScroll(scrollState)
        // Announced when it appears; TalkBack's focus goes to the first grade.
        .semantics { paneTitle = spokenBack }
        .padding(
          start = cardSidePadding(),
          end = cardSidePadding(),
          top = topPadding,
          bottom = bottomPadding,
        ),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    CardSideContent(
      cardId = card.id,
      side = "front",
      fallbackHtml = displayFront,
      spokenText = spokenFront,
      fontScale = fontScale,
      cardFont = cardFont,
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(
      modifier =
        Modifier.padding(vertical = 6.dp)
          .fillMaxWidth(0.5f)
          .height(1.dp)
          .background(Color.DarkGray),
    )
    Box(
      Modifier.onPlaced {
        val top = it.positionInParent().y.roundToInt()
        answerBounds = top..top + it.size.height
      },
    ) {
      CardSideContent(
        cardId = card.id,
        side = "back",
        fallbackHtml = displayBack,
        spokenText = spokenBack,
        fontScale = fontScale,
        cardFont = cardFont,
        forceNative = suppressBackImage,
        modifier = Modifier.fillMaxWidth(),
      )
    }
    if (largeText) {
      GradeButtonList(
        card = card,
        enabled = gradeEnabled,
        colored = coloredButtons,
        pinch = pinch,
        onGrade = grade,
        modifier = Modifier.padding(top = 12.dp),
      )
    }
  }
  if (largeText) {
    Box(modifier = Modifier.fillMaxSize().cachedLayer()) { chrome() }
  } else {
    GradeEdgeButtons(
      card = card,
      enabled = gradeEnabled,
      colored = coloredButtons,
      onGrade = grade,
      chrome = chrome,
    )
    val besideGood = besideGoodPill(card, PINCH_HINT_SIZE)
    PinchHint(pinch, Modifier.align(Alignment.Center).offset(besideGood.x, besideGood.y))
  }
}

/**
 * Renders the phone-rendered bitmap for a card side if the watch has one, else the HTML. The bitmap
 * is decoded off the main thread; until it is ready (only on a cache miss, prefetching usually
 * covers it) the side draws nothing, so the HTML fallback does not flash. [spokenText] is the
 * side's plain text, which TalkBack reads for the image.
 */
@Composable
internal fun CardSideContent(
  cardId: Long,
  side: String,
  fallbackHtml: String,
  spokenText: String,
  fontScale: Float,
  cardFont: WatchSettings.CardFont,
  modifier: Modifier = Modifier,
  forceNative: Boolean = false,
) {
  val context = LocalContext.current
  val widthPx = decodeWidthPx()
  // Keyed state, because produceState would keep showing the previous card's image until the new
  // decode lands. forceNative skips a stale bitmap: the typed-answer diff supersedes the back's
  // nothing-typed image, and the HTML in front of it is the real content.
  var image by
    remember(cardId, side, forceNative) {
      mutableStateOf<SideImage>(
        if (forceNative) {
          SideImage.None
        } else {
          CardBitmaps.cached(cardId, side) ?: SideImage.Loading
        },
      )
    }
  if (image == SideImage.Loading) {
    LaunchedEffect(cardId, side) {
      image = withContext(Dispatchers.IO) { CardBitmaps.load(context, cardId, side, widthPx) }
    }
  }
  CardSide(image, fallbackHtml, spokenText, fontScale, cardFont, modifier)
}

/** Width to decode card images at; the window size can still read 0 before the first layout. */
@Composable
private fun decodeWidthPx(): Int =
  LocalWindowInfo.current.containerSize.width.takeIf { it > 0 }
    ?: LocalContext.current.resources.displayMetrics.widthPixels

/** Decode the next cards' images in the background so moving on doesn't wait on a decode. */
@Composable
internal fun PrefetchUpcomingImages(
  session: ReviewSessionInterface,
  cardId: Long,
  prefetchTrigger: Int,
) {
  val context = LocalContext.current
  val widthPx = decodeWidthPx()
  LaunchedEffect(session, cardId, prefetchTrigger) {
    withContext(Dispatchers.IO) {
      CardBitmaps.prefetch(context, listOf(cardId) + session.upcomingCardIds(2u), widthPx)
    }
  }
}

/**
 * Parse the next cards' HTML in the background so the frame that shows them doesn't pay the Rust
 * passes; the current card is parsed inline on a cache miss (first card of a session).
 */
@Composable
internal fun PrefetchUpcomingText(session: ReviewSessionInterface, cardId: Long, cardOrd: Int) {
  LaunchedEffect(session, cardId, cardOrd) {
    withContext(Dispatchers.Default) { ParsedCards.prefetch(session.upcomingCards(2u)) }
  }
}
