package com.mamoru.procam

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var controller: CameraController
    private var texture: SurfaceTexture? = null
    private var permitted by mutableStateOf(false)

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permitted = granted
            if (granted) texture?.let(controller::start)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = CameraController(applicationContext)
        permitted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!permitted) requestPermission.launch(Manifest.permission.CAMERA)

        setContent {
            CameraScreen(
                controller = controller,
                permitted = permitted,
                onTextureReady = { surface ->
                    texture = surface
                    if (permitted) controller.start(surface)
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (permitted) texture?.let(controller::start)
    }

    override fun onPause() {
        controller.stop()
        super.onPause()
    }

    override fun onDestroy() {
        controller.release()
        super.onDestroy()
    }
}

/** マニュアルで操作する項目 */
private enum class Control(val title: String) { ISO("ISO"), SHUTTER("SS"), WB("WB"), FOCUS("ピント") }

@Composable
private fun CameraScreen(
    controller: CameraController,
    permitted: Boolean,
    onTextureReady: (SurfaceTexture) -> Unit,
) {
    val state by controller.state.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var selected by remember { mutableStateOf<Control?>(null) }

    LaunchedEffect(state.messageId) {
        state.message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    // 画面の端まで広がるので（対象 SDK 35 以上）、状態表示とナビゲーションのバーのぶん内側に置く
    Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        // 上のバー：保存形式
        Row(
            Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val raw = state.format.raw
            Text(
                state.format.title,
                color = if (raw) Color.Black else Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier
                    .background(if (raw) Color.Yellow else Color.White.copy(alpha = 0.15f), RoundedCornerShape(50))
                    .clickable {
                        // JPEG → RAW → RAW+JPEG の順に切り替える（RAW を使えないカメラでは JPEG のまま）
                        val all = CaptureFormat.entries
                        controller.setFormat(all[(all.indexOf(state.format) + 1) % all.size])
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            Spacer(Modifier.weight(1f))
            FlipButton(state, controller)
            Spacer(Modifier.size(8.dp))
            // ヒストグラムのオンオフ
            Text(
                "ヒストグラム",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                modifier = Modifier
                    .background(
                        if (state.showHistogram) Color.White.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.12f),
                        RoundedCornerShape(50),
                    )
                    .clickable { controller.setShowHistogram(!state.showHistogram) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }

        // プレビュー（センサーと同じ 3:4）
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
            if (permitted) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) =
                                    onTextureReady(s)
                                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
                                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    "カメラの使用を許可してください",
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            // タップ：WB を選んでいれば白に合わせ、ピントを選んでいればピントを合わせ、ほかは明るさを測る
            Box(
                Modifier.fillMaxSize().pointerInput(selected, permitted) {
                    if (!permitted) return@pointerInput
                    detectTapGestures { offset ->
                        val point = PreviewPoint(
                            (offset.x / size.width).coerceIn(0f, 1f),
                            (offset.y / size.height).coerceIn(0f, 1f),
                        )
                        when (selected) {
                            Control.WB -> controller.whitePoint(point)
                            Control.FOCUS -> controller.focusAt(point)
                            else -> controller.setMeterPoint(point)
                        }
                    }
                },
            )
            PreviewMarks(state, controller)

            state.histogram?.let { histogram ->
                HistogramView(histogram, Modifier.align(Alignment.TopStart).padding(10.dp))
            }

            // 写真に被るのは、同じ向きのレンズが 2 つ以上あるときのレンズの切り替えだけにする
            LensSelector(state, controller, Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp))
        }

        // マニュアルパネル（プレビューとシャッターのあいだの黒い所に詰めて置く）
        ExposureMeter(state.meter, state.meterMode, controller::cycleMeterMode)
        InfoRow(state)
        Spacer(Modifier.weight(1f))
        selected?.let { Dial(it, state, controller) }

        // 4 つの項目をシャッターの左右に 2 つずつ置く
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val chip = @Composable { control: Control ->
                Chip(control, state, selected == control, Modifier.weight(1f)) {
                    val choosing = selected != control
                    selected = if (choosing) control else null
                    // 選んだときに、タップでできることを一度だけ知らせる
                    if (choosing && control == Control.WB) {
                        Toast.makeText(context, "プレビューの白い所をタップすると、そこを白に合わせます", Toast.LENGTH_SHORT).show()
                    } else if (choosing && control == Control.FOCUS) {
                        Toast.makeText(context, "プレビューをタップすると、そこにピントを合わせます", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            chip(Control.ISO)
            chip(Control.SHUTTER)
            Box(
                Modifier.padding(horizontal = 6.dp).size(64.dp).border(4.dp, Color.White, CircleShape).padding(6.dp)
                    .background(if (state.capturing) Color.Gray else Color.White, CircleShape)
                    .clickable(enabled = permitted && !state.capturing) { controller.capture() },
            )
            chip(Control.WB)
            chip(Control.FOCUS)
        }
    }
}

/** 背面と前面を切り替える。切り替える先がなければ何も出さない */
@Composable
private fun FlipButton(state: CameraUiState, controller: CameraController) {
    val current = state.lenses.firstOrNull { it.id == state.lensId }
    val target = state.lenses.firstOrNull { current != null && it.front != current.front }
    if (target == null) return
    Text(
        if (target.front) "前面へ" else "背面へ",
        color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(50))
            .clickable(enabled = !state.capturing) { controller.selectLens(target.id) }
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/** 同じ向きのレンズの切り替え（iPhone 版の 0.5・1・2 と同じ）。1 つしかなければ出さない */
@Composable
private fun LensSelector(state: CameraUiState, controller: CameraController, modifier: Modifier) {
    val current = state.lenses.firstOrNull { it.id == state.lensId } ?: return
    val lenses = state.lenses.filter { it.front == current.front }
    if (lenses.size < 2) return
    Row(
        modifier.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        lenses.forEach { lens ->
            val selected = lens.id == current.id
            Box(
                Modifier.size(38.dp)
                    .background(if (selected) Color.White.copy(alpha = 0.25f) else Color.Transparent, CircleShape)
                    .clickable(enabled = !selected && !state.capturing) { controller.selectLens(lens.id) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    lens.label,
                    color = if (selected) Color.Yellow else Color.White,
                    fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun Chip(control: Control, state: CameraUiState, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val available = when (control) {
        Control.ISO, Control.SHUTTER -> state.capabilities.manualSensor
        Control.WB -> state.capabilities.manualWhiteBalance
        Control.FOCUS -> state.capabilities.manualFocus
    }
    Column(
        modifier
            .padding(horizontal = 2.dp)
            .background(if (selected) Color.White.copy(alpha = 0.16f) else Color.Transparent, RoundedCornerShape(8.dp))
            .clickable(enabled = available, onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val alpha = if (available) 1f else 0.35f
        val title = if (control == Control.WB && state.manual.tint != 0) "WB ティント${tintText(state.manual.tint)}" else control.title
        Text(title, color = Color.White.copy(alpha = 0.7f * alpha), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(
            valueText(control, state.manual),
            color = Color.White.copy(alpha = alpha),
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

private fun valueText(control: Control, m: ManualSettings): String = when (control) {
    Control.ISO -> m.iso?.toString() ?: "--"
    Control.SHUTTER -> m.shutter?.let(ExposureScale::shutterLabel) ?: "--"
    Control.WB -> m.kelvin?.let { "${it}K" } ?: "--"
    // ディオプターを距離に直す（0 は無限遠）
    Control.FOCUS -> m.focus?.let { if (it < 0.01f) "∞" else "%.2fm".format(1 / it) } ?: "--"
}

/** 項目ごとのダイヤル（段階に吸い付くスライダー） */
@Composable
private fun Dial(control: Control, state: CameraUiState, controller: CameraController) {
    val caps = state.capabilities
    val m = state.manual
    val colors = SliderDefaults.colors(thumbColor = Color.Yellow, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f))
    val modifier = Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 16.dp)
    when (control) {
        Control.ISO -> {
            val stops = caps.isoStops
            val index = ExposureScale.nearestIndex((m.iso ?: stops.first()).toDouble(), stops.map { it.toDouble() })
            Slider(
                value = index.toFloat(),
                onValueChange = { controller.setISO(stops[it.roundToInt().coerceIn(stops.indices)]) },
                valueRange = 0f..(stops.size - 1).toFloat(),
                steps = (stops.size - 2).coerceAtLeast(0),
                colors = colors, modifier = modifier,
            )
        }
        Control.SHUTTER -> {
            val stops = caps.shutterStops
            val index = ExposureScale.nearestIndex(m.shutter ?: stops.first(), stops)
            Slider(
                value = index.toFloat(),
                onValueChange = { controller.setShutter(stops[it.roundToInt().coerceIn(stops.indices)]) },
                valueRange = 0f..(stops.size - 1).toFloat(),
                steps = (stops.size - 2).coerceAtLeast(0),
                colors = colors, modifier = modifier,
            )
        }
        Control.WB -> Slider(
            value = (m.kelvin ?: 5500).toFloat(),
            onValueChange = { controller.setKelvin((it / 100).roundToInt() * 100) },
            valueRange = 2500f..9000f,
            colors = colors, modifier = modifier,
        )
        Control.FOCUS -> Slider(
            // 左が近く、右が無限遠
            value = caps.minFocusDiopters - (m.focus ?: 0f),
            onValueChange = { controller.setFocus((caps.minFocusDiopters - it).coerceAtLeast(0f)) },
            valueRange = 0f..caps.minFocusDiopters.coerceAtLeast(0.01f),
            colors = colors, modifier = modifier,
        )
    }
}

/** F 値と露出値（EV） */
@Composable
private fun InfoRow(state: CameraUiState) {
    val m = state.manual
    val aperture = state.capabilities.aperture
    val settings = if (m.shutter != null && m.iso != null) ExposureScale.settingsEV(aperture, m.shutter, m.iso) else null
    val scene = state.meter?.takeIf { !it.crushed }?.let { reading -> settings?.plus(reading.offset) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        Info("F値（固定）", if (aperture > 0) "f/%.2g".format(aperture) else "--")
        Info("設定 EV", settings?.let { "%.1f".format(it) } ?: "--")
        Info("被写体 EV", scene?.let { "%.1f".format(it) } ?: "--")
    }
}

@Composable
private fun Info(title: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.size(6.dp))
        Text(value, color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
    }
}

/** 赤・緑・青を重ねたヒストグラム。左が暗く、右が明るい */
@Composable
private fun HistogramView(histogram: Histogram, modifier: Modifier = Modifier) {
    Canvas(
        modifier.size(width = 140.dp, height = 70.dp)
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .padding(4.dp),
    ) {
        fun channel(values: FloatArray, color: Color) {
            val path = androidx.compose.ui.graphics.Path()
            val step = size.width / (values.size - 1)
            path.moveTo(0f, size.height)
            values.forEachIndexed { i, v -> path.lineTo(i * step, size.height * (1 - v)) }
            path.lineTo(size.width, size.height)
            path.close()
            // 色を足し合わせて重ねる（3 色が重なると白になる）
            drawPath(path, color.copy(alpha = 0.7f), blendMode = androidx.compose.ui.graphics.BlendMode.Plus)
        }
        channel(histogram.red, Color(0xFFFF3B30))
        channel(histogram.green, Color(0xFF34C759))
        channel(histogram.blue, Color(0xFF0A84FF))
    }
}

/** 露出計（−3〜+3 EV）。18% グレーに写る明るさが 0。測り方のボタンを押すと次の測り方にする */
@Composable
private fun ExposureMeter(reading: MeterReading?, mode: MeterMode, onModeClick: () -> Unit) {
    val offset = reading?.offset
    val value = offset ?: 0f
    val correct = abs(value) < 1f / 6
    val over = abs(value) > 3
    val color = when {
        correct -> Color(0xFF34C759)
        over -> Color.Red
        else -> Color.Yellow
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.size(width = 112.dp, height = 40.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when { offset == null -> "測光中"; correct -> "適正"; value > 0 -> "明るい"; else -> "暗い" },
                    color = color, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, lineHeight = 12.sp,
                )
                Spacer(Modifier.size(4.dp))
                Text(
                    mode.title,
                    color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold, lineHeight = 11.sp,
                    modifier = Modifier
                        .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(50))
                        .clickable(onClick = onModeClick)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            Text(
                when {
                    reading == null -> "--"
                    reading.crushed || reading.clipped -> reading.offsetText
                    correct -> "±0.0"
                    else -> "%+.1f".format(value)
                },
                color = color, fontSize = 20.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                lineHeight = 24.sp,
            )
        }
        Canvas(Modifier.weight(1f).height(28.dp)) {
            val inset = 12.dp.toPx()
            val width = size.width - inset * 2
            fun x(v: Float) = inset + (v + 3f) / 6f * width
            val top = 3.dp.toPx()
            val bar = 12.dp.toPx()
            drawRoundRect(Color.White.copy(alpha = 0.14f), topLeft = Offset(inset, top),
                size = androidx.compose.ui.geometry.Size(width, bar))
            val clamped = value.coerceIn(-3f, 3f)
            val left = minOf(x(0f), x(clamped))
            drawRect(color, topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(maxOf(abs(x(clamped) - x(0f)), 3f), bar))
            for (i in -9..9) {
                val major = i % 3 == 0
                val tx = x(i / 3f)
                drawLine(Color.White.copy(alpha = if (major) 0.9f else 0.45f), Offset(tx, top + bar + 2),
                    Offset(tx, top + bar + if (major) 10 else 6), strokeWidth = if (i == 0) 3f else 2f)
            }
            drawLine(Color.White, Offset(x(0f), top - 3), Offset(x(0f), top + bar + 1), strokeWidth = 4f)
        }
    }
}

/** プレビューに重ねる印：測っている点（何段明るいかとゾーン）と、タップした所の印 */
@Composable
private fun PreviewMarks(state: CameraUiState, controller: CameraController) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        fun position(p: PreviewPoint, size: Float) =
            IntOffset((p.x * widthPx - size / 2).roundToInt(), (p.y * heightPx - size / 2).roundToInt())

        val meterPoint = state.meterPoint ?: if (state.meterMode == MeterMode.SPOT) PreviewPoint(0.5f, 0.5f) else null
        if (meterPoint != null) {
            val ring = with(density) { 22.dp.toPx() }
            Box(
                Modifier.offset { position(meterPoint, ring) }.size(22.dp)
                    .border(1.5.dp, Color.White, CircleShape),
            )
            val reading = state.pointReading
            val warn = reading != null && (reading.clipped || reading.crushed)
            // 札は丸の下に出す。押すと点を消す
            Column(
                Modifier
                    .offset {
                        val p = position(meterPoint, ring)
                        IntOffset(p.x - with(density) { 24.dp.roundToPx() }, p.y + ring.roundToInt() + 4)
                    }
                    .size(width = 70.dp, height = 36.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .clickable(enabled = state.meterPoint != null) { controller.setMeterPoint(null) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val color = if (warn) Color.Red else Color.White
                Text(reading?.offsetText ?: "--", color = color, fontSize = 13.sp, lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                Text(reading?.zoneText ?: " ", color = color, fontSize = 9.sp, lineHeight = 11.sp,
                    fontWeight = FontWeight.SemiBold)
            }
        }

        // タップした所の印：WB は白い丸、ピントは黄色の四角。少しして消える
        val marker = state.tapMarker
        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(marker?.id) {
            if (marker == null) return@LaunchedEffect
            visible = true
            delay(1200)
            visible = false
        }
        if (marker != null && (visible || (!marker.whiteBalance && state.focusing))) {
            val sizeDp = if (marker.whiteBalance) 44.dp else 72.dp
            val sizePx = with(density) { sizeDp.toPx() }
            Box(
                Modifier.offset { position(marker.point, sizePx) }.size(sizeDp)
                    .border(
                        if (marker.whiteBalance) 2.dp else 1.5.dp,
                        if (marker.whiteBalance) Color.White else Color.Yellow,
                        if (marker.whiteBalance) CircleShape else RoundedCornerShape(0.dp),
                    ),
            )
        }
    }
}
