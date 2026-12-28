package com.mamoru.procam

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var controller: CameraController
    private var texture: SurfaceTexture? = null
    private var permitted by mutableStateOf(false)
    /** 撮った写真を画面いっぱいに出しているか */
    private var viewing by mutableStateOf(false)

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permitted = granted
            if (granted) texture?.let(controller::start)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = CameraController(applicationContext)
        permitted = hasPermission()
        if (!permitted) requestPermission.launch(Manifest.permission.CAMERA)

        setContent {
            CameraScreen(
                controller = controller,
                permitted = permitted,
                viewing = viewing,
                onViewingChange = { viewing = it },
                onTextureReady = { surface ->
                    texture = surface
                    if (permitted) controller.start(surface)
                },
            )
        }
    }

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        // 端末の設定で許可して戻ってきたとき
        permitted = hasPermission()
        if (permitted) texture?.let(controller::start)
    }

    override fun onPause() {
        controller.stop()
        super.onPause()
    }

    /** 音量ボタンでもシャッターを切る（押したままにしても 1 枚だけ）。写真を見ているあいだは音量のまま */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        isShutterKey(keyCode) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isShutterKey(keyCode)) return super.onKeyUp(keyCode, event)
        controller.capture()
        return true
    }

    private fun isShutterKey(keyCode: Int) =
        permitted && !viewing && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)

    override fun onDestroy() {
        controller.release()
        super.onDestroy()
    }
}

/** マニュアルで操作する項目 */
private enum class Control {
    ISO, SHUTTER, WB, TINT, FOCUS;

    val title: String
        @Composable get() = when (this) {
            ISO -> "ISO"
            SHUTTER -> "SS"
            WB -> "WB"
            TINT -> stringResource(R.string.tint)
            FOCUS -> stringResource(R.string.focus)
        }

    fun isAvailable(caps: Capabilities): Boolean = when (this) {
        ISO, SHUTTER -> caps.manualSensor
        WB, TINT -> caps.manualWhiteBalance
        FOCUS -> caps.manualFocus
    }
}

/**
 * 操作の組。左右の円弧に、1 組の項目を割り当てる。ピントは同じ値を、左で大まかに、右で細かく動かす
 *
 * @param shortTitle 横向きの細い列に出す名前（英語の「Exposure」が収まらないので短くする）
 */
private enum class ControlGroup(
    @StringRes val title: Int, @StringRes val shortTitle: Int, val left: Control, val right: Control,
) {
    EXPOSURE(R.string.exposure, R.string.exposure_short, Control.SHUTTER, Control.ISO),
    COLOR(R.string.color, R.string.color, Control.TINT, Control.WB),
    FOCUS(R.string.focus, R.string.focus, Control.FOCUS, Control.FOCUS);

    fun control(corner: Corner) = if (corner == Corner.LEFT) left else right

    /** 組を選んだときに一度だけ出す説明 */
    @StringRes
    fun hint(aid: FocusAid): Int? = when (this) {
        EXPOSURE -> null
        COLOR -> R.string.color_hint
        FOCUS -> when (aid) {
            FocusAid.NONE -> R.string.focus_hint
            FocusAid.DOUBLE_IMAGE -> R.string.double_image_hint
            FocusAid.SPLIT -> R.string.split_hint
        }
    }

    /** この組を手動で動かせないカメラのとき、その理由（動かせるときと、カメラを開く前は null） */
    @StringRes
    fun unavailableReason(state: CameraUiState): Int? {
        val caps = state.capabilities
        if (state.lensId == null || left.isAvailable(caps)) return null
        return when (this) {
            EXPOSURE -> R.string.exposure_unavailable
            COLOR -> R.string.color_unavailable
            FOCUS -> if (caps.fixedFocus) R.string.focus_fixed else R.string.focus_unavailable
        }
    }
}

/** ボタンや短い知らせの下地。角の丸みをアプリ全体でそろえる（シャッターだけは丸のまま） */
val ControlShape = RoundedCornerShape(7.dp)

/** 縦向きで、上のバーの高さ */
private val TOP_BAR = 40.dp

/** 縦向きで、円弧より上（切り替え・露出計・値）に使う高さ */
private val PANEL_HEADER = 100.dp

/** 縦向きで、操作パネルに最低限いる高さ。足りない画面ではプレビューを小さくする */
private val PANEL_MIN = 206.dp

