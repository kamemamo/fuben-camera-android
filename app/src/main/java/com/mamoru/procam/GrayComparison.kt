package com.mamoru.procam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

val Magenta = Color(0xFFFF59FF)
private val Correct = Color(0xFF34C759)

/**
 * 写った色と、同じ明るさのグレーを並べて比べる。
 * 白かグレーの物を写し、2 つの境目が見えなくなるまで WB とティントを回す練習に使う
 */
@Composable
fun GrayComparison(sample: ColorSample?, onMatch: () -> Unit, modifier: Modifier = Modifier) {
    val usable = sample?.usable == true
    Column(
        modifier
            .width(120.dp)
            .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
            // パネルの上を押しても、比べる点が動かないようにする
            .pointerInput(Unit) { detectTapGestures {} }
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Chips(sample)
        // 比べられないときの理由
        val problem = when {
            sample == null -> null
            sample.tooBright -> R.string.compare_too_bright
            sample.tooDark -> R.string.compare_too_dark
            else -> null
        }
        if (problem != null) {
            Box(Modifier.fillMaxWidth().height(55.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(problem), color = Color.White, fontSize = 11.sp, lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            }
        } else {
            CastBar(sample?.warmth, stringResource(R.string.blue), Color(0xFF0A84FF), stringResource(R.string.yellow), Color.Yellow)
            CastBar(sample?.magenta, stringResource(R.string.green), Color.Green, stringResource(R.string.magenta), Magenta)
        }
        Box(
            Modifier.fillMaxWidth().height(32.dp).alpha(if (usable) 1f else 0.4f)
                .background(Color.White.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                .clickable(enabled = usable, onClickLabel = stringResource(R.string.match_description), onClick = onMatch),
            contentAlignment = Alignment.Center,
        ) {
            Text(stringResource(R.string.match), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** 境目で見比べられるように、すき間を空けずに並べる */
@Composable
private fun Chips(sample: ColorSample?) {
    val empty = Color.White.copy(alpha = 0.15f)
    val description = description(sample)
    Column(
        Modifier.clearAndSetSemantics { contentDescription = description },
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(6.dp))) {
            Box(Modifier.weight(1f).fillMaxHeight().background(sample?.let { Color(it.red, it.green, it.blue) } ?: empty))
            Box(Modifier.weight(1f).fillMaxHeight().background(sample?.gray?.coerceIn(0f, 1f)?.let { Color(it, it, it) } ?: empty))
        }
        Row(Modifier.fillMaxWidth()) {
            for (name in listOf(R.string.captured_color, R.string.gray)) {
                Text(stringResource(name), Modifier.weight(1f), color = Color.White.copy(alpha = 0.8f), fontSize = 10.sp,
                    lineHeight = 12.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun description(sample: ColorSample?): String {
    if (sample == null || !sample.usable) return stringResource(R.string.comparison)
    val casts = buildList {
        if (abs(sample.warmth) >= ColorSample.TOLERANCE) add(if (sample.warmth > 0) R.string.leans_yellow else R.string.leans_blue)
        if (abs(sample.magenta) >= ColorSample.TOLERANCE) add(if (sample.magenta > 0) R.string.leans_magenta else R.string.leans_green)
    }.ifEmpty { listOf(R.string.no_cast) }
    val text = casts.map { stringResource(it) }.joinToString(stringResource(R.string.list_separator))
    return stringResource(R.string.comparison_result, text)
}

/** 色の偏りを左右の位置で出すバー（端が 1 段）。真ん中なら偏りなし（緑の印になる） */
@Composable
private fun CastBar(value: Float?, low: String, lowColor: Color, high: String, highColor: Color) {
    Column(Modifier.clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Canvas(Modifier.fillMaxWidth().height(9.dp)) {
            val bar = 4.dp.toPx()
            drawRoundRect(
                Brush.horizontalGradient(listOf(lowColor, Color.Gray, highColor)),
                topLeft = Offset(0f, (size.height - bar) / 2), size = Size(size.width, bar),
                cornerRadius = CornerRadius(bar / 2), alpha = 0.8f,
            )
            drawLine(Color.White.copy(alpha = 0.7f), Offset(center.x, 0f), Offset(center.x, size.height), 1.dp.toPx())
            if (value != null) {
                val radius = size.height / 2
                val spot = Offset(center.x + value.coerceIn(-1f, 1f) * (size.width / 2 - radius), center.y)
                drawCircle(if (abs(value) < ColorSample.TOLERANCE) Correct else Color.White, radius, spot)
                drawCircle(Color.Black.copy(alpha = 0.5f), radius, spot, style = Stroke(1.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Text(low, color = Color.White.copy(alpha = 0.8f), fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Text(high, color = Color.White.copy(alpha = 0.8f), fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
