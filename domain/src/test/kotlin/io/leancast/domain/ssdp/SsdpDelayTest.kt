package io.leancast.domain.ssdp

import kotlin.random.Random
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec: ssdp-discovery — Requirement: Respect MX response delay bound. */
class SsdpDelayTest {

    private val responder = SsdpResponder(
        SsdpIdentity("uuid:x", "http://x/", "srv"),
        clockMs = { 0L },
    )

    private fun samples(mx: Int?, count: Int = 2_000): List<Long> =
        (0 until count).map { responder.responseDelayMs(mxSeconds = mx, random = Random(it)) }

    @Test
    fun `delays for MX=0 are immediate`() {
        val delays = samples(0, count = 50)
        assertTrue(delays.all { it == 0L })
    }

    @Test
    fun `delays for MX=2 and MX=10 stay within 0 to 1000 ms fast cap`() {
        val delays2 = samples(2)
        assertTrue(delays2.all { it in 0..1_000 })
        assertTrue("expected variety", delays2.distinct().size > 10)

        val delays10 = samples(10)
        assertTrue(delays10.all { it in 0..1_000 })
        assertTrue("cap should be reachable in distribution", delays10.any { it > 900 })
    }

    @Test
    fun `missing MX defaults to 1 second bound`() {
        val delays = samples(null)
        assertTrue(delays.all { it in 0..1_000 })
        assertTrue("default bound should be reachable", delays.any { it > 900 })
    }
}
