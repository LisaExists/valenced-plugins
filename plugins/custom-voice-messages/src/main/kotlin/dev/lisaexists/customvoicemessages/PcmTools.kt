package dev.lisaexists.customvoicemessages

import android.util.Base64
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class PcmEncoding {
    UNSIGNED_8,
    SIGNED_16,
    FLOAT_32,
}

internal data class VoiceAudioMetadata(
    val sampleCount: Long,
    val durationSecs: Double,
    val waveform: String,
)

/**
 * Converts decoded interleaved PCM into mono 48 kHz signed 16-bit PCM while collecting
 * a waveform from the emitted samples.
 *
 * Streams chunks directly to [onSamples] in memory (or runs waveform-only when [onSamples]
 * is null) to avoid intermediate PCM disk I/O, and uses pure integer fast paths when the
 * decoder already outputs 48 kHz signed 16-bit PCM.
 */
internal class Pcm16MonoResampler(
    private val sourceSampleRate: Int,
    private val channelCount: Int,
    private val encoding: PcmEncoding,
    private val onSamples: ((samples: ShortArray, count: Int) -> Unit)?,
    private val maxOutputSamples: Long,
) {
    private val bytesPerSample = when (encoding) {
        PcmEncoding.UNSIGNED_8 -> 1
        PcmEncoding.SIGNED_16 -> 2
        PcmEncoding.FLOAT_32 -> 4
    }
    private val frameBytes = bytesPerSample * channelCount
    private val sourceStep = sourceSampleRate.toDouble() / OUTPUT_SAMPLE_RATE
    private val isDirect48kPcm16 = sourceSampleRate == OUTPUT_SAMPLE_RATE && encoding == PcmEncoding.SIGNED_16
    private val waveform = WaveformCollector()

    private var byteScratch = ByteArray(32 * 1024)
    private val chunkBuffer = if (onSamples != null) ShortArray(CHUNK_SAMPLES) else null
    private var chunkCount = 0

    private var sourceFramesSeen = 0L
    private var hasPreviousSample = false
    private var previousSample = 0f
    private var nextOutputPosition = 0.0
    private var outputSamples = 0L
    private var finished = false

    init {
        require(sourceSampleRate > 0) { "The decoder reported an invalid sample rate." }
        require(channelCount in 1..8) { "The decoder reported an unsupported channel count: $channelCount." }
        require(sourceStep.isFinite() && sourceStep > 0.0) { "The audio resampling ratio is invalid." }
    }

    fun consume(buffer: ByteBuffer, offset: Int, size: Int) {
        check(!finished) { "PCM processing has already finished." }
        require(offset >= 0 && size >= 0 && offset + size <= buffer.capacity()) {
            "The decoder returned an invalid PCM buffer range."
        }
        if (size == 0) return
        require(size % frameBytes == 0) {
            "The decoder returned a partial PCM frame; this format cannot be converted safely."
        }

        if (byteScratch.size < size) {
            byteScratch = ByteArray(size)
        }
        val slice = buffer.duplicate()
        slice.position(offset)
        slice.limit(offset + size)
        slice.get(byteScratch, 0, size)

        if (isDirect48kPcm16) {
            consumeDirect48kPcm16(byteScratch, size)
        } else {
            consumeResampled(byteScratch, size)
        }
    }

    private fun consumeDirect48kPcm16(bytes: ByteArray, size: Int) {
        var pos = 0
        when (channelCount) {
            1 -> {
                while (pos < size) {
                    val sample = ((bytes[pos + 1].toInt()) shl 8) or (bytes[pos].toInt() and 0xff)
                    emitPcm16(sample)
                    pos += 2
                }
            }
            2 -> {
                while (pos < size) {
                    val left = ((bytes[pos + 1].toInt()) shl 8) or (bytes[pos].toInt() and 0xff)
                    val right = ((bytes[pos + 3].toInt()) shl 8) or (bytes[pos + 2].toInt() and 0xff)
                    emitPcm16((left + right) shr 1)
                    pos += 4
                }
            }
            else -> {
                val channels = channelCount
                while (pos < size) {
                    var sum = 0
                    for (c in 0 until channels) {
                        val s = ((bytes[pos + 1].toInt()) shl 8) or (bytes[pos].toInt() and 0xff)
                        sum += s
                        pos += 2
                    }
                    emitPcm16(sum / channels)
                }
            }
        }
    }

    private fun consumeResampled(bytes: ByteArray, size: Int) {
        val channels = channelCount
        val invChannels = 1f / channels
        var pos = 0

        while (pos < size) {
            var channelSum = 0f
            when (encoding) {
                PcmEncoding.SIGNED_16 -> {
                    for (c in 0 until channels) {
                        val s = ((bytes[pos + 1].toInt()) shl 8) or (bytes[pos].toInt() and 0xff)
                        channelSum += s * INV_32768
                        pos += 2
                    }
                }
                PcmEncoding.UNSIGNED_8 -> {
                    for (c in 0 until channels) {
                        channelSum += ((bytes[pos].toInt() and 0xff) - 128) * INV_128
                        pos += 1
                    }
                }
                PcmEncoding.FLOAT_32 -> {
                    for (c in 0 until channels) {
                        val bits = (bytes[pos].toInt() and 0xff) or
                            ((bytes[pos + 1].toInt() and 0xff) shl 8) or
                            ((bytes[pos + 2].toInt() and 0xff) shl 16) or
                            ((bytes[pos + 3].toInt() and 0xff) shl 24)
                        val f = java.lang.Float.intBitsToFloat(bits)
                        channelSum += if (f > 1f) 1f else if (f < -1f) -1f else f
                        pos += 4
                    }
                }
            }

            var mono = channelSum * invChannels
            if (mono > 1f) mono = 1f else if (mono < -1f) mono = -1f

            if (!hasPreviousSample) {
                hasPreviousSample = true
                previousSample = mono
                sourceFramesSeen = 1L
                nextOutputPosition = sourceStep
                emitFloat(mono)
                continue
            }

            val currentPosition = sourceFramesSeen.toDouble()
            val prev = previousSample
            val delta = mono - prev
            while (nextOutputPosition <= currentPosition) {
                val fraction = (nextOutputPosition - (currentPosition - 1.0)).toFloat()
                emitFloat(prev + delta * fraction)
                nextOutputPosition += sourceStep
            }

            previousSample = mono
            sourceFramesSeen++
        }
    }

    fun finish(): VoiceAudioMetadata {
        check(!finished) { "PCM processing has already finished." }
        if (!isDirect48kPcm16 && hasPreviousSample) {
            // Preserve the input duration when the final output-sample instant lies in the
            // final source frame's interval rather than exactly on a decoded sample.
            while (nextOutputPosition < sourceFramesSeen.toDouble()) {
                emitFloat(previousSample)
                nextOutputPosition += sourceStep
            }
        }
        finished = true
        check(outputSamples > 0L) { "The selected file contains no decodable audio samples." }
        flushChunk()
        return VoiceAudioMetadata(
            sampleCount = outputSamples,
            durationSecs = outputSamples.toDouble() / OUTPUT_SAMPLE_RATE,
            waveform = waveform.finish(),
        )
    }

    private fun emitFloat(sample: Float) {
        val bounded = if (sample > 1f) 1f else if (sample < -1f) -1f else sample
        val scaled = (bounded * 32767f).toInt()
        val pcm = when {
            scaled > Short.MAX_VALUE.toInt() -> Short.MAX_VALUE.toInt()
            scaled < Short.MIN_VALUE.toInt() -> Short.MIN_VALUE.toInt()
            else -> scaled
        }
        emitPcm16(pcm)
    }

    private fun emitPcm16(pcm: Int) {
        if (outputSamples >= maxOutputSamples) {
            throw IllegalArgumentException("Voice messages cannot exceed 20 minutes of audio.")
        }
        waveform.addPcm16(pcm)
        val buffer = chunkBuffer
        if (buffer != null) {
            buffer[chunkCount++] = pcm.toShort()
            if (chunkCount == buffer.size) flushChunk()
        }
        outputSamples++
    }

    private fun flushChunk() {
        val count = chunkCount
        if (count == 0) return
        val buffer = chunkBuffer ?: return
        chunkCount = 0
        onSamples?.invoke(buffer, count)
    }

    companion object {
        const val OUTPUT_SAMPLE_RATE = 48_000
        const val MAX_DURATION_SECONDS = 20 * 60
        const val MAX_OUTPUT_SAMPLES = OUTPUT_SAMPLE_RATE.toLong() * MAX_DURATION_SECONDS
        const val CHUNK_SAMPLES = 4_096

        private const val INV_32768 = 1f / 32768f
        private const val INV_128 = 1f / 128f
    }
}

