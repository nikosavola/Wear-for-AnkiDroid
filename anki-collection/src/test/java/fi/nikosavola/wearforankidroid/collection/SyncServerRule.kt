package fi.nikosavola.wearforankidroid.collection

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.rules.ExternalResource

/**
 * Anki's own sync server on this machine, for the user "user" with the password "pass". Needs a
 * Python with the anki package in ANKI_PYTHON, and skips the test without one.
 */
class SyncServerRule(private val folder: () -> File) : ExternalResource() {
  private val python: String? = System.getenv("ANKI_PYTHON")
  private val port = ServerSocket(0).use { it.localPort }
  private var server: Process? = null

  val url: SyncServerUrl =
    (SyncServerUrl.parse("http://127.0.0.1:$port") as SyncServerUrl.Parsed.Valid).url

  override fun before() {
    check(python != null || System.getenv("CI") == null) { "CI has to set ANKI_PYTHON" }
    assumeTrue("ANKI_PYTHON is not set", python != null)
    server =
      ProcessBuilder(python, "-m", "anki.syncserver")
        .apply {
          environment() +=
            mapOf(
              "SYNC_USER1" to "user:pass",
              "SYNC_BASE" to File(folder(), "server").path,
              "SYNC_HOST" to "127.0.0.1",
              "SYNC_PORT" to port.toString(),
            )
        }
        .redirectErrorStream(true)
        .redirectOutput(File(folder(), "server.log"))
        .start()
    check(
      (1..STARTUP_TRIES).any { accepts() || server?.waitFor(100, TimeUnit.MILLISECONDS) == null },
    )
    check(accepts()) { File(folder(), "server.log").readText() }
  }

  override fun after() {
    server?.destroyForcibly()?.waitFor()
  }

  /** Runs a command of scripts/anki-sync-client.py as the client that lives in [name]. */
  fun client(command: String, name: String = "desktop"): String {
    val errors = File(folder(), "$name.log")
    val process =
      ProcessBuilder(
          python,
          "../scripts/anki-sync-client.py",
          command,
          File(folder(), name).path,
          url.value,
        )
        .redirectError(errors)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { errors.readText() }
    return output
  }

  /** What a client that starts from nothing gets from the server. */
  fun dump(): JSONObject =
    JSONObject(client("dump", "fresh-${System.nanoTime()}").lines().last { it.startsWith("{") })

  private fun accepts(): Boolean =
    try {
      Socket(InetAddress.getLoopbackAddress(), port).close()
      true
    } catch (_: java.io.IOException) {
      Thread.sleep(POLL_MILLIS)
      false
    }

  private companion object {
    const val STARTUP_TRIES = 100
    const val POLL_MILLIS = 100L
  }
}
