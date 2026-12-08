package com.collector.videoeditor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.collector.videoeditor.model.AspectRatioPreset
import com.collector.videoeditor.model.CropRect
import com.collector.videoeditor.model.VideoInfo
import com.collector.videoeditor.ui.theme.EditorColors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Interactive Galaxy Gallery-style Crop Overlay supporting:
 * 1. Two-finger pinch-to-zoom & pan (zooms into/out of the cropped region directly!)
 * 2. 4 corner handles + 4 edge handles + interior drag
 * 3. Active-edit callback (`onInteractingChanged`): when user releases handle/gesture,
 *    the parent viewport smoothly zooms in so unselected outer areas are hidden!
 */
@Composable
fun CropOverlayBox(
    cropRect: CropRect,
    aspectPreset: AspectRatioPreset,
    videoAspect: Float,
    isZoomedPreview: Boolean,
    modifier: Modifier = Modifier,
    onInteractingChanged: (Boolean) -> Unit,
    onCropChange: (CropRect, Boolean) -> Unit
) {
    var boxW by remember { mutableFloatStateOf(1f) }
    var boxH by remember { mutableFloatStateOf(1f) }
    var isActivelyTransforming by remember { mutableStateOf(false) }
    val curCrop by rememberUpdatedState(cropRect)
    val curPreset by rememberUpdatedState(aspectPreset)
    val curZoomed by rememberUpdatedState(isZoomedPreview)

    fun lockedRatioFor(preset: AspectRatioPreset): Float? = when (preset) {
        AspectRatioPreset.FREE -> null
        AspectRatioPreset.ORIGINAL -> videoAspect
        else -> preset.ratio
    }

    Box(
        modifier = modifier
            .onSizeChanged {
                boxW = it.width.toFloat().coerceAtLeast(1f)
                boxH = it.height.toFloat().coerceAtLeast(1f)
            }
            .pointerInput(videoAspect) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    val startPos = firstDown.position

                    // Determine handle relative to current rendered frame:
                    // When zoomed in (selected crop fills viewport), handles sit at the viewport edges (0..boxW, 0..boxH)!
                    // When full frame visible, handles sit at (cropRect * boxW, cropRect * boxH)!
                    val lPx = if (curZoomed) 0f else curCrop.left * boxW
                    val tPx = if (curZoomed) 0f else curCrop.top * boxH
                    val rPx = if (curZoomed) boxW else curCrop.right * boxW
                    val bPx = if (curZoomed) boxH else curCrop.bottom * boxH
                    val tol = 64f
                    val edgeTol = 44f

                    // Handle codes: 1=TL, 2=TR, 3=BL, 4=BR, 5=MOVE, 6=L, 7=R, 8=T, 9=B
                    var activeHandle = when {
                        hypot(startPos.x - lPx, startPos.y - tPx) < tol -> 1
                        hypot(startPos.x - rPx, startPos.y - tPx) < tol -> 2
                        hypot(startPos.x - lPx, startPos.y - bPx) < tol -> 3
                        hypot(startPos.x - rPx, startPos.y - bPx) < tol -> 4
                        abs(startPos.x - lPx) < edgeTol && startPos.y in tPx..bPx -> 6
                        abs(startPos.x - rPx) < edgeTol && startPos.y in tPx..bPx -> 7
                        abs(startPos.y - tPx) < edgeTol && startPos.x in lPx..rPx -> 8
                        abs(startPos.y - bPx) < edgeTol && startPos.x in lPx..rPx -> 9
                        startPos.x in lPx..rPx && startPos.y in tPx..bPx -> 5
                        else -> 5
                    }

                    var undoRecorded = false
                    var wasPinching = false
                    var lastSinglePos = startPos
                    val isHandleDrag = activeHandle != 5

                    // Reveal full uncropped context & rule-of-thirds grid while actively dragging/pinching (Galaxy Gallery feel!)
                    isActivelyTransforming = true
                    if (isHandleDrag) {
                        onInteractingChanged(true)
                    }

                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break

                        if (pressed.size >= 2) {
                            // TWO-FINGER PINCH ZOOM & PAN!
                            if (!wasPinching) {
                                wasPinching = true
                                onInteractingChanged(false) // Keep zoomed crop viewport during pinch for intuitive Galaxy Photos feel!
                            }
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (abs(zoom - 1f) > 0.002f || pan.getDistance() > 0.5f) {
                                if (!undoRecorded) {
                                    onCropChange(curCrop, true)
                                    undoRecorded = true
                                }
                                val c = curCrop
                                val minSize = 0.14f
                                val locked = lockedRatioFor(curPreset)

                                // Zoom > 1 means user spreads fingers to zoom IN -> cropRect shrinks!
                                // Zoom < 1 means user pinches together to zoom OUT -> cropRect expands!
                                val invZoom = (1f / zoom.coerceIn(0.6f, 1.6f))
                                var newW = (c.width * invZoom).coerceIn(minSize, 1f)
                                var newH = if (locked != null) {
                                    (newW * videoAspect / locked).coerceIn(minSize, 1f)
                                } else {
                                    (c.height * invZoom).coerceIn(minSize, 1f)
                                }
                                if (locked != null) {
                                    newW = (newH * locked / videoAspect).coerceIn(minSize, 1f)
                                }

                                // Pan moves image under viewport -> crop moves opposite to finger drag!
                                val panNormX = -(pan.x / boxW) * c.width
                                val panNormY = -(pan.y / boxH) * c.height

                                val anchorX = (centroid.x / boxW).coerceIn(0f, 1f)
                                val anchorY = (centroid.y / boxH).coerceIn(0f, 1f)
                                val focusX = c.left + anchorX * c.width
                                val focusY = c.top + anchorY * c.height

                                val newL = (focusX - anchorX * newW + panNormX).coerceIn(0f, 1f - newW)
                                val newT = (focusY - anchorY * newH + panNormY).coerceIn(0f, 1f - newH)
                                onCropChange(CropRect(newL, newT, newL + newW, newT + newH), false)
                            }
                            pressed.forEach { if (it.positionChanged()) it.consume() }
                        } else if (!wasPinching) {
                            val change = pressed.first()
                            val delta = change.position - lastSinglePos
                            lastSinglePos = change.position

                            if (delta.getDistance() > 0.5f) {
                                if (!undoRecorded) {
                                    onCropChange(curCrop, true)
                                    undoRecorded = true
                                }
                                val c = curCrop
                                val scaleX = if (curZoomed && activeHandle == 5) -c.width / boxW else 1f / boxW
                                val scaleY = if (curZoomed && activeHandle == 5) -c.height / boxH else 1f / boxH
                                val dx = delta.x * scaleX
                                val dy = delta.y * scaleY
                                val minSize = 0.14f
                                val locked = lockedRatioFor(curPreset)

                                var l = c.left
                                var t = c.top
                                var r = c.right
                                var b = c.bottom

                                when (activeHandle) {
                                    5 -> {
                                        val w = r - l
                                        val h = b - t
                                        l = (l + dx).coerceIn(0f, 1f - w)
                                        t = (t + dy).coerceIn(0f, 1f - h)
                                        r = l + w
                                        b = t + h
                                    }
                                    6 -> { // Left edge
                                        l = (l + dx).coerceIn(0f, r - minSize)
                                        if (locked != null) {
                                            val nh = ((r - l) * videoAspect / locked).coerceIn(minSize, 1f)
                                            val cy = (t + b) / 2f
                                            t = (cy - nh / 2f).coerceIn(0f, 1f - nh)
                                            b = t + nh
                                            l = (r - nh * locked / videoAspect).coerceIn(0f, r - minSize)
                                        }
                                    }
                                    7 -> { // Right edge
                                        r = (r + dx).coerceIn(l + minSize, 1f)
                                        if (locked != null) {
                                            val nh = ((r - l) * videoAspect / locked).coerceIn(minSize, 1f)
                                            val cy = (t + b) / 2f
                                            t = (cy - nh / 2f).coerceIn(0f, 1f - nh)
                                            b = t + nh
                                            r = (l + nh * locked / videoAspect).coerceIn(l + minSize, 1f)
                                        }
                                    }
                                    8 -> { // Top edge
                                        t = (t + dy).coerceIn(0f, b - minSize)
                                        if (locked != null) {
                                            val nw = ((b - t) * locked / videoAspect).coerceIn(minSize, 1f)
                                            val cx = (l + r) / 2f
                                            l = (cx - nw / 2f).coerceIn(0f, 1f - nw)
                                            r = l + nw
                                            t = (b - nw * videoAspect / locked).coerceIn(0f, b - minSize)
                                        }
                                    }
                                    9 -> { // Bottom edge
                                        b = (b + dy).coerceIn(t + minSize, 1f)
                                        if (locked != null) {
                                            val nw = ((b - t) * locked / videoAspect).coerceIn(minSize, 1f)
                                            val cx = (l + r) / 2f
                                            l = (cx - nw / 2f).coerceIn(0f, 1f - nw)
                                            r = l + nw
                                            b = (t + nw * videoAspect / locked).coerceIn(t + minSize, 1f)
                                        }
                                    }
                                    1 -> { // TL
                                        l = (l + dx).coerceIn(0f, r - minSize)
                                        t = (t + dy).coerceIn(0f, b - minSize)
                                        if (locked != null) {
                                            val nh = ((r - l) * videoAspect / locked).coerceIn(minSize, b)
                                            t = b - nh
                                            l = (r - nh * locked / videoAspect).coerceIn(0f, r - minSize)
                                        }
                                    }
                                    2 -> { // TR
                                        r = (r + dx).coerceIn(l + minSize, 1f)
                                        t = (t + dy).coerceIn(0f, b - minSize)
                                        if (locked != null) {
                                            val nh = ((r - l) * videoAspect / locked).coerceIn(minSize, b)
                                            t = b - nh
                                            r = (l + nh * locked / videoAspect).coerceIn(l + minSize, 1f)
                                        }
                                    }
                                    3 -> { // BL
                                        l = (l + dx).coerceIn(0f, r - minSize)
                                        b = (b + dy).coerceIn(t + minSize, 1f)
                                        if (locked != null) {
                                            val nh = ((r - l) * videoAspect / locked).coerceIn(minSize, 1f - t)
                                            b = t + nh
                                            l = (r - nh * locked / videoAspect).coerceIn(0f, r - minSize)
                                        }
                                    }
                                    4 -> { // BR
                                        r = (r + dx).coerceIn(l + minSize, 1f)
                                        b = (b + dy).coerceIn(t + minSize, 1f)
                                        if (locked != null) {
                                            val nh = ((r - l) * videoAspect / locked).coerceIn(minSize, 1f - t)
                                            b = t + nh
                                            r = (l + nh * locked / videoAspect).coerceIn(l + minSize, 1f)
                                        }
                                    }
                                }
                                onCropChange(CropRect(l, t, r, b), false)
                                change.consume()
                            }
                        }
                    }

                    // Release -> hide grid & smoothly zoom preview into selected crop region (exact Galaxy Gallery feel!)
                    isActivelyTransforming = false
                    onInteractingChanged(false)
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val l = if (isZoomedPreview) 2f else cropRect.left * size.width
            val t = if (isZoomedPreview) 2f else cropRect.top * size.height
            val r = if (isZoomedPreview) size.width - 2f else cropRect.right * size.width
            val b = if (isZoomedPreview) size.height - 2f else cropRect.bottom * size.height
            val cw = (r - l).coerceAtLeast(1f)
            val ch = (b - t).coerceAtLeast(1f)

            if (!isZoomedPreview) {
                val veil = Color(0xBA000000)
                drawRect(veil, Offset(0f, 0f), Size(size.width, t))
                drawRect(veil, Offset(0f, b), Size(size.width, size.height - b))
                drawRect(veil, Offset(0f, t), Size(l, ch))
                drawRect(veil, Offset(r, t), Size(size.width - r, ch))
            }

            // Rule-of-thirds grid lines fade in dynamically while adjusting (exact Galaxy Gallery style!)
            if (isActivelyTransforming || !isZoomedPreview) {
                val gridColor = Color.White.copy(alpha = if (isActivelyTransforming) 0.45f else 0.28f)
                drawLine(gridColor, Offset(l + cw / 3f, t), Offset(l + cw / 3f, b), 1.5f)
                drawLine(gridColor, Offset(l + 2f * cw / 3f, t), Offset(l + 2f * cw / 3f, b), 1.5f)
                drawLine(gridColor, Offset(l, t + ch / 3f), Offset(r, t + ch / 3f), 1.5f)
                drawLine(gridColor, Offset(l, t + 2f * ch / 3f), Offset(r, t + 2f * ch / 3f), 1.5f)
            }

            // Outer border
            drawLine(Color.White, Offset(l, t), Offset(r, t), 3f)
            drawLine(Color.White, Offset(l, b), Offset(r, b), 3f)
            drawLine(Color.White, Offset(l, t), Offset(l, b), 3f)
            drawLine(Color.White, Offset(r, t), Offset(r, b), 3f)

            // Galaxy L-shaped corner handles + edge midpoint pills
            val hl = 34f
            val hs = 8f
            drawLine(Color.White, Offset(l, t), Offset(l + hl, t), hs)
            drawLine(Color.White, Offset(l, t), Offset(l, t + hl), hs)
            drawLine(Color.White, Offset(r - hl, t), Offset(r, t), hs)
            drawLine(Color.White, Offset(r, t), Offset(r, t + hl), hs)
            drawLine(Color.White, Offset(l, b), Offset(l + hl, b), hs)
            drawLine(Color.White, Offset(l, b - hl), Offset(l, b), hs)
            drawLine(Color.White, Offset(r - hl, b), Offset(r, b), hs)
            drawLine(Color.White, Offset(r, b - hl), Offset(r, b), hs)

            // Edge midpoint grab indicators
            val mx = (l + r) / 2f
            val my = (t + b) / 2f
            val ml = 20f
            drawLine(Color.White, Offset(mx - ml, t), Offset(mx + ml, t), 7f)
            drawLine(Color.White, Offset(mx - ml, b), Offset(mx + ml, b), 7f)
            drawLine(Color.White, Offset(l, my - ml), Offset(l, my + ml), 7f)
            drawLine(Color.White, Offset(r, my - ml), Offset(r, my + ml), 7f)
        }
    }
}

