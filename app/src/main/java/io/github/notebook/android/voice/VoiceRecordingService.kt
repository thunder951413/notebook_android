package io.github.notebook.android.voice

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.SystemClock
import io.github.notebook.android.MainActivity
import io.github.notebook.android.NotebookApp
import io.github.notebook.android.R
import io.github.notebook.android.data.NoteEntity
import io.github.notebook.android.sync.SyncRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

enum class VoicePhase {
    Idle,
    Recording,
    Paused,
    Finalizing,
}

enum class EngineConnectionState {
    Connecting,
    Ready,
    BoundWaitingModel,
    ServiceNotFound,
    SignatureMismatch,
    Error,
}

data class TranscriptSegment(
    val id: Long,
    val startMs: Long,
    val durationMs: Long,
    val text: String,
)

data class TranscriptCommitEvent(
    val noteId: String,
    val text: String,
    val startMs: Long,
    val includeTimestamps: Boolean,
    val startNewParagraph: Boolean,
)

data class VoiceRecordingState(
    val phase: VoicePhase = VoicePhase.Idle,
    val noteId: String? = null,
    val noteTitle: String = "",
    val elapsedMs: Long = 0L,
    val waveformBars: List<Float> = IDLE_WAVEFORM,
    val currentLevel: Float = 0.10f,
    val vadSpeech: Boolean = false,
    val engineState: EngineConnectionState = EngineConnectionState.Connecting,
    val engineModelName: String = "",
    val isAudioTeeShared: Boolean = false,
    val rtf: Float = 0f,
    val segments: List<TranscriptSegment> = emptyList(),
    val partialText: String = "",
    val expanded: Boolean = false,
    val includeTimestamps: Boolean = false,
    val errorMessage: String? = null,
) {
    val isActive: Boolean
        get() = phase != VoicePhase.Idle

    companion object {
        val IDLE_WAVEFORM: List<Float> = List(24) { 0.10f }
    }
}

internal class VoiceSessionRequest(
    val noteSnapshot: NoteEntity,
    val hotwords: List<String>,
    val startExpanded: Boolean,
    val includeTimestamps: Boolean,
)

/**
 * App-wide coordinator for continuous background voice recording + live streaming
 * speech-to-text (`SherpaVoiceEngineService` IPC).
 */
object VoiceRecorder {
    const val EXTRA_EXPAND_VOICE_OVERLAY = "expandVoiceOverlay"

    private val mutableState = MutableStateFlow(VoiceRecordingState())
    val state: StateFlow<VoiceRecordingState> = mutableState.asStateFlow()

    @Volatile internal var pendingRequest: VoiceSessionRequest? = null
    @Volatile internal var service: VoiceRecordingService? = null

    // Live editor callback registered while EditorPane is displaying a specific noteId.
    private class LiveEditorRegistration(
        val token: Any,
        val noteId: String,
        val onCommit: (TranscriptCommitEvent) -> Unit,
    )

    @Volatile private var liveEditor: LiveEditorRegistration? = null

    // Seams for deterministic JVM / Android instrumentation testing without physical mic or external APK.
    @Volatile var testBinderProvider: ((Context) -> IBinder?)? = null
    @Volatile var testPcmSourceOverride: (suspend (emitPcm16k: suspend (ShortArray) -> Unit) -> Unit)? = null
    @Volatile var testRepositoryOverride: SyncRepository? = null
    @Volatile var disableAudioFileEncodingForTest: Boolean = false

    internal fun publish(transform: (VoiceRecordingState) -> VoiceRecordingState) {
        mutableState.update(transform)
    }

