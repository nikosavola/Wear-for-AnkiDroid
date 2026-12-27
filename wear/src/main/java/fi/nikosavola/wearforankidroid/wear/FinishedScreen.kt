package fi.nikosavola.wearforankidroid.wear

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureClickIndicator
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.ReviewSessionInterface
import uniffi.wearos_core.SessionSummary

/**
 * Shown when a deck has nothing left to review. What to do next comes first, then the numbers.
 * [next] is the deck to go on with, and [onUndo] is null once the last grade can't be taken back.
 */
@Composable
fun FinishedScreenContent(
  summary: SessionSummary,
  reviewedToday: Int,
  outstandingCount: Int,
  transformSpec: TransformationSpec,
  onBackToDecks: () -> Unit,
  modifier: Modifier = Modifier,
  laterLine: String? = null,
  next: PoolDeckSummary? = null,
  onStartNext: (deckId: Long) -> Unit = {},
  onUndo: (() -> Unit)? = null,
  onLearnNewCards: (() -> Unit)? = null,
) {
  val listState = rememberTransformingLazyColumnState()
  val pinch = rememberPinch("next_deck")
  ScreenScaffold(
    modifier = modifier,
    scrollState = listState,
    timeText = clockAtTop(listState),
    edgeButton = {
      EdgeButton(onClick = onBackToDecks, buttonSize = EdgeButtonSize.Medium) { Text("Decks") }
    },
  ) { contentPadding ->
    TransformingLazyColumn(
      state = listState,
      contentPadding = contentPadding,
      modifier = Modifier.fillMaxSize().rotaryScroll(listState),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      item { ListTitle(if (summary.total > 0) "Nice Job! 🎉" else "All caught up") }
      val status = laterLine ?: "Done for now".takeIf { summary.total > 0 }
      if (status != null) item { StatusLine(status) }
      if (next != null) {
        item {
          Button(
            onClick = { onStartNext(next.deckId) },
            transformation = SurfaceTransformation(transformSpec),
            modifier =
              Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec).onPinch(
                pinch,
                "next deck",
              ) {
                onStartNext(next.deckId)
              },
            secondaryLabel = {
              Text(pluralStringResource(R.plurals.cards_ready, next.dueNow, next.dueNow))
            },
            label = {
              OneHandedGestureClickIndicator(pinch.configuration, pinch.indicator) {
                Text(
                  stringResource(R.string.next_deck, deckLeafName(next.name)),
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            },
          )
        }
      }
      if (onUndo != null) {
        actionItem(R.string.undo_last_grade, transformSpec, onUndo, icon = R.drawable.ic_undo)
      }
      if (summary.total > 0) recapItem(summary, reviewedToday, outstandingCount, transformSpec)
      if (onLearnNewCards != null) {
        actionItem(R.string.learn_new_cards, transformSpec, onLearnNewCards)
      }
    }
    ListEdgeFade()
  }
}

@Composable
private fun StatusLine(text: String) {
  Text(
    text = text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
    modifier = Modifier.padding(horizontal = roundTextInset(), vertical = 2.dp),
  )
}

private fun TransformingLazyColumnScope.actionItem(
  @StringRes label: Int,
  transformSpec: TransformationSpec,
  onClick: () -> Unit,
  @DrawableRes icon: Int? = null,
) {
  item {
    Button(
      onClick = onClick,
      colors = ButtonDefaults.filledTonalButtonColors(),
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.95f).transformedHeight(this, transformSpec),
      icon =
        icon?.let {
          { Icon(painterResource(it), contentDescription = null, modifier = Modifier.size(20.dp)) }
        },
      label = { ButtonLabel(stringResource(label)) },
    )
  }
}

/** Session recap: relearned cards count more than once. */
private fun TransformingLazyColumnScope.recapItem(
  summary: SessionSummary,
  reviewedToday: Int,
  outstandingCount: Int,
  transformSpec: TransformationSpec,
) {
  item {
    StaticCard(
      transformation = SurfaceTransformation(transformSpec),
      modifier = Modifier.fillMaxWidth(0.9f).transformedHeight(this, transformSpec),
    ) {
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        StatNumeral(
          label = "Reviews",
          value = "${summary.total}",
          color = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = "in ${formatDuration(summary.totalTimeMs)}",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          text =
            "Again ${summary.again} · Hard ${summary.hard}\n" +
              "Good ${summary.good} · Easy ${summary.easy}",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
        )
        if (reviewedToday > 0) {
          Text(
            text = "Today: $reviewedToday 🔥",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary,
          )
        }
        if (outstandingCount > 0) {
          Text(
            text =
              pluralStringResource(R.plurals.reviews_to_sync, outstandingCount, outstandingCount),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

private const val APPEAR_MS = 400

/** Computes this session's summary and wires the Activity's actions into the screen above. */
@Composable
internal fun MainActivity.FinishedScreen(session: ReviewSessionInterface) {
  val deckId = activeDeckId
  var pickingNewCount by remember { mutableStateOf(false) }
  val summary = remember(session, cardCompletedTrigger) { session.getSummary() }
  val canUndo =
    remember(session, cardCompletedTrigger, outstandingAnswersCount) { session.canUndo() }
  // The counts from before the last grade could suggest the deck that was just finished.
  var countsAreCurrent by remember(session, cardCompletedTrigger) { mutableStateOf(false) }
  LaunchedEffect(session, cardCompletedTrigger) {
    vm.refreshDecks()
    countsAreCurrent = true
  }
  // Fades in where the grades were, so the end of a double tap must not land on a button.
  val appeared = remember(session, cardCompletedTrigger) { Animatable(0f) }
  LaunchedEffect(appeared) { appeared.animateTo(1f, tween(APPEAR_MS)) }
  val whenShown = { action: () -> Unit -> if (appeared.value == 1f) action() }
  val thisDeck = vm.cachedDecks.firstOrNull { it.deckId == deckId }
  val formatTime = timeFormatter(LocalContext.current)
  FinishedScreenContent(
    summary = summary,
    reviewedToday = reviewedToday,
    outstandingCount = outstandingAnswersCount,
    transformSpec = rememberEdgeMorphSpec(),
    modifier = Modifier.graphicsLayer { alpha = appeared.value },
    onBackToDecks = {
      AnswerUploadWorker.scheduleNow(this)
      goBack()
    },
    laterLine =
      thisDeck?.let {
        moreLater(it.learningLater, it.nextLearningDueSecs?.times(1000), formatTime)
      },
    next = if (countsAreCurrent) vm.cachedDecks.mostDueFirst().firstOrNull() else null,
    onStartNext = { next ->
      whenShown {
        AnswerUploadWorker.scheduleNow(this)
        selectDeck(next)
      }
    },
    onUndo = { whenShown { undoLastAnswer(session) } }.takeIf { canUndo },
    onLearnNewCards = { pickingNewCount = true },
  )
  if (pickingNewCount && deckId != null) NewCardsMenu(deckId) { pickingNewCount = false }
}