/**
 * Samples peak amplitude in 100 ms windows using integer PCM magnitudes, then downsamples
 * to no more than 256 points for Discord's voice message waveform payload.
 */
internal class WaveformCollector(
    private val samplesPerWindow: Int = 4_800,
    private val maxPoints: Int = 256,
) {
    private val peaks = ArrayList<Int>(256)
    private var samplesInWindow = 0
    private var windowPeak = 0
    private var finished = false

    fun addPcm16(sample: Int) {
        val magnitude = if (sample < 0) -sample else sample
        if (magnitude > windowPeak) windowPeak = magnitude
        samplesInWindow++
        if (samplesInWindow == samplesPerWindow) {
            peaks.add(windowPeak)
            samplesInWindow = 0
            windowPeak = 0
        }
    }

    fun finish(): String {
        check(!finished) { "Waveform collection has already finished." }
        finished = true
        if (samplesInWindow > 0) peaks.add(windowPeak)
        require(peaks.isNotEmpty()) { "Cannot make a waveform from empty audio." }

        val peakCount = peaks.size
        val outputSize = min(peakCount, maxPoints)
        val downsampled = IntArray(outputSize)
        var maximum = 0

        if (peakCount <= maxPoints) {
            for (i in 0 until peakCount) {
                val p = peaks[i]
                downsampled[i] = p
                if (p > maximum) maximum = p
            }
        } else {
            for (point in 0 until maxPoints) {
                val start = (point.toLong() * peakCount / maxPoints).toInt()
                val end = max(start + 1, ((point + 1L) * peakCount / maxPoints).toInt())
                    .coerceAtMost(peakCount)
                var bucketPeak = 0
                for (i in start until end) {
                    val p = peaks[i]
                    if (p > bucketPeak) bucketPeak = p
                }
                downsampled[point] = bucketPeak
                if (bucketPeak > maximum) maximum = bucketPeak
            }
        }

        val bytes = ByteArray(outputSize) { index ->
            val scaled = if (maximum <= 0) 0 else (downsampled[index].toFloat() / maximum * 255f).roundToInt()
            min(255, max(0, scaled)).toByte()
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }
}
