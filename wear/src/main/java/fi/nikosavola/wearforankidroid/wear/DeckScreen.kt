package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import uniffi.wearos_core.*

@Composable
internal fun MainActivity.DeckScreen(session: ReviewSession) {
  val activity = this
  var pickingNewCount by remember { mutableStateOf(false) }
  val due = remember(session, cardCompletedTrigger) { session.remainingBatch().cards.size }
  val listState = rememberTransformingLazyColumnState()
  val transformSpec = rememberEdgeMorphSpec()
  ScreenScaffold(
    scrollState = listState,
    timeText = clockAtTop(listState),
    edgeButton = {
      EdgeButton(onClick = { clearSession() }, buttonSize = EdgeButtonSize.Medium) { Text("Decks") }
    },
  ) { contentPadding ->
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      item {
        // Leaf name only and capped, so a long path cannot push the stats off screen.
        Text(
          text = deckLeafName(session.getDeckName()),
          style = MaterialTheme.typography.titleMedium,
          textAlign = TextAlign.Center,
          maxLines = 3,
          overflow = TextOverflow.Ellipsis,
          modifier =
            Modifier.padding(
              start = roundTextInset(),
              end = roundTextInset(),
              top = clockGrowth(),
              bottom = 4.dp,
            ),
        )
      }
      item {
        StartReviewCard(
          due = due,
          reviewedToday = reviewedToday,
          progress = session.getProgressString(),
          onClick = {
            requestReviewNotificationsIfNeeded()
            pushScreen(WatchScreen.Review)
          },
          transformation = SurfaceTransformation(transformSpec),
          modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
        )
      }
      // Study new cards ahead of the daily queue limit. Only available when we know the deck id.
      if (activeDeckId != null) {
        newCardControlItems(
          picking = pickingNewCount,
          transformSpec = transformSpec,
          onRequestNewCards = { n -> activeDeckId?.let { requestNewCardsFromPhone(it, n) } },
          setPicking = { pickingNewCount = it },
        )
      }
      item {
        SwitchButton(
          checked = ttsEnabled,
          onCheckedChange = {
            ttsEnabled = it
            WatchSettings.setTtsEnabled(activity, it)
          },
          label = { Text("Voice reviews") },
          secondaryLabel = { Text(if (ttsEnabled) "Speaker on" else "Speaker off") },
          transformation = SurfaceTransformation(transformSpec),
          modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
        )
      }
      if (outstandingAnswersCount > 0) {
        item {
          Button(
            onClick = { triggerAnswersSync() },
            colors = ButtonDefaults.filledTonalButtonColors(),
            transformation = SurfaceTransformation(transformSpec),
            modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
          ) {
            Text(
              pluralStringResource(
                R.plurals.sync_reviews,
                outstandingAnswersCount,
                outstandingAnswersCount,
              ),
            )
          }
        }
        if (outstandingOldestSecs >= 86_400) {
          item {
            Text(
              text = "Oldest unsynced ${humanAge(outstandingOldestSecs)} ago",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.error,
              textAlign = TextAlign.Center,
              modifier = Modifier.padding(horizontal = 12.dp),
            )
          }
        }
      }
    }
  }
}

/** The deck's counts and its main action in one card: tapping it starts or continues the review. */
@Composable
internal fun StartReviewCard(
  due: Int,
  reviewedToday: Int,
  progress: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  transformation: SurfaceTransformation? = null,
) {
  val action = if (progress.startsWith("0/")) "Start review" else "Continue $progress"
  val description =
    "$action, $due due" + if (reviewedToday > 0) ", $reviewedToday reviewed today" else ""
  val content = MaterialTheme.colorScheme.onPrimaryContainer
  Card(
    onClick = onClick,
    colors =
      CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = content,
      ),
    transformation = transformation,
    // One spoken line instead of the separate numerals and labels.
    modifier =
      modifier.clearAndSetSemantics {
        contentDescription = description
        role = Role.Button
        onClick(label = action) {
          onClick()
          true
        }
      },
  ) {
    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        StatNumeral(label = "Due", value = "$due", color = content, labelColor = content)
        if (reviewedToday > 0) {
          StatNumeral(
            label = "Today",
            value = "$reviewedToday",
            color = content,
            labelColor = content,
          )
        }
      }
      Text(text = action, style = MaterialTheme.typography.labelMedium)
    }
  }
}

/**
 * "Learn new cards" chip that expands into a 5/10/20 chooser; shared by Deck and Finished.
 * [onRequestNewCards] receives the picked count; the caller owns the request plumbing.
 */
internal fun TransformingLazyColumnScope.newCardControlItems(
  picking: Boolean,
  transformSpec: TransformationSpec,
  onRequestNewCards: (count: Int) -> Unit,
  setPicking: (Boolean) -> Unit,
) {
  if (!picking) {
    item {
      Button(
        onClick = { setPicking(true) },
        colors = ButtonDefaults.filledTonalButtonColors(),
        transformation = SurfaceTransformation(transformSpec),
        modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
        label = { Text("Learn new cards") },
      )
    }
  } else {
    item {
      Text(
        text = "How many new?",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = roundTextInset()),
      )
    }
    item {
      Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(0.9f),
      ) {
        listOf(5, 10, 20).forEach { n ->
          Button(
            onClick = {
              setPicking(false)
              onRequestNewCards(n)
            },
            colors = ButtonDefaults.filledVariantButtonColors(),
            contentPadding = PaddingValues(horizontal = 4.dp),
            modifier = Modifier.weight(1f),
            label = {
              Text("$n", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            },
          )
        }
      }
    }
    item {
      Button(
        onClick = { setPicking(false) },
        colors = ButtonDefaults.filledTonalButtonColors(),
        transformation = SurfaceTransformation(transformSpec),
        modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
        label = { Text("Cancel") },
      )
    }
  }
}
