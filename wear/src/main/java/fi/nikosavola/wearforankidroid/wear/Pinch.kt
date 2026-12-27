package fi.nikosavola.wearforankidroid.wear

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureAction
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureClickIndicator
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureClickIndicatorState
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureConfiguration
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureIndicatorSize
import androidx.wear.compose.material3.onehandedgesture.oneHandedGesture
import androidx.wear.compose.material3.onehandedgesture.rememberOneHandedGestureConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal val PINCH_HINT_SIZE = 36.dp

/**
 * The gesture for the main thing on a screen, a double pinch on a Pixel Watch. It needs Wear OS 7
 * and a watch that supports it. On any other nothing here does anything.
 */
@Stable
internal class Pinch(
  val configuration: OneHandedGestureConfiguration,
  private val scope: CoroutineScope,
) {
  val indicator = OneHandedGestureClickIndicatorState()

  var isHinting by mutableStateOf(false)
    private set

  /**
   * The library forgets a gesture when a screen with an equal one leaves, so the next question must
   * not register its own before the last question is gone.
   */
  var isReady by mutableStateOf(false)

  /** The system decides how often to remind the user of the gesture. */
  fun showHint() {
    scope.launch {
      isHinting = true
      try {
        indicator.showIndicator()
      } finally {
        isHinting = false
      }
    }
  }
}

/** The system counts the hints it has shown for each [id]. */
@Composable
internal fun rememberPinch(id: String): Pinch {
  val configuration = rememberOneHandedGestureConfiguration(OneHandedGestureAction.Primary, id)
  val scope = rememberCoroutineScope()
  val pinch = remember(configuration, scope) { Pinch(configuration, scope) }
  LaunchedEffect(pinch) { pinch.isReady = true }
  return pinch
}

/** [label] tells screen readers what the pinch does. */
internal fun Modifier.onPinch(pinch: Pinch, label: String, action: () -> Unit): Modifier =
  if (!pinch.isReady) {
    this
  } else {
    oneHandedGesture(
      gestureConfiguration = pinch.configuration,
      onGestureLabel = label,
      onGestureAvailable = pinch::showHint,
      onGesture = { action() },
    )
  }

/** A bubble with a pinching hand, next to what the pinch acts on. */
@Composable
internal fun PinchHint(pinch: Pinch, modifier: Modifier = Modifier) {
  val colors = MaterialTheme.colorScheme
  val scale by animateFloatAsState(if (pinch.isHinting) 1f else 0f)
  Box(
    modifier
      .size(PINCH_HINT_SIZE)
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
      }
      .background(colors.tertiary, CircleShape),
    contentAlignment = Alignment.Center,
  ) {
    OneHandedGestureClickIndicator(
      pinch.configuration,
      pinch.indicator,
      gestureIndicatorSize = OneHandedGestureIndicatorSize.Small,
      gestureIndicatorTint = colors.onTertiary,
    ) {}
  }
}
