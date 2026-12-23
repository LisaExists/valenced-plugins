package dev.lisaexists.customvoicemessages

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

internal data class AudioProbeMetadata(
    val durationSecs: Double?,
    val mimeType: String?,
    val isCompatibleOpus: Boolean,
)

internal object AudioTranscoder {
    const val DEFAULT_BITRATE = 32_000
    const val MIN_BITRATE = 16_000
    const val MAX_BITRATE = 96_000

    private const val MIME_OPUS = "audio/opus"
    private const val MIME_OGG = "audio/ogg"
    private const val MAX_DURATION_US = 20L * 60L * 1_000_000L
    private const val MAX_PASSTHROUGH_BYTES = 20L * 1024L * 1024L
    private const val INPUT_PREFIX = "cvm-input-"
    private const val PCM_PREFIX = "cvm-pcm-"
    private const val OUTPUT_PREFIX = "cvm-voice-"
    private const val TEMP_RETENTION_MS = 24L * 60L * 60L * 1_000L
    private const val IDLE_WAIT_US = 2_000L
    private const val PROGRESS_INTERVAL_MS = 100L
    private const val QUEUE_CAPACITY = 16

    fun probeMetadata(context: Context, source: String): AudioProbeMetadata {
        val extractor = MediaExtractor()
        try {
            setExtractorSource(extractor, context, source)
            var durationSecs: Double? = null
            var mimeType: String? = null
            var isMono48kOpus = false

            for (track in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/", ignoreCase = true)) continue
                mimeType = mime
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val us = format.getLong(MediaFormat.KEY_DURATION)
                    if (us > 0L) durationSecs = us.toDouble() / 1_000_000.0
                }
                if (mime.equals(MIME_OPUS, ignoreCase = true)) {
                    val sr = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    } else {
                        0
                    }
                    val ch = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    } else {
                        0
                    }
                    isMono48kOpus = sr == Pcm16MonoResampler.OUTPUT_SAMPLE_RATE && ch == 1
                }
                break
            }

            val size = runCatching { sourceSize(context, source) }.getOrDefault(0L)
            val compatible = isMono48kOpus &&
                size in 1L..MAX_PASSTHROUGH_BYTES &&
                runCatching { hasOggPageHeader(context, source) }.getOrDefault(false)

            return AudioProbeMetadata(
                durationSecs = durationSecs,
                mimeType = mimeType,
                isCompatibleOpus = compatible,
            )
        } finally {
            extractor.release()
        }
    }

    fun prepare(
        context: Context,
        source: String,
        bitrate: Int = DEFAULT_BITRATE,
        isCancelled: () -> Boolean = { false },
        onProgress: (stage: String, progress: Double?) -> Unit = { _, _ -> },
    ): Map<String, Any> {
        require(source.isNotBlank()) { "The selected audio file has no URI." }
        val targetBitrate = bitrate.coerceIn(MIN_BITRATE, MAX_BITRATE)
        cleanStaleFiles(context.cacheDir)

        val token = UUID.randomUUID().toString()
        val stagedInput = File(context.cacheDir, "$INPUT_PREFIX$token.tmp")
        val oggFile = File(context.cacheDir, "$OUTPUT_PREFIX$token.ogg")
        var stagedInputFile: File? = null
        var completed = false

        try {
            checkNotCancelled(isCancelled)
            // ACTION_OPEN_DOCUMENT grants access to the selected URI, not to the whole
            // media library. Copy it into app-private cache first so MediaExtractor
            // and Discord's uploader work reliably without provider dropouts.
            val workingSource = if (Uri.parse(source).scheme.equals("content", ignoreCase = true)) {
                onProgress("Opening audio", 0.01)
                val copiedInput = copyContentUriToCache(context, source, stagedInput, isCancelled, onProgress)
                stagedInputFile = copiedInput
                Uri.fromFile(copiedInput).toString()
            } else {
                source
            }

            checkNotCancelled(isCancelled)
            onProgress("Inspecting audio", 0.04)
            val compatibleSource = inspectCompatibleOggOpus(context, workingSource)

            val metadata: VoiceAudioMetadata
            val preparedUri: String
            val preparedSize: Long

            if (compatibleSource != null) {
                // Already a valid mono 48 kHz Ogg/Opus file: skip re-encoding completely and
                // decode in memory only to compute exact duration and waveform.
                onProgress("Analyzing waveform", 0.08)
                metadata = decodeStreaming(
                    context = context,
                    source = workingSource,
                    onSamples = null,
                    stageLabel = "Analyzing waveform",
                    progressStart = 0.08,
                    progressSpan = 0.88,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                )
                preparedUri = compatibleSource.uri
                preparedSize = compatibleSource.size
            } else {
                onProgress("Converting audio", 0.05)
                metadata = transcodeToOpusOgg(
                    context = context,
                    source = workingSource,
                    outputFile = oggFile,
                    bitrate = targetBitrate,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                )
                require(oggFile.isFile && oggFile.length() > 0L) {
                    "The Opus encoder produced an empty Ogg file."
                }
                preparedUri = Uri.fromFile(oggFile).toString()
                preparedSize = oggFile.length()
                stagedInputFile?.delete()
                stagedInputFile = null
            }

            checkNotCancelled(isCancelled)
            onProgress("Audio ready to send", 1.0)
            completed = true
            return mapOf(
                "uri" to preparedUri,
                "filename" to "voice-message-$token.ogg",
                "mimeType" to MIME_OGG,
                "size" to preparedSize.toDouble(),
                "durationSecs" to metadata.durationSecs,
                "waveform" to metadata.waveform,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            throw IllegalStateException(
                "Could not prepare a genuine voice message from this audio. Check that Android can decode the selected input. Details: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        } finally {
            if (!completed) {
                oggFile.delete()
                stagedInputFile?.delete()
            }
        }
    }

    private fun transcodeToOpusOgg(
        context: Context,
        source: String,
        outputFile: File,
        bitrate: Int,
        isCancelled: () -> Boolean,
        onProgress: (stage: String, progress: Double?) -> Unit,
    ): VoiceAudioMetadata {
        val encoderName = findAndroidOpusEncoder(bitrate)
        var platformError: Exception? = null

        if (encoderName != null) {
            try {
                return runConcurrentPipeline(
                    context = context,
                    source = source,
                    createEncoder = { AndroidOpusSession(outputFile, encoderName, bitrate, isCancelled) },
                    stageLabel = "Converting audio",
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                )
            } catch (cancelled: CancellationException) {
                outputFile.delete()
                throw cancelled
            } catch (error: Exception) {
                outputFile.delete()
                platformError = error
                onProgress("Converting audio", 0.05)
            }
        }

        try {
            return runConcurrentPipeline(
                context = context,
                source = source,
                createEncoder = { SoftwareOpusSink(outputFile, bitrate) },
                stageLabel = "Converting audio",
                isCancelled = isCancelled,
                onProgress = onProgress,
            )
        } catch (cancelled: CancellationException) {
            outputFile.delete()
            throw cancelled
        } catch (softwareError: Exception) {
            platformError?.let(softwareError::addSuppressed)
            throw IllegalStateException(
                "Could not encode this audio as Opus. The Android encoder was unavailable or failed, and the bundled software encoder also failed: ${softwareError.message ?: softwareError.javaClass.simpleName}",
                softwareError,
            )
        }
    }

    /**
     * Runs MediaCodec decoding + resampling on the caller thread while encoding to Opus/Ogg
     * concurrently on a dedicated worker thread using a bounded recycled chunk queue.
     */
    private fun runConcurrentPipeline(
        context: Context,
        source: String,
        createEncoder: () -> OpusStreamSink,
        stageLabel: String,
        isCancelled: () -> Boolean,
        onProgress: (stage: String, progress: Double?) -> Unit,
    ): VoiceAudioMetadata {
        val sink = createEncoder()
        val workQueue = ArrayBlockingQueue<PcmChunk>(QUEUE_CAPACITY)
        val freePool = ArrayBlockingQueue<ShortArray>(QUEUE_CAPACITY + 2)
        val encoderError = AtomicReference<Throwable?>(null)

        val encoderThread = Thread(
            {
                try {
                    while (true) {
                        val chunk = workQueue.poll(50L, TimeUnit.MILLISECONDS)
                        if (chunk == null) {
                            if (isCancelled()) throw CancellationException("Voice message conversion was cancelled.")
                            continue
                        }
                        if (chunk.count < 0) break
                        try {
                            checkNotCancelled(isCancelled)
                            sink.writeSamples(chunk.samples, chunk.count)
                        } finally {
                            freePool.offer(chunk.samples)
                        }
                    }
                    checkNotCancelled(isCancelled)
                    sink.finish()
                } catch (error: Throwable) {
                    encoderError.compareAndSet(null, error)
                } finally {
                    runCatching { sink.close() }
                }
            },
            "cvm-opus-encoder",
        )
        encoderThread.start()

        var decodeError: Throwable? = null
        var metadata: VoiceAudioMetadata? = null
        try {
            metadata = decodeStreaming(
                context = context,
                source = source,
                onSamples = { sourceSamples, count ->
                    encoderError.get()?.let { throw it }
                    checkNotCancelled(isCancelled)
                    val buffer = freePool.poll()?.takeIf { it.size >= count } ?: ShortArray(maxOf(count, Pcm16MonoResampler.CHUNK_SAMPLES))
                    System.arraycopy(sourceSamples, 0, buffer, 0, count)
                    val chunk = PcmChunk(buffer, count)
                    while (!workQueue.offer(chunk, 50L, TimeUnit.MILLISECONDS)) {
                        encoderError.get()?.let { throw it }
                        checkNotCancelled(isCancelled)
                    }
                },
                stageLabel = stageLabel,
                progressStart = 0.05,
                progressSpan = 0.90,
                isCancelled = { isCancelled() || encoderError.get() != null },
                onProgress = onProgress,
            )
        } catch (error: Throwable) {
            decodeError = error
        } finally {
            // Wake the encoder thread cleanly with an EOS sentinel.
            if (decodeError != null) {
                workQueue.clear()
            }
            while (!workQueue.offer(EOS_CHUNK, 50L, TimeUnit.MILLISECONDS)) {
                if (!encoderThread.isAlive) break
                if (decodeError != null) workQueue.clear()
            }
            encoderThread.join()
        }

        val encErr = encoderError.get()
        if (decodeError != null) {
            if (decodeError is CancellationException && encErr != null && encErr !is CancellationException) {
                throw encErr
            }
            throw decodeError
        }
        if (encErr != null) throw encErr

        onProgress("Finalizing audio", 0.98)
        return metadata ?: throw IllegalStateException("Audio decoding produced no metadata.")
    }

    private fun copyContentUriToCache(
        context: Context,
        source: String,
        destination: File,
        isCancelled: () -> Boolean,
        onProgress: (stage: String, progress: Double?) -> Unit,
    ): File {
        val uri = Uri.parse(source)
        val expectedBytes = try {
            queryContentSize(context.contentResolver, uri)
        } catch (_: Exception) {
            0L
        }
        var copiedBytes = 0L
        var lastProgressAt = 0L

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException(
                    "Android could not open the selected audio document. Please select the file again from the system picker.",
                )
            BufferedInputStream(input, 128 * 1024).use { stream ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        checkNotCancelled(isCancelled)
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        copiedBytes += read.toLong()

                        val now = SystemClock.elapsedRealtime()
                        if (now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                            val fraction = if (expectedBytes > 0L) {
                                (copiedBytes.toDouble() / expectedBytes.toDouble()).coerceIn(0.0, 1.0) * 0.04
                            } else {
                                null
                            }
                            onProgress("Opening audio", fraction)
                            lastProgressAt = now
                        }
                    }
                }
            }
            require(copiedBytes > 0L && destination.isFile && destination.length() > 0L) {
                "The selected audio document is empty or could not be read."
            }
            onProgress("Opening audio", if (expectedBytes > 0L) 0.04 else null)
            return destination
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private fun inspectCompatibleOggOpus(context: Context, source: String): CompatibleSource? {
        val inputUri = normalizeLocalUri(source) ?: return null
        val size = sourceSize(context, inputUri)
        if (size !in 1L..MAX_PASSTHROUGH_BYTES || !hasOggPageHeader(context, inputUri)) return null

        val extractor = MediaExtractor()
        try {
            setExtractorSource(extractor, context, inputUri)
            var audioTracks = 0
            var compatible = false
            for (track in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/", ignoreCase = true)) continue
                audioTracks++
                if (audioTracks > 1) return null
                if (!mime.equals(MIME_OPUS, ignoreCase = true)) return null
                if (!format.containsKey(MediaFormat.KEY_SAMPLE_RATE) ||
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE) != Pcm16MonoResampler.OUTPUT_SAMPLE_RATE
                ) return null
                if (!format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ||
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 1
                ) return null
                compatible = true
            }
            return if (compatible) CompatibleSource(inputUri, size) else null
        } finally {
            extractor.release()
        }
    }

    private fun normalizeLocalUri(source: String): String? {
        val parsed = Uri.parse(source)
        return when (parsed.scheme?.lowercase()) {
            "content", "file" -> source
            null -> Uri.fromFile(File(source)).toString()
            else -> null
        }
    }

    private fun sourceSize(context: Context, sourceUri: String): Long {
        val uri = Uri.parse(sourceUri)
        return when (uri.scheme?.lowercase()) {
            "file" -> uri.path?.let(::File)?.length() ?: 0L
            "content" -> {
                val descriptorSize = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                    ?: -1L
                if (descriptorSize > 0L) descriptorSize else queryContentSize(context.contentResolver, uri)
            }
            else -> 0L
        }
    }

    private fun queryContentSize(resolver: ContentResolver, uri: Uri): Long {
        var cursor: Cursor? = null
        try {
            cursor = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (column >= 0 && !cursor.isNull(column)) return cursor.getLong(column)
            }
            return 0L
        } finally {
            cursor?.close()
        }
    }

    private fun hasOggPageHeader(context: Context, sourceUri: String): Boolean {
        val uri = Uri.parse(sourceUri)
        val input = when (uri.scheme?.lowercase()) {
            "file" -> uri.path?.let(::File)?.inputStream()
            "content" -> context.contentResolver.openInputStream(uri)
            else -> null
        } ?: return false
        return BufferedInputStream(input, 16).use { stream ->
            val header = ByteArray(4)
            var read = 0
            while (read < header.size) {
                val amount = stream.read(header, read, header.size - read)
                if (amount < 0) return@use false
                read += amount
            }
            header[0] == 'O'.code.toByte() &&
                header[1] == 'g'.code.toByte() &&
                header[2] == 'g'.code.toByte() &&
                header[3] == 'S'.code.toByte()
        }
    }

    private fun decodeStreaming(
        context: Context,
        source: String,
        onSamples: ((samples: ShortArray, count: Int) -> Unit)?,
        stageLabel: String,
        progressStart: Double,
        progressSpan: Double,
        isCancelled: () -> Boolean,
        onProgress: (stage: String, progress: Double?) -> Unit,
    ): VoiceAudioMetadata {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            setExtractorSource(extractor, context, source)
            var audioTrack = -1
            var audioFormat: MediaFormat? = null
            for (track in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    audioTrack = track
                    audioFormat = format
                    break
                }
            }
            val format = audioFormat
                ?: throw IllegalArgumentException(
                    "Android could not find a decodable audio track in the selected file.",
                )
            require(audioTrack >= 0) {
                "Android could not find a decodable audio track in the selected file."
            }
            val declaredDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).also { declaredDuration ->
                    require(declaredDuration <= MAX_DURATION_US) {
                        "Voice messages cannot exceed 20 minutes of audio."
                    }
                }
            } else {
                0L
            }

            val decoderMime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("The audio track has no MIME type.")
            decoder = MediaCodec.createDecoderByType(decoderMime)
            extractor.selectTrack(audioTrack)
            decoder.configure(format, null, null, 0)
            decoder.start()

            var processor: Pcm16MonoResampler? = null
            var processorConfiguration: PcmOutputConfiguration? = null
            var inputEos = false
            var outputEos = false
            var latestSampleTimeUs = 0L
            var lastProgressAt = 0L
            val info = MediaCodec.BufferInfo()

            while (!outputEos) {
                checkNotCancelled(isCancelled)
                var madeProgress = false

                // Greedily queue all immediately available input buffers without blocking.
                while (!inputEos) {
                    val inputIndex = decoder.dequeueInputBuffer(0L)
                    if (inputIndex < 0) break
                    madeProgress = true
                    val inputBuffer = decoder.getInputBuffer(inputIndex)
                        ?: throw IllegalStateException("The decoder returned no input buffer.")
                    inputBuffer.clear()
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputEos = true
                    } else {
                        val sampleTime = extractor.sampleTime.coerceAtLeast(0L)
                        latestSampleTimeUs = sampleTime
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            sampleSize,
                            sampleTime,
                            extractor.sampleFlags,
                        )
                        extractor.advance()
                    }
                }

                // Greedily drain all immediately available output buffers without blocking.
                while (!outputEos) {
                    val waitUs = if (madeProgress) 0L else IDLE_WAIT_US
                    val outputIndex = decoder.dequeueOutputBuffer(info, waitUs)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            madeProgress = true
                            val config = outputConfiguration(decoder.outputFormat)
                            if (processorConfiguration != null && processorConfiguration != config) {
                                throw IllegalStateException("The decoder changed PCM format mid-stream.")
                            }
                            if (processor == null) {
                                processorConfiguration = config
                                processor = Pcm16MonoResampler(
                                    sourceSampleRate = config.sampleRate,
                                    channelCount = config.channels,
                                    encoding = config.encoding,
                                    onSamples = onSamples,
                                    maxOutputSamples = Pcm16MonoResampler.MAX_OUTPUT_SAMPLES,
                                )
                            }
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                            madeProgress = true
                        }
                        outputIndex >= 0 -> {
                            madeProgress = true
                            if (info.size > 0) {
                                if (processor == null) {
                                    val config = outputConfiguration(decoder.outputFormat)
                                    processorConfiguration = config
                                    processor = Pcm16MonoResampler(
                                        sourceSampleRate = config.sampleRate,
                                        channelCount = config.channels,
                                        encoding = config.encoding,
                                        onSamples = onSamples,
                                        maxOutputSamples = Pcm16MonoResampler.MAX_OUTPUT_SAMPLES,
                                    )
                                }
                                val outputBuffer = decoder.getOutputBuffer(outputIndex)
                                    ?: throw IllegalStateException("The decoder returned no PCM output buffer.")
                                processor!!.consume(outputBuffer, info.offset, info.size)
                            }
                            outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                    val fraction = if (declaredDurationUs > 0L) {
                        (latestSampleTimeUs.toDouble() / declaredDurationUs.toDouble()).coerceIn(0.0, 1.0)
                    } else {
                        null
                    }
                    onProgress(
                        stageLabel,
                        fraction?.let { progressStart + (it * progressSpan) },
                    )
                    lastProgressAt = now
                }
            }

            return (processor ?: throw IllegalArgumentException("The selected file contains no decoded PCM audio.")).finish()
        } finally {
            decoder?.release()
            extractor.release()
        }
    }

    private fun outputConfiguration(format: MediaFormat): PcmOutputConfiguration {
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encodingValue = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val encoding = when (encodingValue) {
            AudioFormat.ENCODING_PCM_8BIT -> PcmEncoding.UNSIGNED_8
            AudioFormat.ENCODING_PCM_16BIT -> PcmEncoding.SIGNED_16
            AudioFormat.ENCODING_PCM_FLOAT -> PcmEncoding.FLOAT_32
            else -> throw IllegalArgumentException("The decoder returned an unsupported PCM encoding ($encodingValue).")
        }
        require(sampleRate > 0) { "The decoder returned an invalid sample rate." }
        require(channels in 1..8) { "The decoder returned an unsupported channel count ($channels)." }
        return PcmOutputConfiguration(sampleRate, channels, encoding)
    }

    private fun findAndroidOpusEncoder(bitrate: Int): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val format = MediaFormat.createAudioFormat(
            MIME_OPUS,
            Pcm16MonoResampler.OUTPUT_SAMPLE_RATE,
            1,
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        return runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).findEncoderForFormat(format)
        }.getOrNull()
    }

    private interface OpusStreamSink : Closeable {
        fun writeSamples(samples: ShortArray, count: Int)
        fun finish()
    }

    private class SoftwareOpusSink(
        outputFile: File,
        bitrate: Int,
    ) : OpusStreamSink {
        private val session = SoftwareOpusSession(outputFile, bitrate)
        override fun writeSamples(samples: ShortArray, count: Int) = session.writeSamples(samples, count)
        override fun finish() = session.finish()
        override fun close() = session.close()
    }

    private class AndroidOpusSession(
        outputFile: File,
        encoderName: String,
        bitrate: Int,
        private val isCancelled: () -> Boolean,
    ) : OpusStreamSink {
        private val encoder: MediaCodec
        private val muxer: MediaMuxer
        private val info = MediaCodec.BufferInfo()
        private var byteBufferScratch = ByteArray(16_384)
        private var inputSamplesQueued = 0L
        private var trackIndex = -1
        private var muxerStarted = false
        private var closed = false

        init {
            val format = MediaFormat.createAudioFormat(
                MIME_OPUS,
                Pcm16MonoResampler.OUTPUT_SAMPLE_RATE,
                1,
            ).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            var createdEncoder: MediaCodec? = null
            var createdMuxer: MediaMuxer? = null
            try {
                createdEncoder = MediaCodec.createByCodecName(encoderName)
                createdMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                createdEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                createdEncoder.start()
                encoder = createdEncoder
                muxer = createdMuxer
            } catch (error: Throwable) {
                runCatching { createdEncoder?.release() }
                runCatching { createdMuxer?.release() }
                throw error
            }
        }

        override fun writeSamples(samples: ShortArray, count: Int) {
            var offset = 0
            while (offset < count) {
                checkNotCancelled(isCancelled)
                val inputIndex = encoder.dequeueInputBuffer(0L)
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex)
                        ?: throw IllegalStateException("The Opus encoder returned no input buffer.")
                    inputBuffer.clear()
                    val maxSamples = inputBuffer.remaining() / 2
                    require(maxSamples >= 1) { "The Opus encoder returned an input buffer too small for a PCM sample." }
                    val take = min(maxSamples, count - offset)
                    val byteCount = take * 2
                    if (byteBufferScratch.size < byteCount) {
                        byteBufferScratch = ByteArray(byteCount)
                    }
                    var outPos = 0
                    for (i in offset until offset + take) {
                        val s = samples[i].toInt()
                        byteBufferScratch[outPos++] = (s and 0xff).toByte()
                        byteBufferScratch[outPos++] = ((s shr 8) and 0xff).toByte()
                    }
                    inputBuffer.put(byteBufferScratch, 0, byteCount)
                    encoder.queueInputBuffer(
                        inputIndex,
                        0,
                        byteCount,
                        inputSamplesQueued * 1_000_000L / Pcm16MonoResampler.OUTPUT_SAMPLE_RATE,
                        0,
                    )
                    inputSamplesQueued += take.toLong()
                    offset += take
                    drainOutput(waitUs = 0L)
                } else {
                    drainOutput(waitUs = IDLE_WAIT_US)
                }
            }
        }

        override fun finish() {
            while (true) {
                checkNotCancelled(isCancelled)
                val inputIndex = encoder.dequeueInputBuffer(IDLE_WAIT_US)
                if (inputIndex >= 0) {
                    encoder.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        inputSamplesQueued * 1_000_000L / Pcm16MonoResampler.OUTPUT_SAMPLE_RATE,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    break
                }
                drainOutput(waitUs = 0L)
            }

            while (!drainOutput(waitUs = IDLE_WAIT_US)) {
                checkNotCancelled(isCancelled)
            }
            check(muxerStarted) { "The Android Opus encoder never produced a muxable Ogg track." }
            muxer.stop()
            muxerStarted = false
        }

        private fun drainOutput(waitUs: Long): Boolean {
            var outputEos = false
            var first = true
            while (!outputEos) {
                val outputIndex = encoder.dequeueOutputBuffer(info, if (first) waitUs else 0L)
                first = false
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("The Opus encoder changed its output format more than once.")
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    outputIndex >= 0 -> {
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                        if (info.size > 0) {
                            check(muxerStarted && trackIndex >= 0) {
                                "The Opus encoder emitted audio before its output format was ready."
                            }
                            val encoded = encoder.getOutputBuffer(outputIndex)
                                ?: throw IllegalStateException("The Opus encoder returned no output buffer.")
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, encoded, info)
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
            return outputEos
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { encoder.release() }
            runCatching { muxer.release() }
        }
    }

    fun cleanupPrepared(context: Context, source: String) {
        val uri = Uri.parse(source)
        if (!uri.scheme.equals("file", ignoreCase = true)) return
        val path = uri.path ?: return
        val root = context.cacheDir.canonicalFile
        val candidate = File(path).canonicalFile
        if (candidate.parentFile == root &&
            (candidate.name.startsWith(OUTPUT_PREFIX) || candidate.name.startsWith(INPUT_PREFIX))
        ) {
            candidate.delete()
        }
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("Voice message conversion was cancelled.")
    }

    private fun setExtractorSource(extractor: MediaExtractor, context: Context, source: String) {
        val uri = Uri.parse(source)
        when (uri.scheme?.lowercase()) {
            "content" -> extractor.setDataSource(context, uri, null)
            "file" -> extractor.setDataSource(uri.path ?: throw IllegalArgumentException("The file URI has no path."))
            "http", "https" -> extractor.setDataSource(source)
            null -> extractor.setDataSource(source)
            else -> throw IllegalArgumentException("Unsupported input URI scheme: ${uri.scheme}")
        }
    }

    private fun cleanStaleFiles(cacheDir: File) {
        val cutoff = System.currentTimeMillis() - TEMP_RETENTION_MS
        cacheDir.listFiles()?.forEach { file ->
            if ((file.name.startsWith(INPUT_PREFIX) || file.name.startsWith(PCM_PREFIX) || file.name.startsWith(OUTPUT_PREFIX)) &&
                file.lastModified() < cutoff
            ) {
                file.delete()
            }
        }
    }

    private class PcmChunk(
        val samples: ShortArray,
        val count: Int,
    )

    private val EOS_CHUNK = PcmChunk(ShortArray(0), -1)

    private data class CompatibleSource(
        val uri: String,
        val size: Long,
    )

    private data class PcmOutputConfiguration(
        val sampleRate: Int,
        val channels: Int,
        val encoding: PcmEncoding,
    )
}
