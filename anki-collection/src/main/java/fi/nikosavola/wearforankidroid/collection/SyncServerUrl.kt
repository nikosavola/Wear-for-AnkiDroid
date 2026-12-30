package fi.nikosavola.wearforankidroid.collection

import java.net.URI
import java.net.URISyntaxException

/** The address of a self-hosted Anki sync server, always ending in a slash. */
@JvmInline
value class SyncServerUrl private constructor(val value: String) {
  /** Reviews and the password travel readable by anyone on the network. */
  val isUnencrypted: Boolean
    get() = value.startsWith("http://")

  sealed interface Parsed {
    data class Valid(val url: SyncServerUrl) : Parsed

    data object Malformed : Parsed

    /** AnkiWeb's terms only allow the official apps. */
    data object AnkiWeb : Parsed
  }

  companion object {
    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")
    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /** Reads what somebody typed. Without a scheme, names on a home network get http. */
    fun parse(typed: String): Parsed {
      val trimmed = typed.trim()
      val scheme =
        when {
          SCHEME.containsMatchIn(trimmed) -> ""
          isLocal(trimmed) -> "http://"
          else -> "https://"
        }
      val uri =
        try {
          URI(scheme + trimmed)
        } catch (_: URISyntaxException) {
          return Parsed.Malformed
        }
      return when {
        !uri.isPlainWebAddress() -> Parsed.Malformed
        uri.isAnkiWeb() -> Parsed.AnkiWeb
        else -> Parsed.Valid(SyncServerUrl(uri.normalized()))
      }
    }

    private fun URI.isPlainWebAddress(): Boolean =
      host != null &&
        scheme.lowercase() in setOf("http", "https") &&
        listOfNotNull(userInfo, query, fragment).isEmpty()

    private fun URI.isAnkiWeb(): Boolean =
      host.lowercase().trimEnd('.').let { it == "ankiweb.net" || it.endsWith(".ankiweb.net") }

    private fun URI.normalized(): String {
      val portPart = if (port == -1) "" else ":$port"
      return "${scheme.lowercase()}://${host.lowercase()}$portPart${rawPath.trimEnd('/')}/"
    }

    private fun isLocal(address: String): Boolean {
      val host = address.substringBefore('/').substringBefore(':').lowercase()
      return IPV4.matches(host) || '.' !in host || host.endsWith(".local") || host.endsWith(".lan")
    }
  }
}