@Composable
private fun CameraScreen(
    controller: CameraController,
    permitted: Boolean,
    viewing: Boolean,
    onViewingChange: (Boolean) -> Unit,
    onTextureReady: (SurfaceTexture) -> Unit,
) {
    val state by controller.state.collectAsState()
    val context = LocalContext.current
    var group by remember { mutableStateOf(ControlGroup.EXPOSURE) }
    var toast by remember { mutableStateOf<String?>(null) }
    var toastId by remember { mutableIntStateOf(0) }
    val showText: (String) -> Unit = { text -> toast = text; toastId++ }
    val showToast: (Int) -> Unit = { showText(context.getString(it)) }
    // 画面の向き（Surface.ROTATION_*）
    val view = LocalView.current
    var rotation by remember { mutableIntStateOf(view.display?.rotation ?: Surface.ROTATION_0) }

    LaunchedEffect(rotation) { controller.setDisplayRotation(rotation) }
    LaunchedEffect(state.messageId) { state.message?.let(showText) }
    LaunchedEffect(toastId) {
        // 長い文は、読み終わるまで出しておく
        delay(if ((toast?.length ?: 0) > 32) 5000 else 2500)
        toast = null
    }
    // 動かせない組を開いたら、故障と間違えないように理由を出す
    val unavailable = group.unavailableReason(state)
    LaunchedEffect(state.lensId, group) { unavailable?.let(showToast) }
    val comparing = group == ControlGroup.COLOR && state.capabilities.manualWhiteBalance
    LaunchedEffect(comparing) { controller.setComparing(comparing) }

    // 画面の端まで広がるので（対象 SDK 35 以上）、状態表示とナビゲーションのバーのぶん内側に置く
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        val landscape = maxWidth > maxHeight
        val screenWidth = maxWidth
        val screenHeight = maxHeight
        val radius: Dp
        val previewWidth: Dp
        val previewHeight: Dp
        if (landscape) {
            radius = (screenHeight * 0.34f).coerceIn(100.dp, 170.dp)
            // 左右に円弧と操作の場所を残して、写真を真ん中に置く
            previewWidth = minOf((screenHeight - 16.dp) * 4 / 3, screenWidth - maxOf(radius + ARC_TOUCH_MARGIN, 122.dp) * 2)
            previewHeight = previewWidth * 3 / 4
        } else {
            previewHeight = minOf(screenWidth * 4 / 3, screenHeight - TOP_BAR - PANEL_MIN)
            previewWidth = previewHeight * 3 / 4
            radius = minOf(screenWidth * 0.36f, screenHeight - TOP_BAR - previewHeight - PANEL_HEADER).coerceIn(100.dp, 170.dp)
        }

        // プレビューは、向きが変わっても同じものを使い続ける（作り直すとカメラの映像が途切れる）
        Box(
            Modifier.align(if (landscape) Alignment.Center else Alignment.TopCenter)
                .padding(top = if (landscape) 0.dp else TOP_BAR)
                // センサーと同じ 4:3
                .size(previewWidth, previewHeight)
                .clipToBounds(),
        ) {
            Preview(state, controller, permitted, group, comparing, rotation, { rotation = it }, toast, onTextureReady)
        }

        val picker = @Composable { modifier: Modifier ->
            GroupPicker(group, landscape, modifier) {
                group = it
                if (it.unavailableReason(state) == null) it.hint(state.focusAid)?.let(showToast)
            }
        }
        if (landscape) {
            val side = Modifier.width((screenWidth - previewWidth) / 2 - 8.dp).height(screenHeight - radius - 6.dp)
                .padding(top = 8.dp)
            // 左：いまの明るさ、何を動かすか
            Column(side.align(Alignment.TopStart), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ExposureMeter(state.meter, state.meterMode, controller::cycleMeterMode, compact = true, meterHeight = 44.dp)
                picker(Modifier.fillMaxWidth())
                Spacer(Modifier.weight(1f))
                ValueLabel(group, Corner.LEFT, state, Modifier.padding(start = 8.dp))
            }
            // 右：保存形式と設定、露出の数字、シャッター
            Column(side.align(Alignment.TopEnd), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    FormatButton(state, controller, fontSize = 11.sp)
                    Spacer(Modifier.weight(1f))
                    SettingsMenu(state, controller)
                }
                Spacer(Modifier.height(6.dp))
                InfoColumn(state, Modifier.fillMaxWidth().padding(horizontal = 4.dp))
                Spacer(Modifier.weight(1f))
                ShutterButton(state, controller, permitted)
                Spacer(Modifier.weight(1f))
                ValueLabel(group, Corner.RIGHT, state, Modifier.align(Alignment.End).padding(end = 8.dp))
            }
        } else {
            Row(
                Modifier.fillMaxWidth().height(TOP_BAR).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FormatButton(state, controller, fontSize = 13.sp)
                Spacer(Modifier.weight(1f))
                SettingsMenu(state, controller)
            }
            Column(Modifier.fillMaxWidth().padding(top = TOP_BAR + previewHeight + 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                // 円弧の上に余裕のある画面では、そのぶんバーを太くし、段の間隔を広げる
                val roomy = (screenHeight - TOP_BAR - previewHeight - radius - PANEL_HEADER).coerceIn(0.dp, 8.dp)
                ExposureMeter(state.meter, state.meterMode, controller::cycleMeterMode, meterHeight = 40.dp + roomy / 2)
                Spacer(Modifier.height(roomy / 2))
                picker(Modifier.width(228.dp))
            }
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = radius + 2.dp),
            ) {
                ValueLabel(group, Corner.LEFT, state)
                Spacer(Modifier.weight(1f))
                ValueLabel(group, Corner.RIGHT, state)
            }
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 幅の狭い画面では、左右の値とぶつからないように詰める
                InfoColumn(state, Modifier.width((screenWidth - 224.dp).coerceIn(96.dp, 124.dp)))
                ShutterButton(state, controller, permitted)
            }
        }

        // 左右の下の角：円弧のダイヤルと、その内側のボタン
        val onUnavailable = { unavailable?.let(showToast) ?: Unit }
        GroupDial(group, Corner.LEFT, radius, state, controller, onUnavailable, Modifier.align(Alignment.BottomStart))
        GroupDial(group, Corner.RIGHT, radius, state, controller, onUnavailable, Modifier.align(Alignment.BottomEnd))
        LastPhotoButton(state, if (radius < 125.dp) 34 else 38, { onViewingChange(true) }, showToast,
            Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = 10.dp))
        FlipButton(state, controller, if (radius < 125.dp) 37 else 42, Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = 8.dp))
    }
    if (viewing) PhotoViewer(state, toast, showToast) { onViewingChange(false) }
}

