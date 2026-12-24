package com.mamoru.procam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaActionSound
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.annotation.StringRes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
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

/**
 * カメラに同時に頼む映像の組み合わせ（プレビューはいつも入る）。
 * 4 つ全部はどの端末でも動くとは限らず、断られたり、カメラごと止まったりすることがある。
 * だめだったら、次の軽い組み合わせで開き直す
 */
private enum class StreamPlan(val analysis: Boolean, val jpeg: Boolean, val raw: Boolean) {
    ALL(analysis = true, jpeg = true, raw = true),
    RAW(analysis = true, jpeg = false, raw = true),
    JPEG(analysis = true, jpeg = true, raw = false),
    /** 測光もあきらめて、写すことだけにする */
    MINIMAL(analysis = false, jpeg = true, raw = false);

    fun covers(format: CaptureFormat) = (raw || !format.raw) && (jpeg || !format.jpeg)

    companion object {
        /** 保存形式に合う組み合わせを、試す順に並べる。RAW は選んでいるときだけ頼む */
        fun candidates(format: CaptureFormat, rawAvailable: Boolean): List<StreamPlan> = when {
            !format.raw || !rawAvailable -> listOf(JPEG, MINIMAL)
            format.jpeg -> listOf(ALL, RAW, JPEG, MINIMAL)
            else -> listOf(RAW, JPEG, MINIMAL)
        }
    }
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
    /** ピントを動かす仕組みがないカメラ（前面カメラに多い） */
    val fixedFocus: Boolean = false,
    val aperture: Float = 0f,
) {
    val manualFocus: Boolean get() = manualSensor && minFocusDiopters > 0f

    /** ディオプターを、いちばん近い所を 0、無限遠を 1 としたレンズの位置に直す */
    fun focusPosition(diopters: Float): Float =
        if (minFocusDiopters > 0f) (1 - diopters / minFocusDiopters).coerceIn(0f, 1f) else 1f

    val isoStops: List<Int> get() = ExposureScale.isoStops(isoRange.first, isoRange.last)
    val shutterStops: List<Double> get() = ExposureScale.shutterStops(minShutter, maxShutter)
}

/** 測り方 */
enum class MeterMode(@StringRes val title: Int, @StringRes val shortTitle: Int = title) {
    AVERAGE(R.string.average),
    CENTER_WEIGHTED(R.string.center_weighted, R.string.center_weighted_short),
    SPOT(R.string.spot),
}

