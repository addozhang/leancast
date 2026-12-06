package io.leancast.app

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.leancast.domain.cast.FlvHeaderPatcher

/**
 * [DataSource] decorator for progressive streams that repairs FLV v1 headers
 * missing the audio (0x04) or video (0x01) flag bit when corresponding tags
 * actually appear at the start of the stream (see [FlvHeaderPatcher]).
 *
 * Non-FLV streams, normal FLV streams (`flags=0x05`), and range requests at
 * `position > 0` pass through untouched with zero buffering overhead beyond
 * the initial read.
 */
class FlvHeaderPatchingDataSource(
    private val upstream: DataSource,
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            FlvHeaderPatchingDataSource(upstreamFactory.createDataSource())
    }

    private val stream = FlvPatchingReader(
        readUpstream = { buf, off, len -> upstream.read(buf, off, len) },
        onPatched = { orig, patched, sniffedBytes ->
            Log.i(
                TAG,
                "patched FLV header flags 0x${orig.toString(16).padStart(2, '0')} -> " +
                    "0x${patched.toString(16).padStart(2, '0')} " +
                    "(sniffed=${sniffedBytes}B) uri=${upstream.uri}",
            )
        },
    )

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val length = upstream.open(dataSpec)
        stream.reset(position = dataSpec.position)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        stream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        stream.clear()
        upstream.close()
    }

    companion object {
        private const val TAG = "LeanCastPlayer"
    }
}

/**
 * Stateful prefix sniffer/drainer backing [FlvHeaderPatchingDataSource];
 * decoupled from Android's `DataSpec`/`Uri` so JVM unit tests can exercise
 * arbitrary chunk sizes, buffer growth, and EOF boundaries directly.
 */
internal class FlvPatchingReader(
    private val readUpstream: (ByteArray, Int, Int) -> Int,
    private val onPatched: (originalFlags: Int, patchedFlags: Int, sniffedBytes: Int) -> Unit = { _, _, _ -> },
) {
    private var passthrough = true
    private var prefix: ByteArray? = null
    private var prefixLen = 0
    private var prefixPos = 0

    fun reset(position: Long) {
        clearPrefix()
        passthrough = position != 0L
    }

    fun clear() {
        clearPrefix()
        passthrough = true
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (prefixPos < prefixLen) {
            return drainPrefix(buffer, offset, length)
        }
        if (passthrough) {
            return readUpstream(buffer, offset, length)
        }
        sniffAndPreparePrefix()
        return if (prefixPos < prefixLen) {
            drainPrefix(buffer, offset, length)
        } else {
            C.RESULT_END_OF_INPUT
        }
    }

    private fun sniffAndPreparePrefix() {
        var buf = ByteArray(INITIAL_SNIFF_CAPACITY)
        var total = 0
        var eof = false

        while (true) {
            val remainingCap = (FlvHeaderPatcher.MAX_SNIFF_BYTES - total).coerceAtLeast(0)
            if (remainingCap == 0) break
            if (total == buf.size) {
                val nextSize = (buf.size * 2).coerceAtMost(FlvHeaderPatcher.MAX_SNIFF_BYTES)
                buf = buf.copyOf(nextSize)
            }
            val toRead = minOf(buf.size - total, READ_CHUNK_BYTES, remainingCap)
            val n = readUpstream(buf, total, toRead)
            if (n == C.RESULT_END_OF_INPUT) {
                eof = true
            } else if (n > 0) {
                total += n
            }

            when (val decision = FlvHeaderPatcher.inspect(buf, total, eof)) {
                FlvHeaderPatcher.Decision.NeedMoreData -> {
                    if (eof) break
                }
                FlvHeaderPatcher.Decision.PassThrough -> break
                is FlvHeaderPatcher.Decision.Patch -> {
                    buf[4] = decision.patchedFlags.toByte()
                    onPatched(decision.originalFlags, decision.patchedFlags, total)
                    break
                }
            }
        }

        passthrough = true
        if (total > 0) {
            prefix = buf
            prefixLen = total
            prefixPos = 0
        }
    }

    private fun drainPrefix(target: ByteArray, offset: Int, length: Int): Int {
        val src = prefix ?: return C.RESULT_END_OF_INPUT
        val count = minOf(length, prefixLen - prefixPos)
        System.arraycopy(src, prefixPos, target, offset, count)
        prefixPos += count
        if (prefixPos >= prefixLen) {
            clearPrefix()
        }
        return count
    }

    private fun clearPrefix() {
        prefix = null
        prefixLen = 0
        prefixPos = 0
    }

    companion object {
        private const val INITIAL_SNIFF_CAPACITY = 2048
        private const val READ_CHUNK_BYTES = 2048
    }
}