/** カメラの映像と、その上に重ねる表示 */
@Composable
private fun Preview(
    state: CameraUiState,
    controller: CameraController,
    permitted: Boolean,
    group: ControlGroup,
    comparing: Boolean,
    rotation: Int,
    onRotationChange: (Int) -> Unit,
    toast: String?,
    onTextureReady: (SurfaceTexture) -> Unit,
) {
    // 像のずれを見て合わせる枠は、ピントを選んでいるときだけ出す
    val showsAid = group == ControlGroup.FOCUS && state.focusAid != FocusAid.NONE && state.capabilities.manualFocus
    val target = state.focusTarget
    val position = state.focusPosition
    val focusImage = if (showsAid && target != null && position != null && !state.measuringFocus) {
        FocusImage(state.focusAid, state.focusAidPoint, FocusAidGeometry.shift(position, target))
    } else null
    Box(Modifier.fillMaxSize()) {
        if (permitted) {
            AndroidView(
                factory = { ctx ->
                    CameraPreviewLayout(ctx).apply {
                        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) =
                                onTextureReady(s)
                            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
                            // 映像が届くたびに向きを確かめる。横向きのまま左右を入れ替えたときは大きさが変わらず、
                            // 画面が変わった知らせ（DisplayListener）では、まだ前の向きが返ることがある
                            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {
                                texture.display?.let { onRotationChange(it.rotation) }
                            }
                        }
                        texture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                            texture.rotatePreview(texture.tag as? Int)
                        }
                    }
                },
                update = { view ->
                    view.texture.tag = rotation
                    view.texture.rotatePreview(rotation)
                    view.focusImage = focusImage
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            PermissionNeeded(Modifier.align(Alignment.Center))
        }

        Box(Modifier.fillMaxSize().outsideFocusFrame(state.focusAid, state.focusAidPoint, hidden = focusImage != null)) {
            state.peaking?.let {
                Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            }
            if (state.showGrid) Grid(Modifier.fillMaxSize())
            if (state.showLevel) LevelOverlay(rotation * 90, Modifier.fillMaxSize())
        }

        // タップ：色ならグレーと比べる所を決め、ピントならピントを合わせ（像を見て合わせるときは、合う位置を測り）、
        // 露出なら明るさを測る
        if (permitted) Box(
            Modifier.fillMaxSize().pointerInput(group, showsAid) {
                detectTapGestures { offset ->
                    val point = PreviewPoint(
                        (offset.x / size.width).coerceIn(0f, 1f),
                        (offset.y / size.height).coerceIn(0f, 1f),
                    )
                    when (group) {
                        ControlGroup.COLOR -> controller.setColorPoint(point)
                        ControlGroup.FOCUS -> if (showsAid) {
                            controller.measureFocus(FocusAidGeometry.clampedPoint(
                                offset.x, offset.y, size.width.toFloat(), size.height.toFloat(),
                            ))
                        } else controller.focusAt(point)
                        ControlGroup.EXPOSURE -> controller.setMeterPoint(point)
                    }
                }
            },
        )
        PreviewMarks(state, controller, comparing, showsAid)
        if (showsAid) FocusAidFrame(state)

        state.histogram?.let { histogram ->
            HistogramView(histogram, Modifier.align(Alignment.TopStart).padding(10.dp))
        }
        LensSelector(state, controller, Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp))
        if (comparing) {
            GrayComparison(
                state.colorSample, onMatch = { controller.matchWhite() },
                Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 8.dp),
            )
        }

        // 撮ったときに一瞬暗くする
        var blink by remember { mutableStateOf(false) }
        LaunchedEffect(state.shutterCount) {
            if (state.shutterCount == 0) return@LaunchedEffect
            blink = true
            delay(90)
            blink = false
        }
        if (blink) Box(Modifier.fillMaxSize().background(Color.Black))

        if (toast != null) ToastText(toast, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
    }
}

