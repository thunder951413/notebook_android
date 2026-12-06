package io.github.notebook.android.voice

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.notebook.android.data.NoteEntity
import io.github.notebook.android.data.NotebookDatabase
import io.github.notebook.android.sync.SyncRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class VoiceTranscriptionTest {

    private lateinit var context: Context
    private lateinit var db: NotebookDatabase
    private lateinit var repo: SyncRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, NotebookDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = SyncRepository(
            context,
            db.dao(),
            context.getSharedPreferences(UUID.randomUUID().toString(), 0),
        )
        VoiceRecorder.testRepositoryOverride = repo
        VoiceRecorder.disableAudioFileEncodingForTest = true
    }

    @After
    fun tearDown() {
        VoiceRecorder.cancelAndDiscard()
        shadowOf(Looper.getMainLooper()).idle()
        VoiceRecorder.testBinderProvider = null
        VoiceRecorder.testPcmSourceOverride = null
        VoiceRecorder.testRepositoryOverride = null
        VoiceRecorder.disableAudioFileEncodingForTest = false
        db.close()
    }

    @Test
    fun protocolMessagesMatchImeVoiceServiceContract() {
        val dummyTarget = Messenger(Handler(Looper.getMainLooper()) { true })
        val start = VoiceServiceProtocol.buildStartSessionMessage(
            sessionId = "sess-123",
            hotwords = listOf("清风输入法 :2.5", "同步架构 :2.5"),
            replyTo = dummyTarget,
            externalPcm = true,
        )
        assertEquals(1001, start.what)
        assertEquals("voice_notes_app", start.data.getString("client_id"))
        assertEquals("sess-123", start.data.getString("session_id"))
        assertEquals("NOTE_CONTINUOUS", start.data.getString("session_mode"))
        assertEquals(16000, start.data.getInt("sample_rate"))
        assertTrue(start.data.getBoolean("external_pcm"))
        assertEquals(
            arrayListOf("清风输入法 :2.5", "同步架构 :2.5"),
            start.data.getStringArrayList("hotwords"),
        )

        val pcmSamples = ShortArray(1600) { (it % 200).toShort() }
        val chunk = VoiceServiceProtocol.buildPcmChunkMessage("sess-123", pcmSamples, dummyTarget)
        assertEquals(1002, chunk.what)
        assertEquals("sess-123", chunk.data.getString("session_id"))
        assertEquals(1600, chunk.data.getShortArray("pcm_shorts")?.size)

        val stop = VoiceServiceProtocol.buildStopSessionMessage("sess-123", dummyTarget)
        assertEquals(1003, stop.what)
        assertEquals("sess-123", stop.data.getString("session_id"))
    }

    @Test
    fun acousticAnalyzerDistinguishesSilenceFromHumanSpeechWave() {
        val silence = ShortArray(1600) { ((it % 5) - 2).toShort() }
        val silentStats = VoiceAudioFormatters.analyzePcmFrame(silence)
        assertFalse(silentStats.isSpeechActive)
        assertTrue(silentStats.normalizedLevel < 0.25f)

        val voiced = ShortArray(1600) { i ->
            val t = i.toDouble() / 16000.0
            (6500.0 * sin(2.0 * PI * 210.0 * t) + 2200.0 * sin(2.0 * PI * 420.0 * t)).toInt().toShort()
        }
        val voicedStats = VoiceAudioFormatters.analyzePcmFrame(voiced)
        assertTrue(voicedStats.isSpeechActive)
        assertTrue("Voiced level should animate waveform prominently", voicedStats.normalizedLevel > 0.60f)
        assertTrue(voicedStats.subLevels.first > 0.55f)
        assertTrue(voicedStats.subLevels.second > 0.55f)
    }

    @Test
    fun formattersBuildCleanMarkdownAndHotwords() {
        assertEquals("00:09", VoiceAudioFormatters.formatDuration(9_400L))
        assertEquals("02:05", VoiceAudioFormatters.formatDuration(125_000L))
        assertEquals("1:01:02", VoiceAudioFormatters.formatDuration(3_662_000L))

        val hotwords = VoiceAudioFormatters.extractHotwords(
            noteTitle = "端侧语音架构评审",
            folderName = "研发笔记",
            tagNames = listOf("SherpaONNX"),
            recentTitles = listOf("语音速记 11月18日 22:00", "WebDAV同步设计"),
        )
        assertTrue(hotwords.contains("端侧语音架构评审 :2.5"))
        assertTrue(hotwords.contains("研发笔记 :2.5"))
        assertTrue(hotwords.contains("SherpaONNX :2.5"))
        assertTrue(hotwords.contains("WebDAV同步设计 :2.5"))
        assertFalse(hotwords.any { it.startsWith("语音速记") })

        val first = VoiceAudioFormatters.appendSegmentToNoteBody(
            existingBody = "## 纪要",
            segmentText = "第一句识别结果。",
            segmentStartMs = 4_000L,
            includeTimestamps = false,
            startNewParagraph = true,
        )
        assertEquals("## 纪要\n\n第一句识别结果。", first)

        val second = VoiceAudioFormatters.appendSegmentToNoteBody(
            existingBody = first,
            segmentText = "紧接着第二句。",
            segmentStartMs = 6_000L,
            includeTimestamps = false,
            startNewParagraph = false,
        )
        assertEquals("## 纪要\n\n第一句识别结果。紧接着第二句。", second)

        val timestamped = VoiceAudioFormatters.appendSegmentToNoteBody(
            existingBody = "## 会议记录",
            segmentText = "开启时间戳模式。",
            segmentStartMs = 65_000L,
            includeTimestamps = true,
            startNewParagraph = true,
        )
        assertEquals("## 会议记录\n[01:05] 开启时间戳模式。", timestamped)
    }

    @Test
    fun serviceStreamsPcmReceivesRealtimePartialsAndPersistsFinalTranscriptToNote(): Unit = runBlocking {
        val noteId = "voice-service-test-note"
        val note = NoteEntity(id = noteId, title = "语音测试笔记", body = "已有开头")
        repo.save(note)

        var receivedStartMode: String? = null
        var receivedPcmChunks = 0

        val fakeImeMessenger = Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                val reply = msg.replyTo
                when (msg.what) {
                    VoiceServiceProtocol.MSG_PING_STATUS -> {
                        reply?.send(
                            Message.obtain(null, VoiceServiceProtocol.EVENT_ENGINE_STATUS).apply {
                                data = Bundle().apply {
                                    putString("model_name", "Paraformer-zh-en-int8")
                                    putBoolean("ready", true)
                                    putBoolean("audio_tee_active", true)
                                }
                            }
                        )
                    }
                    VoiceServiceProtocol.MSG_START_SESSION -> {
                        receivedStartMode = msg.data.getString("session_mode")
                    }
                    VoiceServiceProtocol.MSG_PUSH_PCM_CHUNK -> {
                        val sid = msg.data.getString("session_id").orEmpty()
                        receivedPcmChunks++
                        if (receivedPcmChunks == 1) {
                            reply?.send(
                                Message.obtain(null, VoiceServiceProtocol.EVENT_PARTIAL_RESULT).apply {
                                    data = Bundle().apply {
                                        putString("session_id", sid)
                                        putString("text", "正在实时转换语音")
                                        putFloat("rtf", 0.031f)
                                    }
                                }
                            )
                        } else if (receivedPcmChunks == 2) {
                            reply?.send(
                                Message.obtain(null, VoiceServiceProtocol.EVENT_FINAL_RESULT).apply {
                                    data = Bundle().apply {
                                        putString("session_id", sid)
                                        putString("text", "正在实时转换语音，识别准确。")
                                        putLong("segment_start_ms", 1200L)
                                        putLong("duration_ms", 1800L)
                                        putFloat("rtf", 0.029f)
                                    }
                                }
                            )
                        }
                    }
                    VoiceServiceProtocol.MSG_STOP_SESSION -> {
                        val sid = msg.data.getString("session_id").orEmpty()
                        reply?.send(
                            Message.obtain(null, VoiceServiceProtocol.EVENT_FINAL_RESULT).apply {
                                data = Bundle().apply {
                                    putString("session_id", sid)
                                    putString("text", "收尾最后一句。")
                                    putLong("segment_start_ms", 3500L)
                                    putLong("duration_ms", 900L)
                                }
                            }
                        )
                    }
                }
                true
            }
        )

        VoiceRecorder.testBinderProvider = { _: Context -> fakeImeMessenger.binder }
        VoiceRecorder.testPcmSourceOverride = { emit ->
            val voiced = ShortArray(1600) { i ->
                (5500.0 * sin(2.0 * PI * 220.0 * i / 16000.0)).toInt().toShort()
            }
            emit(voiced)
            delay(40L)
            emit(voiced)
            while (true) delay(200L)
        }

        VoiceRecorder.pendingRequest = VoiceSessionRequest(
            noteSnapshot = note,
            hotwords = listOf("语音测试 :2.5"),
            startExpanded = false,
            includeTimestamps = false,
        )
        val controller = Robolectric.buildService(
            VoiceRecordingService::class.java,
            Intent(context, VoiceRecordingService::class.java).setAction(VoiceRecordingService.ACTION_START),
        ).create().startCommand(0, 1)

        var waitTicks = 0
        while (waitTicks < 40 && VoiceRecorder.state.value.segments.isEmpty()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(25L)
            waitTicks++
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("NOTE_CONTINUOUS", receivedStartMode)
        assertTrue(receivedPcmChunks >= 2)
        val midState = VoiceRecorder.state.value
        assertEquals(EngineConnectionState.Ready, midState.engineState)
        assertTrue(midState.isAudioTeeShared)
        assertEquals(1, midState.segments.size)
        assertEquals("正在实时转换语音，识别准确。", midState.segments.first().text)
        assertTrue(midState.waveformBars.last() > 0.50f)

        VoiceRecorder.stop()
        var saved = repo.loadNote(noteId)
        var attempts = 0
        while (attempts < 40 && saved?.body?.contains("收尾最后一句。") != true) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(30L)
            saved = repo.loadNote(noteId)
            attempts++
        }
        assertNotNull(saved)
        assertTrue("Saved body was: ${saved?.body}", saved!!.body.contains("已有开头"))
        assertTrue("Saved body was: ${saved.body}", saved.body.contains("正在实时转换语音，识别准确。"))
        assertTrue("Saved body was: ${saved.body}", saved.body.contains("收尾最后一句。"))
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
