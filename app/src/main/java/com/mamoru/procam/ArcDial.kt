package com.mamoru.procam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** 円弧の中心にする、画面の下の角 */
enum class Corner { LEFT, RIGHT }

/** 目盛りの帯の幅。輪が小さい画面では細くして、角の内側にボタンを置く場所を残す */
private fun bandWidth(radius: Dp) = (radius * 0.4f).coerceAtMost(50.dp)

/** 帯の外側で、指を受ける幅。円弧の部品は、半径にこの幅を足した大きさの正方形になる */
val ARC_TOUCH_MARGIN = 14.dp

/**
 * 画面の下の角を中心にした、円弧のダイヤル（iPhone 版と同じ）。親指で弧に沿ってなぞって値を変える。
 * 目盛りは時計回りに大きくなり、斜め 45° の黄色い線の所がいまの値になる
 *
 * @param radius 帯の外側の半径
 * @param tickInterval 目盛り 1 本あたりの値
 * @param degreesPerTick 目盛り 1 本あたりの角度。輪が小さいときは、数字が重ならないように広げる
 * @param onDisabledTouch 動かせないとき（enabled が false）に輪に触れたら呼ぶ
 * @param snap 値を丸める単位（null なら連続）
 * @param tickLabel 目盛りに付ける数字（null なら短い目盛りだけ）。引数は端から数えた番号と値
 * @param tickColor 目盛りの色（値ごと）
 */
@Composable
fun ArcDial(
    corner: Corner,
    radius: Dp,
    label: String,
    valueText: String,
    value: Double,
    onValueChange: (Double) -> Unit,
    range: ClosedFloatingPointRange<Double>,
    tickInterval: Double,
    degreesPerTick: Double,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onDisabledTouch: () -> Unit = {},
    snap: Double? = null,
    tickLabel: (Int, Double) -> String?,
    tickColor: (Double) -> Color = { Color.White },
) {
    val current by rememberUpdatedState(value)
    val change by rememberUpdatedState(onValueChange)
    val disabledTouch by rememberUpdatedState(onDisabledTouch)
    // なぞっているあいだの、丸める前の値（輪が指に遅れずついてくるように、こちらで描く）
    var dragValue by remember { mutableStateOf<Double?>(null) }
    val degreesPerUnit = degreesPerTick * (130.dp / radius).coerceIn(1f, 1.4f) / tickInterval
    fun rounded(v: Double) = (if (snap != null) (v / snap).roundToInt() * snap else v).coerceIn(range)

    val measurer = rememberTextMeasurer(cacheSize = 64)
    val labelStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

    Canvas(
        modifier
            .size(radius + ARC_TOUCH_MARGIN)
            .clipToBounds()
            // 画面の左右の端からなぞると「戻る」になるので、輪の所だけ止める
            .systemGestureExclusion()
            .pointerInput(corner, radius, range, degreesPerUnit, snap, enabled) {
                val outer = size.width.toFloat()
                val inner = (radius - bandWidth(radius) - ARC_TOUCH_MARGIN).toPx()
                val center = Offset(if (corner == Corner.LEFT) 0f else size.width.toFloat(), size.height.toFloat())
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // 帯から外れた所（角の内側と外側）では回さない
                    if ((down.position - center).getDistance() !in inner..outer) return@awaitEachGesture
                    down.consume()
                    if (!enabled) {
                        disabledTouch()
                        return@awaitEachGesture
                    }
                    var previous = down.position - center
                    var turned = current
                    var sent = current
                    try {
                        dragValue = turned
                        while (true) {
                            val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!pointer.pressed) break
                            val next = pointer.position - center
                            val angle = atan2(
                                previous.x * next.y - previous.y * next.x,
                                previous.x * next.x + previous.y * next.y,
                            ) * 180 / PI
                            // 角の近くでは少しの動きで角度が大きく変わるので、内側ほど効きを弱める
                            val damping = (next.getDistance() / (radius.toPx() * 0.6f)).coerceAtMost(1f)
                            turned = (turned - angle * damping / degreesPerUnit).coerceIn(range)
                            dragValue = turned
                            val value = rounded(turned)
                            if (value != sent) {
                                sent = value
                                change(value)
                            }
                            previous = next
                            pointer.consume()
                        }
                    } finally {
                        dragValue = null
                    }
                }
            }
            .semantics {
                contentDescription = label
                stateDescription = valueText
                progressBarRangeInfo =
                    ProgressBarRangeInfo(value.toFloat(), range.start.toFloat()..range.endInclusive.toFloat())
                setProgress { if (enabled) change(rounded(it.toDouble())); enabled }
            },
    ) {
        val alpha = if (enabled) 1f else 0.35f
        val shown = dragValue ?: value
        val outer = radius.toPx()
        val band = bandWidth(radius).toPx()
        val center = Offset(if (corner == Corner.LEFT) 0f else size.width, size.height)
        // いまの値を指す角度（真上が 0°、時計回り）
        val pointer = if (corner == Corner.LEFT) 45.0 else -45.0
        fun point(r: Float, degrees: Double): Offset {
            val t = degrees * PI / 180
            return Offset(center.x + r * sin(t).toFloat(), center.y - r * cos(t).toFloat())
        }

        drawCircle(
            Color.White.copy(alpha = (if (dragValue == null) 0.10f else 0.16f) * alpha),
            outer - band / 2, center, style = Stroke(band),
        )

        // 目盛りと数字（見える 90° ぶんだけ）
        val visible = 45.0
        val halfSpan = visible / degreesPerUnit
        val first = maxOf(ceil((shown - halfSpan - range.start) / tickInterval - 1e-6).toInt(), 0)
        val last = floor((minOf(shown + halfSpan, range.endInclusive) - range.start) / tickInterval + 1e-6).toInt()
        for (i in first..last) {
            val v = range.start + i * tickInterval
            val offset = (v - shown) * degreesPerUnit
            val angle = pointer + offset
            // 画面の端に近い目盛りは薄くする
            val fade = ((visible - abs(offset)) / 10).coerceIn(0.0, 1.0).toFloat() * alpha
            val text = tickLabel(i, v)
            drawLine(
                tickColor(v).copy(alpha = (if (text == null) 0.5f else 0.95f) * fade),
                point(outer - 4.dp.toPx(), angle),
                point(outer - (if (text == null) 11.dp else 17.dp).toPx(), angle),
                strokeWidth = (if (text == null) 1.dp else 1.5.dp).toPx(),
            )
            if (text != null) {
                val layout = measurer.measure(text, labelStyle)
                val position = point(outer - 30.dp.toPx(), angle)
                rotate(angle.toFloat(), position) {
                    drawText(
                        layout, Color.White.copy(alpha = 0.9f * fade),
                        position - Offset(layout.size.width / 2f, layout.size.height / 2f),
                    )
                }
            }
        }

        // いまの値を指す線（数字に重ならないよう、目盛りの所だけに引く）
        drawLine(
            Color.Yellow.copy(alpha = alpha),
            point(outer + 5.dp.toPx(), pointer), point(outer - 19.dp.toPx(), pointer),
            strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round,
        )
    }
}
