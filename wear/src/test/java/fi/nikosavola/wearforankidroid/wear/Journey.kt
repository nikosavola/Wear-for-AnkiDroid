package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import java.io.File

private const val MAX_SWIPES = 30
private const val CAPTION_HEIGHT = 44
private const val GAP = 12
private const val COLUMNS = 4

/** What a screen reader would say for this element. */
internal fun SemanticsNode.spokenLabel(): String? =
  (config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
      ?: config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text })
    ?.takeIf { it.isNotBlank() }

internal fun SemanticsNode.tree(): List<SemanticsNode> =
  listOf(this) + children.flatMap { it.tree() }

/** The window on top: an open dialog, or the app itself. */
internal fun ComposeTestRule.topWindow(unmerged: Boolean = false): SemanticsNodeInteraction {
  val roots = onAllNodes(isRoot(), unmerged)
  val dialog =
    roots.fetchSemanticsNodes().indexOfFirst { root ->
      root.tree().any { SemanticsProperties.IsDialog in it.config }
    }
  return roots[dialog.coerceAtLeast(0)]
}

/**
 * Carries out one task the way a user would: it looks for a control by its spoken label, scrolls
 * until the control is on screen and taps it. It counts the taps and swipes and keeps a frame
 * before each one, marked with where the finger lands. [finish] saves the frames as a storyboard.
 */
internal class Journey(
  private val rule: AndroidComposeTestRule<*, out ComponentActivity>,
  private val dir: File,
) {
  var taps = 0
    private set

  var swipes = 0
    private set

  private val frames = mutableListOf<Pair<Bitmap, String>>()

  fun tap(label: Regex) = press(label, "tap")

  fun hold(label: Regex) = press(label, "hold")

  /** Taps the middle of the screen, as on a card. */
  fun tapCard() {
    rule.waitForIdle()
    val size = rule.topWindow().fetchSemanticsNode().size
    val center = Offset(size.width / 2f, size.height / 2f)
    record("${++taps}. tap the card", center)
    rule.topWindow().performTouchInput { click(center) }
    rule.waitForIdle()
  }

  fun back() {
    record("swipe back", null)
    swipes++
    rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
    rule.waitForIdle()
  }

  fun isShown(label: Regex): Boolean = find(label) != null

  private fun press(label: Regex, verb: String) {
    val target = scrollTo(label)
    val at = target.boundsInRoot.center
    record("${++taps}. $verb \"${target.spokenLabel()?.take(28)}\"", at)
    rule.topWindow().performTouchInput { if (verb == "hold") longClick(at) else click(at) }
    rule.waitForIdle()
  }

  private fun find(label: Regex): SemanticsNode? =
    rule.topWindow().fetchSemanticsNode().tree().firstOrNull {
      SemanticsActions.OnClick in it.config && it.spokenLabel()?.let(label::containsMatchIn) == true
    }

  /**
   * Scrolls down, and back up once the end is reached. A control counts as reachable once its
   * middle is on screen and most of it is showing.
   */
  private fun scrollTo(label: Regex): SemanticsNode {
    var down = true
    var before: List<Offset>? = null
    repeat(MAX_SWIPES) {
      rule.waitForIdle()
      val nodes = rule.topWindow().fetchSemanticsNode().tree()
      val height = nodes.first().size.height
      val node = find(label)
      if (node != null) {
        val shown = node.boundsInRoot.height >= node.size.height * 0.7f
        if (shown && node.boundsInRoot.center.y in height * 0.08f..height * 0.92f) return node
      }
      val positions = nodes.map { it.positionInRoot }
      if (positions == before) down = false
      before = positions
      record(if (down) "swipe up" else "swipe down", null)
      swipes++
      val (from, to) = if (down) 0.75f to 0.3f else 0.3f to 0.75f
      rule.topWindow().performTouchInput {
        swipe(Offset(centerX, height * from), Offset(centerX, height * to), 300)
      }
    }
    finish("stuck-${label.pattern.filter(Char::isLetter)}")
    error("nothing labelled $label after $MAX_SWIPES swipes")
  }

  private fun record(caption: String, touch: Offset?) {
    val view = (rule.topWindow().fetchSemanticsNode().root as ViewRootForTest).view.rootView
    val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    rule.runOnUiThread {
      val canvas = Canvas(image)
      canvas.drawColor(Color.BLACK)
      view.draw(canvas)
      if (touch != null) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.argb(150, 0, 230, 255)
        canvas.drawCircle(touch.x, touch.y, view.width * 0.05f, paint)
      }
    }
    frames += image to caption
  }

  fun finish(name: String) {
    rule.waitForIdle()
    record("done: $taps taps, $swipes swipes", null)
    val (width, height) = frames.first().first.let { it.width to it.height }
    val rowHeight = height + CAPTION_HEIGHT + GAP
    val rows = (frames.size + COLUMNS - 1) / COLUMNS
    val board =
      Bitmap.createBitmap(
        minOf(frames.size, COLUMNS) * (width + GAP) + GAP,
        rows * rowHeight + GAP,
        Bitmap.Config.ARGB_8888,
      )
    val canvas = Canvas(board)
    canvas.drawColor(Color.rgb(70, 70, 70))
    val text = Paint(Paint.ANTI_ALIAS_FLAG)
    text.color = Color.WHITE
    text.textSize = width / 18f
    text.typeface = Typeface.DEFAULT_BOLD
    frames.forEachIndexed { index, (image, caption) ->
      val x = (GAP + index % COLUMNS * (width + GAP)).toFloat()
      val y = (GAP + index / COLUMNS * rowHeight).toFloat()
      canvas.drawBitmap(image, x, y, null)
      canvas.drawText(caption, x, y + height + CAPTION_HEIGHT * 0.75f, text)
    }
    dir.mkdirs()
    File(dir, "$name.png").outputStream().use { board.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }
}
