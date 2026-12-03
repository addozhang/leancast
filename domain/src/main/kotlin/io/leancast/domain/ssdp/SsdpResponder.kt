package io.leancast.domain.ssdp

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

/** One advertised (or searchable) target of the device. */
enum class SsdpTarget(val nt: String) {
    ROOT("upnp:rootdevice"),
    DEVICE("urn:schemas-upnp-org:device:MediaRenderer:1"),
    AVT("urn:schemas-upnp-org:service:AVTransport:1"),
    RCS("urn:schemas-upnp-org:service:RenderingControl:1"),
    CM("urn:schemas-upnp-org:service:ConnectionManager:1"),
    ;

    val usn: (String) -> String = { uuid -> "$uuid::$nt" }
}

/**
 * Pure SSDP message factory: search responses, aliveness notifications,
 * departure notifications, and MX-bounded response delays.
 */
class SsdpResponder(
    private val identity: SsdpIdentity,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val locationProvider: () -> String? = { identity.location },
) {

    /**
     * Resolves the current absolute device description URL, returning `null`
     * when the device has no valid LAN IPv4 address yet (e.g. right after boot
     * before Wi-Fi/DHCP completes) so callers never advertise `0.0.0.0`.
     */
    private fun activeLocation(): String? =
        locationProvider()?.trim()?.takeIf { it.isNotEmpty() && !it.contains("://0.0.0.0") }

    /** All search responses owed for an inbound M-SEARCH (empty when unsupported or offline). */
    fun responsesFor(search: SsdpInbound.MSearch): List<ByteArray> {
        val loc = activeLocation() ?: return emptyList()
        val st = search.st.trim()
        // A UDN-targeted search must be answered with the UDN itself as ST and
        // USN; senders that cached our identity look us up exactly this way.
        if (st.startsWith("uuid:", ignoreCase = true)) {
            if (!st.equals(identity.uuid, ignoreCase = true)) return emptyList()
            return listOf(renderUuidResponse(loc))
        }
        if (st.equals("ssdp:all", ignoreCase = true)) {
            // UPnP 1.0 §1.3.2: ssdp:all includes rootdevice, bare device UDN,
            // device type, and every advertised service type (6 messages).
            return listOf(
                renderResponse(SsdpTarget.ROOT, loc),
                renderUuidResponse(loc),
            ) + SsdpTarget.entries.filter { it != SsdpTarget.ROOT }.map { renderResponse(it, loc) }
        }
        return SsdpTarget.entries
            .filter { it.nt.equals(st, ignoreCase = true) }
            .map { renderResponse(it, loc) }
    }

    /** UPnP 1.0 §1.2.2 aliveness set: rootdevice + bare UDN + device type + 3 services. */
    fun aliveMessages(): List<ByteArray> {
        val loc = activeLocation() ?: return emptyList()
        return listOf(
            renderAlive(SsdpTarget.ROOT.nt, SsdpTarget.ROOT.usn(identity.uuid), loc),
            renderAlive(identity.uuid, identity.uuid, loc),
        ) + SsdpTarget.entries
            .filter { it != SsdpTarget.ROOT }
            .map { renderAlive(it.nt, it.usn(identity.uuid), loc) }
    }

    /** UPnP 1.0 §1.2.3 departure set mirroring [aliveMessages]. */
    fun byebyeMessages(): List<ByteArray> =
        listOf(
            renderByebye(SsdpTarget.ROOT.nt, SsdpTarget.ROOT.usn(identity.uuid)),
            renderByebye(identity.uuid, identity.uuid),
        ) + SsdpTarget.entries
            .filter { it != SsdpTarget.ROOT }
            .map { renderByebye(it.nt, it.usn(identity.uuid)) }

    /**
     * Uniform delay in `[0, min(MX, 1)]` seconds (always strictly within UPnP's
     * `[0, MX]` requirement while keeping responses fast enough for short-window
     * mobile scanners); missing/unparseable MX defaults to 1 s.
     */
    fun responseDelayMs(mxSeconds: Int?, random: Random = Random.Default): Long {
        val boundSeconds = (mxSeconds ?: 1).coerceIn(0, MAX_MX_SECONDS)
        if (boundSeconds == 0) return 0L
        return random.nextInt(boundSeconds * 1000 + 1).toLong()
    }

    private fun renderUuidResponse(location: String): ByteArray =
        renderResponse(SsdpTarget.ROOT, location, stOverride = identity.uuid, usnOverride = identity.uuid)

    private fun renderResponse(
        target: SsdpTarget,
        location: String,
        stOverride: String? = null,
        usnOverride: String? = null,
    ): ByteArray = buildString {
        append("HTTP/1.1 200 OK\r\n")
        append("CACHE-CONTROL: max-age=${identity.maxAgeSeconds}\r\n")
        append("DATE: ${rfc1123()}\r\n")
        append("EXT:\r\n")
        append("LOCATION: $location\r\n")
        append("SERVER: ${identity.serverToken}\r\n")
        append("ST: ${stOverride ?: target.nt}\r\n")
        append("USN: ${usnOverride ?: target.usn(identity.uuid)}\r\n")
        append("\r\n")
    }.toByteArray(Charsets.US_ASCII)

    private fun renderAlive(nt: String, usn: String, location: String): ByteArray = buildString {
        append("NOTIFY * HTTP/1.1\r\n")
        append("HOST: $SSDP_HOST\r\n")
        append("CACHE-CONTROL: max-age=${identity.maxAgeSeconds}\r\n")
        append("LOCATION: $location\r\n")
        append("NT: $nt\r\n")
        append("NTS: ssdp:alive\r\n")
        append("SERVER: ${identity.serverToken}\r\n")
        append("USN: $usn\r\n")
        append("\r\n")
    }.toByteArray(Charsets.US_ASCII)

    private fun renderByebye(nt: String, usn: String): ByteArray = buildString {
        append("NOTIFY * HTTP/1.1\r\n")
        append("HOST: $SSDP_HOST\r\n")
        append("NT: $nt\r\n")
        append("NTS: ssdp:byebye\r\n")
        append("USN: $usn\r\n")
        append("\r\n")
    }.toByteArray(Charsets.US_ASCII)

    private fun rfc1123(): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(clockMs()))

    companion object {
        const val SSDP_HOST = "239.255.255.250:1900"
        const val SSDP_PORT = 1900
        const val MAX_MX_SECONDS = 1
    }
}
