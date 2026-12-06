package io.github.notebook.android.voice

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

internal object VoiceOverlayDragState {
    var pillOffset by mutableStateOf(Offset.Zero)
}

private val RecordingRed = Color(0xFFE53935)
private val RecordingAmber = Color(0xFFF59E0B)
private val VoiceWaveGreen = Color(0xFF10B981)

/**
 * App-wide floating recording pill (recording button + elapsed duration + live acoustic waveform)
 * that expands on click into the real-time speech-to-text transcription interface.
 */
@Composable
fun VoiceRecordingOverlay(
    currentOpenNoteId: String? = null,
    onOpenNote: (String) -> Unit,
) {
    val state by VoiceRecorder.state.collectAsState()
    if (!state.isActive) return

    BackHandler(enabled = state.expanded) {
        VoiceRecorder.setExpanded(false)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
    ) {
        if (state.expanded) {
            ExpandedLiveTranscriptSheet(
                state = state,
                isAlreadyViewingTargetNote = currentOpenNoteId != null && currentOpenNoteId == state.noteId,
                onOpenNote = { noteId ->
                    VoiceRecorder.setExpanded(false)
                    onOpenNote(noteId)
                },
            )
        } else {
            val density = LocalDensity.current
            val pillApproxWidth = 196.dp
            val pillHeight = 46.dp
            val topGap = 60.dp
            val endGap = 14.dp
            val (minX, maxX, minY, maxY) = with(density) {
                listOf(
                    -(maxWidth - pillApproxWidth - endGap * 2).coerceAtLeast(0.dp).toPx(),
                    0f,
                    -(topGap - 8.dp).coerceAtLeast(0.dp).toPx(),
                    (maxHeight - pillHeight - topGap - 16.dp).coerceAtLeast(0.dp).toPx(),
                )
            }
            val offset = VoiceOverlayDragState.pillOffset
            FloatingRecordingCapsule(
                state = state,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = topGap, end = endGap)
                    .offset {
                        IntOffset(
                            offset.x.coerceIn(minX, maxX).roundToInt(),
                            offset.y.coerceIn(minY, maxY).roundToInt(),
                        )
                    }
                    .pointerInput(minX, maxX, minY, maxY) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val next = VoiceOverlayDragState.pillOffset + dragAmount
                            VoiceOverlayDragState.pillOffset = Offset(
                                next.x.coerceIn(minX, maxX),
                                next.y.coerceIn(minY, maxY),
                            )
                        }
                    },
            )
        }
    }
}

