package io.github.notebook.android

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.work.WorkManager
import io.github.notebook.android.data.NoteEntity
import io.github.notebook.android.sync.WebdavSettings
import io.github.notebook.android.voice.VoiceRecorder
import io.github.notebook.android.voice.VoiceServiceProtocol
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class VoiceTranscriptionInstrumentedTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val app: NotebookApp
        get() = rule.activity.application as NotebookApp

    @Before
    fun setUp() {
        VoiceRecorder.cancelAndDiscard()
        VoiceRecorder.testBinderProvider = null
        VoiceRecorder.testPcmSourceOverride = null
        VoiceRecorder.disableAudioFileEncodingForTest = false
        WorkManager.getInstance(app).cancelAllWork().result.get()
        runBlocking {
            app.repository.flushAll()
            app.database.clearAllTables()
        }
        app.repository.saveWebdavSettings(
            WebdavSettings("https://example.invalid/", "", "", "voice_ui_test")
        )
    }

    @After
    fun tearDown() {
        VoiceRecorder.cancelAndDiscard()
        VoiceRecorder.testBinderProvider = null
        VoiceRecorder.testPcmSourceOverride = null
        VoiceRecorder.disableAudioFileEncodingForTest = false
    }

    @Test
    fun floatingPillShowsTimerAndWaveformAndExpandsToLiveTranscriptAndSavesAudio() {
        val noteId = "voice-e2e-note"
        runBlocking {
            app.repository.save(NoteEntity(noteId, title = "架构评审记录", body = "初始纪要"))
        }

        var chunkCounter = 0
        val mockVoiceService = Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                val reply = msg.replyTo
                when (msg.what) {
                    VoiceServiceProtocol.MSG_PING_STATUS -> {
                        reply?.send(
                            Message.obtain(null, VoiceServiceProtocol.EVENT_ENGINE_STATUS).apply {
                                data = Bundle().apply {
                                    putString("model_name", "Paraformer-zh-en-int8")
                                    putBoolean("ready", true)
                                    putBoolean("audio_tee_active", false)
                                }
                            }
                        )
                    }
                    VoiceServiceProtocol.MSG_PUSH_PCM_CHUNK -> {
                        val sid = msg.data.getString("session_id").orEmpty()
                        chunkCounter++
                        if (chunkCounter == 2) {
                            reply?.send(
                                Message.obtain(null, VoiceServiceProtocol.EVENT_PARTIAL_RESULT).apply {
                                    data = Bundle().apply {
                                        putString("session_id", sid)
                                        putString("text", "今天测试边录边转文字功能")
                                        putFloat("rtf", 0.032f)
                                    }
                                }
                            )
                        } else if (chunkCounter == 5) {
                            reply?.send(
                                Message.obtain(null, VoiceServiceProtocol.EVENT_FINAL_RESULT).apply {
                                    data = Bundle().apply {
                                        putString("session_id", sid)
                                        putString("text", "今天测试边录边转文字功能，声波反馈清晰。")
                                        putLong("segment_start_ms", 400L)
                                        putLong("duration_ms", 2100L)
                                        putFloat("rtf", 0.030f)
                                    }
                                }
                            )
                        } else if (chunkCounter == 7) {
                            reply?.send(
                                Message.obtain(null, VoiceServiceProtocol.EVENT_PARTIAL_RESULT).apply {
                                    data = Bundle().apply {
                                        putString("session_id", sid)
                                        putString("text", "点击悬浮声波即可查看实时草稿")
                                        putFloat("rtf", 0.028f)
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
                                    putString("text", "点击悬浮声波即可查看实时草稿。")
                                    putLong("segment_start_ms", 2800L)
                                    putLong("duration_ms", 1400L)
                                }
                            }
                        )
                    }
                }
                true
            }
        )

        VoiceRecorder.testBinderProvider = { mockVoiceService.binder }
        VoiceRecorder.testPcmSourceOverride = { emit ->
            var frameIdx = 0
            while (true) {
                val pcm = ShortArray(1600) { i ->
                    val t = (frameIdx * 1600 + i).toDouble() / 16000.0
                    (5800.0 * sin(2.0 * PI * 215.0 * t) + 1600.0 * sin(2.0 * PI * 430.0 * t))
                        .toInt()
                        .toShort()
                }
                emit(pcm)
                frameIdx++
                delay(80L)
            }
        }

        // 1. Open note, enter edit mode, tap voice record button
        rule.onNodeWithTag("note-card-$noteId").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("edit-mode").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("edit-mode").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("editor-voice-button").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("editor-voice-button").performClick()

        // 2. Verify floating recording pill, button, elapsed timer, and live waveform appear
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("voice-floating-pill").fetchSemanticsNodes().isNotEmpty() &&
                VoiceRecorder.state.value.currentLevel > 0.50f
        }
        rule.onNodeWithTag("voice-floating-pill").assertIsDisplayed()
        rule.onNodeWithTag("voice-recording-button", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("voice-floating-duration", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("voice-floating-waveform", useUnmergedTree = true).assertIsDisplayed()

        // 3. Click the waveform to expand the real-time transcription interface
        rule.onNodeWithTag("voice-floating-waveform", useUnmergedTree = true).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("voice-expanded-panel").fetchSemanticsNodes().isNotEmpty()
        }

        // Wait for both finalized segment and live streaming partial text to show up
        rule.waitUntil(5_000) {
            VoiceRecorder.state.value.segments.isNotEmpty() &&
                VoiceRecorder.state.value.partialText.contains("点击悬浮声波")
        }
        rule.onNode(
            hasText("今天测试边录边转文字功能，声波反馈清晰。", substring = true) and
                hasAnyAncestor(hasTestTag("voice-expanded-panel")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        rule.onNode(
            hasText("点击悬浮声波即可查看实时草稿", substring = true) and
                hasAnyAncestor(hasTestTag("voice-expanded-panel")),
            useUnmergedTree = true,
        ).assertIsDisplayed()

        // 4. Collapse back to floating pill, return to Reading mode (recording keeps floating!), then finish
        rule.onNodeWithTag("voice-collapse-button", useUnmergedTree = true).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("voice-floating-pill").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("preview-mode").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("edit-mode").fetchSemanticsNodes().isNotEmpty()
        }
        // Floating pill remains visible in Reading mode too
        rule.onNodeWithTag("voice-floating-pill").assertIsDisplayed()

        // Tap Stop on the floating pill to finish recording and save .m4a + final text
        rule.onNodeWithTag("voice-floating-stop", useUnmergedTree = true).performClick()
        rule.waitUntil(6_000) {
            !VoiceRecorder.state.value.isActive &&
                runBlocking {
                    val saved = app.repository.loadNote(noteId)
                    val assets = app.repository.assetList(noteId)
                    saved?.body?.contains("今天测试边录边转文字功能，声波反馈清晰。") == true &&
                        saved.body.contains("点击悬浮声波即可查看实时草稿。") &&
                        assets.any { it.kind == "audio" }
                }
        }
    }

    @Test
    fun homeCreateVoiceNoteStartsRecordingAndSupportsTimestampedSegmentsAndPauseResume() {
        var chunkCounter = 0
        val mockVoiceService = Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                val reply = msg.replyTo
                when (msg.what) {
                    VoiceServiceProtocol.MSG_PING_STATUS -> {
                        reply?.send(
                            Message.obtain(null, VoiceServiceProtocol.EVENT_ENGINE_STATUS).apply {
                                data = Bundle().apply {
                                    putString("model_name", "Zipformer-zh-en-int8")
                                    putBoolean("ready", true)
                                    putBoolean("audio_tee_active", true)
                                }
                            }
                        )
                    }
                    VoiceServiceProtocol.MSG_PUSH_PCM_CHUNK -> {
                        val sid = msg.data.getString("session_id").orEmpty()
                        chunkCounter++
                        if (chunkCounter == 3) {
                            reply?.send(
                                Message.obtain(null, VoiceServiceProtocol.EVENT_FINAL_RESULT).apply {
                                    data = Bundle().apply {
                                        putString("session_id", sid)
                                        putString("text", "首页一键开启语音速记。")
                                        putLong("segment_start_ms", 5_000L)
                                        putLong("duration_ms", 1_500L)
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
                                    putString("text", "")
                                }
                            }
                        )
                    }
                }
                true
            }
        )

        VoiceRecorder.testBinderProvider = { mockVoiceService.binder }
        VoiceRecorder.setIncludeTimestamps(true)
        VoiceRecorder.testPcmSourceOverride = { emit ->
            var idx = 0
            while (true) {
                val pcm = ShortArray(1600) { i ->
                    (5200.0 * sin(2.0 * PI * 200.0 * (idx * 1600 + i) / 16000.0)).toInt().toShort()
                }
                emit(pcm)
                idx++
                delay(80L)
            }
        }

        // Open Home '+' menu -> click '语音速记'
        rule.onNodeWithTag("new-item").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("create-voice-note").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("create-voice-note").performClick()

        // Verify floating recording pill appears and receives segment
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("voice-floating-pill").fetchSemanticsNodes().isNotEmpty() &&
                VoiceRecorder.state.value.segments.isNotEmpty()
        }

        // Expand via clicking pill, test Pause -> Resume -> Finish
        rule.onNodeWithTag("voice-floating-pill").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("voice-expanded-panel").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("voice-pause-resume-button").performClick()
        rule.waitUntil(3_000) {
            VoiceRecorder.state.value.phase == io.github.notebook.android.voice.VoicePhase.Paused
        }
        rule.onNodeWithTag("voice-pause-resume-button").performClick()
        rule.waitUntil(3_000) {
            VoiceRecorder.state.value.phase == io.github.notebook.android.voice.VoicePhase.Recording
        }
        rule.onNodeWithTag("voice-finish-button").performClick()

        rule.waitUntil(6_000) {
            !VoiceRecorder.state.value.isActive &&
                runBlocking {
                    app.database.dao().allNotes().any {
                        it.title.startsWith("语音速记") &&
                            it.body.contains("[00:05] 首页一键开启语音速记。")
                    }
                }
        }
        VoiceRecorder.setIncludeTimestamps(false)
    }
}
