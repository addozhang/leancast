package io.leancast.domain.cast

import java.util.Locale

/**
 * Rewrites loopback cast media URLs (`127.0.0.1`, `localhost`, `[::1]`, `0.0.0.0`)
 * to the LAN IP of the sender that issued `SetAVTransportURI`.
 *
 * Some mobile video apps run a local HTTP/M3U8 proxy on the phone (e.g. `:7000`)
 * bound to `0.0.0.0`, but mistakenly forward `http://127.0.0.1:7000/...` verbatim
 * over DLNA. Rewriting the authority host to the SOAP caller's LAN IP lets those
 * streams play when the phone proxy accepts LAN connections, and also prevents
 * LAN senders from pointing the TV player at the TV's own loopback services.
 */
object LoopbackUriRewriter {

    private val IPV4_PATTERN = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * Normalizes a remote socket address string (stripping IPv6 brackets, scope IDs,
     * and IPv4-mapped `::ffff:` prefixes) and returns `null` if it is blank or itself
     * a loopback/wildcard address.
     */
    fun normalizeSenderHost(senderHost: String?): String? {
        var host = senderHost?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (host.startsWith('[') && host.endsWith(']') && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        val scopeIdx = host.indexOf('%')
        if (scopeIdx >= 0) {
            host = host.substring(0, scopeIdx)
        }
        if (host.startsWith("::ffff:", ignoreCase = true)) {
            val mapped = host.substring(7)
            if (IPV4_PATTERN.matches(mapped)) {
                host = mapped
            }
        }
        if (host.isEmpty() || isLoopbackOrWildcard(host)) return null
        return host
    }

    /**
     * If [rawUri] is an `http`/`https` URL targeting a loopback/wildcard host and
     * [senderHost] resolves to a non-loopback address, replaces only the authority
     * host with [senderHost], preserving scheme, userinfo, port, path, query
     * (including unescaped characters), and fragment verbatim.
     */
    fun rewrite(rawUri: String?, senderHost: String?): String? {
        val trimmed = rawUri?.trim() ?: return null
        if (trimmed.isEmpty()) return trimmed

        val normalizedSender = normalizeSenderHost(senderHost) ?: return trimmed
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return trimmed
        val scheme = trimmed.substring(0, schemeEnd)
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
            return trimmed
        }

        val authorityStart = schemeEnd + 3
        val authorityEnd = findAuthorityEnd(trimmed, authorityStart)
        if (authorityEnd <= authorityStart) return trimmed

        val authority = trimmed.substring(authorityStart, authorityEnd)
        val atIdx = authority.lastIndexOf('@')
        val hostPortStart = authorityStart + if (atIdx >= 0) atIdx + 1 else 0
        if (hostPortStart >= authorityEnd) return trimmed

        val hostPort = trimmed.substring(hostPortStart, authorityEnd)
        val hostStart: Int
        val hostEnd: Int
        val host: String
        if (hostPort.startsWith('[')) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) return trimmed
            host = hostPort.substring(1, closeBracket)
            hostStart = hostPortStart
            hostEnd = hostPortStart + closeBracket + 1
        } else {
            val colonIdx = hostPort.indexOf(':')
            host = if (colonIdx >= 0) hostPort.substring(0, colonIdx) else hostPort
            if (host.isEmpty()) return trimmed
            hostStart = hostPortStart
            hostEnd = hostPortStart + host.length
        }

        if (!isLoopbackOrWildcard(host)) return trimmed

        val replacement = if (normalizedSender.contains(':')) "[$normalizedSender]" else normalizedSender
        return trimmed.substring(0, hostStart) + replacement + trimmed.substring(hostEnd)
    }

    private fun findAuthorityEnd(uri: String, start: Int): Int {
        for (i in start until uri.length) {
            when (uri[i]) {
                '/', '?', '#' -> return i
            }
        }
        return uri.length
    }

    private fun isLoopbackOrWildcard(rawHost: String): Boolean {
        val h = rawHost.trim().lowercase(Locale.US)
        if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1" || h == "0.0.0.0" || h == "::") {
            return true
        }
        if (h.startsWith("127.")) return true
        if (h.startsWith("::ffff:127.") || h == "::ffff:0.0.0.0") return true
        return false
    }
}
