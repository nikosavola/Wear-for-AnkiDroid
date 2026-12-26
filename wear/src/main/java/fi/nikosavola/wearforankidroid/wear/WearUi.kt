package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.lazy.ResponsiveTransformationSpec
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.TransformationVariableSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import kotlin.math.sqrt

// Shared Wear UI helpers used by every scrollable screen. Top-level (no Activity state) so screens
// extracted out of MainActivity can reuse them.

/**
 * Route rotary bezel/crown input into [state] with animated scrolling and haptic detents (the
 * built-in Wear behavior). Grabs focus when composed; only one screen shows at a time so they don't
 * fight over focus.
 */
@Composable
fun Modifier.rotaryScroll(state: ScrollableState): Modifier {
  val focusRequester = remember { FocusRequester() }
  LaunchedEffect(Unit) { focusRequester.requestFocus() }
  return this.rotaryScrollable(
    RotaryScrollableDefaults.behavior(scrollableState = state),
    focusRequester = focusRequester,
  )
}

// Rows above this line are under the clock.
private val CLOCK_BOTTOM = 22.dp

/**
 * A clock that stays away while the screen is scrolled. The scaffold's default one comes back when
 * scrolling stops, on top of whatever content is there.
 */
@Composable
fun clockAtTop(listState: TransformingLazyColumnState): @Composable () -> Unit {
  val clockBottom = with(LocalDensity.current) { CLOCK_BOTTOM.toPx() }
  val atTop by
    remember(listState, clockBottom) {
      derivedStateOf {
        // On a small screen the first row rests above the line, so the resting list counts too.
        val first = listState.layoutInfo.visibleItems.firstOrNull()
        val belowClock = first != null && first.index == 0 && first.offset >= clockBottom
        belowClock || !listState.canScrollBackward
      }
    }
  return { if (atTop) TimeText() }
}

/**
 * The edge morph for our lists: the default one, except that a row's text is gone by the time the
 * row reaches the edge, so the round screen never cuts through letters.
 */
@Composable
fun rememberEdgeMorphSpec(): TransformationSpec {
  val container = TransformationVariableSpec(0.75f)
  val content = TransformationVariableSpec(0f, transformationZoneExitFraction = 0.6f)
  return rememberTransformationSpec(
    ResponsiveTransformationSpec.smallScreen(containerAlpha = container, contentAlpha = content),
    ResponsiveTransformationSpec.largeScreen(containerAlpha = container, contentAlpha = content),
  )
}

/**
 * Draw static chrome (arcs, curved text) from its own offscreen GPU layer. The layer is only
 * re-rendered when the chrome itself changes; while the content under it scrolls, each frame just
 * composites the cached texture, with no re-rasterizing of arcs and rotated glyphs.
 */
fun Modifier.cachedLayer(): Modifier =
  graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)

/**
 * [style] for text along an arc, with whole glyphs from the glyph cache. The default bends each
 * one, which looks the same in short labels and costs a path per glyph on the main thread.
 */
fun curvedLabelStyle(style: TextStyle): CurvedTextStyle =
  CurvedTextStyle(style).merge(CurvedTextStyle(warpOffset = CurvedTextStyle.WarpOffset.None))

/** Fades to [background] towards the round edge, solid from [solidInset] outwards. */
fun DrawScope.drawRoundFade(background: Color, solidInset: Dp, fade: Dp) {
  val radius = size.minDimension / 2
  val solid = radius - solidInset.toPx()
  drawRect(
    Brush.radialGradient(
      (solid - fade.toPx()) / radius to Color.Transparent,
      solid / radius to background,
      radius = radius,
    ),
  )
}

/** Clear space between a line of text at rest and the round edge. ScreenSweepTest enforces it. */
internal val SAFE_MARGIN = 6.dp

/** Drawn over a list so text scrolling into the safe margin fades out before the edge cuts it. */
@Composable
fun ListEdgeFade(modifier: Modifier = Modifier) {
  if (!LocalConfiguration.current.isScreenRound) return
  val background = MaterialTheme.colorScheme.background
  Canvas(modifier.fillMaxSize().cachedLayer()) { drawRoundFade(background, 0.dp, SAFE_MARGIN) }
}

/** First row of a list screen, wrapped inside the round edge and clear of the clock above it. */
@Composable
fun ListTitle(text: String, modifier: Modifier = Modifier) {
  Text(
    text = text,
    style = MaterialTheme.typography.titleMedium,
    textAlign = TextAlign.Center,
    maxLines = 3,
    overflow = TextOverflow.Ellipsis,
    modifier =
      modifier.padding(
        start = roundTextInset(),
        end = roundTextInset(),
        top = 6.dp + clockGrowth(),
        bottom = 6.dp,
      ),
  )
}

/**
 * Bottom space for a list that ends in a full-width button, so its corners clear the round edge.
 */
@Composable
fun lastButtonClearance(widthFraction: Float): Dp {
  val screen = LocalConfiguration.current
  if (!screen.isScreenRound) return 0.dp
  // Where the button's rounded corners touch the screen's edge from inside.
  val radius = screen.screenWidthDp / 2f
  val inner = radius - BUTTON_CORNER_DP
  val across = radius * widthFraction - BUTTON_CORNER_DP
  return (inner - sqrt((inner * inner - across * across).coerceAtLeast(0f))).dp
}

private const val BUTTON_CORNER_DP = 26f

/** The label of a button. Material centers one that wraps, next to labels that don't. */
@Composable
fun ButtonLabel(text: String, modifier: Modifier = Modifier) {
  Text(text, modifier, textAlign = TextAlign.Start)
}

// Share of the screen width kept clear on each side of a round display, where the visible chord
// narrows away from the centre.
private const val ROUND_TEXT_INSET_FRACTION = 0.14f

// Larger text starts lower, under a larger clock, where the screen is wider.
private const val INSET_SHRINK_PER_SCALE = 0.04f

/**
 * Side inset that keeps a text line inside a round display's edge. At large font sizes a line that
 * fits the rectangle still runs off the circle near the top, so titles and card text inset by a
 * share of the screen instead of a fixed dp.
 */
@Composable
fun roundTextInset(): Dp {
  val screen = LocalConfiguration.current
  if (!screen.isScreenRound) return 14.dp
  val growth = (LocalDensity.current.fontScale - 1f).coerceIn(0f, 1f)
  return (screen.screenWidthDp * (ROUND_TEXT_INSET_FRACTION - INSET_SHRINK_PER_SCALE * growth)).dp
}

// How much lower the clock's curved text reaches per step of system font scale.
private const val CLOCK_GROWTH_DP = 20f

/**
 * Extra top space that keeps content clear of the clock, which grows with the system font size
 * while the scaffold's own padding does not. Zero at the default size.
 */
@Composable
fun clockGrowth(): Dp =
  ((LocalDensity.current.fontScale - 1f).coerceAtLeast(0f) * CLOCK_GROWTH_DP).dp
