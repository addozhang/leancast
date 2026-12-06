package io.leancast.domain.cast

/**
 * Pure FLV v1 header inspector for live HTTP-FLV streams whose 9-byte file
 * header omits the audio (0x04) or video (0x01) presence bit even though
 * matching tags immediately follow in the stream body.
 *
 * Media3's `FlvExtractor` trusts the header `flags` byte strictly and calls
 * `endTracks()` immediately after reading the 9-byte header; a stream with
 * `flags=0x01` (common on CN live CDN edge nodes such as Tencent Cloud TLSS /
 * Huya) therefore plays video silently with no error. Inspecting the initial
 * FLV tag headers before handing bytes to the extractor lets us repair missing
 * flag bits only when real audio/video tags are actually present, leaving
 * genuinely video-only or non-FLV streams untouched.
 */
object FlvHeaderPatcher {

    const val HEADER_SIZE: Int = 9
    const val FLAG_VIDEO: Int = 0x01
    const val FLAG_AUDIO: Int = 0x04
    const val FLAG_BOTH: Int = FLAG_VIDEO or FLAG_AUDIO

    const val TAG_TYPE_AUDIO: Int = 8
    const val TAG_TYPE_VIDEO: Int = 9
    const val TAG_TYPE_SCRIPT: Int = 18

    const val MAX_HEADER_OFFSET: Int = 1024
    const val MAX_SNIFF_BYTES: Int = 256 * 1024
    const val MAX_TAGS_TO_SCAN: Int = 32

    private const val PREV_TAG_SIZE_BYTES = 4
    private const val TAG_HEADER_BYTES = 11

    sealed interface Decision {
        /** More stream bytes are needed before deciding whether to patch byte 4. */
        data object NeedMoreData : Decision

        /** Stream is not FLV, already has complete flags, or has no undeclared tracks. */
        data object PassThrough : Decision

        /** Patch byte 4 of the FLV header to [patchedFlags] (original bits preserved). */
        data class Patch(val originalFlags: Int, val patchedFlags: Int) : Decision
    }

    /**
     * Inspects `bytes[0 until length]` from the start of a stream (position 0).
     *
     * Callers buffer bytes lazily starting at offset 0 and invoke this after
     * each read until a terminal decision ([Decision.PassThrough] or
     * [Decision.Patch]) is returned.
     */
    fun inspect(bytes: ByteArray, length: Int, eof: Boolean): Decision {
        if (length <= 0) {
            return if (eof) Decision.PassThrough else Decision.NeedMoreData
        }

        // Fail fast for non-FLV streams as soon as the 4-byte signature is available.
        if (length >= 4 && !hasFlvV1Signature(bytes)) {
            return Decision.PassThrough
        }
        if (length < HEADER_SIZE) {
            return if (eof) Decision.PassThrough else Decision.NeedMoreData
        }
        if (!hasFlvV1Signature(bytes)) {
            return Decision.PassThrough
        }

        val originalFlags = bytes[4].toInt() and 0xFF
        val dataOffset = readUInt32Be(bytes, 5)
        if (dataOffset < HEADER_SIZE || dataOffset > MAX_HEADER_OFFSET) {
            return Decision.PassThrough
        }

        // Already declares both audio and video: nothing to repair.
        if ((originalFlags and FLAG_BOTH) == FLAG_BOTH) {
            return Decision.PassThrough
        }

        var observedFlags = originalFlags and FLAG_BOTH
        var pos = dataOffset.toInt() + PREV_TAG_SIZE_BYTES
        var tagsScanned = 0

        while (tagsScanned < MAX_TAGS_TO_SCAN) {
            if (pos + TAG_HEADER_BYTES > length) {
                if (eof || length >= MAX_SNIFF_BYTES || pos + TAG_HEADER_BYTES > MAX_SNIFF_BYTES) {
                    return finalizeDecision(originalFlags, observedFlags)
                }
                return Decision.NeedMoreData
            }

            val tagType = bytes[pos].toInt() and 0xFF
            if (tagType != TAG_TYPE_AUDIO && tagType != TAG_TYPE_VIDEO && tagType != TAG_TYPE_SCRIPT) {
                // Desynced or non-standard framing; stop scanning safely.
                return finalizeDecision(originalFlags, observedFlags)
            }

            when (tagType) {
                TAG_TYPE_AUDIO -> observedFlags = observedFlags or FLAG_AUDIO
                TAG_TYPE_VIDEO -> observedFlags = observedFlags or FLAG_VIDEO
            }

            // Early exit as soon as both audio and video tracks are confirmed.
            if ((observedFlags and FLAG_BOTH) == FLAG_BOTH) {
                return finalizeDecision(originalFlags, observedFlags)
            }

            val dataSize = readUInt24Be(bytes, pos + 1)
            val nextPos = pos.toLong() + TAG_HEADER_BYTES.toLong() + dataSize.toLong() + PREV_TAG_SIZE_BYTES.toLong()
            if (nextPos > MAX_SNIFF_BYTES.toLong()) {
                return finalizeDecision(originalFlags, observedFlags)
            }
            pos = nextPos.toInt()
            tagsScanned++
        }

        return finalizeDecision(originalFlags, observedFlags)
    }

    private fun finalizeDecision(originalFlags: Int, observedFlags: Int): Decision {
        val patched = originalFlags or observedFlags
        return if (patched != originalFlags) {
            Decision.Patch(originalFlags = originalFlags, patchedFlags = patched)
        } else {
            Decision.PassThrough
        }
    }

    private fun hasFlvV1Signature(bytes: ByteArray): Boolean =
        bytes[0] == 'F'.code.toByte() &&
            bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'V'.code.toByte() &&
            bytes[3] == 1.toByte()

    private fun readUInt24Be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)

    private fun readUInt32Be(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
}
