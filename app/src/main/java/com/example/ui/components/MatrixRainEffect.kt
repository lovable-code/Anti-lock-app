package com.example.ui.components

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.random.Random

private val MATRIX_CHARS = "0123456789ABCDEFGHIKLMNOPNQRSTUVXYZλμπθΩ$#@%&*!?"
private val MATRIX_CHAR_STRINGS = Array(MATRIX_CHARS.length) { MATRIX_CHARS[it].toString() }

private data class MatrixStream(
    val xIndex: Int,
    var headY: Float,
    var speed: Float,
    val length: Int,
    val charIndices: IntArray
)

@Composable
fun MatrixRainEffect(
    modifier: Modifier = Modifier,
    fontSizeSp: Int = 14
) {
    val density = LocalDensity.current
    val fontSizePx = with(density) { fontSizeSp.sp.toPx() }

    val androidPaint = remember(fontSizePx) {
        Paint().apply {
            isAntiAlias = true
            typeface = Typeface.MONOSPACE
            textSize = fontSizePx
            isFakeBoldText = true
        }
    }

    var streams by remember { mutableStateOf<List<MatrixStream>>(emptyList()) }
    var canvasWidth by remember { mutableFloatStateOf(0f) }
    var canvasHeight by remember { mutableFloatStateOf(0f) }
    var frameTick by remember { mutableLongStateOf(0L) }

    // Pre-computed ARGB colors to avoid per-frame Color allocations
    val headColorArgb = remember { Color(0xFFE2FFEC).toArgb() }
    val neonColorArgb = remember { Color(0xFF00FF66).toArgb() }
    val emeraldColorArgb = remember { Color(0xFF00CC44).toArgb() }
    val darkGreenColorArgb = remember { Color(0xFF008822).toArgb() }
    val fadeColorsArgb = remember {
        IntArray(26) { idx ->
            val alpha = (1f - (idx.toFloat() / 25f)).coerceIn(0.1f, 0.6f)
            Color(0xFF004411).copy(alpha = alpha).toArgb()
        }
    }

    // Pause rain animation when lifecycle is not resumed so backgrounded screens stay cool
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isResumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            isResumed = event != androidx.lifecycle.Lifecycle.Event.ON_PAUSE &&
                event != androidx.lifecycle.Lifecycle.Event.ON_STOP
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Animation frame tick (~12 FPS for low thermal/battery impact)
    LaunchedEffect(canvasWidth, canvasHeight, isResumed) {
        if (canvasWidth <= 0f || canvasHeight <= 0f || !isResumed) return@LaunchedEffect

        val columnCount = (canvasWidth / (fontSizePx * 1.4f)).toInt().coerceIn(8, 28)

        if (streams.size != columnCount) {
            streams = List(columnCount) { colIdx ->
                MatrixStream(
                    xIndex = colIdx,
                    headY = Random.nextFloat() * canvasHeight * -1f,
                    speed = Random.nextFloat() * 14f + 10f,
                    length = Random.nextInt(10, 22),
                    charIndices = IntArray(24) { Random.nextInt(MATRIX_CHARS.length) }
                )
            }
        }

        while (true) {
            delay(80)
            streams.forEach { stream ->
                stream.headY += stream.speed
                if (Random.nextFloat() < 0.15f) {
                    val randomPos = Random.nextInt(stream.charIndices.size)
                    stream.charIndices[randomPos] = Random.nextInt(MATRIX_CHARS.length)
                }
                if (stream.headY - (stream.length * fontSizePx * 1.5f) > canvasHeight) {
                    stream.headY = Random.nextFloat() * -150f
                    stream.speed = Random.nextFloat() * 14f + 10f
                }
            }
            frameTick++
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { intSize ->
                val w = intSize.width.toFloat()
                val h = intSize.height.toFloat()
                if (w != canvasWidth) canvasWidth = w
                if (h != canvasHeight) canvasHeight = h
            }
    ) {
        // Read frameTick so Compose invalidates and redraws on every animation tick
        @Suppress("UNUSED_VARIABLE")
        val tick = frameTick

        // Deep Pitch Black Cyber Canvas
        drawRect(color = Color(0xFF030A06))

        val charHeight = fontSizePx * 1.5f
        val colStep = if (streams.isNotEmpty()) size.width / streams.size else fontSizePx * 1.3f

        drawIntoCanvas { canvas ->
            val nativeCanvas = canvas.nativeCanvas
            streams.forEach { stream ->
                val xPos = stream.xIndex * colStep
                val streamLen = stream.length.coerceAtLeast(1)

                for (i in 0 until stream.length) {
                    val yPos = stream.headY - (i * charHeight)
                    if (yPos in 0f..(size.height + charHeight)) {
                        val charText = MATRIX_CHAR_STRINGS[stream.charIndices[i % stream.charIndices.size]]

                        androidPaint.color = when (i) {
                            0 -> headColorArgb
                            1 -> neonColorArgb
                            in 2..5 -> emeraldColorArgb
                            in 6..12 -> darkGreenColorArgb
                            else -> {
                                val fadeIdx = ((i * 25) / streamLen).coerceIn(0, fadeColorsArgb.lastIndex)
                                fadeColorsArgb[fadeIdx]
                            }
                        }

                        nativeCanvas.drawText(charText, xPos, yPos, androidPaint)
                    }
                }
            }
        }
    }
}
