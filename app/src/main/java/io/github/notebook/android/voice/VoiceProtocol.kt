package io.github.notebook.android.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Cross-app Messenger IPC contract matching `VOICE_SERVICE_AND_NOTES_ARCHITECTURE.md` (Method 2:
 * Sherpa-ONNX Streaming Paraformer / Zipformer + Silero VAD hosted by the Chinese IME APK).
 */
object VoiceServiceProtocol {

    const val ACTION_BIND_SHERPA_VOICE_SERVICE =
        "com.aistudio.chineseime.action.BIND_SHERPA_VOICE_SERVICE"

    const val DEFAULT_IME_PACKAGE = "com.aistudio.chineseime.qwpxrk"

    val PREFERRED_HOST_PACKAGES = listOf(
        DEFAULT_IME_PACKAGE,
        "com.aistudio.chineseime",
        "com.aistudio.voiceservice",
        "com.k2fsa.sherpa.onnx",
    )

    // --- Client -> Service Request Message Codes ---
    const val MSG_PING_STATUS = 1000
    const val MSG_START_SESSION = 1001
    const val MSG_PUSH_PCM_CHUNK = 1002
    const val MSG_STOP_SESSION = 1003
    const val MSG_CANCEL_SESSION = 1004
    const val MSG_SYNC_HOTWORDS = 1005

    // --- Service -> Client Callback Event Codes ---
    const val EVENT_ENGINE_STATUS = 2001
    const val EVENT_AUDIO_LEVEL = 2002
    const val EVENT_PARTIAL_RESULT = 2003
    const val EVENT_FINAL_RESULT = 2004
    const val EVENT_ERROR = 2005

    // --- Bundle Payload Keys ---
    const val KEY_CLIENT_ID = "client_id"
    const val KEY_SESSION_ID = "session_id"
    const val KEY_SESSION_MODE = "session_mode"
    const val KEY_SAMPLE_RATE = "sample_rate"
    const val KEY_HOTWORDS = "hotwords"
    const val KEY_EXTERNAL_PCM = "external_pcm"
    const val KEY_PCM_SHORTS = "pcm_shorts"

    const val KEY_MODEL_NAME = "model_name"
    const val KEY_AUDIO_TEE_ACTIVE = "audio_tee_active"
    const val KEY_READY = "ready"
    const val KEY_RMS_DB = "rms_db"
    const val KEY_VAD_SPEECH = "vad_speech"
    const val KEY_TEXT = "text"
    const val KEY_RTF = "rtf"
    const val KEY_DURATION_MS = "duration_ms"
    const val KEY_SEGMENT_START_MS = "segment_start_ms"
    const val KEY_ERROR_CODE = "error_code"
    const val KEY_ERROR_MESSAGE = "error_message"

    // --- Session Modes ---
    const val MODE_IME_PTT = "IME_PTT"
    const val MODE_NOTE_CONTINUOUS = "NOTE_CONTINUOUS"

    const val CLIENT_ID_NOTES = "voice_notes_app"
    const val SAMPLE_RATE = 16000
    /** 100 ms @ 16 kHz mono 16-bit PCM = 1600 shorts = 3.2 KB per Binder message. */
    const val CHUNK_SAMPLES = 1600

    fun resolveServiceIntent(context: Context): Intent? {
        val probe = Intent(ACTION_BIND_SHERPA_VOICE_SERVICE)
        val matches = runCatching { context.packageManager.queryIntentServices(probe, 0) }.getOrNull().orEmpty()
        if (matches.isNotEmpty()) {
            val chosen = matches.minByOrNull { info ->
                val pkg = info.serviceInfo?.packageName.orEmpty()
                val idx = PREFERRED_HOST_PACKAGES.indexOf(pkg)
                if (idx >= 0) idx else PREFERRED_HOST_PACKAGES.size
            } ?: matches.first()
            val si = chosen.serviceInfo
            if (si != null) {
                return Intent(ACTION_BIND_SHERPA_VOICE_SERVICE).apply {
                    component = ComponentName(si.packageName, si.name)
                }
            }
        }
        // Fallback explicit package bind in case package visibility only whitelisted DEFAULT_IME_PACKAGE
        val fallback = Intent(ACTION_BIND_SHERPA_VOICE_SERVICE).setPackage(DEFAULT_IME_PACKAGE)
        val pkgInstalled = runCatching {
            context.packageManager.getPackageInfo(DEFAULT_IME_PACKAGE, 0)
            true
        }.getOrDefault(false)
        return if (pkgInstalled) fallback else null
    }

    fun buildPingMessage(replyTo: Messenger): Message =
        Message.obtain(null, MSG_PING_STATUS).apply {
            this.replyTo = replyTo
            data = Bundle().apply {
                putString(KEY_CLIENT_ID, CLIENT_ID_NOTES)
            }
        }

    fun buildStartSessionMessage(
        sessionId: String,
        hotwords: List<String>,
        replyTo: Messenger,
        externalPcm: Boolean = true,
    ): Message =
        Message.obtain(null, MSG_START_SESSION).apply {
            this.replyTo = replyTo
            data = Bundle().apply {
                putString(KEY_CLIENT_ID, CLIENT_ID_NOTES)
                putString(KEY_SESSION_ID, sessionId)
                putString(KEY_SESSION_MODE, MODE_NOTE_CONTINUOUS)
                putInt(KEY_SAMPLE_RATE, SAMPLE_RATE)
                putBoolean(KEY_EXTERNAL_PCM, externalPcm)
                putStringArrayList(KEY_HOTWORDS, ArrayList(hotwords))
            }
        }

