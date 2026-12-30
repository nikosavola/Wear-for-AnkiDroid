package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// About what shows of an answer above the grade buttons.
private const val MAX_PICTURE_HEIGHT_FRACTION = 0.6f

/**
 * The pictures marked in [text] by name, where null is one that isn't on the watch. It stays null
 * while the card is open, or the text would move when the picture comes. Null as a whole until they
 * are read, so that the text doesn't flash without them.
 */
@Composable
internal fun rememberPictures(text: String): Map<String, ImageBitmap?>? {
  val names = remember(text) { PictureMarks.names(text) }
  if (names.isEmpty()) return emptyMap()
  val store = LocalContext.current.pictures
  var pictures by
    remember(names) {
      mutableStateOf(
        names
          .associateWith { store.cached(it) }
          .takeIf { null !in it.values }
          ?.mapValues { (_, image) -> image.bitmap() },
      )
    }
  if (pictures == null) {
    LaunchedEffect(names) {
      pictures = withContext(Dispatchers.IO) { names.associateWith { store.load(it).bitmap() } }
    }
  }
  return pictures
}

private fun SideImage?.bitmap(): ImageBitmap? = (this as? SideImage.Ready)?.bitmap

/** Gives [content] what to draw in place of the marks, made to fit the width there is. */
@Composable
internal fun WithInlinePictures(
  pictures: Map<String, ImageBitmap?>,
  modifier: Modifier = Modifier,
  content: @Composable (Map<String, InlineTextContent>) -> Unit,
) {
  val density = LocalDensity.current
  val maxHeight = (LocalConfiguration.current.screenHeightDp * MAX_PICTURE_HEIGHT_FRACTION).dp
  BoxWithConstraints(modifier) {
    val inlineContent =
      remember(pictures, maxWidth, maxHeight, density) {
        pictures
          .mapNotNull { (name, picture) -> picture?.let { name to it } }
          .associate { (name, picture) ->
            name to
              InlineTextContent(density.placeholderFor(picture, maxWidth, maxHeight)) {
                // The text in its place is read out instead.
                Image(picture, null, Modifier.fillMaxSize().padding(vertical = 2.dp))
              }
          }
      }
    content(inlineContent)
  }
}

// A pixel of a picture is as large as on the phone, where that is a dp, if the picture fits.
private fun Density.placeholderFor(picture: ImageBitmap, maxWidth: Dp, maxHeight: Dp): Placeholder {
  val scale = minOf(1f, maxWidth.value / picture.width, maxHeight.value / picture.height)
  return Placeholder(
    width = (picture.width * scale).dp.toSp(),
    height = (picture.height * scale).dp.toSp(),
    placeholderVerticalAlign = PlaceholderVerticalAlign.Center,
  )
}

internal fun withPictures(
  text: AnnotatedString,
  pictures: Map<String, ImageBitmap?>,
): AnnotatedString = buildAnnotatedString {
  var end = 0
  PictureMarks.find(text.text).forEach { (range, name) ->
    append(text.subSequence(end, range.first))
    if (pictures[name] == null) {
      append(PictureMarks.placeholder)
    } else {
      appendInlineContent(name, PictureMarks.placeholder)
    }
    end = range.last + 1
  }
  append(text.subSequence(end, text.length))
}
