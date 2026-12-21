package com.mamoru.procam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * 水準器：基準の線と、実際の水平線を重ねて出す。
 * 真上や真下を向けているとき（端末がほぼ水平なとき）は出さない
 *
 * @param displayDegrees 画面を回している角度（端末を縦に持ったときが 0）
 */
@Composable
fun LevelOverlay(displayDegrees: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    /** 端末を縦に持ったときの画面に対する水平線の角度（度、時計回りが正） */
    var angle by remember { mutableDoubleStateOf(0.0) }
    var flat by remember { mutableStateOf(true) }

    DisposableEffect(owner) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            private var x = 0.0
            private var y = 0.0
            private var started = false

            override fun onSensorChanged(event: SensorEvent) {
                // 細かな揺れを抑える
                val k = if (started) 0.25 else 1.0
                started = true
                x += (event.values[0] - x) * k
                y += (event.values[1] - y) * k
                flat = abs(event.values[2]) > 0.92 * SensorManager.GRAVITY_EARTH
                angle = Math.toDegrees(atan2(x, y))
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        // アプリが後ろにあるあいだは止める
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> sensor?.let { sensors.registerListener(listener, it, 33_000) }
                Lifecycle.Event.ON_PAUSE -> sensors.unregisterListener(listener)
                else -> {}
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            sensors.unregisterListener(listener)
        }
    }

    Canvas(modifier) {
        if (flat) return@Canvas
        val shown = angle - displayDegrees
        val nearest = (shown / 90).roundToInt() * 90.0
        val level = abs(shown - nearest) < 0.6
        rotate(nearest.toFloat()) {
            val color = if (level) Color.Yellow else Color.White.copy(alpha = 0.7f)
            bar(color, from = -82.dp.toPx(), to = -60.dp.toPx())
            bar(color, from = 60.dp.toPx(), to = 82.dp.toPx())
        }
        rotate(shown.toFloat()) {
            val half = (if (level) 82.dp else 55.dp).toPx()
            bar(if (level) Color.Yellow else Color.White, from = -half, to = half)
        }
    }
}

private fun DrawScope.bar(color: Color, from: Float, to: Float) =
    drawLine(color, Offset(center.x + from, center.y), Offset(center.x + to, center.y), 1.5.dp.toPx())
