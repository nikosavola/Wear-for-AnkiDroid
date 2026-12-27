package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputEventHandler
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.AnchorType
import androidx.wear.compose.foundation.CurvedAlignment
import androidx.wear.compose.foundation.CurvedDirection
import androidx.wear.compose.foundation.CurvedLayout
import androidx.wear.compose.foundation.CurvedModifier
import androidx.wear.compose.foundation.angularSize
import androidx.wear.compose.foundation.background
import androidx.wear.compose.foundation.curvedColumn
import androidx.wear.compose.foundation.curvedRow
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.material3.ButtonGroup
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TextButton
import androidx.wear.compose.material3.TextButtonDefaults
import androidx.wear.compose.material3.curvedText
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureClickIndicator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import uniffi.wearos_core.WearosCard

// Angular gap (degrees) between adjacent segments. Round caps would stick out half the two-line
// pill's thickness past each end, more than any gap that still fits four pills on the bottom arc,
// so the segments are square-ended and the gap alone separates them.
private const val GAP_SWEEP_DEG = 3f
// A two-line answer only just fits above the curved pills on a 192dp watch at the default size, so
// any larger text puts the grades in ordinary buttons below it.
private const val MAX_PILL_FONT_SCALE = 1.02f
// Share of the screen height that TalkBack's grade elements cover.
private const val PILL_AREA_FRACTION = 0.42f
// Arc length of a pill at the bezel. Every pill has the same one, so a tap's angle names its grade.
private const val PILL_ARC_DP = 66f
// How far in from the bezel a tap still counts: the pill plus a little slack for a thumb.
private const val PILL_TOUCH_DEPTH_DP = 54f
// Thickness of a two-line pill.
private const val PILL_DEPTH_DP = 40f
// Slack past the two outer pills' ends.
private const val PILL_END_SLACK_DEG = 6f
// Tint of the pill fill over the background. Kept low so the full-strength grade color on top
// clears 4.5:1 even for Again's red.
internal const val PILL_FILL_ALPHA = 0.2f
private const val PILL_PRESSED_ALPHA = 0.5f

/**
 * Whether the review screen lays everything out in the scrolling column instead of along the bezel.
 * Either the system font size or the app's own text size ([cardFontScale]) can call for it.
 */
@Composable
internal fun usesLargeTextLayout(cardFontScale: Float): Boolean =
  LocalDensity.current.fontScale * cardFontScale.coerceAtLeast(1f) > MAX_PILL_FONT_SCALE

/** The angle each pill spans on a round screen of [radiusDp]. */
private fun pillSweepDeg(radiusDp: Float): Float =
  Math.toDegrees((PILL_ARC_DP / radiusDp).toDouble()).toFloat()

/** How far above the bottom of the screen the outer pills reach. */
private fun pillsHeight(radiusDp: Float, sweepDeg: Float, count: Int): Dp {
  val halfSweep = Math.toRadians((sweepDeg * count + GAP_SWEEP_DEG * (count - 1)) / 2.0)
  return (radiusDp - (radiusDp - PILL_DEPTH_DP) * cos(halfSweep).toFloat()).dp
}

/**
 * The index of the pill under a tap at ([dx], [dy]) from the screen's center, or null off the
 * pills. All lengths are in dp, and the pills run left to right, centered on the bottom.
 */
private fun pillAt(dx: Float, dy: Float, radiusDp: Float, sweepDeg: Float, count: Int): Int? {
  if (hypot(dx, dy) < radiusDp - PILL_TOUCH_DEPTH_DP) return null
  val pitch = sweepDeg + GAP_SWEEP_DEG
  val fromStart = Math.toDegrees(atan2(dx, dy).toDouble()).toFloat() + pitch * count / 2
  if (fromStart < -PILL_END_SLACK_DEG || fromStart > pitch * count + PILL_END_SLACK_DEG) return null
  return (fromStart / pitch).toInt().coerceIn(0, count - 1)
}

/** Where something next to the Good pill goes, from the center of the screen. */
@Composable
internal fun besideGoodPill(card: WearosCard, size: Dp): DpOffset {
  val grades = remember(card.buttonCount) { gradeSpecs(card.buttonCount) }
  val radiusDp = LocalConfiguration.current.screenWidthDp / 2f
  val fromMiddle = grades.indexOfFirst { it.ease == EASE_GOOD } - (grades.size - 1) / 2f
  val angle = Math.toRadians((fromMiddle * (pillSweepDeg(radiusDp) + GAP_SWEEP_DEG)).toDouble())
  val distance = radiusDp.dp - PILL_DEPTH_DP.dp - size / 2
  return DpOffset(distance * sin(angle).toFloat(), distance * cos(angle).toFloat())
}

/** One interval per grade, or empty when the phone sent none or a mismatched set. */
private fun intervalLabels(card: WearosCard, grades: List<GradeSpec>): List<String> =
  card.nextReviewTimes.takeIf { it.size == grades.size }.orEmpty()

