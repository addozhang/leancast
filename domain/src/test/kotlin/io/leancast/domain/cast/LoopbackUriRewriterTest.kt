package io.leancast.domain.cast

import io.leancast.domain.upnp.SoapRequest
import io.leancast.domain.upnp.SoapRouter
import io.leancast.domain.upnp.UpnpService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LoopbackUriRewriterTest {

    @Test
    fun `rewrites 127_0_0_1 URI to sender LAN IP preserving port path and query`() {
        val rewritten = LoopbackUriRewriter.rewrite(
            rawUri = "http://127.0.0.1:7000/proxy/index.m3u8?url=https://cdn.example.com/a.m3u8&name=电影",
            senderHost = "192.168.1.5",
        )
        assertEquals(
            "http://192.168.1.5:7000/proxy/index.m3u8?url=https://cdn.example.com/a.m3u8&name=电影",
            rewritten,
        )
    }

    @Test
    fun `rewrites localhost ipv6 loopback and 0_0_0_0 hosts`() {
        assertEquals(
            "http://192.168.1.5:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://localhost:7000/v.m3u8", "192.168.1.5"),
        )
        assertEquals(
            "https://192.168.1.5:8443/v.mp4",
            LoopbackUriRewriter.rewrite("https://[::1]:8443/v.mp4", "192.168.1.5"),
        )
        assertEquals(
            "http://192.168.1.5:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://0.0.0.0:7000/v.m3u8", "192.168.1.5"),
        )
        assertEquals(
            "http://192.168.1.5:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://127.0.1.1:7000/v.m3u8", "192.168.1.5"),
        )
    }

    @Test
    fun `preserves userinfo unescaped query chars and fragments`() {
        val raw = "http://u:p@127.0.0.1:7000/p?h={\"Referer\":\"https://x\"}#t=10"
        assertEquals(
            "http://u:p@192.168.1.9:7000/p?h={\"Referer\":\"https://x\"}#t=10",
            LoopbackUriRewriter.rewrite(raw, "192.168.1.9"),
        )
    }

    @Test
    fun `normalizes IPv4-mapped IPv6 and scoped IPv6 sender addresses`() {
        assertEquals(
            "http://192.168.1.5:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://127.0.0.1:7000/v.m3u8", "::ffff:192.168.1.5"),
        )
        assertEquals(
            "http://[fe80::1234]:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://127.0.0.1:7000/v.m3u8", "fe80::1234%wlan0"),
        )
    }

    @Test
    fun `leaves non-loopback URIs and non-http schemes untouched`() {
        assertEquals(
            "https://cdn.example.com:8443/v.m3u8",
            LoopbackUriRewriter.rewrite("https://cdn.example.com:8443/v.m3u8", "192.168.1.5"),
        )
        assertEquals(
            "http://192.168.1.20:8080/v.mp4",
            LoopbackUriRewriter.rewrite("http://192.168.1.20:8080/v.mp4", "192.168.1.5"),
        )
        assertEquals(
            "rtsp://127.0.0.1:554/live",
            LoopbackUriRewriter.rewrite("rtsp://127.0.0.1:554/live", "192.168.1.5"),
        )
    }

    @Test
    fun `does not rewrite when sender itself is null or loopback`() {
        assertEquals(
            "http://127.0.0.1:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://127.0.0.1:7000/v.m3u8", null),
        )
        assertEquals(
            "http://127.0.0.1:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://127.0.0.1:7000/v.m3u8", "127.0.0.1"),
        )
        assertEquals(
            "http://127.0.0.1:7000/v.m3u8",
            LoopbackUriRewriter.rewrite("http://127.0.0.1:7000/v.m3u8", "::1"),
        )
        assertNull(LoopbackUriRewriter.normalizeSenderHost("127.0.0.1"))
    }

    @Test
    fun `SoapRouter passes senderHost to CastSession so loopback CurrentURI is rewritten`() {
        val played = mutableListOf<String>()
        val port = object : PlayerPort {
            override fun prepareAndPlay(uri: String) { played += uri }
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(ms: Long) = Unit
            override fun stop() = Unit
            override fun currentPositionMs() = 0L
            override fun currentDurationMs() = 0L
        }
        val session = CastSession(port)
        val router = SoapRouter(session)

        router.route(
            SoapRequest(
                service = UpnpService.AVT,
                action = "SetAVTransportURI",
                args = mapOf("CurrentURI" to "http://127.0.0.1:7000/live.m3u8"),
            ),
            senderHost = "192.168.1.15",
        )

        assertEquals("http://192.168.1.15:7000/live.m3u8", session.currentUri)
        assertEquals("192.168.1.15", session.currentSenderHost)
        assertEquals(listOf("http://192.168.1.15:7000/live.m3u8"), played)
    }
}
