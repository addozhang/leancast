package io.leancast.domain.cast

import java.io.EOFException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Classifies media playback exceptions into concise, diagnostic UI error codes
 * so screenshots alone distinguish TLS certificate failures, timeouts, DNS
 * errors, connection resets, HTTP rejections, codec limits, and format issues.
 *
 * For connection-level failures (`CONN_REFUSED`, `UNREACHABLE`, `DNS`), also
 * attaches a privacy-safe `host[:port]` (never path, query, or credentials)
 * and identifies loopback targets so transient proxy startup races can be
 * retried while sender-side `127.0.0.1` bugs fail fast with clear feedback.
 */
object PlaybackErrorClassifier {

    enum class Kind {
        HTTP,
        TLS_CERT,
        TLS,
        TIMEOUT,
        DNS,
        CONN_REFUSED,
        UNREACHABLE,
        CONN_RESET,
        BAD_URL,
        CLEARTEXT,
        NETWORK,
        CODEC,
        FORMAT,
        OTHER,
    }

    data class Classification(
        val kind: Kind,
        val code: String,
        val endpoint: String? = null,
        val isLoopback: Boolean = false,
    )

    private const val MAX_CAUSE_DEPTH = 16
    private const val MAX_ENDPOINT_LENGTH = 48
    private const val ENDPOINT_SEPARATOR = " · "

    /** Short backoff delays for transient `CONN_REFUSED` during initial cast startup. */
    private val CONN_REFUSED_RETRY_DELAYS_MS = longArrayOf(400L, 800L)

    /** Matches Android/OkHttp `Failed to connect to /127.0.0.1:8080` or `host/1.2.3.4:8080`. */
    private val CONNECT_TO_COLON_PORT = Regex(
        """connect to\s+([^\s/()]+)?/([0-9a-fA-F.:]+):(\d+)""",
        RegexOption.IGNORE_CASE,
    )

    /** Matches Android libcore `failed to connect to host/1.2.3.4 (port 8080)`. */
    private val CONNECT_TO_PAREN_PORT = Regex(
        """connect to\s+([^\s/()]+)?/([0-9a-fA-F.:]+)\s*\(port\s+(\d+)\)""",
        RegexOption.IGNORE_CASE,
    )

    private val CODEC_ERROR_CODES = setOf(
        "ERROR_CODE_DECODER_INIT_FAILED",
        "ERROR_CODE_DECODER_QUERY_FAILED",
        "ERROR_CODE_DECODING_FAILED",
        "ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES",
        "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
    )

    private val FORMAT_ERROR_CODES = setOf(
        "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
        "ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED",
        "ERROR_CODE_PARSING_CONTAINER_MALFORMED",
        "ERROR_CODE_PARSING_MANIFEST_MALFORMED",
    )

    private val TIMEOUT_ERROR_CODES = setOf(
        "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
        "ERROR_CODE_TIMEOUT",
    )

    fun classify(
        httpStatusCode: Int?,
        errorCodeName: String?,
        cause: Throwable?,
        uri: String? = null,
    ): Classification {
        if (httpStatusCode != null && httpStatusCode > 0) {
            return Classification(Kind.HTTP, "HTTP $httpStatusCode")
        }

        val normalizedCode = errorCodeName?.trim()?.uppercase(Locale.US).orEmpty()
        if (normalizedCode == "ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED") {
            return Classification(Kind.CLEARTEXT, "CLEARTEXT")
        }

        val causes = collectCauses(cause)
        val endpoint = extractEndpoint(uri, causes)
        val loopback = isLoopbackEndpoint(endpoint)

        if (causes.any(::isTlsCertFailure)) {
            return Classification(Kind.TLS_CERT, "TLS_CERT", endpoint, loopback)
        }
        if (causes.any { it is SocketTimeoutException } || normalizedCode in TIMEOUT_ERROR_CODES) {
            return Classification(Kind.TIMEOUT, "TIMEOUT", endpoint, loopback)
        }
        if (causes.any { it is SSLException }) {
            return Classification(Kind.TLS, "TLS", endpoint, loopback)
        }
        if (causes.any { it is UnknownHostException }) {
            return withEndpoint(Kind.DNS, "DNS", endpoint, loopback)
        }
        if (causes.any { it is ConnectException }) {
            return withEndpoint(Kind.CONN_REFUSED, "CONN_REFUSED", endpoint, loopback)
        }
        if (causes.any { it is NoRouteToHostException || it is PortUnreachableException }) {
            return withEndpoint(Kind.UNREACHABLE, "UNREACHABLE", endpoint, loopback)
        }
        if (causes.any { it is MalformedURLException || it is URISyntaxException }) {
            return Classification(Kind.BAD_URL, "BAD_URL")
        }
        if (causes.any { it is EOFException || it is ProtocolException || it is SocketException }) {
            return Classification(Kind.CONN_RESET, "CONN_RESET", endpoint, loopback)
        }

        return when {
            normalizedCode == "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED" ->
                Classification(Kind.NETWORK, "NETWORK", endpoint, loopback)
            normalizedCode in CODEC_ERROR_CODES ->
                Classification(Kind.CODEC, "CODEC")
            normalizedCode in FORMAT_ERROR_CODES ->
                Classification(Kind.FORMAT, "FORMAT")
            else -> {
                val fallback = normalizedCode.removePrefix("ERROR_CODE_").ifBlank { "PLAYBACK_ERROR" }
                Classification(Kind.OTHER, fallback)
            }
        }
    }

