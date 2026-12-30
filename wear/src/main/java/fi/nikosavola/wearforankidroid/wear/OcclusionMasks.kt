package fi.nikosavola.wearforankidroid.wear

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withRotation
import uniffi.wearos_core.MaskKind
import uniffi.wearos_core.MaskPoint
import uniffi.wearos_core.MaskShape
import uniffi.wearos_core.OcclusionMask

// Anki's colours.
private const val ASKED = 0xFFFF8E8E.toInt()
private const val OTHER = 0xFFFFEBA2.toInt()
private const val EDGE = 0xFF212121.toInt()

// Thicker than Anki's, to be seen on a watch.
private const val STROKE_FRACTION = 0.008f

private const val LINE_HEIGHT = 1.2f

/** Draws [masks] on the picture that fills this canvas. */
internal fun Canvas.drawMasks(masks: List<OcclusionMask>) {
  val fill = Paint(Paint.ANTI_ALIAS_FLAG)
  val edge = Paint(Paint.ANTI_ALIAS_FLAG)
  edge.style = Paint.Style.STROKE
  edge.strokeWidth = maxOf(width, height) * STROKE_FRACTION
  for (mask in masks) {
    val left = mask.left * width
    val top = mask.top * height
    val color = mask.color?.toColorInt()
    withRotation(mask.angle, left, top) {
      val shape = mask.shape
      if (shape is MaskShape.Text) {
        drawLabel(shape, left, top, color ?: Color.BLACK)
      } else {
        val outline = shape.outline(left, top, width, height)
        if (mask.kind != MaskKind.ANSWER) {
          fill.color = if (mask.kind == MaskKind.ASKED) ASKED else color ?: OTHER
          drawPath(outline, fill)
        }
        edge.color = if (mask.kind == MaskKind.ANSWER) ASKED else EDGE
        drawPath(outline, edge)
      }
    }
  }
}

private fun MaskShape.outline(left: Float, top: Float, width: Int, height: Int): Path {
  val path = Path()
  when (this) {
    is MaskShape.Rect -> {
      val right = left + this.width * width
      path.addRect(left, top, right, top + this.height * height, Path.Direction.CW)
    }
    is MaskShape.Ellipse -> {
      val right = left + 2 * radiusX * width
      path.addOval(left, top, right, top + 2 * radiusY * height, Path.Direction.CW)
    }
    is MaskShape.Polygon -> {
      fun MaskPoint.go(move: (Float, Float) -> Unit) = move(x * width, y * height)
      points.first().go(path::moveTo)
      points.drop(1).forEach { it.go(path::lineTo) }
      path.close()
    }
    is MaskShape.Text -> {}
  }
  return path
}

private fun Canvas.drawLabel(label: MaskShape.Text, left: Float, top: Float, color: Int) {
  val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  paint.textSize = label.fontSize * height
  val lines = label.text.lines()
  val lineHeight = paint.textSize * LINE_HEIGHT
  paint.color = Color.WHITE
  drawRect(left, top, left + lines.maxOf(paint::measureText), top + lineHeight * lines.size, paint)
  paint.color = color
  lines.forEachIndexed { index, line ->
    drawText(line, left, top + lineHeight * index - paint.ascent(), paint)
  }
}
