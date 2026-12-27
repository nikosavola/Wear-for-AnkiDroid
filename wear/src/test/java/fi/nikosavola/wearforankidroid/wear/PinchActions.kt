package fi.nikosavola.wearforankidroid.wear

import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.platform.InspectableValue
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureAction
import fi.nikosavola.wearforankidroid.uitest.topWindow
import fi.nikosavola.wearforankidroid.uitest.tree

/**
 * What a double pinch does in the window on top. Only a watch with Wear OS 7 hands the gesture to
 * the library, so this reads it from the library's own modifiers.
 */
internal fun ComposeTestRule.pinchActions(): List<suspend () -> Unit> =
  topWindow()
    .fetchSemanticsNode()
    .tree()
    .flatMap { node -> generateSequence<LayoutInfo>(node.layoutInfo) { it.parentInfo } }
    .distinct()
    .flatMap { layout -> layout.getModifierInfo().map { it.modifier } }
    .filterIsInstance<InspectableValue>()
    .filter { gesture ->
      gesture.nameFallback == "GestureElement" &&
        gesture.inspectableElements.any {
          it.name == "action" && it.value == OneHandedGestureAction.Primary
        }
    }
    .map(::actionOf)

@Suppress("UNCHECKED_CAST")
private fun actionOf(gesture: InspectableValue): suspend () -> Unit =
  gesture.javaClass.getDeclaredField("onGesture").run {
    isAccessible = true
    get(gesture) as suspend () -> Unit
  }