    fun buildPcmChunkMessage(
        sessionId: String,
        pcmSamples: ShortArray,
        replyTo: Messenger,
    ): Message =
        Message.obtain(null, MSG_PUSH_PCM_CHUNK).apply {
            this.replyTo = replyTo
            data = Bundle().apply {
                putString(KEY_SESSION_ID, sessionId)
                putShortArray(KEY_PCM_SHORTS, pcmSamples)
            }
        }

    fun buildStopSessionMessage(sessionId: String, replyTo: Messenger): Message =
        Message.obtain(null, MSG_STOP_SESSION).apply {
            this.replyTo = replyTo
            data = Bundle().apply {
                putString(KEY_SESSION_ID, sessionId)
            }
        }

    fun buildCancelSessionMessage(sessionId: String, replyTo: Messenger): Message =
        Message.obtain(null, MSG_CANCEL_SESSION).apply {
            this.replyTo = replyTo
            data = Bundle().apply {
                putString(KEY_SESSION_ID, sessionId)
            }
        }
}

data class AcousticTelemetry(
    val normalizedLevel: Float,
    val subLevels: Pair<Float, Float>,
    val isSpeechActive: Boolean,
    val rms: Double,
)

internal object VoiceAudioFormatters {

    /**
     * Evaluates a 100 ms 16 kHz PCM frame into normalized waveform levels (`0.08f..1.0f`)
     * plus two 50 ms half-window bars for smooth 20 fps waveform scrolling.
     */
    fun analyzePcmFrame(samples: ShortArray, noiseFloorRms: Double = 180.0): AcousticTelemetry {
        if (samples.isEmpty()) {
            return AcousticTelemetry(0.08f, 0.08f to 0.08f, false, 0.0)
        }
        var sumSq = 0.0
        var sumSqFirst = 0.0
        var sumSqSecond = 0.0
        val mid = (samples.size / 2).coerceAtLeast(1)
        var zeroCrossings = 0
        var prev = samples[0].toInt()
        for (i in samples.indices) {
            val v = samples[i].toInt()
            val sq = v.toDouble() * v.toDouble()
            sumSq += sq
            if (i < mid) sumSqFirst += sq else sumSqSecond += sq
            if ((v >= 0 && prev < 0) || (v < 0 && prev >= 0)) zeroCrossings++
            prev = v
        }
        val rms = sqrt(sumSq / samples.size)
        val rms1 = sqrt(sumSqFirst / mid)
        val rms2 = sqrt(sumSqSecond / (samples.size - mid).coerceAtLeast(1))
        val norm = rmsToBarHeight(rms)
        val bar1 = rmsToBarHeight(rms1)
        val bar2 = rmsToBarHeight(rms2)
        val zcr = zeroCrossings.toFloat() / samples.size
        val threshold = maxOf(320.0, noiseFloorRms * 2.25)
        val isSpeech = rms >= threshold && zcr in 0.01f..0.46f
        return AcousticTelemetry(norm, bar1 to bar2, isSpeech, rms)
    }

    private fun rmsToBarHeight(rms: Double): Float {
        val db = 20.0 * log10((rms + 1.0) / 32768.0)
        return ((db + 52.0) / 42.0).toFloat().coerceIn(0.08f, 1.0f)
    }

    fun formatDuration(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatSegmentTimestamp(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    /**
     * Extracts clean domain hotwords (`"词条 :2.5"`) from note metadata so Sherpa-ONNX
     * boosts personal terms, project names, and note titles during live transcription.
     */
    fun extractHotwords(
        noteTitle: String,
        folderName: String,
        tagNames: List<String> = emptyList(),
        recentTitles: List<String> = emptyList(),
    ): List<String> {
        val candidates = LinkedHashSet<String>()
        val tokenRegex = Regex("[\\u4e00-\\u9fffA-Za-z0-9]{2,12}")
        fun collectFrom(raw: String) {
            tokenRegex.findAll(raw).forEach { m ->
                val word = m.value.trim()
                if (word.length in 2..12 && !word.startsWith("语音速记") && word != "未分类" && word != "无标题") {
                    candidates.add(word)
                }
            }
        }
        collectFrom(noteTitle)
        collectFrom(folderName)
        tagNames.forEach(::collectFrom)
        recentTitles.take(15).forEach(::collectFrom)
        return candidates.take(40).map { "$it :2.5" }
    }

    /**
     * Formats and appends a newly finalized speech segment to an existing Markdown note body.
     */
    fun appendSegmentToNoteBody(
        existingBody: String,
        segmentText: String,
        segmentStartMs: Long,
        includeTimestamps: Boolean,
        startNewParagraph: Boolean,
    ): String {
        val trimmed = segmentText.trim()
        if (trimmed.isEmpty()) return existingBody
        val formattedLine = if (includeTimestamps) {
            "[${formatSegmentTimestamp(segmentStartMs)}] $trimmed"
        } else {
            trimmed
        }
        if (existingBody.isBlank()) return formattedLine
        val separator = when {
            existingBody.endsWith("\n\n") -> ""
            existingBody.endsWith("\n") -> if (startNewParagraph && !includeTimestamps) "\n" else ""
            includeTimestamps -> "\n"
            startNewParagraph -> "\n\n"
            else -> ""
        }
        return existingBody + separator + formattedLine
    }
}