@Composable
private fun FloatingRecordingCapsule(
    state: VoiceRecordingState,
    modifier: Modifier = Modifier,
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val isRecording = state.phase == VoicePhase.Recording
    val isPaused = state.phase == VoicePhase.Paused
    val pulseAlpha = if (isRecording) {
        0.72f + 0.28f * abs(sin(state.elapsedMs / 420.0)).toFloat()
    } else {
        1f
    }
    val badgeColor = when {
        isPaused -> RecordingAmber
        else -> RecordingRed
    }
    val waveColor = when {
        isPaused -> MaterialTheme.colorScheme.outline
        state.vadSpeech || state.currentLevel > 0.20f -> VoiceWaveGreen
        else -> RecordingRed.copy(alpha = 0.85f)
    }

    Surface(
        onClick = { VoiceRecorder.setExpanded(true) },
        modifier = modifier
            .height(46.dp)
            .shadow(8.dp, CircleShape)
            .testTag("voice-floating-pill")
            .semantics { contentDescription = "正在录音转文字，点击展开实时转写界面" },
        shape = CircleShape,
        color = if (dark) Color(0xFF222326) else Color(0xFFFAFAFC),
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .border(
                    width = 1.dp,
                    color = badgeColor.copy(alpha = if (dark) 0.42f else 0.28f),
                    shape = CircleShape,
                )
                .padding(start = 7.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 1. Recording indicator button
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = pulseAlpha))
                    .testTag("voice-recording-button"),
                contentAlignment = Alignment.Center,
            ) {
                if (state.phase == VoicePhase.Finalizing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                } else {
                    Icon(
                        imageVector = if (isPaused) Icons.Default.Pause else Icons.Default.Mic,
                        contentDescription = if (isPaused) "录音已暂停" else "正在录制",
                        tint = Color.White,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            // 2. Elapsed recording duration (MM:SS)
            Text(
                text = VoiceAudioFormatters.formatDuration(state.elapsedMs),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                modifier = Modifier.testTag("voice-floating-duration"),
            )

            // 3. Mini live acoustic waveform showing real-time mic input
            AcousticWaveformCanvas(
                bars = state.waveformBars.takeLast(10),
                activeColor = waveColor,
                isPaused = !isRecording,
                modifier = Modifier
                    .width(44.dp)
                    .height(24.dp)
                    .testTag("voice-floating-waveform")
                    .semantics {
                        contentDescription = if (state.vadSpeech || state.currentLevel > 0.20f) {
                            "实时声波：检测到声音输入"
                        } else {
                            "实时声波：等待声音输入"
                        }
                    },
            )

            // 4. Compact 1-tap Stop & Save button
            IconButton(
                onClick = { VoiceRecorder.stop() },
                modifier = Modifier
                    .size(32.dp)
                    .testTag("voice-floating-stop"),
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(RecordingRed.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(RecordingRed),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoxScope.ExpandedLiveTranscriptSheet(
    state: VoiceRecordingState,
    isAlreadyViewingTargetNote: Boolean,
    onOpenNote: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val isRecording = state.phase == VoicePhase.Recording
    val isPaused = state.phase == VoicePhase.Paused
    val listState = rememberLazyListState()

    // Auto-scroll to follow live streaming words as they appear
    LaunchedEffect(state.segments.size, state.partialText) {
        val totalItems = state.segments.size + if (state.partialText.isNotEmpty()) 1 else 0
        if (totalItems > 0 && !listState.isScrollInProgress) {
            listState.animateScrollToItem(totalItems - 1)
        }
    }

    // Backdrop scrim: tap outside to collapse back to the floating mini pill while continuing recording
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                VoiceRecorder.setExpanded(false)
            },
    )

    Surface(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(horizontal = 12.dp, vertical = 12.dp)
            .widthIn(max = 580.dp)
            .fillMaxWidth()
            .imePadding()
            .testTag("voice-expanded-panel"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 8.dp,
        shadowElevation = 12.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 1. Header: Recording status + Live Timer + Collapse button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val dotColor = if (isPaused) RecordingAmber else RecordingRed
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when (state.phase) {
                        VoicePhase.Paused -> "录音已暂停"
                        VoicePhase.Finalizing -> "正在收尾转写…"
                        else -> "正在边录边转"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(10.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = VoiceAudioFormatters.formatDuration(state.elapsedMs),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = { VoiceRecorder.setExpanded(false) },
                    modifier = Modifier
                        .size(36.dp)
                        .testTag("voice-collapse-button"),
                ) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "收起为悬浮窗")
                }
            }

            // 2. Engine Status + Target Note & Options Row
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EngineStatusBadge(state)

                if (state.isAudioTeeShared) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = VoiceWaveGreen.copy(alpha = 0.15f),
                    ) {
                        Text(
                            text = "Audio Tee 共享采麦",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = VoiceWaveGreen,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                val noteId = state.noteId
                if (noteId != null && !isAlreadyViewingTargetNote) {
                    Surface(
                        onClick = { onOpenNote(noteId) },
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Text(
                                text = "打开「${state.noteTitle.take(10)}」",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // 3. Full 24-Bar Acoustic Waveform + Voice Input Indicator
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val hasVoiceInput = isRecording && (state.vadSpeech || state.currentLevel > 0.20f)
                    AcousticWaveformCanvas(
                        bars = state.waveformBars,
                        activeColor = if (hasVoiceInput) VoiceWaveGreen else RecordingRed.copy(alpha = 0.78f),
                        isPaused = !isRecording,
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .testTag("voice-expanded-waveform"),
                    )
                    Text(
                        text = when {
                            isPaused -> "已暂停收音"
                            hasVoiceInput -> "有声音输入"
                            else -> "等待说话…"
                        },
                        fontSize = 12.sp,
                        fontWeight = if (hasVoiceInput) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (hasVoiceInput) VoiceWaveGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 4. Real-Time Streaming Converted Text Box
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 320.dp),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            ) {
                if (state.segments.isEmpty() && state.partialText.isBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                            .padding(20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when (state.engineState) {
                                EngineConnectionState.Ready ->
                                    "请开始说话，识别出的文字会在这里实时滚动显示并自动写入笔记…"
                                EngineConnectionState.BoundWaitingModel ->
                                    "已连接清风输入法语音底座（${state.engineModelName.ifBlank { "待导入 .onnx 模型" }}）。音频正在正常录制，导入模型后即可实时出字。"
                                EngineConnectionState.ServiceNotFound ->
                                    "正在录制音频（上方波形反映实时麦克风音量）。安装并启用清风输入法语音转文字服务后，此处将实时显示转换出的文字。"
                                EngineConnectionState.SignatureMismatch,
                                EngineConnectionState.Error ->
                                    state.errorMessage ?: "语音转写服务暂不可用，当前仅录制音频附件。"
                                EngineConnectionState.Connecting ->
                                    "正在连接语音转文字服务，开口说话即可开始记录…"
                            },
                            fontSize = 14.sp,
                            lineHeight = 21.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    SelectionContainer {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("voice-transcript-list"),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(state.segments, key = { it.id }) { segment ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = VoiceAudioFormatters.formatSegmentTimestamp(segment.startMs),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 3.dp),
                                    )
                                    Text(
                                        text = segment.text,
                                        fontSize = 16.sp,
                                        lineHeight = 24.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            if (state.partialText.isNotBlank()) {
                                item(key = "streaming-partial") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("voice-partial-text"),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = "实时",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.padding(top = 4.dp),
                                        )
                                        Text(
                                            text = "${state.partialText} ▍",
                                            fontSize = 16.sp,
                                            lineHeight = 24.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Transcript Tools + Recording Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = state.includeTimestamps,
                    onClick = { VoiceRecorder.setIncludeTimestamps(!state.includeTimestamps) },
                    label = { Text("附带时间戳", fontSize = 12.sp) },
                    modifier = Modifier.testTag("voice-timestamp-toggle"),
                )

                val fullTranscript = remember(state.segments, state.partialText) {
                    buildString {
                        state.segments.forEach { seg ->
                            if (isNotEmpty()) append('\n')
                            if (state.includeTimestamps) {
                                append('[').append(VoiceAudioFormatters.formatSegmentTimestamp(seg.startMs)).append("] ")
                            }
                            append(seg.text)
                        }
                        if (state.partialText.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(state.partialText)
                        }
                    }
                }
                if (fullTranscript.isNotBlank()) {
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(fullTranscript))
                            Toast.makeText(context, "已复制转写文字", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = "复制实时文字",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                FilledTonalButton(
                    onClick = { VoiceRecorder.togglePause() },
                    enabled = state.phase != VoicePhase.Finalizing,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("voice-pause-resume-button"),
                ) {
                    Icon(
                        imageVector = if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (isPaused) "继续" else "暂停", fontSize = 13.sp)
                }

                Button(
                    onClick = { VoiceRecorder.stop() },
                    enabled = state.phase != VoicePhase.Finalizing,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RecordingRed,
                        contentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("voice-finish-button"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("完成", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun EngineStatusBadge(state: VoiceRecordingState) {
    val (dotColor, label) = when (state.engineState) {
        EngineConnectionState.Ready ->
            VoiceWaveGreen to state.engineModelName.ifBlank { "Sherpa-ONNX 实时转写" }
        EngineConnectionState.BoundWaitingModel ->
            RecordingAmber to "语音底座已连 · 待放入模型"
        EngineConnectionState.ServiceNotFound ->
            MaterialTheme.colorScheme.outline to "待安装输入法语音服务"
        EngineConnectionState.SignatureMismatch ->
            MaterialTheme.colorScheme.error to "语音服务签名不匹配"
        EngineConnectionState.Error ->
            MaterialTheme.colorScheme.error to "语音服务异常"
        EngineConnectionState.Connecting ->
            RecordingAmber to "连接语音服务中…"
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = label,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Center-symmetric rounded acoustic waveform bars drawn on [Canvas] for crisp,
 * zero-recomposition-overhead soundwave feedback.
 */
@Composable
internal fun AcousticWaveformCanvas(
    bars: List<Float>,
    activeColor: Color,
    isPaused: Boolean,
    modifier: Modifier = Modifier,
) {
    val idleColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    Canvas(modifier = modifier) {
        if (bars.isEmpty()) return@Canvas
        val count = bars.size
        val totalWidth = size.width
        val totalHeight = size.height
        val slotWidth = totalWidth / count.coerceAtLeast(1)
        val barWidth = (slotWidth * 0.56f).coerceIn(2.dp.toPx(), 4.5.dp.toPx())
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
        val centerY = totalHeight / 2f

        for (i in 0 until count) {
            val raw = if (isPaused) 0.12f else bars[i].coerceIn(0.10f, 1.0f)
            val barHeight = (totalHeight * raw).coerceAtLeast(barWidth)
            val left = i * slotWidth + (slotWidth - barWidth) / 2f
            val top = centerY - barHeight / 2f
            drawRoundRect(
                color = if (isPaused) idleColor else activeColor,
                topLeft = Offset(left, top),
                size = Size(barWidth, barHeight),
                cornerRadius = radius,
            )
        }
    }
}
