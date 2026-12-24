package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text

// Presentational rows for the deck picker, and the glanceable stat used on the deck/session
// screens.
// Kept top-level (state + click callbacks passed in, no Activity coupling) so they're reusable and
// render-testable outside MainActivity. The navigation each row triggers stays in the Activity via
// the onClick lambdas.

/**
 * A folder row (Anki parent deck): folder icon, name, and the cards ready in the decks under it.
 * [dueNow] null means none of them is on the watch yet, shown as "Folder". Taps drill in.
 */
@Composable
fun FolderCard(
  name: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  dueNow: Int? = null,
  onLongClick: (() -> Unit)? = null,
  transformation: SurfaceTransformation? = null,
) {
  Card(
    onClick = onClick,
    onLongClick = onLongClick,
    onLongClickLabel = onLongClick?.let { "More options" },
    transformation = transformation,
    modifier = modifier,
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Icon(
        painter = painterResource(id = R.drawable.ic_folder),
        contentDescription = null,
        modifier = Modifier.size(22.dp),
        tint = MaterialTheme.colorScheme.primary,
      )
      Spacer(modifier = Modifier.width(10.dp))
      Column {
        Text(
          text = name,
          style = MaterialTheme.typography.bodyMedium,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
        CardsReadyText(dueNow, whenUnknown = "Folder")
      }
    }
  }
}

/**
 * A studyable deck row. [dueNow] null means the deck isn't pooled on the watch yet, shown as "Tap
 * to download"; otherwise "N cards ready" in green. Taps open it offline if pooled, else request
 * it.
 */
@Composable
fun DeckCard(
  label: String,
  dueNow: Int?,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  onLongClick: (() -> Unit)? = null,
  transformation: SurfaceTransformation? = null,
) {
  Card(
    onClick = onClick,
    onLongClick = onLongClick,
    onLongClickLabel = onLongClick?.let { "More options" },
    transformation = transformation,
    modifier = modifier,
  ) {
    Column {
      Text(
        text = label,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      CardsReadyText(dueNow, whenUnknown = "Tap to download")
    }
  }
}

@Composable
private fun CardsReadyText(dueNow: Int?, whenUnknown: String) {
  Text(
    text =
      when (dueNow) {
        null -> whenUnknown
        0 -> stringResource(R.string.no_cards_due)
        else -> pluralStringResource(R.plurals.cards_ready, dueNow, dueNow)
      },
    style = MaterialTheme.typography.labelSmall,
    color =
      if (dueNow != null && dueNow > 0) {
        MaterialTheme.colorScheme.tertiary
      } else {
        MaterialTheme.colorScheme.onSurfaceVariant
      },
  )
}

/** A card that only shows information. Wear's own Card is always a button. */
@Composable
internal fun StaticCard(
  transformation: SurfaceTransformation,
  modifier: Modifier = Modifier,
  content: @Composable ColumnScope.() -> Unit,
) {
  val shape = CardDefaults.shape
  val color = MaterialTheme.colorScheme.surfaceContainer
  val container =
    remember(transformation, shape, color) {
      transformation.createContainerPainter(ColorPainter(color), shape)
    }
  Column(
    modifier =
      modifier
        .graphicsLayer { with(transformation) { applyContainerTransformation() } }
        .paint(container, contentScale = ContentScale.FillBounds)
        .graphicsLayer { with(transformation) { applyContentTransformation() } }
        // Read out as one item.
        .semantics(mergeDescendants = true) {}
        .padding(CardDefaults.ContentPadding),
    horizontalAlignment = Alignment.CenterHorizontally,
    content = content,
  )
}

/**
 * A glanceable stat: a small caps label above a bold M3 Numeral (tabular digits). Used for the
 * deck/session counts where the number is the point.
 */
@Composable
fun StatNumeral(
  label: String,
  value: String,
  color: Color,
  modifier: Modifier = Modifier,
  labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
  Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = modifier) {
    Text(
      text = label.uppercase(),
      style = MaterialTheme.typography.labelSmall,
      color = labelColor,
    )
    Text(text = value, style = MaterialTheme.typography.numeralMedium, color = color)
  }
}