/** 少しのあいだ出す知らせ */
@Composable
fun ToastText(text: String, modifier: Modifier = Modifier) {
    Text(
        text, color = Color.White, fontSize = 13.sp, lineHeight = 18.sp, textAlign = TextAlign.Center,
        modifier = modifier.padding(horizontal = 20.dp)
            .background(Color.Black.copy(alpha = 0.7f), ControlShape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** カメラの使用が許可されていないとき */
@Composable
private fun PermissionNeeded(modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(stringResource(R.string.permission_needed), color = Color.White)
        LabelButton(stringResource(R.string.open_settings), {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            )
        }, highlighted = true, fontSize = 14.sp)
    }
}

/**
 * 画面を回したぶん、映像を逆に回す。
 * TextureView の中身は端末を縦に持ったときの向きのまま、画面の大きさに引き伸ばされているので、それも戻す
 */
private fun TextureView.rotatePreview(rotation: Int?) {
    val w = width.toFloat()
    val h = height.toFloat()
    if (w == 0f || h == 0f) return
    val values = when (rotation) {
        Surface.ROTATION_90 -> floatArrayOf(0f, w / h, 0f, -h / w, 0f, h, 0f, 0f, 1f)
        Surface.ROTATION_180 -> floatArrayOf(-1f, 0f, w, 0f, -1f, h, 0f, 0f, 1f)
        Surface.ROTATION_270 -> floatArrayOf(0f, -w / h, w, h / w, 0f, 0f, 0f, 0f, 1f)
        else -> null
    }
    setTransform(Matrix().apply { values?.let(::setValues) })
}

/** 三分割のグリッド */
@Composable
private fun Grid(modifier: Modifier) {
    Canvas(modifier) {
        val color = Color.White.copy(alpha = 0.35f)
        for (i in 1..2) {
            val x = size.width * i / 3
            val y = size.height * i / 3
            drawLine(color, Offset(x, 0f), Offset(x, size.height), 0.5.dp.toPx())
            drawLine(color, Offset(0f, y), Offset(size.width, y), 0.5.dp.toPx())
        }
    }
}

/** 円弧に割り当てる組の切り替え */
@Composable
private fun GroupPicker(group: ControlGroup, short: Boolean, modifier: Modifier, onSelect: (ControlGroup) -> Unit) {
    Row(modifier) {
        for (item in ControlGroup.entries) {
            val chosen = item == group
            Text(
                stringResource(if (short) item.shortTitle else item.title),
                color = if (chosen) Color.Yellow else Color.White.copy(alpha = 0.75f),
                fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                maxLines = 1, softWrap = false,
                modifier = Modifier.weight(1f)
                    .background(if (chosen) Color.White.copy(alpha = 0.18f) else Color.Transparent, ControlShape)
                    .selectable(selected = chosen, role = Role.Tab) { if (!chosen) onSelect(item) }
                    .padding(vertical = 4.dp),
            )
        }
    }
}

/** 円弧のそばに出す、項目名といまの値 */
@Composable
private fun ValueLabel(group: ControlGroup, corner: Corner, state: CameraUiState, modifier: Modifier = Modifier) {
    val control = group.control(corner)
    val available = control.isAvailable(state.capabilities)
    val alpha = if (available) 1f else 0.35f
    val title = when {
        control != Control.FOCUS -> control.title
        corner == Corner.LEFT -> stringResource(R.string.coarse)
        else -> stringResource(R.string.fine)
    }
    // 読み上げは円弧のほうに任せる
    Row(modifier.clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, Modifier.alignByBaseline(), color = Color.White.copy(alpha = 0.7f * alpha), fontSize = 12.sp,
            lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
        Text(valueText(control, state), Modifier.alignByBaseline(), color = Color.White.copy(alpha = alpha),
            // 「非対応」と距離（1.86m など）は幅を取るので、真ん中の露出の数字にぶつからないように小さくする
            fontSize = when {
                !available -> 14.sp
                control == Control.FOCUS -> 17.sp
                else -> 19.sp
            }, lineHeight = 22.sp, fontWeight = FontWeight.Bold)
    }
}

/** 上のバーなどに置く、文字のボタン */
@Composable
private fun LabelButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, highlighted: Boolean = false, fontSize: TextUnit = 12.sp,
) {
    Text(
        text,
        color = if (highlighted) Color.Black else Color.White,
        fontSize = fontSize, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = modifier
            .background(if (highlighted) Color.Yellow else Color.White.copy(alpha = 0.15f), ControlShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/** 保存形式。JPEG → RAW → RAW+JPEG の順に切り替える（RAW を使えないカメラでは JPEG のまま） */
@Composable
private fun FormatButton(state: CameraUiState, controller: CameraController, fontSize: TextUnit) {
    val all = CaptureFormat.entries
    LabelButton(
        state.format.title, { controller.setFormat(all[(all.indexOf(state.format) + 1) % all.size]) },
        highlighted = state.format.raw, fontSize = fontSize,
    )
}

/** 表示の設定 */
@Composable
private fun SettingsMenu(state: CameraUiState, controller: CameraController) {
    var open by remember { mutableStateOf(false) }
    Box {
        LabelButton(stringResource(R.string.settings), { open = true })
        DropdownMenu(open, { open = false }, Modifier.background(Color(0xFF2C2C2E))) {
            @Composable
            fun item(title: String, checked: Boolean, onClick: () -> Unit) {
                val description = stringResource(if (checked) R.string.item_on else R.string.item_off, title)
                DropdownMenuItem(
                    text = { Text((if (checked) "✓ " else "　 ") + title, color = Color.White, fontSize = 15.sp) },
                    onClick = onClick,
                    modifier = Modifier.semantics { contentDescription = description },
                )
            }
            item(stringResource(R.string.grid), state.showGrid) { controller.setShowGrid(!state.showGrid) }
            item(stringResource(R.string.level), state.showLevel) { controller.setShowLevel(!state.showLevel) }
            item(stringResource(R.string.histogram), state.showHistogram) { controller.setShowHistogram(!state.showHistogram) }
            item(stringResource(R.string.peaking), state.showPeaking) { controller.setShowPeaking(!state.showPeaking) }
            HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
            for (aid in FocusAid.entries) {
                item(stringResource(R.string.focus_aid_item, stringResource(aid.title)), state.focusAid == aid) {
                    if (state.focusAid != aid) controller.setFocusAid(aid)
                    // 選んだらすぐ枠を見られるように閉じる
                    open = false
                }
            }
            HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
            for (mode in MeterMode.entries) {
                item(stringResource(R.string.metering_item, stringResource(mode.title)), state.meterMode == mode) { controller.setMeterMode(mode) }
            }
        }
    }
}

/** 最後に撮った写真。押すと画面いっぱいに出す（まだ撮っていなければ写真のアプリを開く） */
@Composable
private fun LastPhotoButton(
    state: CameraUiState, size: Int, onView: () -> Unit, onMessage: (Int) -> Unit, modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val photo = state.lastPhoto
    val view = photo != null || state.savesInFlight > 0
    val description = stringResource(if (view) R.string.view_last_photo else R.string.open_gallery)
    val button = modifier.size(size.dp).clip(ControlShape).background(Color.White.copy(alpha = 0.12f))
        .clickable {
            if (view) return@clickable onView()
            try {
                context.startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY))
            } catch (e: ActivityNotFoundException) {
                onMessage(R.string.no_gallery)
            }
        }
        .semantics { contentDescription = description }
    val thumbnail = photo?.thumbnail
    if (thumbnail != null) {
        Image(thumbnail.asImageBitmap(), null, button, contentScale = ContentScale.Crop)
    } else {
        Box(button)
    }
}

@Composable
private fun ShutterButton(state: CameraUiState, controller: CameraController, permitted: Boolean, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.shutter)
    Box(
        modifier.size(64.dp).border(4.dp, Color.White, CircleShape).padding(6.dp)
            .background(if (state.capturing) Color.Gray else Color.White, CircleShape)
            .clickable(enabled = permitted && !state.capturing) { controller.capture() }
            .semantics { contentDescription = description },
    )
}