    fun start(
        context: Context,
        note: NoteEntity,
        hotwords: List<String> = emptyList(),
        startExpanded: Boolean = false,
    ) {
        val current = mutableState.value
        if (current.isActive && current.noteId == note.id) {
            if (startExpanded) setExpanded(true)
            if (current.phase == VoicePhase.Paused) togglePause()
            return
        }
        val keepTimestamps = current.includeTimestamps
        pendingRequest = VoiceSessionRequest(
            noteSnapshot = note,
            hotwords = hotwords,
            startExpanded = startExpanded,
            includeTimestamps = keepTimestamps,
        )
        mutableState.value = VoiceRecordingState(
            phase = VoicePhase.Recording,
            noteId = note.id,
            noteTitle = note.title.ifBlank { "无标题笔记" },
            elapsedMs = 0L,
            waveformBars = VoiceRecordingState.IDLE_WAVEFORM,
            engineState = EngineConnectionState.Connecting,
            expanded = startExpanded,
            includeTimestamps = keepTimestamps,
        )
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, VoiceRecordingService::class.java)
            .setAction(VoiceRecordingService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appCtx.startForegroundService(intent)
        } else {
            appCtx.startService(intent)
        }
    }

    fun togglePause() {
        service?.togglePause()
    }

    fun stop() {
        val svc = service
        if (svc != null) {
            svc.stopSessionAndSave()
        } else {
            mutableState.value = VoiceRecordingState(includeTimestamps = mutableState.value.includeTimestamps)
        }
    }

    fun cancelAndDiscard() {
        val svc = service
        if (svc != null) {
            svc.cancelSessionAndDiscard()
        } else {
            mutableState.value = VoiceRecordingState(includeTimestamps = mutableState.value.includeTimestamps)
        }
    }

    fun setExpanded(expanded: Boolean) {
        mutableState.update { if (it.isActive) it.copy(expanded = expanded) else it }
    }

    fun setIncludeTimestamps(enabled: Boolean) {
        mutableState.update { it.copy(includeTimestamps = enabled) }
    }

    fun updateNoteTitleIfRecording(noteId: String, title: String) {
        mutableState.update { current ->
            if (current.isActive && current.noteId == noteId) {
                current.copy(noteTitle = title.ifBlank { "无标题笔记" })
            } else {
                current
            }
        }
    }

    fun registerLiveEditor(
        token: Any,
        noteId: String,
        onCommit: (TranscriptCommitEvent) -> Unit,
    ) {
        liveEditor = LiveEditorRegistration(token, noteId, onCommit)
    }

    fun unregisterLiveEditor(token: Any) {
        if (liveEditor?.token === token) {
            liveEditor = null
        }
    }

    internal fun dispatchToLiveEditorIfActive(event: TranscriptCommitEvent): Boolean {
        val reg = liveEditor ?: return false
        if (reg.noteId != event.noteId) return false
        reg.onCommit(event)
        return true
    }
}

/**
 * Foreground microphone service (`foregroundServiceType="microphone"`) that:
 * 1) Captures 16 kHz mono 16-bit PCM once via [AudioRecord]
 * 2) Computes real-time acoustic waveform levels locally (20 fps smooth bars)
 * 3) Pushes 3.2 KB / 100 ms PCM frames (`MSG_PUSH_PCM_CHUNK`) to `SherpaVoiceEngineService`
 *    for streaming Paraformer/Zipformer speech-to-text + Audio Tee sharing with the IME
 * 4) Simultaneously encodes `.m4a` audio to attach to the target note on completion.
 */
class VoiceRecordingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var captureJob: Job? = null
    private var tickerJob: Job? = null
    private var reconnectJob: Job? = null

    private var activeRequest: VoiceSessionRequest? = null
    private var activeSessionId: String? = null
    private var accumulatedElapsedBeforeLegMs: Long = 0L
    private var currentLegStartedRealtimeMs: Long = 0L
    private var sessionBaseOffsetMs: Long = 0L

    private var nextSegmentId: Long = 1L
    private var committedCountInSession: Int = 0
    private var lastSegmentWallMs: Long = 0L
    private var noiseFloorRms: Double = 180.0
    private var lastRemoteVadWallMs: Long = 0L
    private var lastNotifiedSecond: Long = -1L

    private var imeMessenger: Messenger? = null
    private var isBoundToSystemService: Boolean = false
    private var aacWriter: AacPcmFileWriter? = null
    private var recordingOutputFile: File? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var flushWaiter: CompletableDeferred<Unit>? = null

    private val replyMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            handleEngineCallback(msg)
            true
        }
    )

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) return
            attachRemoteBinder(binder)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            imeMessenger = null
            isBoundToSystemService = false
            VoiceRecorder.publish { current ->
                if (!current.isActive) current
                else current.copy(
                    engineState = EngineConnectionState.Connecting,
                    isAudioTeeShared = false,
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        VoiceRecorder.service = this
        val channel = NotificationChannel(
            CHANNEL_ID,
            "语音录制与实时转写",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            description = "在后台持续录音并实时将语音转为笔记文字"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> beginNewSession()
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_STOP -> stopSessionAndSave()
            ACTION_CANCEL -> cancelSessionAndDiscard()
            else -> if (activeRequest == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        captureJob?.cancel()
        tickerJob?.cancel()
        reconnectJob?.cancel()
        unbindVoiceEngine()
        aacWriter?.discard()
        aacWriter = null
        releaseWakeLock()
        if (VoiceRecorder.service === this) {
            VoiceRecorder.service = null
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun beginNewSession() {
        val req = VoiceRecorder.pendingRequest
        VoiceRecorder.pendingRequest = null
        enterForegroundImmediate(req?.noteSnapshot?.title.orEmpty(), VoicePhase.Recording, 0L)
        if (req == null) {
            teardownService()
            return
        }

        // Clean up any previous in-flight session
        captureJob?.cancel()
        tickerJob?.cancel()
        reconnectJob?.cancel()
        sendCancelIfSessionOpen()
        aacWriter?.discard()
        aacWriter = null

        activeRequest = req
        accumulatedElapsedBeforeLegMs = 0L
        currentLegStartedRealtimeMs = SystemClock.elapsedRealtime()
        sessionBaseOffsetMs = 0L
        committedCountInSession = 0
        lastSegmentWallMs = 0L
        noiseFloorRms = 180.0
        lastRemoteVadWallMs = 0L
        lastNotifiedSecond = -1L

        val repo = resolveRepository()
        val outFile = repo.recordingFile(req.noteSnapshot.id)
        recordingOutputFile = outFile
        if (!VoiceRecorder.disableAudioFileEncodingForTest) {
            val writer = AacPcmFileWriter(outFile)
            if (writer.start()) {
                aacWriter = writer
            }
        }

        acquireWakeLock()

        VoiceRecorder.publish {
            VoiceRecordingState(
                phase = VoicePhase.Recording,
                noteId = req.noteSnapshot.id,
                noteTitle = req.noteSnapshot.title.ifBlank { "无标题笔记" },
                elapsedMs = 0L,
                waveformBars = VoiceRecordingState.IDLE_WAVEFORM,
                engineState = EngineConnectionState.Connecting,
                expanded = req.startExpanded,
                includeTimestamps = req.includeTimestamps,
            )
        }

        connectAndStartRemoteSession()
        startCaptureLoop()
        startClockTicker()
        startReconnectWatchdog()
    }

    fun togglePause() {
        val current = VoiceRecorder.state.value
        if (current.phase == VoicePhase.Recording) {
            pauseRecording()
        } else if (current.phase == VoicePhase.Paused) {
            resumeRecording()
        }
    }

    private fun pauseRecording() {
        val now = SystemClock.elapsedRealtime()
        accumulatedElapsedBeforeLegMs += (now - currentLegStartedRealtimeMs).coerceAtLeast(0L)
        captureJob?.cancel()
        captureJob = null

        // Flush any partial utterance currently in the recognizer before pausing
        val sid = activeSessionId
        activeSessionId = null
        if (sid != null) {
            sendToEngine(VoiceServiceProtocol.buildStopSessionMessage(sid, replyMessenger))
        }

        VoiceRecorder.publish {
            it.copy(
                phase = VoicePhase.Paused,
                elapsedMs = accumulatedElapsedBeforeLegMs,
                waveformBars = VoiceRecordingState.IDLE_WAVEFORM,
                currentLevel = 0.10f,
                vadSpeech = false,
            )
        }
        updateNotification()
    }

    private fun resumeRecording() {
        if (activeRequest == null) return
        currentLegStartedRealtimeMs = SystemClock.elapsedRealtime()
        sessionBaseOffsetMs = accumulatedElapsedBeforeLegMs
        VoiceRecorder.publish {
            it.copy(
                phase = VoicePhase.Recording,
                errorMessage = null,
            )
        }
        if (imeMessenger != null) {
            startRemoteNoteSession()
        } else {
            connectAndStartRemoteSession()
        }
        startCaptureLoop()
        updateNotification()
    }

    fun stopSessionAndSave() {
        if (VoiceRecorder.state.value.phase == VoicePhase.Finalizing) return
        val req = activeRequest
        if (req == null) {
            teardownService()
            VoiceRecorder.publish { VoiceRecordingState(includeTimestamps = it.includeTimestamps) }
            return
        }

        val wasRecording = VoiceRecorder.state.value.phase == VoicePhase.Recording
        if (wasRecording) {
            accumulatedElapsedBeforeLegMs +=
                (SystemClock.elapsedRealtime() - currentLegStartedRealtimeMs).coerceAtLeast(0L)
        }
        captureJob?.cancel()
        captureJob = null
        tickerJob?.cancel()
        tickerJob = null
        reconnectJob?.cancel()
        reconnectJob = null

        VoiceRecorder.publish {
            it.copy(
                phase = VoicePhase.Finalizing,
                elapsedMs = accumulatedElapsedBeforeLegMs,
                vadSpeech = false,
            )
        }

        scope.launch {
            withContext(NonCancellable) {
                // 1. Flush any trailing spoken words from SherpaVoiceEngineService
                val sid = activeSessionId
                activeSessionId = null
                val trailingPartial = VoiceRecorder.state.value.partialText.trim()
                if (sid != null && imeMessenger != null) {
                    val waiter = CompletableDeferred<Unit>()
                    flushWaiter = waiter
                    val sent = sendToEngine(VoiceServiceProtocol.buildStopSessionMessage(sid, replyMessenger))
                    if (sent) {
                        withTimeoutOrNull(650L) { waiter.await() }
                    }
                    flushWaiter = null
                }
                // Fallback: if service disconnected mid-utterance before emitting EVENT_FINAL_RESULT,
                // commit the partial text so the user never loses spoken words.
                val unushedPartial = VoiceRecorder.state.value.partialText.trim().ifEmpty {
                    if (sid == null) "" else trailingPartial.takeIf {
                        VoiceRecorder.state.value.segments.lastOrNull()?.text != it
                    }.orEmpty()
                }
                if (unushedPartial.isNotEmpty() &&
                    VoiceRecorder.state.value.segments.lastOrNull()?.text != unushedPartial
                ) {
                    commitSegmentText(
                        text = unushedPartial,
                        startMs = accumulatedElapsedBeforeLegMs,
                        durationMs = 0L,
                    )
                }

                // 2. Finalize .m4a audio file & attach to the note
                val writer = aacWriter
                aacWriter = null
                val outFile = recordingOutputFile
                recordingOutputFile = null
                val audioSaved = withContext(Dispatchers.IO) { writer?.finish() == true }
                if (audioSaved && outFile != null && outFile.isFile) {
                    val repo = resolveRepository()
                    runCatching {
                        if (!repo.hasStoredNote(req.noteSnapshot.id)) {
                            repo.save(req.noteSnapshot)
                        }
                        repo.addRecordedAudio(req.noteSnapshot.id, outFile)
                    }
                } else {
                    outFile?.delete()
                }

                unbindVoiceEngine()
                activeRequest = null
                val keepTimestamps = VoiceRecorder.state.value.includeTimestamps
                VoiceRecorder.publish { VoiceRecordingState(includeTimestamps = keepTimestamps) }
                teardownService()
            }
        }
    }

    fun cancelSessionAndDiscard() {
        captureJob?.cancel()
        captureJob = null
        tickerJob?.cancel()
        tickerJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        sendCancelIfSessionOpen()
        aacWriter?.discard()
        aacWriter = null
        recordingOutputFile?.delete()
        recordingOutputFile = null
        unbindVoiceEngine()
        activeRequest = null
        val keepTimestamps = VoiceRecorder.state.value.includeTimestamps
        VoiceRecorder.publish { VoiceRecordingState(includeTimestamps = keepTimestamps) }
        teardownService()
    }

    private fun connectAndStartRemoteSession() {
        val testBinder = VoiceRecorder.testBinderProvider?.invoke(this)
        if (testBinder != null) {
            attachRemoteBinder(testBinder)
            return
        }
        if (isBoundToSystemService && imeMessenger != null) {
            startRemoteNoteSession()
            return
        }
        val bindIntent = VoiceServiceProtocol.resolveServiceIntent(this)
        if (bindIntent == null) {
            VoiceRecorder.publish { it.copy(engineState = EngineConnectionState.ServiceNotFound) }
            return
        }
        try {
            val bound = bindService(
                bindIntent,
                serviceConnection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
            if (bound) {
                isBoundToSystemService = true
            } else {
                VoiceRecorder.publish { it.copy(engineState = EngineConnectionState.ServiceNotFound) }
            }
        } catch (_: SecurityException) {
            VoiceRecorder.publish {
                it.copy(
                    engineState = EngineConnectionState.SignatureMismatch,
                    errorMessage = "语音服务签名校验未通过，请确认输入法与笔记使用同一签名构建",
                )
            }
        } catch (e: Throwable) {
            VoiceRecorder.publish {
                it.copy(
                    engineState = EngineConnectionState.Error,
                    errorMessage = e.localizedMessage,
                )
            }
        }
    }

    private fun attachRemoteBinder(binder: IBinder) {
        imeMessenger = Messenger(binder)
        sendToEngine(VoiceServiceProtocol.buildPingMessage(replyMessenger))
        if (VoiceRecorder.state.value.phase == VoicePhase.Recording) {
            startRemoteNoteSession()
        }
    }

    private fun startRemoteNoteSession() {
        val req = activeRequest ?: return
        val sid = "note-" + UUID.randomUUID().toString()
        activeSessionId = sid
        sessionBaseOffsetMs = computeCurrentElapsedMs()
        sendToEngine(
            VoiceServiceProtocol.buildStartSessionMessage(
                sessionId = sid,
                hotwords = req.hotwords,
                replyTo = replyMessenger,
                externalPcm = true,
            )
        )
    }

    private fun sendCancelIfSessionOpen() {
        val sid = activeSessionId
        activeSessionId = null
        if (sid != null) {
            sendToEngine(VoiceServiceProtocol.buildCancelSessionMessage(sid, replyMessenger))
        }
    }

    private fun unbindVoiceEngine() {
        imeMessenger = null
        if (isBoundToSystemService) {
            isBoundToSystemService = false
            runCatching { unbindService(serviceConnection) }
        }
    }

    private fun sendToEngine(msg: Message): Boolean {
        val remote = imeMessenger ?: return false
        return runCatching {
            remote.send(msg)
            true
        }.onFailure {
            imeMessenger = null
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureLoop() {
        captureJob?.cancel()
        val overrideSource = VoiceRecorder.testPcmSourceOverride
        if (overrideSource != null) {
            captureJob = scope.launch(Dispatchers.Default) {
                overrideSource { chunk ->
                    onPcmChunkCaptured(chunk)
                }
            }
            return
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val minBuf = AudioRecord.getMinBufferSize(
                VoiceServiceProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                withContext(Dispatchers.Main) {
                    VoiceRecorder.publish {
                        it.copy(
                            engineState = EngineConnectionState.Error,
                            errorMessage = "当前设备不支持 16kHz 麦克风采样",
                        )
                    }
                }
                return@launch
            }

            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    VoiceServiceProtocol.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, VoiceServiceProtocol.SAMPLE_RATE * 2),
                )
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    VoiceRecorder.publish {
                        it.copy(
                            engineState = EngineConnectionState.Error,
                            errorMessage = "无法开启麦克风：${e.localizedMessage}",
                        )
                    }
                }
                return@launch
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                withContext(Dispatchers.Main) {
                    VoiceRecorder.publish {
                        it.copy(
                            engineState = EngineConnectionState.Error,
                            errorMessage = "麦克风初始化失败，请检查录音权限或是否被其他应用独占",
                        )
                    }
                }
                return@launch
            }

            try {
                record.startRecording()
                val buffer = ShortArray(VoiceServiceProtocol.CHUNK_SAMPLES)
                while (isActive) {
                    var offset = 0
                    while (offset < buffer.size && isActive) {
                        val read = record.read(buffer, offset, buffer.size - offset)
                        if (read > 0) {
                            offset += read
                        } else {
                            delay(15L)
                            break
                        }
                    }
                    if (offset > 0) {
                        val snapshot = if (offset == buffer.size) buffer.copyOf() else buffer.copyOf(offset)
                        onPcmChunkCaptured(snapshot)
                    }
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }
    }

    private suspend fun onPcmChunkCaptured(pcmChunk: ShortArray) {
        // 1. Encode .m4a attachment in background IO thread
        aacWriter?.writePcm(pcmChunk)

        // 2. Push 3.2 KB PCM chunk over Binder IPC to SherpaVoiceEngineService
        val sid = activeSessionId
        if (sid != null && imeMessenger != null) {
            sendToEngine(VoiceServiceProtocol.buildPcmChunkMessage(sid, pcmChunk, replyMessenger))
        }

        // 3. Compute local real-time acoustic waveform & fallback VAD
        val telemetry = VoiceAudioFormatters.analyzePcmFrame(pcmChunk, noiseFloorRms)
        if (!telemetry.isSpeechActive) {
            noiseFloorRms = noiseFloorRms * 0.92 + telemetry.rms * 0.08
        }
        val nowWall = SystemClock.elapsedRealtime()
        val elapsed = computeCurrentElapsedMs()

        VoiceRecorder.publish { st ->
            if (st.phase != VoicePhase.Recording) return@publish st
            val nextBars = ArrayList<Float>(24).apply {
                val existing = st.waveformBars
                val startIdx = (existing.size - 22).coerceAtLeast(0)
                for (i in startIdx until existing.size) add(existing[i])
                add(telemetry.subLevels.first)
                add(telemetry.subLevels.second)
            }
            val useLocalVad = (nowWall - lastRemoteVadWallMs) > 350L
            st.copy(
                elapsedMs = elapsed,
                waveformBars = nextBars,
                currentLevel = telemetry.normalizedLevel,
                vadSpeech = if (useLocalVad) telemetry.isSpeechActive else st.vadSpeech,
            )
        }
    }

    private fun startClockTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(250L)
                val st = VoiceRecorder.state.value
                if (st.phase == VoicePhase.Recording) {
                    val elapsed = computeCurrentElapsedMs()
                    VoiceRecorder.publish { it.copy(elapsedMs = elapsed) }
                    val sec = elapsed / 1000L
                    if (sec != lastNotifiedSecond) {
                        lastNotifiedSecond = sec
                        updateNotification()
                    }
                }
            }
        }
    }

    private fun startReconnectWatchdog() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            while (isActive) {
                delay(4_000L)
                val st = VoiceRecorder.state.value
                if (st.phase == VoicePhase.Recording &&
                    imeMessenger == null &&
                    st.engineState != EngineConnectionState.SignatureMismatch
                ) {
                    connectAndStartRemoteSession()
                }
            }
        }
    }

    private fun computeCurrentElapsedMs(): Long {
        return if (VoiceRecorder.state.value.phase == VoicePhase.Recording) {
            accumulatedElapsedBeforeLegMs +
                (SystemClock.elapsedRealtime() - currentLegStartedRealtimeMs).coerceAtLeast(0L)
        } else {
            accumulatedElapsedBeforeLegMs
        }
    }

    private fun handleEngineCallback(msg: Message) {
        val data = msg.data ?: Bundle.EMPTY
        when (msg.what) {
            VoiceServiceProtocol.EVENT_ENGINE_STATUS -> {
                val model = data.getString(VoiceServiceProtocol.KEY_MODEL_NAME).orEmpty()
                val ready = data.getBoolean(VoiceServiceProtocol.KEY_READY, false)
                val tee = data.getBoolean(VoiceServiceProtocol.KEY_AUDIO_TEE_ACTIVE, false)
                VoiceRecorder.publish {
                    it.copy(
                        engineState = if (ready) {
                            EngineConnectionState.Ready
                        } else {
                            EngineConnectionState.BoundWaitingModel
                        },
                        engineModelName = model,
                        isAudioTeeShared = tee,
                        errorMessage = null,
                    )
                }
            }

            VoiceServiceProtocol.EVENT_AUDIO_LEVEL -> {
                val sid = data.getString(VoiceServiceProtocol.KEY_SESSION_ID)
                if (sid != null && sid != activeSessionId) return
                val vad = data.getBoolean(VoiceServiceProtocol.KEY_VAD_SPEECH, false)
                lastRemoteVadWallMs = SystemClock.elapsedRealtime()
                VoiceRecorder.publish {
                    if (it.phase == VoicePhase.Recording) it.copy(vadSpeech = vad) else it
                }
            }

            VoiceServiceProtocol.EVENT_PARTIAL_RESULT -> {
                val sid = data.getString(VoiceServiceProtocol.KEY_SESSION_ID)
                if (sid != null && sid != activeSessionId) return
                val draft = data.getString(VoiceServiceProtocol.KEY_TEXT).orEmpty().trim()
                val rtf = data.getFloat(VoiceServiceProtocol.KEY_RTF, 0f)
                VoiceRecorder.publish {
                    it.copy(
                        engineState = EngineConnectionState.Ready,
                        partialText = draft,
                        rtf = rtf,
                    )
                }
            }

            VoiceServiceProtocol.EVENT_FINAL_RESULT -> {
                val finalText = data.getString(VoiceServiceProtocol.KEY_TEXT).orEmpty().trim()
                val rtf = data.getFloat(VoiceServiceProtocol.KEY_RTF, 0f)
                val durationMs = data.getLong(VoiceServiceProtocol.KEY_DURATION_MS, 0L)
                val relStartMs = data.getLong(VoiceServiceProtocol.KEY_SEGMENT_START_MS, 0L)
                val hasTeeKey = data.containsKey(VoiceServiceProtocol.KEY_AUDIO_TEE_ACTIVE)
                val tee = data.getBoolean(VoiceServiceProtocol.KEY_AUDIO_TEE_ACTIVE, false)

                VoiceRecorder.publish {
                    it.copy(
                        partialText = "",
                        rtf = if (rtf > 0f) rtf else it.rtf,
                        isAudioTeeShared = if (hasTeeKey) tee else it.isAudioTeeShared,
                    )
                }

                if (finalText.isNotEmpty()) {
                    commitSegmentText(
                        text = finalText,
                        startMs = sessionBaseOffsetMs + relStartMs.coerceAtLeast(0L),
                        durationMs = durationMs,
                    )
                }
                flushWaiter?.complete(Unit)
            }

            VoiceServiceProtocol.EVENT_ERROR -> {
                val code = data.getInt(VoiceServiceProtocol.KEY_ERROR_CODE, -1)
                val errMsg = data.getString(VoiceServiceProtocol.KEY_ERROR_MESSAGE, "语音服务异常")
                VoiceRecorder.publish {
                    it.copy(
                        engineState = if (code == -403) {
                            EngineConnectionState.SignatureMismatch
                        } else {
                            EngineConnectionState.Error
                        },
                        errorMessage = errMsg,
                    )
                }
                flushWaiter?.complete(Unit)
            }
        }
    }

    private fun commitSegmentText(text: String, startMs: Long, durationMs: Long) {
        val req = activeRequest ?: return
        val nowWall = SystemClock.elapsedRealtime()
        val startNewParagraph = committedCountInSession == 0 || (nowWall - lastSegmentWallMs) >= 3_800L
        committedCountInSession++
        lastSegmentWallMs = nowWall

        val seg = TranscriptSegment(
            id = nextSegmentId++,
            startMs = startMs,
            durationMs = durationMs,
            text = text,
        )
        val includeTimestamps = VoiceRecorder.state.value.includeTimestamps
        VoiceRecorder.publish {
            it.copy(
                partialText = "",
                segments = it.segments + seg,
            )
        }

        val commitEvent = TranscriptCommitEvent(
            noteId = req.noteSnapshot.id,
            text = text,
            startMs = startMs,
            includeTimestamps = includeTimestamps,
            startNewParagraph = startNewParagraph,
        )
        val handledByLiveEditor = VoiceRecorder.dispatchToLiveEditorIfActive(commitEvent)
        if (!handledByLiveEditor) {
            val repo = resolveRepository()
            scope.launch(Dispatchers.IO) {
                runCatching {
                    repo.appendVoiceTranscript(
                        noteId = req.noteSnapshot.id,
                        segmentText = text,
                        segmentStartMs = startMs,
                        includeTimestamps = includeTimestamps,
                        startNewParagraph = startNewParagraph,
                        fallbackDraft = req.noteSnapshot,
                    )
                }
            }
        }
    }

    private fun enterForegroundImmediate(title: String, phase: VoicePhase, elapsedMs: Long) {
        val notification = buildNotification(title, phase, elapsedMs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val st = VoiceRecorder.state.value
        if (!st.isActive) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(st.noteTitle, st.phase, st.elapsedMs))
    }

    private fun buildNotification(title: String, phase: VoicePhase, elapsedMs: Long): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(VoiceRecorder.EXTRA_EXPAND_VOICE_OVERLAY, true)
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val durationText = VoiceAudioFormatters.formatDuration(elapsedMs)
        val statusText = when (phase) {
            VoicePhase.Paused -> "已暂停 ($durationText) · 点击查看转写内容"
            VoicePhase.Finalizing -> "正在完成转写并保存录音…"
            else -> "正在边录边转 ($durationText) · 点击查看实时文字"
        }

        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (phase == VoicePhase.Paused) android.R.drawable.ic_media_play
                else android.R.drawable.ic_media_pause,
            ),
            if (phase == VoicePhase.Paused) "继续" else "暂停",
            PendingIntent.getService(
                this,
                11,
                Intent(this, VoiceRecordingService::class.java).setAction(ACTION_TOGGLE_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_save),
            "完成保存",
            PendingIntent.getService(
                this,
                12,
                Intent(this, VoiceRecordingService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voice_mic)
            .setContentTitle(title.ifBlank { "语音速记" })
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(toggleAction)
            .addAction(stopAction)
            .apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notebook:voice_record").apply {
                setReferenceCounted(false)
                acquire(MAX_RECORDING_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun resolveRepository(): SyncRepository =
        VoiceRecorder.testRepositoryOverride ?: (application as NotebookApp).repository

    private fun teardownService() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_START = "io.github.notebook.android.voice.START"
        const val ACTION_TOGGLE_PAUSE = "io.github.notebook.android.voice.TOGGLE_PAUSE"
        const val ACTION_STOP = "io.github.notebook.android.voice.STOP"
        const val ACTION_CANCEL = "io.github.notebook.android.voice.CANCEL"

        private const val CHANNEL_ID = "voice_recording"
        private const val NOTIFICATION_ID = 7302
        private const val MAX_RECORDING_MS = 4L * 60 * 60 * 1000L
    }
}
