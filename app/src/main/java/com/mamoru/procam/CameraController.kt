package com.mamoru.procam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaActionSound
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** 保存形式 */
enum class CaptureFormat(val title: String, val jpeg: Boolean, val raw: Boolean) {
    JPEG("JPEG", jpeg = true, raw = false),
    RAW("RAW", jpeg = false, raw = true),
    RAW_JPEG("RAW+JPEG", jpeg = true, raw = true),
}

/** カメラでできること */
data class Capabilities(
    val manualSensor: Boolean = false,
    val manualWhiteBalance: Boolean = false,
    val raw: Boolean = false,
    val isoRange: IntRange = 100..3200,
    val minShutter: Double = 1.0 / 8000,
    val maxShutter: Double = 1.0 / 3,
    /** いちばん近くでピントが合う距離（ディオプター。0 はピント固定） */
    val minFocusDiopters: Float = 0f,
    val aperture: Float = 0f,
) {
    val manualFocus: Boolean get() = manualSensor && minFocusDiopters > 0f
    val isoStops: List<Int> get() = ExposureScale.isoStops(isoRange.first, isoRange.last)
    val shutterStops: List<Double> get() = ExposureScale.shutterStops(minShutter, maxShutter)
}

/** 手動で固定している値。自動はなく、null は「まだ決めていない」 */
data class ManualSettings(
    val iso: Int? = null,
    val shutter: Double? = null,
    val kelvin: Int? = null,
    /** ピントの位置（ディオプター。0 が無限遠） */
    val focus: Float? = null,
)

/** アプリから使えるカメラ（レンズ）。label は背面なら「1×」のような倍率、前面なら「前面」 */
data class Lens(val id: String, val front: Boolean, val label: String, val ratio: Float)

data class CameraUiState(
    val lenses: List<Lens> = emptyList(),
    val lensId: String? = null,
    val capabilities: Capabilities = Capabilities(),
    val manual: ManualSettings = ManualSettings(),
    /** 露出計：18% グレーに写る明るさを 0 として、何段明るいか */
    val meter: Float? = null,
    val format: CaptureFormat = CaptureFormat.JPEG,
    val capturing: Boolean = false,
    val message: String? = null,
    val messageId: Long = 0,
    val showHistogram: Boolean = false,
    val histogram: Histogram? = null,
)

/** 赤・緑・青のヒストグラム（64 区間、いちばん高い山を 1 とする） */
class Histogram(val red: FloatArray, val green: FloatArray, val blue: FloatArray)

/**
 * Camera2 でカメラを動かす。自動は使わず、起動直後にカメラが測った値で固定し、
 * そのあとは手で決めた ISO・SS・WB・ピントで写す（iPhone 版と同じ考え方）。
 * カメラへの操作はすべて camera スレッドの上で行う。
 */
