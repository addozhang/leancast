package io.leancast.domain.cast

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class FlvHeaderPatcherTest {

    @Test
    fun `passes through non-FLV streams immediately at 4 bytes`() {
        val mp4Prefix = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte())
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(mp4Prefix, 4, eof = false),
        )

        val hlsPrefix = "#EXTM3U\n".toByteArray()
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(hlsPrefix, 4, eof = false),
        )
    }

    @Test
    fun `passes through normal FLV with both audio and video flags set`() {
        val stream = flvHeader(flags = 0x05)
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(stream, stream.size, eof = false),
        )
    }

    @Test
    fun `patches Huya-style flags 0x01 to 0x05 as soon as audio sequence tag arrives`() {
        val stream = buildFlv(
            flags = 0x01,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_SCRIPT to ByteArray(463),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(49),
                FlvHeaderPatcher.TAG_TYPE_AUDIO to byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(147_000),
            ),
        )

        // Even with only the first 600 bytes (before the 147KB IDR), patcher decides immediately.
        assertEquals(
            FlvHeaderPatcher.Decision.Patch(originalFlags = 0x01, patchedFlags = 0x05),
            FlvHeaderPatcher.inspect(stream, 600, eof = false),
        )
    }

    @Test
    fun `requests more data incrementally until missing track tag header arrives`() {
        val stream = buildFlv(
            flags = 0x01,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_SCRIPT to ByteArray(200),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(50),
                FlvHeaderPatcher.TAG_TYPE_AUDIO to ByteArray(4),
            ),
        )

        // Header only -> need more data
        assertEquals(
            FlvHeaderPatcher.Decision.NeedMoreData,
            FlvHeaderPatcher.inspect(stream, 9, eof = false),
        )
        // Through script tag only -> still need more data
        assertEquals(
            FlvHeaderPatcher.Decision.NeedMoreData,
            FlvHeaderPatcher.inspect(stream, 100, eof = false),
        )
        // Through video tag only -> still need more data
        assertEquals(
            FlvHeaderPatcher.Decision.NeedMoreData,
            FlvHeaderPatcher.inspect(stream, 240, eof = false),
        )
        // Full buffer including audio tag -> Patch!
        assertEquals(
            FlvHeaderPatcher.Decision.Patch(originalFlags = 0x01, patchedFlags = 0x05),
            FlvHeaderPatcher.inspect(stream, stream.size, eof = false),
        )
    }

    @Test
    fun `patches audio tag even when it follows a large video keyframe within sniff window`() {
        val stream = buildFlv(
            flags = 0x01,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_SCRIPT to ByteArray(300),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(120_000),
                FlvHeaderPatcher.TAG_TYPE_AUDIO to ByteArray(4),
            ),
        )

        assertEquals(
            FlvHeaderPatcher.Decision.Patch(originalFlags = 0x01, patchedFlags = 0x05),
            FlvHeaderPatcher.inspect(stream, stream.size, eof = false),
        )
    }

    @Test
    fun `patches missing video flag when audio-only header has video tags`() {
        val stream = buildFlv(
            flags = 0x04,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_AUDIO to ByteArray(4),
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(40),
            ),
        )

        assertEquals(
            FlvHeaderPatcher.Decision.Patch(originalFlags = 0x04, patchedFlags = 0x05),
            FlvHeaderPatcher.inspect(stream, stream.size, eof = false),
        )
    }

    @Test
    fun `leaves genuinely video-only FLV untouched on EOF or tag scan cap`() {
        val shortVideoOnly = buildFlv(
            flags = 0x01,
            tags = List(4) { FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(100) },
        )
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(shortVideoOnly, shortVideoOnly.size, eof = true),
        )

        val longVideoOnly = buildFlv(
            flags = 0x01,
            tags = List(FlvHeaderPatcher.MAX_TAGS_TO_SCAN + 2) {
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(64)
            },
        )
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(longVideoOnly, longVideoOnly.size, eof = false),
        )
    }

    @Test
    fun `stops safely when tag exceeds sniff byte budget`() {
        val hugeFirstTag = buildFlv(
            flags = 0x01,
            tags = listOf(
                FlvHeaderPatcher.TAG_TYPE_VIDEO to ByteArray(FlvHeaderPatcher.MAX_SNIFF_BYTES + 1024),
            ),
        )
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(hugeFirstTag, 64, eof = false),
        )
    }

    @Test
    fun `passes through invalid FLV header offset or corrupt tag framing`() {
        val badOffset = byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 0x01, 0, 0, 0, 5)
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(badOffset, badOffset.size, eof = false),
        )

        val corruptBody = flvHeader(flags = 0x01) + ByteArray(4) + ByteArray(20) { 0x7F }
        assertEquals(
            FlvHeaderPatcher.Decision.PassThrough,
            FlvHeaderPatcher.inspect(corruptBody, corruptBody.size, eof = false),
        )
    }

    private fun flvHeader(flags: Int, dataOffset: Int = 9): ByteArray = byteArrayOf(
        'F'.code.toByte(),
        'L'.code.toByte(),
        'V'.code.toByte(),
        1,
        flags.toByte(),
        ((dataOffset ushr 24) and 0xFF).toByte(),
        ((dataOffset ushr 16) and 0xFF).toByte(),
        ((dataOffset ushr 8) and 0xFF).toByte(),
        (dataOffset and 0xFF).toByte(),
    )

    private fun buildFlv(flags: Int, tags: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(flvHeader(flags))
        // PreviousTagSize0
        out.write(ByteArray(4))
        for ((type, payload) in tags) {
            val size = payload.size
            // Tag header (11 bytes): type(1) + dataSize(3) + ts(4) + streamId(3)
            out.write(type and 0xFF)
            out.write((size ushr 16) and 0xFF)
            out.write((size ushr 8) and 0xFF)
            out.write(size and 0xFF)
            out.write(ByteArray(7))
            out.write(payload)
            // PreviousTagSize = 11 + size
            val prev = 11 + size
            out.write((prev ushr 24) and 0xFF)
            out.write((prev ushr 16) and 0xFF)
            out.write((prev ushr 8) and 0xFF)
            out.write(prev and 0xFF)
        }
        return out.toByteArray()
    }
}
