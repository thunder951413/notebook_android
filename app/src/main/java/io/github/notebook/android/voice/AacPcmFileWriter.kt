package io.github.notebook.android.voice

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Encodes 16 kHz mono 16-bit PCM frames directly into an `.m4a` (AAC-LC / MP4) file
 * so a single hardware [android.media.AudioRecord] stream simultaneously powers:
 * 1) Real-time acoustic waveform & VAD
 * 2) Low-latency 3.2 KB/100ms PCM IPC streaming to `SherpaVoiceEngineService`
 * 3) Persistent `.m4a` audio attachment storage on the note.
 */
internal class AacPcmFileWriter(
    private val outputFile: File,
    private val sampleRate: Int = VoiceServiceProtocol.SAMPLE_RATE,
) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var totalSamplesWritten: Long = 0L
    private var closed: Boolean = false
    private val bufferInfo = MediaCodec.BufferInfo()

    val isActive: Boolean
        get() = codec != null && !closed

    fun start(): Boolean {
        return runCatching {
            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) outputFile.delete()

            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                1,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            codec = encoder
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            true
        }.onFailure {
            releaseQuietly()
        }.getOrDefault(false)
    }

    fun writePcm(samples: ShortArray) {
        val encoder = codec ?: return
        if (closed || samples.isEmpty()) return
        runCatching {
            val pcmBytes = ByteArray(samples.size * 2)
            ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
            var offset = 0
            while (offset < pcmBytes.size) {
                val inputIndex = encoder.dequeueInputBuffer(10_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex) ?: break
                    inputBuffer.clear()
                    val toWrite = minOf(inputBuffer.remaining(), pcmBytes.size - offset)
                    inputBuffer.put(pcmBytes, offset, toWrite)
                    val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                    encoder.queueInputBuffer(inputIndex, 0, toWrite, ptsUs, 0)
                    totalSamplesWritten += (toWrite / 2)
                    offset += toWrite
                }
                drainOutput(endOfStream = false)
                if (inputIndex < 0) break
            }
            drainOutput(endOfStream = false)
        }
    }

    /**
     * Flushes the AAC encoder & MP4 muxer and returns `true` if a valid `.m4a`
     * recording (>= 300 ms) was written to [outputFile].
     */
    fun finish(): Boolean {
        if (closed) return false
        closed = true
        val encoder = codec
        if (encoder == null) {
            releaseQuietly()
            outputFile.delete()
            return false
        }
        val ok = runCatching {
            val inputIndex = encoder.dequeueInputBuffer(20_000L)
            if (inputIndex >= 0) {
                val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRate
                encoder.queueInputBuffer(
                    inputIndex,
                    0,
                    0,
                    ptsUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                )
            }
            drainOutput(endOfStream = true)
            muxerStarted && totalSamplesWritten >= (sampleRate * 3 / 10)
        }.getOrDefault(false)

        releaseQuietly()
        val valid = ok && outputFile.isFile && outputFile.length() > 128L
        if (!valid) outputFile.delete()
        return valid
    }

    fun discard() {
        closed = true
        releaseQuietly()
        runCatching { outputFile.delete() }
    }

    private fun drainOutput(endOfStream: Boolean) {
        val encoder = codec ?: return
        val mp4Muxer = muxer ?: return
        var spins = 0
        while (spins < 64) {
            spins++
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = mp4Muxer.addTrack(encoder.outputFormat)
                        mp4Muxer.start()
                        muxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && bufferInfo.size > 0 && muxerStarted && encodedData != null) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        mp4Muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(outIndex, false)
                    if (isEos) break
                }
            }
        }
    }

    private fun releaseQuietly() {
        val encoder = codec
        codec = null
        if (encoder != null) {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
        }
        val mp4Muxer = muxer
        muxer = null
        if (mp4Muxer != null) {
            if (muxerStarted) runCatching { mp4Muxer.stop() }
            runCatching { mp4Muxer.release() }
        }
        muxerStarted = false
    }
}
