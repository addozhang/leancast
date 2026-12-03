package io.leancast.domain.upnp

import io.leancast.domain.cast.CastSession
import io.leancast.domain.cast.PlaybackSpeedPolicy
import io.leancast.domain.cast.TransportActions

/**
 * Pure SOAP control dispatcher: maps a parsed [SoapRequest] to an HTTP status +
 * response body, driving the [CastSession]. The Android control server is a thin
 * HTTP shell around this.
 */
class SoapRouter(private val session: CastSession) {

    data class Result(val httpStatus: Int, val body: String)

    @JvmOverloads
    fun route(request: SoapRequest?, senderHost: String? = null): Result {
        if (request == null) return Result(400, SoapResponses.fault(402, "Invalid Args"))
        val (service, action, args) = request
        return when (service) {
            UpnpService.AVT -> routeAvt(action, args, senderHost)
            UpnpService.RCS -> routeRcs(action, args)
            UpnpService.CM -> routeCm(action, args)
        }
    }

    private fun ok(action: String, service: UpnpService) =
        Result(200, SoapResponses.empty(action, service))

    private fun invalidAction() = Result(401, SoapResponses.fault(401, "Invalid Action"))

    private fun routeAvt(action: String, args: Map<String, String>, senderHost: String?): Result = when (action) {
        "SetAVTransportURI" -> {
            session.setUri(args["CurrentURI"], args["CurrentURIMetaData"], senderHost)
            // Many CN senders (e.g. bilibili) never send Play: they set the URI
            // and poll state. Auto-start so they see TRANSITIONING/PLAYING.
            if (session.currentUri != null) session.play()
            ok(action, UpnpService.AVT)
        }
        "Play" -> {
            session.play()
            PlaybackSpeedPolicy.parseExplicitUpnpSpeed(args["Speed"])?.let {
                session.setPlaybackSpeed(it)
            }
            ok(action, UpnpService.AVT)
        }
        "Pause" -> {
            session.pause()
            ok(action, UpnpService.AVT)
        }
        "Stop" -> {
            session.stop()
            ok(action, UpnpService.AVT)
        }
        "Seek" -> {
            val unit = args["Unit"] ?: ""
            val target = args["Target"]
            if (unit == "REL_TIME" && target != null) {
                UpnpTime.parseHmsToMs(target)?.let { session.seekTo(it) }
            }
            ok(action, UpnpService.AVT)
        }
        "GetPositionInfo" -> Result(
            200,
            SoapResponses.getPositionInfo(
                track = if (session.currentUri != null) 1 else 0,
                relTimeMs = session.positionMs(),
                durationMs = session.durationMs(),
                trackMetaData = session.currentMetaData,
                currentUri = session.currentUri,
            ),
        )
        "GetTransportInfo" -> Result(
            200,
            SoapResponses.getTransportInfo(
                state = session.state.name,
                currentSpeed = PlaybackSpeedPolicy.formatUpnpSpeed(session.playbackSpeed),
            ),
        )
        "GetMediaInfo" -> Result(
            200,
            SoapResponses.getMediaInfo(
                nrTracks = if (session.currentUri != null) 1 else 0,
                durationMs = session.durationMs(),
                currentUri = session.currentUri,
                currentUriMetaData = session.currentMetaData,
            ),
        )
        "GetTransportSettings" -> Result(200, SoapResponses.getTransportSettings())
        "GetDeviceCapabilities" -> Result(200, SoapResponses.getDeviceCapabilities())
        "GetCurrentTransportActions" -> Result(
            200,
            SoapResponses.getCurrentTransportActions(
                TransportActions.forState(session.state, session.currentUri != null, session.isLive()),
            ),
        )
        else -> invalidAction()
    }

    private fun routeRcs(action: String, args: Map<String, String>): Result = when (action) {
        "SetVolume" -> {
            if (isMasterChannel(args["Channel"])) {
                args["DesiredVolume"]?.toIntOrNull()?.let { session.setVolume(it) }
            }
            ok(action, UpnpService.RCS)
        }
        "GetVolume" -> Result(200, SoapResponses.getVolume(session.volume))
        "SetMute" -> {
            if (isMasterChannel(args["Channel"])) {
                parseUpnpBoolean(args["DesiredMute"])?.let { session.setMute(it) }
            }
            ok(action, UpnpService.RCS)
        }
        "GetMute" -> Result(200, SoapResponses.getMute(session.muted))
        "ListPresets" -> Result(200, SoapResponses.listPresets())
        "SelectPreset" -> ok(action, UpnpService.RCS)
        "GetVolumeDBRange" -> Result(200, SoapResponses.getVolumeDbRange())
        else -> invalidAction()
    }

    private fun isMasterChannel(channel: String?): Boolean =
        channel.isNullOrBlank() || channel.equals("Master", ignoreCase = true)

    private fun parseUpnpBoolean(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun routeCm(action: String, args: Map<String, String>): Result = when (action) {
        "GetProtocolInfo" -> Result(200, SoapResponses.getProtocolInfo())
        "GetCurrentConnectionIDs" -> Result(200, SoapResponses.getCurrentConnectionIDs())
        "GetCurrentConnectionInfo" -> Result(
            200,
            SoapResponses.getCurrentConnectionInfo(SINK_PROTOCOL_SAMPLE),
        )
        else -> invalidAction()
    }

    private companion object {
        /** Advertised shape of what this renderer accepts; see SoapResponses.getProtocolInfo. */
        const val SINK_PROTOCOL_SAMPLE = "http-get:*:video/mp4:*"
    }
}
