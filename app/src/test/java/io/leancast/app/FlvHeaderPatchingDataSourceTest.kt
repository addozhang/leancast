package io.leancast.app

import androidx.media3.common.C
import io.leancast.domain.cast.FlvHeaderPatcher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class FlvHeaderPatchingDataSourceTest {

    @Test
    fun `repairs byte 4 and preserves every other byte across small reads`() {
        val raw = buildFlv(
            flags = 0x01,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_SCRIPT to ByteArray(460) { (it % 251).toByte() },
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(50) { (it % 199).toByte() },
                FlvHeaderPatcher.TAG_TYPE_AUDIO to byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(8192) { ((it * 7) % 256).toByte() },
            ),
        )
        var patchedEvent: Triple<Int, Int, Int>? = null
        val out = readAll(raw, position = 0L, upstreamChunk = 137, callerChunk = 257) { o, p, n ->
            patchedEvent = Triple(o, p, n)
        }

        val expected = raw.copyOf().also { it[4] = 0x05 }
        assertArrayEquals(expected, out)
        assertEquals(0x01, patchedEvent?.first)
        assertEquals(0x05, patchedEvent?.second)
    }

    @Test
    fun `grows sniff buffer cleanly when audio tag follows a large video keyframe`() {
        val raw = buildFlv(
            flags = 0x01,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_SCRIPT to ByteArray(300) { 0x11 },
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(10_000) { (it % 256).toByte() },
                FlvHeaderPatcher.TAG_TYPE_AUDIO to byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(4096) { 0x22 },
            ),
        )
        val out = readAll(raw, position = 0L, upstreamChunk = 1024, callerChunk = 500)
        val expected = raw.copyOf().also { it[4] = 0x05 }
        assertArrayEquals(expected, out)
    }

    @Test
    fun `does not alter non-FLV streams`() {
        val raw = ByteArray(4096) { ((it * 13 + 5) % 256).toByte() }
        var patched = false
        val out = readAll(raw, position = 0L, upstreamChunk = 512, callerChunk = 1024) { _, _, _ ->
            patched = true
        }
        assertArrayEquals(raw, out)
        assertEquals(false, patched)
    }

    @Test
    fun `passes through untouched when opened at nonzero position`() {
        val raw = buildFlv(
            flags = 0x01,
            tags = listOf(FlvHeaderPatcher.TAG_TYPE_AUDIO to ByteArray(4)),
        )
        val out = readAll(raw, position = 9L, upstreamChunk = 64, callerChunk = 64)
        assertArrayEquals(raw.copyOfRange(9, raw.size), out)
    }

    @Test
    fun `handles empty stream cleanly`() {
        val out = readAll(ByteArray(0), position = 0L, upstreamChunk = 64, callerChunk = 64)
        assertEquals(0, out.size)
    }

    private fun readAll(
        raw: ByteArray,
        position: Long,
        upstreamChunk: Int,
        callerChunk: Int,
        onPatched: (Int, Int, Int) -> Unit = { _, _, _ -> },
    ): ByteArray {
        var pos = position.toInt().coerceAtMost(raw.size)
        val reader = FlvPatchingReader(
            readUpstream = { buf, off, len ->
                if (pos >= raw.size) {
                    C.RESULT_END_OF_INPUT
                } else {
                    val n = minOf(len, upstreamChunk, raw.size - pos)
                    System.arraycopy(raw, pos, buf, off, n)
                    pos += n
                    n
                }
            },
            onPatched = onPatched,
        )
        reader.reset(position)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(callerChunk)
        while (true) {
            val n = reader.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        reader.clear()
        return out.toByteArray()
    }

    private fun buildFlv(flags: Int, tags: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, flags.toByte(), 0, 0, 0, 9))
        out.write(ByteArray(4))
        for ((type, payload) in tags) {
            val size = payload.size
            out.write(type and 0xFF)
            out.write((size ushr 16) and 0xFF)
            out.write((size ushr 8) and 0xFF)
            out.write(size and 0xFF)
            out.write(ByteArray(7))
            out.write(payload)
            val prev = 11 + size
            out.write((prev ushr 24) and 0xFF)
            out.write((prev ushr 16) and 0xFF)
            out.write((prev ushr 8) and 0xFF)
            out.write(prev and 0xFF)
        }
        return out.toByteArray()
    }
}
