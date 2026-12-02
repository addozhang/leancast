package io.leancast.domain.cast

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.EOFException
import java.io.IOException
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
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException

class PlaybackErrorClassifierTest {

    @Test
    fun `http status code takes precedence over generic network error`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = 403,
            errorCodeName = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            cause = IOException("Response code: 403"),
        )
        assertEquals(PlaybackErrorClassifier.Kind.HTTP, result.kind)
        assertEquals("HTTP 403", result.code)
        assertEquals(PlaybackErrorClassifier.Kind.HTTP, PlaybackErrorClassifier.kindOf(result.code))
    }

    @Test
    fun `nested CertPathValidatorException classifies as TLS_CERT`() {
        val cause = IOException(
            "Unable to connect",
            SSLHandshakeException("Chain validation failed").apply {
                initCause(CertificateException(CertPathValidatorException("Trust anchor not found")))
            },
        )
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = cause,
        )
        assertEquals(PlaybackErrorClassifier.Kind.TLS_CERT, result.kind)
        assertEquals("TLS_CERT", result.code)
    }

    @Test
    fun `SSLPeerUnverifiedException classifies as TLS_CERT`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = SSLPeerUnverifiedException("Hostname 1.2.3.4 not verified"),
        )
        assertEquals(PlaybackErrorClassifier.Kind.TLS_CERT, result.kind)
        assertEquals("TLS_CERT", result.code)
    }

    @Test
    fun `SSLHandshakeException with cert message classifies as TLS_CERT`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = SSLHandshakeException("java.security.cert.CertPathValidatorException: Trust anchor for certification path not found."),
        )
        assertEquals(PlaybackErrorClassifier.Kind.TLS_CERT, result.kind)
        assertEquals("TLS_CERT", result.code)
    }

    @Test
    fun `non-cert SSLException classifies as TLS`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = SSLHandshakeException("Handshake failed").apply {
                initCause(SSLProtocolException("SSL handshake aborted"))
            },
        )
        assertEquals(PlaybackErrorClassifier.Kind.TLS, result.kind)
        assertEquals("TLS", result.code)
    }

    @Test
    fun `timeout during TLS handshake classifies as TIMEOUT`() {
        val cause = SSLHandshakeException("Read timed out").apply {
            initCause(SocketTimeoutException("Read timed out"))
        }
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
            cause = cause,
        )
        assertEquals(PlaybackErrorClassifier.Kind.TIMEOUT, result.kind)
        assertEquals("TIMEOUT", result.code)
    }

    @Test
    fun `socket timeout or timeout error code classifies as TIMEOUT`() {
        val byCause = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = SocketTimeoutException("connect timed out"),
        )
        assertEquals("TIMEOUT", byCause.code)

        val byCode = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT",
            cause = null,
        )
        assertEquals("TIMEOUT", byCode.code)
    }

    @Test
    fun `UnknownHostException classifies as DNS`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = UnknownHostException("Unable to resolve host"),
        )
        assertEquals(PlaybackErrorClassifier.Kind.DNS, result.kind)
        assertEquals("DNS", result.code)
    }

    @Test
    fun `ConnectException classifies as CONN_REFUSED rather than CONN_RESET`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = ConnectException("Failed to connect to /192.168.1.20:8080"),
        )
        assertEquals(PlaybackErrorClassifier.Kind.CONN_REFUSED, result.kind)
        assertEquals("CONN_REFUSED", result.code)
    }

    @Test
    fun `NoRouteToHostException and PortUnreachableException classify as UNREACHABLE`() {
        val noRoute = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = NoRouteToHostException("No route to host"),
        )
        assertEquals("UNREACHABLE", noRoute.code)

        val portUnreachable = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = PortUnreachableException("Port unreachable"),
        )
        assertEquals("UNREACHABLE", portUnreachable.code)
    }

    @Test
    fun `MalformedURLException and URISyntaxException classify as BAD_URL`() {
        val badUrl = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = MalformedURLException("no protocol"),
        )
        assertEquals("BAD_URL", badUrl.code)

        val badUri = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_UNSPECIFIED",
            cause = URISyntaxException("bad uri", "Illegal character"),
        )
        assertEquals("BAD_URL", badUri.code)
    }

    @Test
    fun `EOFException SocketException and ProtocolException classify as CONN_RESET`() {
        val eof = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = EOFException("unexpected end of stream"),
        )
        assertEquals("CONN_RESET", eof.code)

        val reset = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = SocketException("Connection reset by peer"),
        )
        assertEquals("CONN_RESET", reset.code)

        val proto = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = ProtocolException("Too many follow-up requests"),
        )
        assertEquals("CONN_RESET", proto.code)
    }

    @Test
    fun `cleartext blocked classifies as CLEARTEXT`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED",
            cause = IOException("Cleartext HTTP traffic not permitted"),
        )
        assertEquals(PlaybackErrorClassifier.Kind.CLEARTEXT, result.kind)
        assertEquals("CLEARTEXT", result.code)
    }

    @Test
    fun `unmatched network failure falls back to NETWORK`() {
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = IOException("generic io failure"),
        )
        assertEquals(PlaybackErrorClassifier.Kind.NETWORK, result.kind)
        assertEquals("NETWORK", result.code)
    }

    @Test
    fun `decoder failures classify as CODEC and parsing failures classify as FORMAT`() {
        val codec = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES",
            cause = null,
        )
        assertEquals(PlaybackErrorClassifier.Kind.CODEC, codec.kind)
        assertEquals("CODEC", codec.code)

        val format = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED",
            cause = null,
        )
        assertEquals(PlaybackErrorClassifier.Kind.FORMAT, format.kind)
        assertEquals("FORMAT", format.code)
    }

    @Test
    fun `unclassified error strips prefix and defaults cleanly when blank`() {
        val drm = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_DRM_SCHEME_UNSUPPORTED",
            cause = null,
        )
        assertEquals(PlaybackErrorClassifier.Kind.OTHER, drm.kind)
        assertEquals("DRM_SCHEME_UNSUPPORTED", drm.code)

        val empty = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "",
            cause = null,
        )
        assertEquals(PlaybackErrorClassifier.Kind.OTHER, empty.kind)
        assertEquals("PLAYBACK_ERROR", empty.code)
    }

    @Test
    fun `kindOf round-trips all known diagnostic codes`() {
        val samples = mapOf(
            "HTTP 404" to PlaybackErrorClassifier.Kind.HTTP,
            "TLS_CERT" to PlaybackErrorClassifier.Kind.TLS_CERT,
            "TLS" to PlaybackErrorClassifier.Kind.TLS,
            "TIMEOUT" to PlaybackErrorClassifier.Kind.TIMEOUT,
            "DNS" to PlaybackErrorClassifier.Kind.DNS,
            "CONN_REFUSED" to PlaybackErrorClassifier.Kind.CONN_REFUSED,
            "UNREACHABLE" to PlaybackErrorClassifier.Kind.UNREACHABLE,
            "CONN_RESET" to PlaybackErrorClassifier.Kind.CONN_RESET,
            "BAD_URL" to PlaybackErrorClassifier.Kind.BAD_URL,
            "CLEARTEXT" to PlaybackErrorClassifier.Kind.CLEARTEXT,
            "NETWORK" to PlaybackErrorClassifier.Kind.NETWORK,
            "CODEC" to PlaybackErrorClassifier.Kind.CODEC,
            "FORMAT" to PlaybackErrorClassifier.Kind.FORMAT,
            "DRM_SCHEME_UNSUPPORTED" to PlaybackErrorClassifier.Kind.OTHER,
        )
        samples.forEach { (code, expected) ->
            assertEquals(code, expected, PlaybackErrorClassifier.kindOf(code))
        }
    }

    @Test
    fun `cyclic cause chain terminates safely`() {
        class SelfCyclicException : IOException("cycle") {
            override val cause: Throwable get() = this
        }
        val result = PlaybackErrorClassifier.classify(
            httpStatusCode = null,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
            cause = SelfCyclicException(),
        )
        assertEquals("NETWORK", result.code)
    }
}
