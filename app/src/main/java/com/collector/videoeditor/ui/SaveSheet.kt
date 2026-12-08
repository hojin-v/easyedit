package com.collector.videoeditor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.collector.videoeditor.engine.VideoExporter
import com.collector.videoeditor.model.ExportCodec
import com.collector.videoeditor.model.ExportConfig
import com.collector.videoeditor.ui.theme.EditorColors

/**
 * Simplified, transparent Smart Save Dialog:
 * - Zero manual quality % knobs! Automatically computes optimal perceptual encoding & anti-bloat bitrate.
 * - Clearly explains WHY stream copy (no re-encode) vs smart optimized re-encode is automatically chosen!
 */
@Composable
fun SaveDialog(
    state: EditorUiState,
    onUpdateConfig: (ExportConfig) -> Unit,
    onStartExport: () -> Unit,
    onCancelExport: () -> Unit,
    onDismiss: () -> Unit
) {
    val video = state.video ?: return
    val context = LocalContext.current
    val keptSegs = state.effectiveSegments.filter { it.keep }
    val effectiveConfig = state.exportConfig.copy(
        losslessStreamCopy = state.canStreamCopy && state.exportConfig.losslessStreamCopy,
        matchSourceBitrate = true,
        qualityScale = 1.0f // Preserve full perceptual source quality with anti-bloat cap!
    )
    val initialEstBytes = VideoExporter.estimateOutputSizeBytes(
        video = video,
        keptSegments = keptSegs,
        crop = state.cropRect,
        hasActiveWatermarks = state.hasActiveWatermarks,
        config = effectiveConfig
    )
    var estBytes by remember(video.uri, keptSegs, state.cropRect, state.hasActiveWatermarks, effectiveConfig) {
        mutableLongStateOf(initialEstBytes)
    }
    LaunchedEffect(video.uri, keptSegs, state.cropRect, state.hasActiveWatermarks, effectiveConfig) {
        estBytes = VideoExporter.estimateExactOutputSizeBytes(
            context = context,
            video = video,
            keptSegments = keptSegs,
            crop = state.cropRect,
            hasActiveWatermarks = state.hasActiveWatermarks,
            config = effectiveConfig
        )
    }
    val origBytes = video.fileSizeBytes.coerceAtLeast(1L)
    val deltaPct = (((estBytes - origBytes).toDouble() / origBytes.toDouble()) * 100.0).toInt()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .clip(RoundedCornerShape(24.dp))
                .background(EditorColors.CardDark)
                .border(1.dp, EditorColors.Divider, RoundedCornerShape(24.dp))
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("스마트 저장", color = EditorColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (!state.isExporting) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "닫기", tint = EditorColors.TextSecondary)
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            when {
                state.exportResult != null -> {
                    val res = state.exportResult
                    val actualDelta = if (res.originalSizeBytes > 0) {
                        (((res.outputSizeBytes - res.originalSizeBytes).toDouble() / res.originalSizeBytes) * 100.0).toInt()
                    } else 0

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = EditorColors.KeepGreen, modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("저장 완료!", color = EditorColors.KeepGreen, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            Text("갤러리(Movies/CollectorEditor)에 저장되었습니다.", color = EditorColors.TextSecondary, fontSize = 12.sp)
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(EditorColors.CardElevated)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        InfoRow("용량 비교", "${formatFileSize(res.originalSizeBytes)} → ${formatFileSize(res.outputSizeBytes)} (${if (actualDelta <= 0) "${actualDelta}%" else "+${actualDelta}%"})")
                        InfoRow("해상도 / 길이", "${res.outputWidth}×${res.outputHeight} · ${formatTimeMs(res.outputDurationMs)}")
                        InfoRow("처리 방식", "${"%.1f".format(res.elapsedMs / 1000.0)}초 (${if (res.usedStreamCopy) "무손실 고속" else "최적화 자동 인코딩"})")
                        if (res.maskedFramesRun > 0) {
                            InfoRow(
                                "워터마크 가리기",
                                "처리 ${res.maskedFramesRun}f · 클린스킵 ${res.skippedCleanFrames}f"
                            )
                        }
                        InfoRow("저장 위치", res.outputPath)
                    }

                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = EditorColors.OneUiBlue),
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Text("확인", fontWeight = FontWeight.Bold)
                    }
                }

                state.isExporting -> {
                    val prog = state.exportProgress
                    Text(prog.stageLabel, color = EditorColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { prog.fraction },
                        color = EditorColors.OneUiBlue,
                        trackColor = EditorColors.CardElevated,
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("${(prog.fraction * 100).toInt()}% (${prog.framesProcessed} 프레임)", color = EditorColors.OneUiBlue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("${"%.1f".format(prog.elapsedMs / 1000.0)}초 경과", color = EditorColors.TextSecondary, fontSize = 12.sp)
                    }
                    if (prog.maskedFramesRun > 0) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "워터마크 가리기 ${prog.maskedFramesRun}f · 클린스킵 ${prog.skippedCleanFrames}f",
                            color = EditorColors.KeepGreen,
                            fontSize = 11.sp
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "앱을 닫아도 백그라운드에서 계속 저장되며 상단 알림에서 진행률을 확인할 수 있습니다.",
                        color = EditorColors.TextSecondary,
                        fontSize = 11.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onCancelExport,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(0.9f).height(44.dp)
                        ) {
                            Text("저장 취소", color = EditorColors.DiscardRed, fontSize = 13.sp)
                        }
                        Button(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = EditorColors.CardElevated),
                            modifier = Modifier.weight(1.1f).height(44.dp)
                        ) {
                            Text("백그라운드로", color = EditorColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                else -> {
                    // Size Comparison Card
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(EditorColors.CardElevated)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("원본 → 예상 저장 용량", color = EditorColors.TextSecondary, fontSize = 11.sp)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "${formatFileSize(origBytes)} → ~${formatFileSize(estBytes)}",
                                color = EditorColors.TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "길이 ${formatTimeMs(video.durationMs)} → ${formatTimeMs(state.totalKeptDurationMs)}",
                                color = EditorColors.TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(EditorColors.KeepGreen.copy(alpha = 0.16f))
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = if (deltaPct < 0) "${deltaPct}% 절감" else "용량 증가 없음",
                                color = EditorColors.KeepGreen,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // Crystal-Clear Automatic Engine Explanation Card (No mysterious disabled toggles!)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (state.canStreamCopy) EditorColors.KeepGreen.copy(alpha = 0.10f)
                                else EditorColors.OneUiBlueSoft
                            )
                            .border(
                                1.dp,
                                if (state.canStreamCopy) EditorColors.KeepGreen.copy(alpha = 0.35f)
                                else EditorColors.OneUiBlue.copy(alpha = 0.35f),
                                RoundedCornerShape(16.dp)
                            )
                            .padding(13.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = if (state.canStreamCopy) Icons.Rounded.Speed else Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = if (state.canStreamCopy) EditorColors.KeepGreen else EditorColors.OneUiBlue,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(7.dp))
                            Text(
                                text = if (state.canStreamCopy) {
                                    if (effectiveConfig.losslessStreamCopy) "자동 선택: 무손실 고속 저장 (재인코딩 없음)"
                                    else "0.01초 정밀 자르기 모드 (최적 자동 인코딩)"
                                } else {
                                    "자동 선택: 최적 화질 스마트 인코딩"
                                },
                                color = EditorColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(Modifier.height(5.dp))
                        Text(
                            text = if (state.canStreamCopy) {
                                "구간 자르기·이어붙이기만 편집했기 때문에 영상 화질을 건드리지 않고 원본 스트림 그대로 고속 저장합니다."
                            } else {
                                val reasons = buildList {
                                    if (!state.cropRect.isFullFrame()) add("화면 크기 조절")
                                    if (state.hasActiveWatermarks) add("워터마크 제거")
                                }.joinToString("·")
                                "${reasons}은(는) 영상 픽셀을 새로 그려야 하므로 재인코딩이 필요하며, 원본 용량을 넘지 않는 최적 화질로 자동 저장됩니다."
                            },
                            color = EditorColors.TextSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )

                        // Only show optional frame-exact toggle when stream copy is applicable
                        if (state.canStreamCopy) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "0.01초 프레임 단위 정밀 자르기 (재인코딩)",
                                    color = EditorColors.TextPrimary,
                                    fontSize = 12.sp
                                )
                                Switch(
                                    checked = !state.exportConfig.losslessStreamCopy,
                                    onCheckedChange = { wantExact ->
                                        onUpdateConfig(state.exportConfig.copy(losslessStreamCopy = !wantExact, matchSourceBitrate = true, qualityScale = 0.92f))
                                    }
                                )
                            }
                        }
                    }

                    // Codec selector ONLY when re-encoding will actually occur (No quality % slider!)
                    if (!effectiveConfig.losslessStreamCopy) {
                        Spacer(Modifier.height(12.dp))
                        Text("저장 포맷", color = EditorColors.TextSecondary, fontSize = 11.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ExportCodec.entries.forEach { codec ->
                                val active = state.exportConfig.codec == codec
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (active) EditorColors.OneUiBlueSoft else EditorColors.CardElevated)
                                        .border(1.dp, if (active) EditorColors.OneUiBlue else Color.Transparent, RoundedCornerShape(14.dp))
                                        .clickable {
                                            onUpdateConfig(state.exportConfig.copy(codec = codec, matchSourceBitrate = true, qualityScale = 0.92f))
                                        }
                                        .padding(vertical = 9.dp, horizontal = 10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = if (codec == ExportCodec.H264) "H.264 (호환성 최적)" else "HEVC (더 작은 용량)",
                                        color = if (active) EditorColors.OneUiBlue else EditorColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    Button(
                        onClick = {
                            onUpdateConfig(effectiveConfig)
                            onStartExport()
                        },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = EditorColors.OneUiBlue),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text(
                            text = if (effectiveConfig.losslessStreamCopy) "무손실 고속 저장" else "최적 화질로 저장",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = EditorColors.TextSecondary, fontSize = 12.sp)
        Spacer(Modifier.width(12.dp))
        Text(value, color = EditorColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}
