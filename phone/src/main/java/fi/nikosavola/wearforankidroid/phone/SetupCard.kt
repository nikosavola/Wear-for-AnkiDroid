package fi.nikosavola.wearforankidroid.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private class SetupStep(
  val title: String,
  val text: String,
  val isDone: Boolean,
  val button: String? = null,
  val onClick: () -> Unit = {},
)

private fun cardsStep(vm: PhoneViewModel, actions: PhoneActions): SetupStep {
  val title = "Your cards"
  return when (vm.cardAccess) {
    CardAccess.GRANTED -> {
      SetupStep(title, "Connected to AnkiDroid", isDone = true)
    }
    CardAccess.ANKIDROID_MISSING -> {
      val text = "They come from AnkiDroid, which isn't on this phone yet."
      SetupStep(title, text, isDone = false, "Get AnkiDroid", actions.onGetAnkiDroid)
    }
    CardAccess.BLOCKED -> {
      val text =
        "Access to them is off, and Android won't ask again. Allow \"AnkiDroid database\" in " +
          "the app settings."
      SetupStep(title, text, isDone = false, "Open app settings", actions.onOpenAppSettings)
    }
    CardAccess.UNKNOWN,
    CardAccess.DENIED -> {
      val text = "Let this app read your due cards from AnkiDroid and enter your reviews there."
      SetupStep(title, text, isDone = false, "Allow access", actions.onRequestCardAccess)
    }
  }
}

private fun watchStep(vm: PhoneViewModel, actions: PhoneActions): SetupStep {
  val title = "Your watch"
  return when (val watch = vm.watch) {
    WatchState.Unknown -> {
      SetupStep(title, "Looking for it…", isDone = false)
    }
    WatchState.OutOfReach -> {
      val text = "None in reach. Check that it's paired with this phone and that Bluetooth is on."
      SetupStep(title, text, isDone = false)
    }
    is WatchState.WithoutApp -> {
      val text = "${watch.name} is connected, but the app there is missing or out of date."
      SetupStep(title, text, isDone = false, "Open Play Store on watch") {
        actions.onOpenStoreOnWatch(watch)
      }
    }
    is WatchState.Ready -> {
      SetupStep(title, "${watch.name} is connected", isDone = true)
    }
  }
}

private fun syncStep(vm: PhoneViewModel) =
  SetupStep(
    "First sync",
    if (vm.hasSynced) "Done" else "Choose your decks and tap Sync.",
    isDone = vm.hasSynced,
  )

/** Whether something still keeps the cards from reaching the watch. */
internal fun PhoneViewModel.needsSetup() =
  cardAccess != CardAccess.GRANTED || watch is WatchState.WithoutApp || !hasSynced

/** What is left to do before the first review on the watch. */
@Composable
internal fun SetupCard(vm: PhoneViewModel, actions: PhoneActions, modifier: Modifier = Modifier) {
  val steps = listOf(cardsStep(vm, actions), watchStep(vm, actions), syncStep(vm))
  val next = steps.firstOrNull { !it.isDone }
  Card(
    colors = CardDefaults.cardColors(MaterialTheme.colorScheme.secondaryContainer),
    shape = MaterialTheme.shapes.extraLargeIncreased,
    modifier = modifier.fillMaxWidth(),
  ) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
      Text(
        "Set up",
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() },
      )
      steps.forEachIndexed { index, step -> SetupRow(index + 1, step, isNext = step === next) }
    }
  }
}

@Composable
private fun SetupRow(number: Int, step: SetupStep, isNext: Boolean) {
  Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    StepMark(number, step.isDone)
    Column(Modifier.weight(1f)) {
      Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(
          step.title,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = if (isNext) FontWeight.Bold else null,
        )
        Text(step.text, style = MaterialTheme.typography.bodyMedium)
      }
      if (isNext && step.button != null) {
        Button(
          step.onClick,
          shapes = ButtonDefaults.shapes(),
          modifier = Modifier.padding(top = 8.dp),
        ) {
          Text(step.button)
        }
      }
    }
  }
}

@Composable
private fun StepMark(number: Int, isDone: Boolean) {
  val colors = MaterialTheme.colorScheme
  // Grows with the text, as the number inside does.
  val size = with(LocalDensity.current) { 28.sp.toDp() }
  val color = if (isDone) colors.primary else colors.surface
  Box(Modifier.size(size).background(color, CircleShape), contentAlignment = Alignment.Center) {
    if (isDone) {
      Icon(painterResource(R.drawable.ic_check), "Done", tint = colors.onPrimary)
    } else {
      Text("$number", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
    }
  }
}
