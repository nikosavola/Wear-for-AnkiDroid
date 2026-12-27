package fi.nikosavola.wearforankidroid.wear

import androidx.annotation.DrawableRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.ButtonGroup
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text

/**
 * One of a few actions in a row: an [icon] or a [number] above a [label] of a word or two. [spoken]
 * is the whole sentence for a screen reader.
 */
internal class QuickAction(
  val spoken: String,
  val label: String?,
  @param:DrawableRes val icon: Int? = null,
  val number: String? = null,
  val run: () -> Unit,
)

private val ICON_SIZE = 24.dp

/** Big buttons side by side, to hit without looking for long. The pressed one takes more room. */
@Composable
internal fun QuickActions(
  actions: List<QuickAction>,
  transformation: SurfaceTransformation,
  modifier: Modifier = Modifier,
) {
  val style = MaterialTheme.typography.labelSmall
  val density = LocalDensity.current
  // Two words don't fit next to each other in half the screen once the text is larger.
  val lines = if (density.fontScale > 1f && actions.any { ' ' in it.label.orEmpty() }) 2 else 1
  val height = 44.dp + with(density) { style.lineHeight.toDp() } * lines
  // The list has room on the sides already.
  ButtonGroup(modifier, contentPadding = PaddingValues(0.dp), transformation = transformation) {
    actions.forEach { action ->
      val interactions = remember { MutableInteractionSource() }
      IconButton(
        onClick = action.run,
        colors = IconButtonDefaults.filledTonalIconButtonColors(),
        shapes = IconButtonDefaults.animatedShapes(),
        interactionSource = interactions,
        modifier =
          Modifier.weight(1f).animateWidth(interactions).height(height).semantics {
            contentDescription = action.spoken
          },
      ) {
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          modifier = Modifier.clearAndSetSemantics {},
        ) {
          action.icon?.let {
            Icon(painterResource(it), contentDescription = null, Modifier.size(ICON_SIZE))
          }
          action.number?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
          action.label?.let {
            Text(it, style = style, textAlign = TextAlign.Center, maxLines = lines)
          }
        }
      }
    }
  }
}
