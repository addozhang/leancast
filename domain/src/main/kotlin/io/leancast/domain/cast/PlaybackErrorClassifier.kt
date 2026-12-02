package io.leancast.domain.cast

import java.io.EOFException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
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
    )

    private const val MAX_CAUSE_DEPTH = 16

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
    ): Classification {
        if (httpStatusCode != null && httpStatusCode > 0) {
            return Classification(Kind.HTTP, "HTTP $httpStatusCode")
        }

        val normalizedCode = errorCodeName?.trim()?.uppercase(Locale.US).orEmpty()
        if (normalizedCode == "ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED") {
            return Classification(Kind.CLEARTEXT, "CLEARTEXT")
        }

        val causes = collectCauses(cause)

        if (causes.any(::isTlsCertFailure)) {
            return Classification(Kind.TLS_CERT, "TLS_CERT")
        }
        if (causes.any { it is SocketTimeoutException } || normalizedCode in TIMEOUT_ERROR_CODES) {
            return Classification(Kind.TIMEOUT, "TIMEOUT")
        }
        if (causes.any { it is SSLException }) {
            return Classification(Kind.TLS, "TLS")
        }
        if (causes.any { it is UnknownHostException }) {
            return Classification(Kind.DNS, "DNS")
        }
        if (causes.any { it is ConnectException }) {
            return Classification(Kind.CONN_REFUSED, "CONN_REFUSED")
        }
        if (causes.any { it is NoRouteToHostException || it is PortUnreachableException }) {
            return Classification(Kind.UNREACHABLE, "UNREACHABLE")
        }
        if (causes.any { it is MalformedURLException || it is URISyntaxException }) {
            return Classification(Kind.BAD_URL, "BAD_URL")
        }
        if (causes.any { it is EOFException || it is ProtocolException || it is SocketException }) {
            return Classification(Kind.CONN_RESET, "CONN_RESET")
        }

        return when {
            normalizedCode == "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED" ->
                Classification(Kind.NETWORK, "NETWORK")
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

    fun kindOf(code: String?): Kind {
        val normalized = code?.trim()?.uppercase(Locale.US) ?: return Kind.OTHER
        return when {
            normalized.startsWith("HTTP ") -> Kind.HTTP
            normalized == "TLS_CERT" -> Kind.TLS_CERT
            normalized == "TLS" -> Kind.TLS
            normalized == "TIMEOUT" -> Kind.TIMEOUT
            normalized == "DNS" -> Kind.DNS
            normalized == "CONN_REFUSED" -> Kind.CONN_REFUSED
            normalized == "UNREACHABLE" -> Kind.UNREACHABLE
            normalized == "CONN_RESET" -> Kind.CONN_RESET
            normalized == "BAD_URL" -> Kind.BAD_URL
            normalized == "CLEARTEXT" -> Kind.CLEARTEXT
            normalized == "NETWORK" -> Kind.NETWORK
            normalized == "CODEC" -> Kind.CODEC
            normalized == "FORMAT" -> Kind.FORMAT
            else -> Kind.OTHER
        }
    }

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