/** The grades as two rows of ordinary buttons for large text, below the answer. */
@Composable
internal fun GradeButtonGrid(
  card: WearosCard,
  enabled: Boolean,
  colored: Boolean,
  pinch: Pinch,
  onGrade: (ease: Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val grades = remember(card.buttonCount) { gradeSpecs(card.buttonCount) }
  val labels = intervalLabels(card, grades)
  val nameLine = MaterialTheme.typography.labelMedium.lineHeight
  val intervalLine = MaterialTheme.typography.labelSmall.lineHeight
  val height = with(LocalDensity.current) { nameLine.toDp() + intervalLine.toDp() } + 16.dp
  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    for (row in grades.indices.chunked(2)) {
      ButtonGroup(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        for (i in row) {
          val interactions = remember { MutableInteractionSource() }
          GradeButton(
            onClick = { onGrade(grades[i].ease) },
            grade = grades[i],
            interval = labels.getOrNull(i),
            enabled = enabled,
            colored = colored,
            pinch = pinch.takeIf { grades[i].ease == EASE_GOOD },
            interactions = interactions,
            modifier = Modifier.weight(1f).height(height).animateWidth(interactions),
          )
        }
      }
    }
  }
}

@Composable
private fun GradeButton(
  onClick: () -> Unit,
  grade: GradeSpec,
  interval: String?,
  enabled: Boolean,
  colored: Boolean,
  pinch: Pinch?,
  interactions: MutableInteractionSource,
  modifier: Modifier = Modifier,
) {
  val tint = if (colored) grade.color else MaterialTheme.colorScheme.onSurfaceVariant
  val container = tint.copy(PILL_FILL_ALPHA).compositeOver(MaterialTheme.colorScheme.background)
  TextButton(
    onClick = onClick,
    enabled = enabled,
    colors =
      TextButtonDefaults.filledTextButtonColors(containerColor = container, contentColor = tint),
    shapes = TextButtonDefaults.animatedShapes(),
    interactionSource = interactions,
    modifier = modifier,
  ) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      val name = @Composable { Text(grade.text, style = MaterialTheme.typography.labelMedium) }
      if (pinch == null) {
        name()
      } else {
        OneHandedGestureClickIndicator(pinch.configuration, pinch.indicator) { name() }
      }
      if (interval != null) Text(interval, style = MaterialTheme.typography.labelSmall)
    }
  }
}

/**
 * Grade buttons as curved segments hugging the bottom bezel: an arc background
 * ([CurvedModifier.background]) with centered [curvedText], one per grade.
 *
 * wear-compose has no clickable curved modifier, so a single pointerInput maps a tap to the pill
 * under it by angle and distance from the bezel ([pillAt]). Taps on the answer grade nothing. Each
 * pill shows the grade name with what that grade would schedule beneath it (from
 * [WearosCard.nextReviewTimes]), so the intervals are visible without scrolling.
 */
