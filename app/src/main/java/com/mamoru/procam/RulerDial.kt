package com.mamoru.procam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 左右になぞって値を変える目盛りのダイヤル（iPhone 版と同じ）
 *
 * @param tickInterval 目盛り 1 本あたりの値
 * @param majorEvery 何本ごとに長い目盛りにするか
 * @param snap 値を丸める単位（null なら連続）
 * @param tickColor 目盛りの色（値ごと）
 */
@Composable
fun RulerDial(
    label: String,
    value: Double,
    onValueChange: (Double) -> Unit,
    range: ClosedFloatingPointRange<Double>,
    tickInterval: Double,
    modifier: Modifier = Modifier,
    majorEvery: Int = 5,
    snap: Double? = null,
    tickSpacing: Dp = 10.dp,
    tickColor: (Double) -> Color = { Color.White },
) {
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState { next: Double ->
        val snapped = if (snap != null) (next / snap).roundToInt() * snap else next
        val limited = snapped.coerceIn(range)
        if (limited != current) onValueChange(limited)
    }
    Canvas(
        modifier
            .pointerInput(range, tickInterval, tickSpacing) {
                val pixelsPerUnit = tickSpacing.toPx() / tickInterval
                var start = 0.0
                var moved = 0f
                detectHorizontalDragGestures(onDragStart = { start = current; moved = 0f }) { _, amount ->
                    moved += amount
                    change(start - moved / pixelsPerUnit)
                }
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), range.start.toFloat()..range.endInclusive.toFloat())
                setProgress { change(it.toDouble()); true }
            },
    ) {
        val pixelsPerUnit = tickSpacing.toPx() / tickInterval
        val middle = size.width / 2
        val halfSpan = middle / pixelsPerUnit
        val low = maxOf(range.start, value - halfSpan)
        val high = minOf(range.endInclusive, value + halfSpan)
        var i = ceil((low - range.start) / tickInterval - 1e-9).toInt()
        while (true) {
            val v = range.start + i * tickInterval
            if (v > high + 1e-9) break
            val x = middle + ((v - value) * pixelsPerUnit).toFloat()
            val major = i % majorEvery == 0
            // 両端は薄くして消す
            val fade = (minOf(x, size.width - x) / (size.width * 0.18f)).coerceIn(0f, 1f)
            drawLine(
                tickColor(v).copy(alpha = (if (major) 0.9f else 0.4f) * fade),
                Offset(x, size.height * if (major) 0.2f else 0.42f), Offset(x, size.height * 0.8f),
                strokeWidth = 1.dp.toPx(),
            )
            i++
        }
        drawLine(Color.Yellow, Offset(middle, 0f), Offset(middle, size.height), strokeWidth = 2.dp.toPx())
    }
}
