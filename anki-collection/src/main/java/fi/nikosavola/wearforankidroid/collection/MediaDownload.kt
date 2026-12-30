package fi.nikosavola.wearforankidroid.collection

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Downloads single files of the media on [account]'s server. The engine can only sync all of it,
 * which is often gigabytes. This is the request that Anki's clients made before version 2.1.57,
 * which needs nothing but a form and a zip file.
 */
class MediaDownload(private val account: SyncAccount) {
  /**
   * The files called [names], at most [MAX_NAMES]. The server leaves out the last ones when they
   * get large, and those over [MAX_BYTES] have no content. Null when it doesn't have one of them,
   * without a word on which. Blocks.
   */
  @Throws(IOException::class)
  fun fetch(names: List<String>): Map<String, ByteArray?>? {
    val request = JSONObject().put("files", JSONArray(names)).toString()
    val connection = URL(account.server.value + "msync/downloadFiles").openConnection()
    return with(connection as HttpURLConnection) {
      try {
        connectTimeout = TIMEOUT_MILLIS
        readTimeout = TIMEOUT_MILLIS
        // Another server mustn't get the key.
        instanceFollowRedirects = false
        doOutput = true
        val boundary = UUID.randomUUID().toString()
        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        outputStream.use {
          // The first says that the request isn't compressed.
          val form = listOf("c" to "0", "k" to account.key, "data" to request)
          it.write(form.toMultipart(boundary).encodeToByteArray())
        }
        when (responseCode) {
          HttpURLConnection.HTTP_OK -> inputStream.use(::unzip)
          HttpURLConnection.HTTP_CONFLICT -> null
          else -> throw IOException("The server answered $responseCode")
        }
      } finally {
        disconnect()
      }
    }
  }

  private fun List<Pair<String, String>>.toMultipart(boundary: String): String =
    joinToString("", postfix = "--$boundary--\r\n") { (name, value) ->
      "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
    }

  // The files are numbered, and the last entry tells their names.
  internal fun unzip(input: InputStream): Map<String, ByteArray?> {
    val files = mutableMapOf<String, ByteArray?>()
    val zip = ZipInputStream(input)
    generateSequence { zip.nextNamedEntry() }
      // Anki's server stops after the file that takes it past 2.5 MB, which can be a large one.
      .onEach { files.values.checkSize() }
      .forEach { files[it.name] = zip.readFile() }
    val names =
      try {
        JSONObject(files.remove(NAMES)?.decodeToString().orEmpty())
      } catch (e: JSONException) {
        throw IOException("The server's answer has no names", e)
      }
    return files.mapKeys { (number, _) -> names.optString(number) }
  }

  private fun Collection<ByteArray?>.checkSize() {
    if (sumOf { it?.size ?: MAX_BYTES } > 2 * MAX_BYTES) throw IOException("Too much")
  }

  private fun ZipInputStream.nextNamedEntry(): ZipEntry? =
    try {
      nextEntry
    } catch (e: IllegalArgumentException) {
      throw IOException("A name in the server's answer can't be read", e)
    }

  // Null for one over the limit. The next entry skips what is left of it.
  private fun ZipInputStream.readFile(): ByteArray? {
    val file = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER_BYTES)
    generateSequence { read(buffer).takeIf { it >= 0 } }
      .takeWhile { file.size() <= MAX_BYTES }
      .forEach { file.write(buffer, 0, it) }
    return if (file.size() <= MAX_BYTES) file.toByteArray() else null
  }

  companion object {
    /** The most files that the server gives at once. */
    const val MAX_NAMES = 25

    /** The largest file that is kept. */
    const val MAX_BYTES = 16 * 1024 * 1024

    private const val NAMES = "_meta"
    private const val BUFFER_BYTES = 64 * 1024
    private const val TIMEOUT_MILLIS = 20_000
  }
}
