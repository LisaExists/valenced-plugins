package dev.lisaexists.customvoicemessages

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import java.io.Closeable
import java.io.File
import java.util.Arrays
import kotlin.math.min

/**
 * Streaming pure-Java Opus encoder backed by Concentus and [OggOpusWriter].
 *
 * Uses complexity 5 (Opus's mobile speed/quality sweet spot, ~3-4x faster than the default
 * complexity 10) and encodes 20 ms frames directly from streamed PCM chunks with a single
 * frame of lookahead so the final packet receives the exact EOS flag and granule position.
 */
internal class SoftwareOpusSession(
    private val outputFile: File,
    bitrate: Int,
) : Closeable {
    private val encoder = OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_AUDIO).apply {
        setBitrate(bitrate.coerceIn(MIN_BITRATE, MAX_BITRATE))
        setComplexity(COMPLEXITY)
    }
    private val preSkip = encoder.getLookahead().also {
        require(it in 0..0xffff) { "Concentus returned an invalid Opus encoder delay ($it samples)." }
    }
    private val ogg = OggOpusWriter(outputFile).apply {
        writeHeaders(preSkip)
    }

    private val pendingFrame = ShortArray(FRAME_SAMPLES)
    private var pendingCount = 0
    private val opusPacket = ByteArray(MAX_OPUS_PACKET_BYTES)
    private var totalSamples = 0L
    private var framesEncoded = 0L
    private var closed = false

    fun writeSamples(samples: ShortArray, count: Int) {
        var offset = 0
        while (offset < count) {
            if (pendingCount == FRAME_SAMPLES) {
                encodePendingFrame(isLast = false)
                pendingCount = 0
            }
            val take = min(FRAME_SAMPLES - pendingCount, count - offset)
            System.arraycopy(samples, offset, pendingFrame, pendingCount, take)
            pendingCount += take
            totalSamples += take.toLong()
            offset += take
        }
    }

    fun finish() {
        require(totalSamples > 0L && pendingCount > 0) {
            "No decoded audio samples were supplied to the software Opus encoder."
        }
        if (pendingCount < FRAME_SAMPLES) {
            Arrays.fill(pendingFrame, pendingCount, FRAME_SAMPLES, 0.toShort())
        }
        encodePendingFrame(isLast = true)
        pendingCount = 0
        close()
        require(outputFile.isFile && outputFile.length() > 0L) {
            "The software Opus encoder did not produce an Ogg file."
        }
    }

    private fun encodePendingFrame(isLast: Boolean) {
        val packetLength = encoder.encode(
            pendingFrame,
            0,
            FRAME_SAMPLES,
            opusPacket,
            0,
            opusPacket.size,
        )
        check(packetLength in 1..opusPacket.size) {
            "Concentus produced an invalid Opus packet length ($packetLength)."
        }
        framesEncoded += 1L
        val packetGranule = if (isLast) {
            preSkip.toLong() + totalSamples
        } else {
            preSkip.toLong() + framesEncoded * FRAME_SAMPLES
        }
        ogg.writeAudioPacket(opusPacket, packetLength, packetGranule, isLast)
    }

    override fun close() {
        if (closed) return
        closed = true
        ogg.close()
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 1
        private const val MIN_BITRATE = 16_000
        private const val MAX_BITRATE = 96_000
        private const val COMPLEXITY = 5
        private const val FRAME_SAMPLES = SAMPLE_RATE / 50 // 20 ms (960 samples)
        private const val MAX_OPUS_PACKET_BYTES = 1_275
    }
}
