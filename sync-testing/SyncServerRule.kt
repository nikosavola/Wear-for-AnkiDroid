package fi.nikosavola.wearforankidroid.synctest

import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.rules.ExternalResource

/**
 * Anki's own sync server on this machine, for the user "user" with the password [password]. Needs a
 * Python with the anki package in ANKI_PYTHON, and skips the test without one.
 */
internal class SyncServerRule(private val folder: () -> File) : ExternalResource() {
  private val python: String? = System.getenv("ANKI_PYTHON")
  var port = 0
    private set

  /** Another one is valid from the next [start]. */
  var password = "pass"

  private var server: Process? = null
  private val log
    get() = File(folder(), "server.log")

  val url: SyncServerUrl
    get() = (SyncServerUrl.parse("http://127.0.0.1:$port") as SyncServerUrl.Parsed.Valid).url

  override fun before() {
    check(python != null || System.getenv("CI") == null) { "CI has to set ANKI_PYTHON" }
    assumeTrue("ANKI_PYTHON is not set", python != null)
    // Another test's server can take the port between finding it and using it.
    val started =
      (1..PORT_TRIES).any {
        port = ServerSocket(0).use { it.localPort }
        launch()
      }
    check(started) { log.readText() }
  }

  override fun after() = stop()

  /** Starts the server again, with what it held before [stop]. */
  fun start() = check(launch()) { log.readText() }

  /** False when the server ended instead of listening. */
  private fun launch(): Boolean {
    val process =
      ProcessBuilder(python, "-m", "anki.syncserver")
        .apply {
          environment() +=
            mapOf(
              "SYNC_USER1" to "user:$password",
              "SYNC_BASE" to File(folder(), "server").path,
              "SYNC_HOST" to "127.0.0.1",
              "SYNC_PORT" to port.toString(),
            )
        }
        .redirectErrorStream(true)
        .redirectOutput(log)
        .start()
    server = process
    // Only its own word counts, because another server may answer on the port.
    val settled =
      (1..STARTUP_TRIES).any {
        "listening" in log.readText() || process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)
      }
    return settled && process.isAlive
  }

  fun stop() {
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
        .apply { environment()["SYNC_PASSWORD"] = password }
        .redirectError(errors)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { errors.readText() }
    return output
  }

  /** What a client that starts from nothing gets from the server. */
  fun dump(): JSONObject =
    JSONObject(client("dump", "fresh-${System.nanoTime()}").lines().last { it.startsWith("{") })

  private companion object {
    const val PORT_TRIES = 5
    const val STARTUP_TRIES = 200
    const val POLL_MILLIS = 100L
  }
}