@Composable
fun CropPanel(
    video: VideoInfo,
    cropRect: CropRect,
    selectedPreset: AspectRatioPreset,
    onSelectPreset: (AspectRatioPreset) -> Unit,
    onResetCrop: () -> Unit
) {
    val pix = cropRect.toPixelRect(video.displayWidth, video.displayHeight)
    val zoomFactor = (1f / cropRect.width.coerceAtLeast(0.1f)).coerceAtLeast(1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(EditorColors.SurfaceDark)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("화면 크기 조절", color = EditorColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.Rounded.ZoomIn, contentDescription = null, tint = EditorColors.TextSecondary, modifier = Modifier.size(14.dp))
                    Text(" 두 손가락 확대·이동 가능", color = EditorColors.TextSecondary, fontSize = 11.sp)
                }
                Text(
                    text = "출력 ${pix.width} × ${pix.height} (${"%.1f".format(zoomFactor)}x · 원본 ${video.displayWidth}×${video.displayHeight})",
                    color = EditorColors.OneUiBlue,
                    fontSize = 12.sp
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(EditorColors.CardElevated)
                    .clickable(onClick = onResetCrop)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = EditorColors.TextSecondary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("원래대로", color = EditorColors.TextPrimary, fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AspectRatioPreset.entries.forEach { preset ->
                val active = preset == selectedPreset
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (active) EditorColors.OneUiBlue else EditorColors.CardElevated)
                        .border(
                            1.dp,
                            if (active) EditorColors.OneUiBlue else Color.Transparent,
                            RoundedCornerShape(18.dp)
                        )
                        .clickable { onSelectPreset(preset) }
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = preset.label,
                        color = if (active) Color.White else EditorColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }
    }
}