/** 背面と前面を切り替える。切り替える先がなければ何も出さない */
@Composable
private fun FlipButton(state: CameraUiState, controller: CameraController, size: Int, modifier: Modifier = Modifier) {
    val current = state.lenses.firstOrNull { it.id == state.lensId }
    val target = state.lenses.firstOrNull { current != null && it.front != current.front }
    if (target == null) return
    Box(
        modifier.size(size.dp).clip(ControlShape).background(Color.White.copy(alpha = 0.12f))
            .clickable(enabled = !state.capturing) { controller.selectLens(target.id) },
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(if (target.front) R.string.to_front else R.string.to_back), color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, softWrap = false)
    }
}

/** 同じ向きのレンズの切り替え（iPhone 版の 0.5・1・2 と同じ）。1 つしかなければ出さない */
@Composable
private fun LensSelector(state: CameraUiState, controller: CameraController, modifier: Modifier) {
    val current = state.lenses.firstOrNull { it.id == state.lensId } ?: return
    val lenses = state.lenses.filter { it.front == current.front }
    if (lenses.size < 2) return
    Row(
        // 余白のぶん丸みを足すと、内側のボタンの角と平行に見える
        modifier.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(11.dp)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        lenses.forEach { lens ->
            val selected = lens.id == current.id
            Box(
                Modifier.size(38.dp)
                    .background(if (selected) Color.White.copy(alpha = 0.25f) else Color.Transparent, ControlShape)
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
private fun valueText(control: Control, state: CameraUiState): String {
    val caps = state.capabilities
    return when {
        control.isAvailable(caps) -> manualText(control, state.manual)
        // カメラを開くまでは、対応しているかわからない
        state.lensId == null -> "--"
        control == Control.FOCUS && caps.fixedFocus -> stringResource(R.string.fixed)
        else -> stringResource(R.string.unsupported)
    }
}

private fun manualText(control: Control, m: ManualSettings): String = when (control) {
    Control.ISO -> m.iso?.toString() ?: "--"
    Control.SHUTTER -> m.shutter?.let(ExposureScale::shutterLabel) ?: "--"
    Control.WB -> m.kelvin?.let { "${it}K" } ?: "--"
    Control.TINT -> tintText(m.tint)
    // ディオプターを距離に直す（0 は無限遠）
    Control.FOCUS -> m.focus?.let {
        when {
            it < 0.01f -> "∞"
            it <= 0.1f -> "%.0fm".format(1 / it)
            else -> "%.2fm".format(1 / it)
        }
    } ?: "--"
}

/** 円弧のダイヤル。組と左右で、動かす項目が決まる */
@Composable
private fun GroupDial(
    group: ControlGroup, corner: Corner, radius: Dp, state: CameraUiState, controller: CameraController,
    onUnavailable: () -> Unit, modifier: Modifier,
) {
    val control = group.control(corner)
    val caps = state.capabilities
    val m = state.manual
    val enabled = control.isAvailable(caps)
    val text = valueText(control, state)
    // 項目が変わったら、なぞっている途中の値を引き継がない
    key(control) {
        when (control) {
            // 1 段ごとの値にだけ数字を付ける。本物のカメラのダイヤルと同じく、SS の「1/」は省く
            Control.SHUTTER -> {
                val stops = caps.shutterStops
                ArcDial(
                    corner, radius, control.title, text,
                    ExposureScale.nearestIndex(m.shutter ?: stops.first(), stops).toDouble(),
                    { controller.setShutter(stops[it.roundToInt()]) },
                    0.0..(stops.size - 1).toDouble(), tickInterval = 1.0, degreesPerTick = 7.0, modifier, enabled, onUnavailable,
                    snap = 1.0,
                    tickLabel = { i, _ ->
                        val seconds = stops[i]
                        when {
                            !isFullStop(ExposureScale.shutterStops.indexOf(seconds)) -> null
                            seconds < 0.3 -> "${(1 / seconds).roundToInt()}"
                            else -> ExposureScale.shutterLabel(seconds)
                        }
                    },
                )
            }
            Control.ISO -> {
                val stops = caps.isoStops
                ArcDial(
                    corner, radius, control.title, text,
                    ExposureScale.nearestIndex((m.iso ?: stops.first()).toDouble(), stops.map { it.toDouble() }).toDouble(),
                    { controller.setISO(stops[it.roundToInt()]) },
                    0.0..(stops.size - 1).toDouble(), tickInterval = 1.0, degreesPerTick = 7.0, modifier, enabled, onUnavailable,
                    snap = 1.0,
                    tickLabel = { i, _ -> if (isFullStop(ExposureScale.isoStops.indexOf(stops[i]))) "${stops[i]}" else null },
                )
            }
            Control.WB -> ArcDial(
                corner, radius, control.title, text,
                (m.kelvin ?: 5500).toDouble(), { controller.setKelvin(it.roundToInt()) },
                2500.0..9000.0, tickInterval = 100.0, degreesPerTick = 4.2, modifier, enabled, onUnavailable, snap = 50.0,
                tickLabel = { i, v -> if (i % 5 == 0) "${v.roundToInt()}" else null },
            )
            // マイナスは緑、プラスはマゼンタに寄る。どちらへ回すかがわかるように目盛りに色を付ける
            Control.TINT -> ArcDial(
                corner, radius, control.title, text,
                m.tint.toDouble(), { controller.setTint(it.roundToInt()) },
                TINT_RANGE.first.toDouble()..TINT_RANGE.last.toDouble(), tickInterval = 5.0, degreesPerTick = 5.0,
                modifier, enabled, onUnavailable, snap = 1.0,
                tickLabel = { _, v -> v.roundToInt().let { if (it % 20 == 0) tintText(it) else null } },
                tickColor = { if (it < -0.5) Color.Green else if (it > 0.5) Magenta else Color.White },
            )
            // 反時計回りで遠くなり、端が無限遠。左は大まかに、右は約 1/7 の速さで細かく動かす
            Control.FOCUS -> {
                val coarse = corner == Corner.LEFT
                val nearest = caps.minFocusDiopters.coerceAtLeast(0.01f)
                ArcDial(
                    corner, radius, stringResource(if (coarse) R.string.focus_coarse else R.string.focus_fine), text,
                    (1 - (m.focus ?: 0f) / nearest).toDouble().coerceIn(0.0, 1.0),
                    { controller.setFocus((nearest * (1 - it)).toFloat()) },
                    0.0..1.0, tickInterval = if (coarse) 0.02 else 0.005, degreesPerTick = if (coarse) 4.0 else 6.5,
                    modifier, enabled, onUnavailable,
                    tickLabel = { i, v ->
                        if (i % (if (coarse) 5 else 4) == 0) distanceLabel(nearest * (1 - v)) else null
                    },
                )
            }
        }
    }
}

/** 1/3 段刻みの表の番号が、1 段ごとの切りのよい値か（表にない、カメラの限界値は -1 になる） */
private fun isFullStop(index: Int) = index >= 0 && index % 3 == 0

/** ピントの目盛りに付ける距離（m）。ディオプターを距離に直す（0 は無限遠）。ごく近い所は細かい桁まで出す */
private fun distanceLabel(diopters: Double): String {
    if (diopters < 0.01) return "∞"
    val meters = 1 / diopters
    return if (meters < 0.2) "%.3f".format(meters) else "%.2f".format(meters)
}

/** F 値と露出値（EV） */
@Composable
private fun infoItems(state: CameraUiState): List<Pair<String, String>> {
    val m = state.manual
    val aperture = state.capabilities.aperture
    val settings = if (m.shutter != null && m.iso != null) ExposureScale.settingsEV(aperture, m.shutter, m.iso) else null
    val scene = state.meter?.takeIf { !it.crushed }?.let { reading -> settings?.plus(reading.offset) }
    return listOf(
        stringResource(R.string.aperture) to if (aperture > 0) "f/%.2g".format(aperture) else "--",
        stringResource(R.string.set_ev) to (settings?.let { "%.1f".format(it) } ?: "--"),
        stringResource(R.string.scene_ev) to (scene?.let { "%.1f".format(it) } ?: "--"),
    )
}

@Composable
private fun InfoColumn(state: CameraUiState, modifier: Modifier) {
    Column(modifier) {
        for ((title, value) in infoItems(state)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), color = Color.White.copy(alpha = 0.65f), fontSize = 11.sp,
                    lineHeight = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Text(value, color = Color.White, fontSize = 13.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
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

/**
 * 露出計（−3〜+3 EV）。18% グレーに写る明るさが 0。測り方のボタンを押すと次の測り方にする。
 * 適正からのずれの数字は、バーの中の、塗っていない側に出す。
 * [meterHeight] はバーと目盛りを合わせた高さ（40dp 以上）。高くしたぶんだけ、バーと数字が大きくなる
 */
@Composable
private fun ExposureMeter(
    reading: MeterReading?, mode: MeterMode, onModeClick: () -> Unit, compact: Boolean = false, meterHeight: Dp = 40.dp,
) {
    if (compact) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MeterModeButton(mode, onModeClick, Modifier.padding(start = 8.dp))
            MeterBar(reading, Modifier.fillMaxWidth().height(meterHeight))
        }
    } else {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            MeterModeButton(mode, onModeClick)
            MeterBar(reading, Modifier.weight(1f).height(meterHeight))
        }
    }
}

/** 押すたびに名前の長さが変わっても、大きさと位置が変わらないように、大きさを決めておく */
@Composable
private fun MeterModeButton(mode: MeterMode, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.size(width = 74.dp, height = 34.dp).clip(ControlShape).background(Color.White.copy(alpha = 0.18f))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(mode.shortTitle), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, softWrap = false)
    }
}

@Composable
private fun MeterBar(reading: MeterReading?, modifier: Modifier) {
    val value = reading?.offset ?: 0f
    val correct = abs(value) < 1f / 6
    val over = abs(value) > 3
    val color = when {
        reading == null -> Color.White.copy(alpha = 0.6f)
        correct -> Color(0xFF34C759)
        // 暗い地の上でも数字を読めるように、少し明るい赤にする
        over -> Color(0xFFFF453A)
        else -> Color.Yellow
    }
    val number = when {
        reading == null -> "--"
        reading.crushed || reading.clipped -> reading.offsetText(LocalContext.current.resources)
        correct -> "±0.0"
        else -> "%+.1f".format(value)
    }
    // 画面ではバーの向きと色で見分ける。読み上げには言葉を付ける
    val description = stringResource(
        when {
            reading == null -> R.string.measuring
            correct -> R.string.correct
            value > 0 -> R.string.bright
            else -> R.string.dark
        },
    ) + " $number EV"
    val measurer = rememberTextMeasurer()
    Canvas(modifier.semantics { contentDescription = description }) {
        // 端の目盛りの数字と、範囲を超えたときの矢印が入る余白
        val inset = 12.dp.toPx()
        val width = size.width - inset * 2
        fun x(v: Float) = inset + (v + 3f) / 6f * width
        val zero = x(0f)

        // 帯。適正なら全体を緑にして、ひと目でわかるようにする
        val top = 3.dp.toPx()
        val bar = size.height - 24.dp.toPx()
        val middle = top + bar / 2
        val inTune = reading != null && correct
        drawRoundRect(if (inTune) color.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.14f),
            topLeft = Offset(inset, top), size = Size(width, bar), cornerRadius = CornerRadius(4.dp.toPx()))

        // 0 から現在値までを塗る
        if (!correct) {
            val end = x(value.coerceIn(-3f, 3f))
            drawRoundRect(color, topLeft = Offset(minOf(zero, end), top), size = Size(abs(end - zero), bar),
                cornerRadius = CornerRadius(3.dp.toPx()))
        }

        // 範囲を超えたら端に矢印
        if (over) {
            val direction = if (value > 0) 1 else -1
            val edge = x(3f * direction) + 2.dp.toPx() * direction
            drawPath(Path().apply {
                moveTo(edge, middle - 8.dp.toPx())
                lineTo(edge + 9.dp.toPx() * direction, middle)
                lineTo(edge, middle + 8.dp.toPx())
                close()
            }, color)
        }

        // 数字：適正なら真ん中、ずれていれば塗っていない側の、0 の線のそば。
        // 帯の高さに合わせるので、端末の文字の大きさの設定には合わせない（dp から決める）
        val gap = 7.dp.toPx()
        fun measure(fontSize: Float) = measurer.measure(number, TextStyle(color = color, fontSize = fontSize.toSp(),
            fontFamily = if (reading?.crushed == true) null else FontFamily.Monospace, fontWeight = FontWeight.Bold),
            softWrap = false, maxLines = 1)
        var text = measure(bar * 0.75f)
        // 「暗すぎ」などの長い言葉は、バーの半分に収まるように縮める
        val room = width / 2 - gap - 2.dp.toPx()
        if (text.size.width > room) text = measure(bar * 0.75f * room / text.size.width)
        val left = when {
            correct -> zero - text.size.width / 2
            value > 0 -> zero - gap - text.size.width
            else -> zero + gap
        }
        drawText(text, topLeft = Offset(left, middle - text.size.height / 2))
        // 0（適正）の線を帯の上にも引く
        if (!correct) drawLine(Color.White, Offset(zero, 0f), Offset(zero, top + bar + 1.dp.toPx()), strokeWidth = 2.dp.toPx())

        // 目盛り（1/3 段ごと、1 段ごとに長く）と数字
        val tickTop = top + bar + 2.dp.toPx()
        for (i in -9..9) {
            val major = i % 3 == 0
            val tx = x(i / 3f)
            drawLine(Color.White.copy(alpha = if (major) 0.9f else 0.45f), Offset(tx, tickTop),
                Offset(tx, tickTop + (if (major) 6 else 3).dp.toPx()), strokeWidth = (if (i == 0) 2 else 1).dp.toPx())
            if (major) {
                val label = measurer.measure(
                    if (i == 0) "0" else "%+d".format(i / 3),
                    TextStyle(color = Color.White.copy(alpha = 0.85f), fontSize = 11.dp.toSp(), fontFamily = FontFamily.Monospace,
                        fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Medium),
                )
                drawText(label, topLeft = Offset(tx - label.size.width / 2, tickTop + 13.dp.toPx() - label.size.height / 2))
            }
        }
    }
}

/** プレビューに重ねる印：測っている点（何段明るいかとゾーン）か色を比べる点と、ピントを合わせた所の枠 */
@Composable
private fun PreviewMarks(state: CameraUiState, controller: CameraController, comparing: Boolean, focusing: Boolean) {
    val resources = LocalContext.current.resources
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        fun position(p: PreviewPoint, size: Float) =
            IntOffset((p.x * widthPx - size / 2).roundToInt(), (p.y * heightPx - size / 2).roundToInt())

        val meterPoint = state.meterPoint ?: if (state.meterMode == MeterMode.SPOT) PreviewPoint(0.5f, 0.5f) else null
        if (comparing) {
            // 色を合わせているあいだは、測光の点の代わりに、色を比べる点を出す
            val ring = with(density) { 26.dp.toPx() }
            Box(
                Modifier.offset { position(state.colorPoint, ring) }.size(26.dp).border(2.dp, Color.White, CircleShape),
            )
        } else if (meterPoint != null && !focusing) {
            // ピントの枠を出しているあいだは、重なって見にくいので出さない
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
                Text(reading?.offsetText(resources) ?: "--", color = color, fontSize = 13.sp, lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                Text(reading?.zoneText(resources) ?: " ", color = color, fontSize = 9.sp, lineHeight = 11.sp,
                    fontWeight = FontWeight.SemiBold)
            }
        }

        // ピントを合わせた所の枠。少しして消える
        val marker = state.tapMarker
        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(marker?.id) {
            if (marker == null) return@LaunchedEffect
            visible = true
            delay(1200)
            visible = false
        }
        if (marker != null && (visible || state.focusing)) {
            val side = with(density) { 72.dp.toPx() }
            Box(Modifier.offset { position(marker.point, side) }.size(72.dp).border(1.5.dp, Color.Yellow))
        }
    }
}