@Composable
fun GradeEdgeButtons(
  card: WearosCard,
  enabled: Boolean,
  colored: Boolean,
  onGrade: (ease: Int) -> Unit,
  modifier: Modifier = Modifier,
  chrome: @Composable () -> Unit = {},
) {
  // Stable across recompositions of the same card so the pointerInput gesture isn't re-registered
  // each frame (gradeSpecs depends only on the button count).
  val grades = remember(card.buttonCount) { gradeSpecs(card.buttonCount) }
  val labels = intervalLabels(card, grades)
  // Neutral color for the uncolored mode; read here (a @Composable context), not inside
  // CurvedScope.
  val neutral = MaterialTheme.colorScheme.onSurfaceVariant
  // Segments are opaque (the tint blended over the background) so the answer scrolling underneath
  // never shows through the labels.
  val background = MaterialTheme.colorScheme.background
  val radiusDp = LocalConfiguration.current.screenWidthDp / 2f
  val pillSweep = pillSweepDeg(radiusDp)
  var pressedPill by remember { mutableStateOf<Int?>(null) }
  // The handler sits on this root Box because Compose only shares a gesture with the node's direct
  // siblings, here the scrolling answer. It never consumes the down, so everything else on the
  // screen sees the gesture as before; a drag that scrolls consumes the moves and cancels the tap.
  val pillTaps =
    if (!enabled) {
      Modifier
    } else {
      Modifier.pointerInputSharedWithSiblings(grades) {
        awaitEachGesture {
          val radius = size.width / 2f

          fun pillUnder(change: PointerInputChange) =
            pillAt(
              dx = (change.position.x - radius).toDp().value,
              dy = (change.position.y - (size.height - radius)).toDp().value,
              radiusDp = radius.toDp().value,
              sweepDeg = pillSweep,
              count = grades.size,
            )
          val pressed = pillUnder(awaitFirstDown()) ?: return@awaitEachGesture
          pressedPill = pressed
          val up = waitForUpOrCancellation()
          pressedPill = null
          // Sliding onto another pill before lifting is not a clear choice of either.
          if (up == null || pillUnder(up) != pressed) return@awaitEachGesture
          up.consume()
          onGrade(grades[pressed].ease)
        }
      }
    }
  val labelStyle = curvedLabelStyle(LocalTextStyle.current)
  Box(modifier = modifier.fillMaxSize().then(pillTaps)) {
    // Visual layer: the caller's [chrome] (progress ring etc.) and the pills, cached as one GPU
    // layer so the arcs and rotated glyphs aren't re-rasterized while the card scrolls underneath.
    // Pills are decorative for a11y: curvedText would otherwise expose each label as its own node,
    // duplicating the
    // accessible overlay below, which is the single labelled + activatable representation.
    Box(modifier = Modifier.fillMaxSize().cachedLayer()) {
      // Fades a long answer out within a line of where the outer pills start to cut into it.
      // Scrolling still brings every line up into the clear.
      Canvas(modifier = Modifier.fillMaxSize()) {
        val top = size.height - pillsHeight(radiusDp, pillSweep, grades.size).toPx()
        val start = top - 6.dp.toPx()
        drawRect(
          Brush.verticalGradient(
            listOf(Color.Transparent, background),
            startY = start,
            endY = top + 14.dp.toPx(),
          ),
          topLeft = Offset(0f, start),
        )
      }
      chrome()
      CurvedLayout(
        modifier = Modifier.clearAndSetSemantics {},
        anchor = 90f,
        anchorType = AnchorType.Center,
        angularDirection = CurvedDirection.Angular.Reversed,
      ) {
        grades.forEachIndexed { i, g ->
          if (i > 0) curvedRow(modifier = CurvedModifier.angularSize(GAP_SWEEP_DEG)) {}
          val pill = if (colored) g.color else neutral
          // Name and interval stack radially inside one pill, so the interval makes the pill
          // thicker, not longer, and four still fit the bottom arc.
          curvedColumn(
            angularAlignment = CurvedAlignment.Angular.Center,
            modifier =
              CurvedModifier.angularSize(pillSweep)
                .background(
                  color =
                    pill
                      .copy(alpha = if (i == pressedPill) PILL_PRESSED_ALPHA else PILL_FILL_ALPHA)
                      .compositeOver(background),
                  cap = StrokeCap.Butt,
                )
                .padding(radial = 4.dp),
          ) {
            val text = if (i == pressedPill) Color.White else pill
            curvedText(text = g.text, color = text, fontSize = 13.sp, style = labelStyle)
            labels.getOrNull(i)?.let { label ->
              curvedText(text = label, color = text, fontSize = 12.sp, style = labelStyle)
            }
          }
        }
      }
    }
    if (enabled) {
      // Accessibility: the pointerInput is invisible to TalkBack, so overlay one focusable,
      // activatable element per grade, left to right like the pills. They carry no pointer input,
      // so sighted taps still reach the handler on the root.
      Row(
        modifier =
          Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(PILL_AREA_FRACTION),
      ) {
        grades.forEachIndexed { i, g ->
          val label = labels.getOrNull(i)
          Box(
            modifier =
              Modifier.weight(1f).fillMaxHeight().semantics {
                contentDescription = if (label != null) "${g.text}, $label" else g.text
                onClick(label = "Grade ${g.text}") {
                  onGrade(g.ease)
                  true
                }
              },
          )
        }
      }
    }
  }
}

/**
 * Like `pointerInput(key)`, but the gesture also reaches the siblings underneath. The grade strip
 * sits over the bottom of the scrolling answer, and a plain pointerInput would swallow every swipe
 * that starts there; shared, a drag scrolls the answer (whose consumption cancels the tap) while a
 * tap still grades.
 */
private fun Modifier.pointerInputSharedWithSiblings(key: Any?, handler: PointerInputEventHandler) =
  this then SharedPointerInputElement(key, handler)

private class SharedPointerInputElement(val key: Any?, val handler: PointerInputEventHandler) :
  ModifierNodeElement<SharedPointerInputNode>() {
  override fun create() = SharedPointerInputNode(handler)

  override fun update(node: SharedPointerInputNode) = node.update(handler)

  // Keyed like pointerInput: an unchanged key keeps the running gesture detector.
  override fun equals(other: Any?) = other is SharedPointerInputElement && other.key == key

  override fun hashCode() = key.hashCode()
}

private class SharedPointerInputNode(handler: PointerInputEventHandler) :
  DelegatingNode(), PointerInputModifierNode {
  private val input = delegate(SuspendingPointerInputModifierNode(handler))

  fun update(handler: PointerInputEventHandler) {
    input.pointerInputEventHandler = handler
  }

  override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) =
    input.onPointerEvent(pointerEvent, pass, bounds)

  override fun onCancelPointerInput() = input.onCancelPointerInput()

  override fun sharePointerInputWithSiblings() = true
}