/** 自前の測光の結果。18% グレー（ゾーン V）に写る明るさを 0 として、何段明るいか */
data class MeterReading(
    val offset: Float,
    /** 白飛びしていて、本当はもっと明るいかもしれない */
    val clipped: Boolean = false,
    /** 暗すぎて測れない */
    val crushed: Boolean = false,
) {
    fun offsetText(res: Resources): String {
        if (crushed) return res.getString(R.string.too_dark)
        val text = if (abs(offset) < 0.05f) "±0.0" else "%+.1f".format(offset)
        return if (clipped) res.getString(R.string.at_least, text) else text
    }

    /** ゾーンシステムのゾーン（0〜X）。ゾーン V が 18% グレー */
    fun zoneText(res: Resources): String = when {
        clipped -> res.getString(R.string.blown_out)
        crushed -> res.getString(R.string.crushed)
        else -> {
            val numerals = listOf("0", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")
            res.getString(R.string.zone, numerals[(5 + offset).roundToInt().coerceIn(0, 10)])
        }
    }
}

/** プレビューの上の位置（左上が 0、右下が 1） */
data class PreviewPoint(val x: Float, val y: Float)

/** ピントを合わせる所に少しのあいだ出す印 */
data class TapMarker(val point: PreviewPoint, val id: Long)

/** 映像の一部の色（値は 0〜1、ガンマのかかったまま） */
data class ColorSample(val red: Float, val green: Float, val blue: Float, val maxChannel: Float) {
    /** ガンマを外して光の量に直した色 */
    val linearRed: Double get() = red.toDouble().pow(2.2)
    val linearGreen: Double get() = green.toDouble().pow(2.2)
    val linearBlue: Double get() = blue.toDouble().pow(2.2)

    /** 飛んでいる色は本当の比がわからない */
    val tooBright: Boolean get() = maxChannel > 0.97f
    /** 暗すぎる色は、ノイズで比があてにならない */
    val tooDark: Boolean get() = gray < 0.09f || minOf(red, green, blue) < 0.03f
    val usable: Boolean get() = !tooBright && !tooDark

    /** 青〜黄の偏り（段）。プラスなら黄、マイナスなら青に寄っている */
    val warmth: Float get() = (ln(linearRed / linearBlue) / ln(2.0)).toFloat()
    /** 緑〜マゼンタの偏り（段）。プラスならマゼンタ、マイナスなら緑に寄っている */
    val magenta: Float get() = (ln(linearRed * linearBlue / (linearGreen * linearGreen)) / 2 / ln(2.0)).toFloat()

    /** 同じ明るさのグレーの値（ガンマのかかったまま） */
    val gray: Float
        get() = (0.2126 * linearRed + 0.7152 * linearGreen + 0.0722 * linearBlue).pow(1 / 2.2).toFloat()

    companion object {
        /** これより偏りが小さければ、合っているとみなす（段） */
        const val TOLERANCE = 0.07f
    }
}

/** 手動で固定している値。自動はなく、null は「まだ決めていない」 */
data class ManualSettings(
    val iso: Int? = null,
    val shutter: Double? = null,
    val kelvin: Int? = null,
    /** 緑〜マゼンタのずれ（−150〜+150、最初は 0）。ダイヤルか「合わせる」で決める */
    val tint: Int = 0,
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
    val meter: MeterReading? = null,
    val meterMode: MeterMode = MeterMode.CENTER_WEIGHTED,
    /** タップして測っている点（なければ、スポットのときは真ん中を測る） */
    val meterPoint: PreviewPoint? = null,
    /** 点で測った値（印の札に出す） */
    val pointReading: MeterReading? = null,
    val tapMarker: TapMarker? = null,
    /** タップした所にピントを合わせている途中 */
    val focusing: Boolean = false,
    /** ピントの合わせ方（タップで合わせるか、像のずれを見て自分で合わせるか） */
    val focusAid: FocusAid = FocusAid.NONE,
    /** 像のずれを見て合わせる所。最初は真ん中 */
    val focusAidPoint: PreviewPoint = PreviewPoint(0.5f, 0.5f),
    /** focusAidPoint にピントが合うレンズの位置（focusPosition と同じ表し方）。まだ測っていなければ null */
    val focusTarget: Float? = null,
    val measuringFocus: Boolean = false,
    /** レンズが focusTarget に合っているか */
    val focusAligned: Boolean = false,
    val format: CaptureFormat = CaptureFormat.JPEG,
    val capturing: Boolean = false,
    val message: String? = null,
    val messageId: Long = 0,
    val showGrid: Boolean = false,
    val showLevel: Boolean = true,
    val showHistogram: Boolean = false,
    val showPeaking: Boolean = false,
    val histogram: Histogram? = null,
    /** ピントの合っている輪郭（プレビューと同じ向き。輪郭のほかは透明） */
    val peaking: Bitmap? = null,
    /** WB かティントを選んでいて、グレーと比べているか */
    val comparing: Boolean = false,
    /** グレーと比べる所。最初は真ん中 */
    val colorPoint: PreviewPoint = PreviewPoint(0.5f, 0.5f),
    val colorSample: ColorSample? = null,
    /** 最後に撮った写真 */
    val lastPhoto: Photo? = null,
    /** 撮った回数（増えたときに画面を一瞬暗くする） */
    val shutterCount: Int = 0,
    /** 撮ってから lastPhoto になるまでの途中の写真の数 */
    val savesInFlight: Int = 0,
) {
    /** レンズの位置（いちばん近い所が 0、無限遠が 1）。手動で動かせないか、まだ決めていなければ null */
    val focusPosition: Float?
        get() = if (capabilities.manualFocus) manual.focus?.let(capabilities::focusPosition) else null

    /** 像がそろったかを、いまのレンズの位置で決め直す */
    fun withFocusAligned(): CameraUiState {
        val position = focusPosition
        val aligned = position != null && focusTarget != null &&
            FocusAidGeometry.isAligned(position, focusTarget, wasAligned = focusAligned)
        return if (aligned == focusAligned) this else copy(focusAligned = aligned)
    }

    /** 測った位置を捨てて、枠を真ん中に戻す */
    fun withoutFocusTarget(): CameraUiState = copy(
        focusAidPoint = PreviewPoint(0.5f, 0.5f), focusTarget = null, measuringFocus = false, focusAligned = false,
    )
}

/** 保存したファイルの場所と形式 */
data class PhotoFile(val uri: Uri, val mime: String)

/** 撮った写真（RAW+JPEG ではファイルが 2 つ）と、小さな画像 */
class Photo(val files: List<PhotoFile>, val thumbnail: Bitmap?) {
    /** 画面に出すほう。RAW+JPEG では、撮ったときの見た目に近い JPEG */
    val preview: PhotoFile get() = preview(files)

    companion object {
        const val RAW_MIME = "image/x-adobe-dng"
        fun preview(files: List<PhotoFile>) = files.firstOrNull { it.mime != RAW_MIME } ?: files.first()
    }
}

/** 赤・緑・青のヒストグラム（64 区間、いちばん高い山を 1 とする） */
class Histogram(val red: FloatArray, val green: FloatArray, val blue: FloatArray)

/** 白に合わせるときの、測り直しの回数の上限 */
private const val WHITE_MATCH_STEPS = 10
/**
 * 白に合わせるときの、比の弱め方。CPH2557 では、色がゲインの変化の 1.5 倍（明るい所）から
 * 2.6 倍（中くらいの明るさ）動いた。弱めないと行き過ぎて、くり返しても合わない
 */
private const val WHITE_MATCH_DAMPING = 0.35
/** 新しい値で写り始めてから、色が落ち着くまで待つ時間 */
private const val WHITE_MATCH_SETTLE_NS = 100_000_000L
/** ピーキングで輪郭とみなす、明るさの変わり方（隣どうしの差、0〜255） */
private const val PEAKING_THRESHOLD = 48
private const val TAG = "ProCam"

/**
 * Camera2 でカメラを動かす。自動は使わず、起動直後にカメラが測った値で固定し、
 * そのあとは手で決めた ISO・SS・WB・ピントで写す（iPhone 版と同じ考え方）。
 * カメラへの操作はすべて camera スレッドの上で行う。
 */
class CameraController(private val context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = CameraHandler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state

    private var cameraId: String? = null
    /** 次に開くカメラ（レンズを切り替えたとき） */
    private var requestedId: String? = null
    private var texture: SurfaceTexture? = null
    /** 開いている途中で切り替えたとき、古い方を閉じるための番号 */
    private var openGeneration = 0
    /** いま使っている映像の組み合わせ */
    private var plan: StreamPlan? = null
    /** plan を頼んでから、最初の 1 枚が写るまでのあいだ true */
    private var starting = false
    /** 動かなかった組み合わせ（カメラごと） */
    private val rejectedPlans = mutableSetOf<Pair<String, StreamPlan>>()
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
    /** 撮影中の写真の、もう保存したファイル */
    private var savedFiles = emptyList<PhotoFile>()
    private var lastMeterTime = 0L

    private val prefs = context.getSharedPreferences("procam", Context.MODE_PRIVATE)
    /** タップした所を白に合わせている途中の状態 */
    private var whiteMatch: WhiteMatch? = null
    /** プレビューのリクエストの通し番号。新しい値で写った映像を見分けるのに使う */
    private var previewGeneration = 0
    /** タップでピントを合わせているあいだの範囲 */
    private var focusRegion: MeteringRectangle? = null
    /** ピント合わせを頼んだコマの番号。これより前のコマの「合った」は、前のピント合わせのもの */
    private var focusTriggerFrame: Long? = null
    private var focusDeadline = 0L
    /** ピントを合わせるたびに増やす。やり直したあとに届いた古い知らせを捨てるため */
    private var focusGeneration = 0

    /**
     * カメラへの操作は、端末の都合（ほかのアプリに取られた、組み合わせを断られたなど）で例外になることがある。
     * アプリごと落とさず、開き直すか、理由を画面に出す
     */
    private inner class CameraHandler(looper: Looper) : Handler(looper) {
        override fun dispatchMessage(msg: Message) {
            try {
                super.dispatchMessage(msg)
            } catch (e: CameraAccessException) {
                onCameraException(e)
            } catch (e: IllegalStateException) {
                onCameraException(e)
            } catch (e: IllegalArgumentException) {
                onCameraException(e)
            } catch (e: SecurityException) {
                onCameraException(e)
            }
        }
    }

    private fun onCameraException(e: Exception) {
        Log.e(TAG, "カメラの操作に失敗（$plan）", e)
        val reason = if (e is CameraAccessException) errorCode(e.reason) else e.javaClass.simpleName
        if (starting) planFailed(reason) else message(R.string.camera_operation_failed, reason)
    }

    private fun errorCode(code: Int) = context.getString(R.string.error_code, code.toString())

    init {
        val saved = prefs.getString("meterMode", null)
        val mode = MeterMode.entries.firstOrNull { it.name == saved } ?: MeterMode.CENTER_WEIGHTED
        val format = CaptureFormat.entries.firstOrNull { it.name == prefs.getString("format", null) } ?: CaptureFormat.JPEG
        val aid = FocusAid.entries.firstOrNull { it.name == prefs.getString("focusAid", null) } ?: FocusAid.NONE
        _state.update {
            it.copy(
                focusAid = aid,
                meterMode = mode,
                format = format,
                showGrid = prefs.getBoolean("showGrid", false),
                showLevel = prefs.getBoolean("showLevel", true),
                showHistogram = prefs.getBoolean("showHistogram", false),
                showPeaking = prefs.getBoolean("showPeaking", false),
            )
        }
    }

    /** シャッター音（標準のカメラと同じ音。消す設定は付けない） */
    private val shutterSound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }

    /** 保存した写真の小さな画像を作るスレッド（カメラのスレッドを止めないため） */
    private val thumbnailExecutor = Executors.newSingleThreadExecutor()

    /** 画面の向き（Surface.ROTATION_*）。プレビューの上の位置を映像の位置に直すのに使う */
    @Volatile private var displayRotation = Surface.ROTATION_0

    fun setDisplayRotation(rotation: Int) {
        if (displayRotation == rotation) return
        displayRotation = rotation
        // 測っている所が変わるので、白に合わせている途中ならやめ、ピントは測り直してもらう
        handler.post {
            whiteMatch = null
            resetFocusAid()
        }
    }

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
        handler.post {
            close()
            // ほかのアプリに取られただけかもしれないので、ふだんの組み合わせは次に開くときにまた試す
            rejectedPlans.removeAll { it.second == StreamPlan.JPEG }
        }
    }

    fun release() {
        stop()
        shutterSound.release()
        thumbnailExecutor.shutdown()
        thread.quitSafely()
    }

    @SuppressLint("MissingPermission")
    private fun open(texture: SurfaceTexture) {
        // もう開いているか、開いている途中
        if (device != null || previewSurface != null) return
        val lenses = _state.value.lenses.ifEmpty { findLenses() }
        val id = requestedId?.takeIf { want -> lenses.any { it.id == want } }
            ?: lenses.firstOrNull { !it.front }?.id
            ?: lenses.firstOrNull()?.id
        if (id == null) {
            message(R.string.no_camera)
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
            // レンズが変わると、測ったピントの位置は使えない
            (if (switched) s.withoutFocusTarget() else s).copy(
                lenses = lenses,
                lensId = id,
                capabilities = caps,
                meter = if (switched) null else s.meter,
                pointReading = if (switched) null else s.pointReading,
                focusing = false,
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
        // ほかの映像と同時に使えると決まっているのは 1080p まで
        val preview = largest43(map.getOutputSizes(SurfaceTexture::class.java), maxHeight = 1080)
        texture.setDefaultBufferSize(preview.width, preview.height)
        previewSurface = Surface(texture)

        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)
        val vga = Size(640, 480)
        val analysis = if (yuvSizes == null || vga in yuvSizes) vga else largest43(yuvSizes, maxHeight = 1080)
        analysisReader = ImageReader.newInstance(analysis.width, analysis.height, ImageFormat.YUV_420_888, 2).apply {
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
                if (generation == openGeneration) close()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                Log.e(TAG, "カメラのエラー $error（$plan）")
                camera.close()
                if (generation != openGeneration) return
                // 頼んだ組み合わせのせいで、カメラごと止まることがある
                val broken = error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE
                if (starting && broken) {
                    planFailed(errorCode(error))
                } else {
                    close()
                    message(R.string.camera_open_failed, error)
                }
            }
        })
    }

    /** いまの保存形式に合う組み合わせのうち、まだ断られていない最初のもの */
    private fun nextPlan(): StreamPlan? {
        val id = cameraId ?: return null
        val candidates = StreamPlan.candidates(_state.value.format, rawReader != null)
        return candidates.firstOrNull { (id to it) !in rejectedPlans }
    }

    /** 頼んだ組み合わせが動かなかった。覚えておいて、次の組み合わせで開き直す */
    private fun planFailed(reason: String) {
        val id = cameraId
        val failed = plan
        close()
        if (id == null || failed == null) return
        Log.w(TAG, "カメラ $id で $failed が使えない（$reason）")
        rejectedPlans += id to failed
        if (StreamPlan.candidates(_state.value.format, _state.value.capabilities.raw).all { (id to it) in rejectedPlans }) {
            // 次に開くときは、また最初から試す
            rejectedPlans.removeAll { it.first == id }
            message(R.string.camera_setup_failed, reason)
            return
        }
        // カメラが止まったあとは、立ち直るまで少し待つ
        val generation = openGeneration
        handler.postDelayed({ if (generation == openGeneration) texture?.let(::open) }, 500)
    }

    /** 保存形式のとおりには撮れない組み合わせになったら、撮れる形式に変えて知らせる */
    private fun adoptPlan(plan: StreamPlan) {
        val format = _state.value.format
        if (rawReader == null || plan.covers(format)) return
        val next = if (plan.raw) CaptureFormat.RAW else CaptureFormat.JPEG
        prefs.edit().putString("format", next.name).apply()
        _state.update { it.copy(format = next) }
        message(
            if (plan.raw) R.string.raw_only else R.string.raw_to_jpeg,
        )
    }

    private fun createSession(camera: CameraDevice) {
        val next = nextPlan() ?: return
        session = null
        plan = next
        starting = true
        val surfaces = listOfNotNull(
            previewSurface,
            analysisReader?.surface?.takeIf { next.analysis },
            jpegReader?.surface?.takeIf { next.jpeg },
            rawReader?.surface?.takeIf { next.raw },
        )
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            surfaces.map { OutputConfiguration(it) },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== camera || plan != next) return
                    adoptPlan(next)
                    session = s
                    lockNotBefore = SystemClock.elapsedRealtime() + 1000
                    updatePreview()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (device === camera && plan == next) planFailed(context.getString(R.string.stream_combination))
                }
            },
        )
        camera.createCaptureSession(config)
    }

    private fun close() {
        whiteMatch = null
        cancelFocus()
        openGeneration++
        plan = null
        starting = false
        session?.close(); session = null
        device?.close(); device = null
        analysisReader?.close(); analysisReader = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        pendingRawImage?.close(); pendingRawImage = null
        pendingRawResult = null
        previewSurface?.release(); previewSurface = null
        // 撮っている途中で閉じたら、その写真はもう届かない。次に撮れるように戻す
        finishCapture()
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
                info.front -> context.getString(R.string.front)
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
            raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in list &&
                !chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.RAW_SENSOR).isNullOrEmpty(),
            isoRange = if (iso != null) iso.lower..iso.upper else 100..3200,
            minShutter = (exposure?.lower ?: 125_000L) / 1e9,
            // 1 秒より長い露光はプレビューが止まるので、ここでは 1 秒までにする
            maxShutter = min((exposure?.upper ?: 333_000_000L) / 1e9, 1.0),
            minFocusDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            // 値を教えてくれないカメラ（null）は、固定とは言い切れない
            fixedFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) == 0f,
            aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
        )
    }

    private fun largest43(sizes: Array<Size>, maxHeight: Int = Int.MAX_VALUE): Size {
        val fourThree = sizes.filter { it.width * 3 == it.height * 4 && it.height <= maxHeight }
        return (fourThree.ifEmpty { sizes.filter { it.height <= maxHeight }.ifEmpty { sizes.toList() } })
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

    fun setTint(value: Int) = updateManual { it.copy(tint = value.coerceIn(TINT_RANGE)) }

    fun setFocus(diopters: Float) = updateManual { it.copy(focus = diopters) }

    fun setShowGrid(show: Boolean) {
        prefs.edit().putBoolean("showGrid", show).apply()
        _state.update { it.copy(showGrid = show) }
    }

    fun setShowLevel(show: Boolean) {
        prefs.edit().putBoolean("showLevel", show).apply()
        _state.update { it.copy(showLevel = show) }
    }

    fun setShowHistogram(show: Boolean) {
        prefs.edit().putBoolean("showHistogram", show).apply()
        _state.update { it.copy(showHistogram = show, histogram = null) }
    }

    fun setShowPeaking(show: Boolean) {
        prefs.edit().putBoolean("showPeaking", show).apply()
        _state.update { it.copy(showPeaking = show, peaking = null) }
    }

    fun setFocusAid(aid: FocusAid) {
        prefs.edit().putString("focusAid", aid.name).apply()
        _state.update { it.copy(focusAid = aid) }
        handler.post { resetFocusAid() }
    }

    fun setFormat(requested: CaptureFormat) = handler.post {
        // 撮っている途中で組み合わせを変えると、写真が届かなくなる
        if (pendingFiles > 0) return@post
        val id = cameraId
        fun rejected(plan: StreamPlan) = id != null && (id to plan) in rejectedPlans
        if (requested.raw && (!_state.value.capabilities.raw || rejected(StreamPlan.RAW))) {
            message(R.string.raw_unsupported)
            return@post
        }
        // RAW と JPEG を同時に撮れないとわかっていたら、飛ばして JPEG に戻る
        val format = if (requested == CaptureFormat.RAW_JPEG && rejected(StreamPlan.ALL)) CaptureFormat.JPEG else requested
        prefs.edit().putString("format", format.name).apply()
        _state.update { it.copy(format = format) }
        val camera = device ?: return@post
        if (plan?.covers(format) != true) createSession(camera)
    }

    private fun updateManual(change: (ManualSettings) -> ManualSettings) {
        _state.update { it.copy(manual = change(it.manual)).withFocusAligned() }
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
            // 値を入れてこない端末がある。0 のまま計算すると、カメラに渡せない値になる
            if (gains != null && listOf(gains.red, gains.greenEven, gains.greenOdd, gains.blue).all { it.isFinite() && it > 0f }) {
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
            val gains = manualGains(m.kelvin, m.tint, base)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
            colorTransform?.let { builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        val region = focusRegion
        if (region != null) {
            // タップした所に一度だけピントを合わせる。合ったらその位置で固定する
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        } else if (caps.manualFocus && m.focus != null) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, m.focus)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    private fun analysisTarget(): Surface? = analysisReader?.surface?.takeIf { plan?.analysis == true }

    private fun updatePreview() {
        val s = session ?: return
        val camera = device ?: return
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        previewSurface?.let(builder::addTarget)
        analysisTarget()?.let(builder::addTarget)
        applyManual(builder)
        builder.setTag(++previewGeneration)
        s.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
            ) {
                if (session === this@CameraController.session) starting = false
                lastResult = result
                whiteMatch?.let { match ->
                    val generation = request.tag as? Int ?: 0
                    if (match.readyTime == null && generation >= match.generation) {
                        match.readyTime = result.get(CaptureResult.SENSOR_TIMESTAMP)
                    }
                }
                checkFocus(result)
                lockUnsetValues(result)
            }
        }, handler)
    }

    // ---- タップ

    fun cycleMeterMode() {
        val all = MeterMode.entries
        setMeterMode(all[(all.indexOf(_state.value.meterMode) + 1) % all.size])
    }

    fun setMeterMode(mode: MeterMode) {
        prefs.edit().putString("meterMode", mode.name).apply()
        _state.update { it.copy(meterMode = mode) }
    }

    /** タップした所で明るさを測る。null で点を消す */
    fun setMeterPoint(point: PreviewPoint?) {
        _state.update { it.copy(meterPoint = point, pointReading = null) }
    }

    /** WB かティントを選んでいるあいだ、映像の色をグレーと比べる */
    fun setComparing(on: Boolean) {
        _state.update { if (it.comparing == on) it else it.copy(comparing = on, colorSample = null) }
    }

    /** グレーと比べる所を決める（色はダイヤルで自分で合わせる） */
    fun setColorPoint(point: PreviewPoint) {
        _state.update { it.copy(colorPoint = point, colorSample = null) }
    }

    /** グレーと比べている所が白になるように、色温度とティントを決める（測り直しながら寄せる） */
    fun matchWhite() = handler.post {
        val s = _state.value
        if (whiteMatch != null || !s.comparing || !s.capabilities.manualWhiteBalance) return@post
        if (baseGains == null || s.manual.kelvin == null) {
            message(R.string.color_not_ready)
            return@post
        }
        whiteMatch = WhiteMatch(s.colorPoint, s.manual.kelvin, s.manual.tint, previewGeneration)
    }

    /** タップした所に一度だけピントを合わせ、その位置で固定する */
    fun focusAt(point: PreviewPoint) = handler.post { startFocus(point, measuring = false) }

    /** タップした所にピントが合う位置を測り、そこからのずれを像で出す（レンズは元の位置に戻す） */
    fun measureFocus(point: PreviewPoint) = handler.post { startFocus(point, measuring = true) }

    private fun startFocus(point: PreviewPoint, measuring: Boolean) {
        val chars = characteristics ?: return
        val s = session ?: return
        val camera = device ?: return
        val caps = _state.value.capabilities
        val regions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        if (!caps.manualFocus || regions < 1) {
            message(R.string.tap_focus_unsupported)
            return
        }
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val (ix, iy) = toImage(point)
        // 短い辺の 10% 四方
        val side = max(min(active.width(), active.height()) / 10, 8)
        val x = (ix * active.width() - side / 2).toInt().coerceIn(0, active.width() - side)
        val y = (iy * active.height() - side / 2).toInt().coerceIn(0, active.height() - side)
        val restarting = focusRegion != null
        focusRegion = MeteringRectangle(x, y, side, side, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        focusTriggerFrame = null
        focusDeadline = SystemClock.elapsedRealtime() + 3000
        val generation = ++focusGeneration
        val current = lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE)
        _state.update {
            if (measuring) it.copy(
                focusing = false, measuringFocus = true, focusAidPoint = point, focusTarget = null, focusAligned = false,
                // 測ったあとに戻す位置
                manual = if (it.manual.focus == null) it.manual.copy(focus = current ?: 0f) else it.manual,
            ) else it.copy(
                focusing = true, measuringFocus = false, tapMarker = TapMarker(point, SystemClock.elapsedRealtime()),
            )
        }
        updatePreview()

        fun request(trigger: Int, callback: CameraCaptureSession.CaptureCallback?) {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            previewSurface?.let(builder::addTarget)
            analysisTarget()?.let(builder::addTarget)
            applyManual(builder)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
            s.capture(builder.build(), callback, handler)
        }
        // 前のピント合わせの途中なら、いったんやめさせてから頼み直す
        if (restarting) request(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL, null)
        request(CaptureRequest.CONTROL_AF_TRIGGER_START, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long,
            ) {
                if (generation == focusGeneration) focusTriggerFrame = frameNumber
            }
        })
    }

    /**
     * ピントが合ったら（3 秒たっても合わなければそこで）、その位置で手動に固定する。
     * 測るだけのときは、合った位置を覚えて、レンズは元の位置に戻す
     */
    private fun checkFocus(result: TotalCaptureResult) {
        if (focusRegion == null) return
        val timedOut = SystemClock.elapsedRealtime() >= focusDeadline
        // 頼む前のコマに残っている「合った」を、いまの結果と取り違えない
        val triggered = focusTriggerFrame?.let { result.frameNumber > it } == true
        val af = result.get(CaptureResult.CONTROL_AF_STATE)
        val locked = triggered && af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
        // 合ったと知らせてきても、レンズがまだ動いていることがある
        val stopped = result.get(CaptureResult.LENS_STATE) != CaptureResult.LENS_STATE_MOVING
        val done = stopped && (locked || triggered && af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
        if (!done && !timedOut) return
        cancelFocus(keepState = true)
        val distance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val measuring = _state.value.measuringFocus
        // 合いきっていない位置を正解にすると、ぼけた所で像がそろってしまう
        val measured = distance != null && locked && stopped
        _state.update { s ->
            if (measuring) s.copy(
                measuringFocus = false,
                focusTarget = if (distance != null && measured) s.capabilities.focusPosition(distance) else null,
            ).withFocusAligned()
            else s.copy(focusing = false, manual = if (distance != null) s.manual.copy(focus = distance) else s.manual)
        }
        updatePreview()
        if (measuring) {
            if (!measured) message(R.string.focus_not_measured)
        } else if (!locked) message(R.string.focus_not_found)
    }

    /** ピント合わせの途中ならやめる */
    private fun cancelFocus(keepState: Boolean = false) {
        focusRegion = null
        focusTriggerFrame = null
        focusGeneration++
        if (!keepState) _state.update {
            if (it.focusing || it.measuringFocus) it.copy(focusing = false, measuringFocus = false) else it
        }
    }

    /** 測った位置を捨てて、枠を真ん中に戻す */
    private fun resetFocusAid() {
        val measuring = _state.value.measuringFocus
        if (measuring) cancelFocus()
        _state.update { it.withoutFocusTarget() }
        if (measuring) updatePreview()
    }

    /** プレビューの位置を、解析用の映像（センサーの向きのまま）の位置に直す */
    private fun toImage(point: PreviewPoint): Pair<Float, Float> {
        val chars = characteristics
        val sensor = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        // 画面を回しているときは、端末を縦に持ったときの位置に直す
        val (nx, ny) = when (displayRotation) {
            Surface.ROTATION_90 -> Pair(1 - point.y, point.x)
            Surface.ROTATION_180 -> Pair(1 - point.x, 1 - point.y)
            Surface.ROTATION_270 -> Pair(point.y, 1 - point.x)
            else -> Pair(point.x, point.y)
        }
        // 前面カメラのプレビューは左右が反転している
        val dx = if (front) 1 - nx else nx
        val dy = ny
        return when (sensor) {
            90 -> Pair(dy, 1 - dx)
            180 -> Pair(1 - dx, 1 - dy)
            270 -> Pair(1 - dy, dx)
            else -> Pair(dx, dy)
        }
    }

    /** 手動のゲイン。色温度から求め、ティントの分だけ緑を変える（どれも 1 以上にそろえる） */
    private fun manualGains(kelvin: Int, tint: Int, base: RggbChannelVector): RggbChannelVector {
        val g = WhiteBalance.gains(kelvin, base, baseKelvin)
        val green = g.greenEven * 2.0.pow(-tint / 200.0).toFloat()
        val lowest = minOf(g.red, green, g.blue)
        val scale = if (lowest < 1f) 1f / lowest else 1f
        return RggbChannelVector(g.red * scale, green * scale, green * scale, g.blue * scale)
    }

    /** 白に合わせている途中の状態。kelvin と tint は、いま試している値 */
    private class WhiteMatch(val point: PreviewPoint, var kelvin: Int?, var tint: Int, var generation: Int) {
        var step = 0
        /** 試している値で写った最初の映像の時刻。まだ写っていなければ null */
        var readyTime: Long? = null
    }

    /**
     * 色を測り、白に近づくように WB を少し動かす。白になるまで、新しい値の映像が届くたびにくり返す。
     * ゲインのあとにも色の変換があり、ゲインの変化より大きく色が動くので、一度の計算で合わせると行き過ぎる
     */
    private fun stepWhiteMatch(image: Image, match: WhiteMatch) {
        val state = _state.value
        val m = state.manual
        // 途中で自分で値を動かしたり、比べる所を変えたりしたら、そこでやめる
        if (m.kelvin != match.kelvin || m.tint != match.tint || !state.comparing || state.colorPoint != match.point) {
            whiteMatch = null
            return
        }
        // いまの値で写った映像が届き、色が落ち着くのを待つ（新しい値になっても、色は少しずつ移る）
        val ready = match.readyTime ?: return
        if (image.timestamp < ready + WHITE_MATCH_SETTLE_NS) return

        fun finish(@StringRes text: Int, vararg args: Any) {
            whiteMatch = null
            message(text, *args)
        }
        val (ix, iy) = toImage(match.point)
        val sample = sample(image, ix, iy, 0.03f)
        val base = baseGains
        val kelvin = m.kelvin
        if (sample == null || base == null || kelvin == null) return finish(R.string.color_unreadable)
        val color = sample.color
        if (color.tooBright) return finish(R.string.color_too_bright)
        if (color.tooDark) return finish(R.string.color_too_dark)
        val r = color.linearRed
        val g = color.linearGreen
        val b = color.linearBlue

        // 残っている色の偏り（段）。青〜黄と、緑〜マゼンタの大きいほう
        val cast = max(abs(color.warmth), abs(color.magenta))
        // 緑との比をいまのゲインにかけると白に近づく。行き過ぎないように、比は弱めてからかける
        val current = manualGains(kelvin, m.tint, base)
        val green = current.greenEven.toDouble()
        val (k, tint) = WhiteBalance.decompose(
            current.red / green * (g / r).pow(WHITE_MATCH_DAMPING),
            current.blue / green * (g / b).pow(WHITE_MATCH_DAMPING),
            base, baseKelvin,
        )
        // 回数の上限まで来たか、もう値が動かない
        val last = match.step == WHITE_MATCH_STEPS || (k == kelvin && tint == m.tint)
        if (cast < ColorSample.TOLERANCE * 0.6 || (last && cast < ColorSample.TOLERANCE)) {
            return finish(R.string.white_matched, kelvin, tintText(m.tint))
        }
        if (last) return finish(R.string.white_not_matched)

        // 計算のあいだに自分で値を動かしていたら、そちらを残す（次の映像でやめる）
        _state.update { if (it.manual == m) it.copy(manual = m.copy(kelvin = k, tint = tint)) else it }
        updatePreview()
        match.kelvin = k
        match.tint = tint
        match.step++
        match.generation = previewGeneration
        match.readyTime = null
    }

    // ---- 露出計

    /** 映像の点のまわりの、平均の色（ガンマのまま 0〜1）と、光の量に直した明るさの平均 */
    private class Sample(
        val red: Float, val green: Float, val blue: Float,
        val maxChannel: Float, val linearLuma: Double,
    ) {
        val color get() = ColorSample(red, green, blue, maxChannel)
    }

    /** (x, y) は映像の上の割合の位置。size は短い辺に対する四角の大きさ */
    private fun sample(image: Image, x: Float, y: Float, size: Float): Sample? {
        val width = image.width
        val height = image.height
        val half = max((min(width, height) * size / 2).toInt(), 2)
        val cx = (x * width).toInt().coerceIn(half, width - half - 1)
        val cy = (y * height).toInt().coerceIn(half, height - half - 1)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        var r = 0.0; var g = 0.0; var b = 0.0; var linear = 0.0
        var top = 0.0
        var count = 0
        for (py in cy - half..cy + half) {
            for (px in cx - half..cx + half) {
                val l = (yPlane.buffer.get(py * yPlane.rowStride + px * yPlane.pixelStride).toInt() and 0xFF).toDouble()
                val u = (uPlane.buffer.get((py / 2) * uPlane.rowStride + (px / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
                val v = (vPlane.buffer.get((py / 2) * vPlane.rowStride + (px / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
                val pr = (l + 1.402 * v).coerceIn(0.0, 255.0)
                val pg = (l - 0.344 * u - 0.714 * v).coerceIn(0.0, 255.0)
                val pb = (l + 1.772 * u).coerceIn(0.0, 255.0)
                r += pr; g += pg; b += pb
                top = max(top, max(pr, max(pg, pb)))
                linear += (l / 255).pow(2.2)
                count++
            }
        }
        if (count == 0) return null
        return Sample(
            (r / count / 255).toFloat(), (g / count / 255).toFloat(), (b / count / 255).toFloat(),
            (top / 255).toFloat(), linear / count,
        )
    }

    /** 点で測る（短い辺の 4% 四方）。どれかの色が上限に届いていたら、白飛びとする */
    private fun spotReading(image: Image, point: Pair<Float, Float>): MeterReading? {
        val sample = sample(image, point.first, point.second, 0.04f) ?: return null
        return reading(sample.linearLuma).copy(clipped = sample.maxChannel > 0.98f)
    }

    private fun reading(linear: Double): MeterReading {
        val offset = (ln(max(linear, 0.0001) / 0.18) / ln(2.0)).toFloat()
        return MeterReading(offset, crushed = linear < 0.0015)
    }

    /**
     * 映像の明るさを自分で測る。18% グレーが 0。
     * 平均：全体、中央重点：中央の半分を 75%・全体を 25%、スポット：タップした所か真ん中
     */
    private fun meter(image: Image) {
        whiteMatch?.let { stepWhiteMatch(image, it) }
        val now = SystemClock.elapsedRealtime()
        if (now - lastMeterTime < 100) return
        lastMeterTime = now
        val plane = image.planes[0]
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val state = _state.value
        val withHistogram = state.showHistogram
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
                // ガンマを外して光の量に直す（見た目の値のまま平均すると暗めに出る）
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
        val point = state.meterPoint?.let { spotReading(image, toImage(it)) }
        val reading = when (state.meterMode) {
            MeterMode.AVERAGE -> reading(all / allCount)
            MeterMode.CENTER_WEIGHTED -> reading(0.75 * center / centerCount + 0.25 * all / allCount)
            MeterMode.SPOT -> point ?: spotReading(image, Pair(0.5f, 0.5f))
        }
        // スポットで点がないときは、真ん中の印に同じ値を出す
        val shown = point ?: if (state.meterMode == MeterMode.SPOT) reading else null
        val histogram = if (withHistogram) histogram(red, green, blue) else null
        val color = if (state.comparing) {
            val (x, y) = toImage(state.colorPoint)
            sample(image, x, y, 0.03f)?.color
        } else null
        val peaking = if (state.showPeaking) peaking(image) else null
        _state.update {
            it.copy(
                meter = reading,
                pointReading = shown,
                histogram = if (it.showHistogram) histogram else null,
                peaking = if (it.showPeaking) peaking else null,
                // 測っているあいだに比べる所が変わっていたら、次の映像で測り直す
                colorSample = if (it.comparing && it.colorPoint == state.colorPoint) color else null,
            )
        }
    }

    private var lumaBytes = ByteArray(0)

    /** 明るさが急に変わる所（ピントの合っている輪郭）を赤く塗った、プレビューと同じ向きの画像 */
    private fun peaking(image: Image): Bitmap {
        val plane = image.planes[0]
        val stride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer.duplicate().apply { rewind() }
        if (lumaBytes.size < buffer.remaining()) lumaBytes = ByteArray(buffer.remaining())
        buffer.get(lumaBytes, 0, buffer.remaining())
        val luma = lumaBytes
        val width = image.width
        val height = image.height

        // プレビューの位置から映像の位置への変換は一次式なので、3 点から求める
        val (ox, oy) = toImage(PreviewPoint(0f, 0f))
        val (rx, ry) = toImage(PreviewPoint(1f, 0f))
        val (dx, dy) = toImage(PreviewPoint(0f, 1f))
        val upright = abs(rx - ox) < 0.5f
        val outWidth = if (upright) height else width
        val outHeight = if (upright) width else height
        val pixels = IntArray(outWidth * outHeight)
        for (row in 0 until outHeight) {
            val v = (row + 0.5f) / outHeight
            for (column in 0 until outWidth) {
                val u = (column + 0.5f) / outWidth
                val x = ((ox + (rx - ox) * u + (dx - ox) * v) * width).toInt()
                val y = ((oy + (ry - oy) * u + (dy - oy) * v) * height).toInt()
                if (x < 1 || y < 1 || x >= width - 1 || y >= height - 1) continue
                val i = y * stride + x * pixelStride
                val gx = (luma[i + pixelStride].toInt() and 0xFF) - (luma[i - pixelStride].toInt() and 0xFF)
                val gy = (luma[i + stride].toInt() and 0xFF) - (luma[i - stride].toInt() and 0xFF)
                if (abs(gx) + abs(gy) > PEAKING_THRESHOLD) pixels[row * outWidth + column] = 0xFFFF0000.toInt()
            }
        }
        return Bitmap.createBitmap(pixels, outWidth, outHeight, Bitmap.Config.ARGB_8888)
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
        if (_state.value.measuringFocus) {
            // 測るあいだはレンズが動いているので、決めたピントで撮れない
            message(R.string.focus_measuring)
            return@post
        }
        val format = _state.value.format
        val withRaw = format.raw && rawReader != null && plan?.raw == true
        // RAW だけを選んでいても、RAW を使えないカメラでは JPEG で撮る
        val withJpeg = (format.jpeg || !withRaw) && plan?.jpeg == true
        if (!withRaw && !withJpeg) return@post
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        if (withJpeg) jpegReader?.surface?.let(builder::addTarget)
        if (withRaw) rawReader?.surface?.let(builder::addTarget)
        applyManual(builder)
        builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
        builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())

        pendingName = "ProCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        pendingRawResult = null
        pendingFiles = (if (withJpeg) 1 else 0) + (if (withRaw) 1 else 0)
        savedFiles = emptyList()
        _state.update { it.copy(capturing = true, savesInFlight = it.savesInFlight + 1) }
        s.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long,
            ) {
                // 露光が始まったときに鳴らす
                shutterSound.play(MediaActionSound.SHUTTER_CLICK)
                _state.update { it.copy(shutterCount = it.shutterCount + 1) }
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
                pendingRawImage?.close(); pendingRawImage = null
                finishCapture()
                message(R.string.capture_failed)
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
        if (!saved) message(R.string.jpeg_save_failed)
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
                save("$pendingName.dng", Photo.RAW_MIME) { dng.writeImage(it, image) }
            }
        } catch (e: IllegalArgumentException) {
            // DNG に要る情報を返さない端末がある
            Log.e(TAG, "DNG を作れない", e)
            false
        } finally {
            image.close()
        }
        fileSaved()
        if (!saved) message(R.string.raw_save_failed)
    }

    /** 撮ったファイルを 1 つ保存し終えた。全部そろったらシャッターを戻す */
    private fun fileSaved() {
        if (pendingFiles > 1) pendingFiles-- else finishCapture()
    }

    /** 撮影を終える。保存できたファイルがあれば、最後に撮った写真として画面に出す */
    private fun finishCapture() {
        pendingFiles = 0
        if (!_state.value.capturing) return
        _state.update { it.copy(capturing = false) }
        showLastPhoto(savedFiles)
        savedFiles = emptyList()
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
            savedFiles += PhotoFile(uri, mime)
            true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    /** 撮った写真を、小さな画像にして画面に出す。保存できなかったときは、前の写真のままにする */
    private fun showLastPhoto(files: List<PhotoFile>) {
        if (files.isEmpty() || thumbnailExecutor.isShutdown) {
            _state.update { it.copy(savesInFlight = it.savesInFlight - 1) }
            return
        }
        thumbnailExecutor.execute {
            val thumbnail = try {
                val file = Photo.preview(files)
                val image = context.contentResolver.loadThumbnail(file.uri, Size(192, 192), null)
                if (file.mime == Photo.RAW_MIME) upright(image, context.contentResolver, file.uri) else image
            } catch (e: java.io.IOException) {
                // RAW の画像を作れない端末がある
                null
            }
            _state.update { it.copy(lastPhoto = Photo(files, thumbnail), savesInFlight = it.savesInFlight - 1) }
        }
    }

    private fun message(@StringRes text: Int, vararg args: Any) {
        val message = context.getString(text, *args)
        _state.update { it.copy(message = message, messageId = it.messageId + 1) }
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

    /**
     * 緑を 1 とした赤・青のゲインを、色温度とティントに分ける。
     * 赤と青の比で色温度を決め、残りの緑とのずれをティントにする（正で赤紫寄り）
     */
    fun decompose(red: Double, blue: Double, base: RggbChannelVector, baseKelvin: Int): Pair<Int, Int> {
        val target = ln(red / blue)
        // ダイヤルは 50K 刻みだが、低い色温度では少しの差でも色が見えて変わるので、細かく探す
        val kelvin = (2500..9000 step 10).minBy { k ->
            val g = gains(k, base, baseKelvin)
            abs(ln((g.red / g.blue).toDouble()) - target)
        }
        val g = gains(kelvin, base, baseKelvin)
        val green = g.greenEven.toDouble()
        val ratio = kotlin.math.sqrt((red / (g.red / green)) * (blue / (g.blue / green)))
        val tint = (200 * ln(ratio) / ln(2.0)).roundToInt().coerceIn(TINT_RANGE)
        return Pair(kelvin, tint)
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

/** ティントの範囲。マイナスで緑、プラスでマゼンタに寄る */
val TINT_RANGE = -150..150

/** ティントの表し方（0 か、符号付き） */
fun tintText(tint: Int): String = if (tint == 0) "0" else "%+d".format(tint)