class CameraController(private val context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state

    private var cameraId: String? = null
    /** 次に開くカメラ（レンズを切り替えたとき） */
    private var requestedId: String? = null
    private var texture: SurfaceTexture? = null
    /** 開いている途中で切り替えたとき、古い方を閉じるための番号 */
    private var openGeneration = 0
    private var characteristics: CameraCharacteristics? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var analysisReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    /** 起動直後は自動で測り、この時刻を過ぎて落ち着いたら手動で固定する */
    private var lockNotBefore = Long.MAX_VALUE
    private var lastResult: TotalCaptureResult? = null
    /** 自動の WB のときのゲインと色の変換。色温度を変えるときの基準にする */
    private var baseGains: RggbChannelVector? = null
    private var baseKelvin = 5500
    private var colorTransform: ColorSpaceTransform? = null

    private var pendingRawResult: TotalCaptureResult? = null
    private var pendingRawImage: Image? = null
    private var pendingName = ""
    /** 撮影中のファイルのうち、まだ保存していない数 */
    private var pendingFiles = 0
    private var lastMeterTime = 0L

    /** シャッター音（標準のカメラと同じ音。消す設定は付けない） */
    private val shutterSound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }

    private var deviceRotation = 0
    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            deviceRotation = ((orientation + 45) / 90 * 90) % 360
        }
    }

    // ---- 起動と停止

    /** プレビューの SurfaceTexture ができたら呼ぶ */
    fun start(texture: SurfaceTexture) {
        orientationListener.enable()
        handler.post {
            this.texture = texture
            open(texture)
        }
    }

    /** レンズを切り替える。ISO・SS は新しいレンズで使える段階に合わせ、WB の基準とピントは測り直す */
    fun selectLens(id: String) = handler.post {
        if (id == cameraId) return@post
        val tex = texture ?: return@post
        close()
        requestedId = id
        open(tex)
    }

    fun stop() {
        orientationListener.disable()
        handler.post { close() }
    }

    fun release() {
        stop()
        shutterSound.release()
        thread.quitSafely()
    }

    @SuppressLint("MissingPermission")
    private fun open(texture: SurfaceTexture) {
        if (device != null) return
        val lenses = _state.value.lenses.ifEmpty { findLenses() }
        val id = requestedId?.takeIf { want -> lenses.any { it.id == want } }
            ?: lenses.firstOrNull { !it.front }?.id
            ?: lenses.firstOrNull()?.id
        if (id == null) {
            message("使えるカメラが見つかりませんでした。")
            return
        }
        val chars = manager.getCameraCharacteristics(id)
        val switched = cameraId != null && cameraId != id
        cameraId = id
        characteristics = chars
        val caps = capabilities(chars)
        if (switched) {
            // WB の基準のゲインはレンズごとに違うので測り直す。ピントの範囲も違うので決め直す
            baseGains = null
            colorTransform = null
            lastResult = null
        }
        _state.update { s ->
            val m = s.manual
            s.copy(
                lenses = lenses,
                lensId = id,
                capabilities = caps,
                meter = if (switched) null else s.meter,
                manual = if (!switched) m else m.copy(
                    iso = m.iso?.let { iso ->
                        caps.isoStops.getOrNull(ExposureScale.nearestIndex(iso.toDouble(), caps.isoStops.map { it.toDouble() }))
                    },
                    shutter = m.shutter?.let { caps.shutterStops.getOrNull(ExposureScale.nearestIndex(it, caps.shutterStops)) },
                    focus = null,
                ),
            )
        }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        // プレビューも写真もセンサーと同じ 4:3 にする
        val preview = largest43(map.getOutputSizes(SurfaceTexture::class.java), maxWidth = 1920)
        texture.setDefaultBufferSize(preview.width, preview.height)
        previewSurface = Surface(texture)

        analysisReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ reader -> reader.acquireLatestImage()?.use(::meter) }, handler)
        }
        val jpegSize = largest43(map.getOutputSizes(ImageFormat.JPEG))
        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader -> reader.acquireNextImage()?.use(::saveJpeg) }, handler)
        }
        rawReader = if (caps.raw) {
            val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width * it.height }
            ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                setOnImageAvailableListener({ reader ->
                    pendingRawImage?.close()
                    pendingRawImage = reader.acquireNextImage()
                    saveRawIfReady()
                }, handler)
            }
        } else null

        val generation = ++openGeneration
        manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (generation != openGeneration || previewSurface == null) {
                    camera.close()
                    return
                }
                device = camera
                createSession(camera)
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                device = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                device = null
                message("カメラを開けませんでした（エラー $error）")
            }
        })
    }

    private fun createSession(camera: CameraDevice) {
        val surfaces = listOfNotNull(previewSurface, analysisReader?.surface, jpegReader?.surface, rawReader?.surface)
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            surfaces.map { OutputConfiguration(it) },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    lockNotBefore = SystemClock.elapsedRealtime() + 1000
                    updatePreview()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    message("カメラの準備に失敗しました。")
                }
            },
        )
        camera.createCaptureSession(config)
    }

    private fun close() {
        openGeneration++
        session?.close(); session = null
        device?.close(); device = null
        analysisReader?.close(); analysisReader = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        pendingRawImage?.close(); pendingRawImage = null
        previewSurface?.release(); previewSurface = null
    }

    /** アプリから開けるカメラを並べる。背面はメインのカメラを 1× とした倍率で呼ぶ */
    private fun findLenses(): List<Lens> {
        data class Info(val id: String, val front: Boolean, val equivalent: Float)
        val infos = manager.cameraIdList.mapNotNull { id ->
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return@mapNotNull null
            if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) return@mapNotNull null
            val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val diagonal = sensor?.let { kotlin.math.hypot(it.width, it.height) } ?: 0f
            // 35mm 判に直した焦点距離
            val equivalent = if (diagonal > 0) focal * 43.27f / diagonal else focal
            Info(id, facing == CameraCharacteristics.LENS_FACING_FRONT, equivalent)
        }
        val main = infos.firstOrNull { !it.front }?.equivalent ?: 0f
        return infos.map { info ->
            val ratio = if (main > 0) info.equivalent / main else 1f
            val label = when {
                info.front -> "前面"
                abs(ratio - ratio.roundToInt()) < 0.05f -> "${ratio.roundToInt()}×"
                else -> "%.1f×".format(ratio)
            }
            Lens(info.id, info.front, label, ratio)
        }.sortedWith(compareBy({ it.front }, { it.ratio }))
    }

    private fun capabilities(chars: CameraCharacteristics): Capabilities {
        val list = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        return Capabilities(
            manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in list,
            manualWhiteBalance = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in list,
            raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in list,
            isoRange = if (iso != null) iso.lower..iso.upper else 100..3200,
            minShutter = (exposure?.lower ?: 125_000L) / 1e9,
            // 1 秒より長い露光はプレビューが止まるので、ここでは 1 秒までにする
            maxShutter = min((exposure?.upper ?: 333_000_000L) / 1e9, 1.0),
            minFocusDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
        )
    }

    private fun largest43(sizes: Array<Size>, maxWidth: Int = Int.MAX_VALUE): Size {
        val fourThree = sizes.filter { it.width * 3 == it.height * 4 && it.width <= maxWidth }
        return (fourThree.ifEmpty { sizes.filter { it.width <= maxWidth }.ifEmpty { sizes.toList() } })
            .maxBy { it.width * it.height }
    }

    // ---- 手動の値

    fun setISO(value: Int) = updateManual { m ->
        m.copy(iso = value, shutter = m.shutter ?: currentShutterStop())
    }

    fun setShutter(seconds: Double) = updateManual { m ->
        m.copy(shutter = seconds, iso = m.iso ?: currentIsoStop())
    }

    fun setKelvin(value: Int) = updateManual { it.copy(kelvin = value) }

    fun setFocus(diopters: Float) = updateManual { it.copy(focus = diopters) }

    fun setShowHistogram(show: Boolean) {
        _state.update { it.copy(showHistogram = show, histogram = null) }
    }

    fun setFormat(format: CaptureFormat) {
        if (format.raw && !_state.value.capabilities.raw) {
            message("このカメラは RAW に対応していません。")
            return
        }
        _state.update { it.copy(format = format) }
    }

    private fun updateManual(change: (ManualSettings) -> ManualSettings) {
        _state.update { it.copy(manual = change(it.manual)) }
        handler.post { updatePreview() }
    }

    private fun currentIsoStop(): Int? {
        val iso = lastResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        val stops = _state.value.capabilities.isoStops
        return stops[ExposureScale.nearestIndex(iso.toDouble(), stops.map { it.toDouble() })]
    }

    private fun currentShutterStop(): Double? {
        val ns = lastResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val stops = _state.value.capabilities.shutterStops
        return stops[ExposureScale.nearestIndex(ns / 1e9, stops)]
    }

    /** 自動はないので、まだ決めていない値は、カメラが測った値（近い段階に丸める）で固定する */
    private fun lockUnsetValues(result: TotalCaptureResult) {
        if (SystemClock.elapsedRealtime() < lockNotBefore) return
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        if (aeState == CaptureResult.CONTROL_AE_STATE_SEARCHING) return
        val caps = _state.value.capabilities
        val m = _state.value.manual
        var next = m
        if (caps.manualSensor) {
            if (m.iso == null) next = next.copy(iso = currentIsoStop())
            if (m.shutter == null) next = next.copy(shutter = currentShutterStop())
        }
        // WB の基準（自動で測ったゲイン）は、まだないときだけ取る。レンズを替えたときも取り直す
        var baseChanged = false
        if (caps.manualWhiteBalance && baseGains == null) {
            val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            if (gains != null) {
                colorTransform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                baseGains = gains
                baseKelvin = (WhiteBalance.kelvin(gains) / 100f).roundToInt() * 100
                baseChanged = true
                if (m.kelvin == null) next = next.copy(kelvin = baseKelvin)
            }
        }
        if (caps.manualFocus && m.focus == null) {
            next = next.copy(focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f)
        }
        if (next != m) _state.update { it.copy(manual = next) }
        if (next != m || baseChanged) updatePreview()
    }

    /** 手動の値をリクエストに入れる。まだ決めていない項目は自動のまま測る */
    private fun applyManual(builder: CaptureRequest.Builder) {
        val m = _state.value.manual
        val caps = _state.value.capabilities
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        if (caps.manualSensor && m.iso != null && m.shutter != null) {
            val ns = (m.shutter * 1e9).toLong()
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, m.iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, ns)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        val base = baseGains
        if (caps.manualWhiteBalance && m.kelvin != null && base != null) {
            val gains = WhiteBalance.gains(m.kelvin, base, baseKelvin)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
            colorTransform?.let { builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        if (caps.manualFocus && m.focus != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, m.focus)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    private fun updatePreview() {
        val s = session ?: return
        val camera = device ?: return
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        previewSurface?.let(builder::addTarget)
        analysisReader?.surface?.let(builder::addTarget)
        applyManual(builder)
        s.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
            ) {
                lastResult = result
                lockUnsetValues(result)
            }
        }, handler)
    }

    // ---- 露出計

    /** 映像の明るさを自分で測る（中央重点：中央の半分を 75%、全体を 25%）。18% グレーが 0 */
    private fun meter(image: Image) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMeterTime < 100) return
        lastMeterTime = now
        val plane = image.planes[0]
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val withHistogram = _state.value.showHistogram
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val bins = 64
        val red = IntArray(bins)
        val green = IntArray(bins)
        val blue = IntArray(bins)
        var all = 0.0
        var allCount = 0
        var center = 0.0
        var centerCount = 0
        val step = 4
        for (y in 0 until height step step) {
            for (x in 0 until width step step) {
                val luma = (buffer.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF) / 255.0
                // ガンマを外して光の量に直す
                val linear = luma.pow(2.2)
                all += linear; allCount++
                if (x in width / 4 until width * 3 / 4 && y in height / 4 until height * 3 / 4) {
                    center += linear; centerCount++
                }
                if (withHistogram) {
                    // 色の情報（U・V）は縦横半分の大きさなので、位置も半分にする
                    val u = (uPlane.buffer.get((y / 2) * uPlane.rowStride + (x / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
                    val v = (vPlane.buffer.get((y / 2) * vPlane.rowStride + (x / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
                    val l = luma * 255
                    fun bin(value: Double) = (value.coerceIn(0.0, 255.0) * bins / 256).toInt()
                    red[bin(l + 1.402 * v)]++
                    green[bin(l - 0.344 * u - 0.714 * v)]++
                    blue[bin(l + 1.772 * u)]++
                }
            }
        }
        if (allCount == 0 || centerCount == 0) return
        val value = 0.75 * center / centerCount + 0.25 * all / allCount
        val offset = (ln(max(value, 0.0001) / 0.18) / ln(2.0)).toFloat()
        val histogram = if (withHistogram) histogram(red, green, blue) else null
        _state.update { it.copy(meter = offset, histogram = histogram) }
    }

    private fun histogram(red: IntArray, green: IntArray, blue: IntArray): Histogram? {
        // 両端（白飛び・黒つぶれ）の山で全体がつぶれないよう、内側の最大値でそろえる
        val inner = 1 until red.size - 1
        val peak = inner.maxOf { maxOf(red[it], green[it], blue[it]) }
        if (peak == 0) return null
        fun normalize(values: IntArray) = FloatArray(values.size) { minOf(values[it].toFloat() / peak, 1f) }
        return Histogram(normalize(red), normalize(green), normalize(blue))
    }

    // ---- 撮影

    fun capture() = handler.post {
        val s = session ?: return@post
        val camera = device ?: return@post
        if (pendingFiles > 0) return@post
        val format = _state.value.format
        val withRaw = format.raw && rawReader != null
        // RAW だけを選んでいても、RAW を使えないカメラでは JPEG で撮る
        val withJpeg = format.jpeg || !withRaw
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        if (withJpeg) jpegReader?.surface?.let(builder::addTarget)
        if (withRaw) rawReader?.surface?.let(builder::addTarget)
        applyManual(builder)
        builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
        builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())

        pendingName = "ProCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        pendingRawResult = null
        pendingFiles = (if (withJpeg) 1 else 0) + (if (withRaw) 1 else 0)
        _state.update { it.copy(capturing = true) }
        s.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long,
            ) {
                // 露光が始まったときに鳴らす
                shutterSound.play(MediaActionSound.SHUTTER_CLICK)
            }

            override fun onCaptureCompleted(
                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
            ) {
                if (withRaw) {
                    pendingRawResult = result
                    saveRawIfReady()
                }
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession, request: CaptureRequest,
                failure: android.hardware.camera2.CaptureFailure,
            ) {
                pendingFiles = 0
                pendingRawImage?.close(); pendingRawImage = null
                _state.update { it.copy(capturing = false) }
                message("撮影に失敗しました。")
            }
        }, handler)
    }

    /** 写真の向き：センサーの向きと、いまの端末の向きを合わせる（前面カメラは端末の向きを逆に数える） */
    private fun jpegOrientation(): Int {
        val chars = characteristics
        val sensor = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val rotation = if (front) -deviceRotation else deviceRotation
        return (sensor + rotation + 360) % 360
    }

    private fun saveJpeg(image: Image) {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining()).also(buffer::get)
        val saved = save("$pendingName.jpg", "image/jpeg") { it.write(bytes) }
        fileSaved()
        if (!saved) message("JPEG を保存できませんでした。")
    }

    private fun saveRawIfReady() {
        val result = pendingRawResult ?: return
        val image = pendingRawImage ?: return
        val chars = characteristics ?: return
        pendingRawResult = null
        pendingRawImage = null
        val saved = try {
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(exifOrientation(jpegOrientation()))
                save("$pendingName.dng", "image/x-adobe-dng") { dng.writeImage(it, image) }
            }
        } finally {
            image.close()
        }
        fileSaved()
        if (!saved) message("RAW（DNG）を保存できませんでした。")
    }

    /** 撮ったファイルを 1 つ保存し終えた。全部そろったらシャッターを戻す */
    private fun fileSaved() {
        pendingFiles = max(pendingFiles - 1, 0)
        if (pendingFiles == 0) _state.update { it.copy(capturing = false) }
    }

    private fun exifOrientation(degrees: Int) = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    /** 写真フォルダ（DCIM/ProCam）に保存する */
    private fun save(name: String, mime: String, write: (java.io.OutputStream) -> Unit): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/ProCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use(write) ?: return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    private fun message(text: String) {
        _state.update { it.copy(message = text, messageId = it.messageId + 1) }
    }
}