    /**
     * Returns the retry delay in ms for a transient startup `CONN_REFUSED` on a
     * non-loopback endpoint, or `null` when playback should fail immediately.
     */
    fun retryDelayMs(classification: Classification, attempt: Int): Long? {
        if (classification.kind != Kind.CONN_REFUSED) return null
        if (classification.isLoopback) return null
        return CONN_REFUSED_RETRY_DELAYS_MS.getOrNull(attempt)
    }

    fun kindOf(code: String?): Kind {
        val base = code?.substringBefore(ENDPOINT_SEPARATOR)?.trim()?.uppercase(Locale.US)
            ?: return Kind.OTHER
        return when {
            base.startsWith("HTTP ") -> Kind.HTTP
            base == "TLS_CERT" -> Kind.TLS_CERT
            base == "TLS" -> Kind.TLS
            base == "TIMEOUT" -> Kind.TIMEOUT
            base == "DNS" -> Kind.DNS
            base == "CONN_REFUSED" -> Kind.CONN_REFUSED
            base == "UNREACHABLE" -> Kind.UNREACHABLE
            base == "CONN_RESET" -> Kind.CONN_RESET
            base == "BAD_URL" -> Kind.BAD_URL
            base == "CLEARTEXT" -> Kind.CLEARTEXT
            base == "NETWORK" -> Kind.NETWORK
            base == "CODEC" -> Kind.CODEC
            base == "FORMAT" -> Kind.FORMAT
            else -> Kind.OTHER
        }
    }

    /** True when a formatted diagnostic code points at a loopback host (`127.x`, `localhost`, `::1`). */
    fun isLoopbackError(code: String?): Boolean {
        if (code == null || !code.contains(ENDPOINT_SEPARATOR)) return false
        val endpoint = code.substringAfter(ENDPOINT_SEPARATOR).trim()
        return isLoopbackEndpoint(endpoint)
    }

    fun isLoopbackEndpoint(endpoint: String?): Boolean {
        val host = extractHostOnly(endpoint) ?: return false
        return host == "localhost" ||
            host == "::1" ||
            host == "0.0.0.0" ||
            host.startsWith("127.")
    }

    private fun withEndpoint(
        kind: Kind,
        baseCode: String,
        endpoint: String?,
        loopback: Boolean,
    ): Classification {
        val formatted = if (endpoint != null) "$baseCode$ENDPOINT_SEPARATOR$endpoint" else baseCode
        return Classification(kind, formatted, endpoint, loopback)
    }

    private fun extractEndpoint(uri: String?, causes: List<Throwable>): String? {
        for (t in causes) {
            if (t is ConnectException || t is NoRouteToHostException) {
                parseConnectMessageEndpoint(t.message)?.let { return truncateEndpoint(it) }
            }
        }
        return parseUriEndpoint(uri)?.let(::truncateEndpoint)
    }

    private fun parseConnectMessageEndpoint(message: String?): String? {
        if (message.isNullOrBlank()) return null
        val match = CONNECT_TO_COLON_PORT.find(message)
            ?: CONNECT_TO_PAREN_PORT.find(message)
            ?: return null
        val hostName = match.groupValues[1].trim()
        val ip = match.groupValues[2].trim()
        val port = match.groupValues[3].trim()
        val target = if (isLoopbackEndpoint(ip)) ip else hostName.ifEmpty { ip }
        if (target.isEmpty() || port.isEmpty()) return null
        val formattedHost = if (target.contains(':') && !target.startsWith('[')) "[$target]" else target
        return "$formattedHost:$port"
    }

    private fun parseUriEndpoint(rawUri: String?): String? {
        val trimmed = rawUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val host = parsed.host?.takeIf { it.isNotBlank() } ?: return null
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        return if (parsed.port > 0) "$formattedHost:${parsed.port}" else formattedHost
    }

    private fun extractHostOnly(endpoint: String?): String? {
        val trimmed = endpoint?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.startsWith('[')) {
            trimmed.substringAfter('[').substringBefore(']')
        } else {
            trimmed.substringBefore(':')
        }
    }

    private fun truncateEndpoint(endpoint: String): String =
        if (endpoint.length <= MAX_ENDPOINT_LENGTH) endpoint else endpoint.take(MAX_ENDPOINT_LENGTH - 1) + "…"

    private fun isTlsCertFailure(t: Throwable): Boolean {
        if (t is CertPathValidatorException || t is CertificateException || t is SSLPeerUnverifiedException) {
            return true
        }
        if (t is SSLHandshakeException) {
            val msg = t.message?.lowercase(Locale.US) ?: return false
            return msg.contains("certpath") ||
                msg.contains("certificate") ||
                msg.contains("trust anchor") ||
                msg.contains("chain validation") ||
                msg.contains("not verified") ||
                msg.contains("hostname")
        }
        return false
    }

    private fun collectCauses(root: Throwable?): List<Throwable> {
        if (root == null) return emptyList()
        val result = ArrayList<Throwable>(4)
        var current: Throwable? = root
        while (current != null && result.size < MAX_CAUSE_DEPTH) {
            if (result.any { it === current }) break
            result += current
            current = current.cause
        }
        return result
    }
}