/**
 * 色温度と WB ゲインの換算。黒体の色の近似式で光の色を出し、
 * それを打ち消すゲインを求める。起動時の自動 WB のゲインを基準にして、そこからの比で動かす
 */
object WhiteBalance {
    /** 色温度 kelvin の光の色（sRGB、0〜1）。Tanner Helland の近似式 */
    private fun lightColor(kelvin: Int): Triple<Double, Double, Double> {
        val t = kelvin / 100.0
        val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
        val g = if (t <= 66) 99.4708025861 * ln(t) - 161.1195681661 else 288.1221695283 * (t - 60).pow(-0.0755148492)
        val b = when {
            t >= 66 -> 255.0
            t <= 19 -> 0.0
            else -> 138.5177312231 * ln(t - 10) - 305.0447927307
        }
        fun c(v: Double) = (v.coerceIn(1.0, 255.0)) / 255.0
        return Triple(c(r), c(g), c(b))
    }

    /** その光を白くする赤・青のゲイン（緑を 1 とする） */
    private fun neutralGains(kelvin: Int): Pair<Double, Double> {
        val (r, g, b) = lightColor(kelvin)
        return Pair(g / r, g / b)
    }

    /** 基準（自動 WB のときのゲインと色温度）からの比で、kelvin のゲインを求める */
    fun gains(kelvin: Int, base: RggbChannelVector, baseKelvin: Int): RggbChannelVector {
        val (r, b) = neutralGains(kelvin)
        val (r0, b0) = neutralGains(baseKelvin)
        val green = (base.greenEven + base.greenOdd) / 2
        return RggbChannelVector(
            (base.red * r / r0).toFloat(), green, green, (base.blue * b / b0).toFloat(),
        )
    }

    /** 自動 WB のゲインに近い色温度を探す */
    fun kelvin(gains: RggbChannelVector): Int {
        val green = (gains.greenEven + gains.greenOdd) / 2
        val ratio = ln((gains.red / green) / (gains.blue / green).toDouble())
        return (2500..9000 step 50).minBy { k ->
            val (r, b) = neutralGains(k)
            abs(ln(r / b) - ratio)
        }
    }
}
