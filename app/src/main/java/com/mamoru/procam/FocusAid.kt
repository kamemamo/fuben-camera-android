package com.mamoru.procam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.TextureView
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tanh

/** ピントの合わせ方。昔のカメラのように、像のずれを見ながら自分で合わせることもできる（iPhone 版と同じ） */
enum class FocusAid(@StringRes val title: Int) {
    /** 像を出さない（タップした所にピントが合う） */
    NONE(R.string.aid_none),
    /** レンジファインダーのように、二重の像を重ねる */
    DOUBLE_IMAGE(R.string.aid_double_image),
    /** 一眼レフのスプリットのように、上下の半円の像をつなげる */
    SPLIT(R.string.aid_split),
}

/** 像を出す枠の大きさと、像のずれの量。レンズの位置は、いちばん近い所を 0、無限遠を 1 とする */
object FocusAidGeometry {
    /** 枠の幅（プレビューの短い辺に対する割合） */
    private const val WIDTH_RATIO = 0.3f
    /** 二重像の枠の高さ（幅に対する割合） */
    const val HEIGHT_RATIO = 0.68f
    /** ずれの上限（枠の幅に対する割合） */
    private const val MAX_SHIFT = 0.45f
    /** レンズの位置が 1 違うときのずれ（枠の幅に対する割合） */
    private const val SENSITIVITY = 3.5f

    fun width(previewWidth: Float, previewHeight: Float) = min(previewWidth, previewHeight) * WIDTH_RATIO

    /** 枠がプレビューの外に出ない所まで、タップした点を内側に寄せる */
    fun clampedPoint(x: Float, y: Float, previewWidth: Float, previewHeight: Float): PreviewPoint {
        val half = width(previewWidth, previewHeight) / 2 + 4
        return PreviewPoint(
            x.coerceIn(half, previewWidth - half) / previewWidth,
            y.coerceIn(half, previewHeight - half) / previewHeight,
        )
    }

    /** 像のずれ（枠の幅に対する割合）。大きくずれているときは、枠からはみ出さないように抑える */
    fun shift(position: Float, target: Float): Float =
        MAX_SHIFT * tanh((position - target) * SENSITIVITY / MAX_SHIFT)

    /**
     * 像がそろったとみなすか（0.005 は右のダイヤルの 1 目盛り）。
     * 境目で何度も切り替わらないよう、いったん合ったら少し広い範囲まで合ったままにする
     */
    fun isAligned(position: Float, target: Float, wasAligned: Boolean) =
        abs(position - target) <= if (wasAligned) 0.008f else 0.005f
}

/** 枠の中に出す像。point は枠の真ん中、shift は像のずれ（枠の幅に対する割合） */
data class FocusImage(val aid: FocusAid, val point: PreviewPoint, val shift: Float)

/**
 * カメラの映像と、ピントの枠の中の像。
 * 同じ映像の画面をずらして何度か描くので、映像を写し取らずに、プレビューと同じ細かさで出せる
 */
class CameraPreviewLayout(context: Context) : FrameLayout(context) {
    val texture = TextureView(context)
    private val shape = Path()
    private val bounds = RectF()
    private val line = Paint().apply { color = 0x66000000; strokeWidth = resources.displayMetrics.density / 2 }

    var focusImage: FocusImage? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val image = focusImage ?: return
        val side = FocusAidGeometry.width(width.toFloat(), height.toFloat())
        val x = image.point.x * width
        val y = image.point.y * height
        val shift = image.shift * side
        shape.reset()
        when (image.aid) {
            FocusAid.NONE -> return
            FocusAid.DOUBLE_IMAGE -> {
                val halfHeight = side * FocusAidGeometry.HEIGHT_RATIO / 2
                bounds.set(x - side / 2, y - halfHeight, x + side / 2, y + halfHeight)
                val corner = 4 * resources.displayMetrics.density
                shape.addRoundRect(bounds, corner, corner, Path.Direction.CW)
                // 同じ像をもう 1 枚、ずらして半分の濃さで重ねる
                canvas.save()
                canvas.clipPath(shape)
                canvas.saveLayerAlpha(bounds, 128)
                drawShifted(canvas, shift)
                canvas.restore()
                canvas.restore()
            }
            FocusAid.SPLIT -> {
                // 上の半分と下の半分を、反対の向きに半分ずつずらす
                shape.addCircle(x, y, side / 2, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(shape)
                canvas.drawColor(0xFF000000.toInt())
                canvas.save()
                canvas.clipRect(x - side, y - side, x + side, y)
                drawShifted(canvas, shift / 2)
                canvas.restore()
                canvas.save()
                canvas.clipRect(x - side, y, x + side, y + side)
                drawShifted(canvas, -shift / 2)
                canvas.restore()
                canvas.drawLine(x - side, y, x + side, y, line)
                canvas.restore()
            }
        }
    }

    private fun drawShifted(canvas: Canvas, dx: Float) {
        canvas.save()
        canvas.translate(dx, 0f)
        drawChild(canvas, texture, drawingTime)
        canvas.restore()
    }
}

/** 枠の形。レンジファインダーは横長の四角、スプリットは丸 */
private fun framePath(aid: FocusAid, center: Offset, side: Float, corner: Float) =
    androidx.compose.ui.graphics.Path().apply {
        if (aid == FocusAid.SPLIT) {
            addOval(Rect(center, side / 2))
        } else {
            val size = Size(side, side * FocusAidGeometry.HEIGHT_RATIO)
            addRoundRect(RoundRect(Rect(center - Offset(size.width / 2, size.height / 2), size), CornerRadius(corner)))
        }
    }

/** 像を見やすいように、グリッドや水準器の線を枠の中に出さない */
fun Modifier.outsideFocusFrame(aid: FocusAid, point: PreviewPoint, hidden: Boolean): Modifier =
    if (!hidden) this else drawWithContent {
        val side = FocusAidGeometry.width(size.width, size.height)
        val center = Offset(point.x * size.width, point.y * size.height)
        clipPath(framePath(aid, center, side, 4.dp.toPx()), ClipOp.Difference) { this@drawWithContent.drawContent() }
    }

/** 合わせたい所に重ねる枠。中の像は CameraPreviewLayout が描く。合ったら緑になり、1 回だけ震える */
@Composable
fun FocusAidFrame(state: CameraUiState) {
    val aligned = state.focusAligned
    val view = LocalView.current
    var wasAligned by remember { mutableStateOf(aligned) }
    LaunchedEffect(aligned) {
        if (aligned && !wasAligned) {
            view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS,
            )
        }
        wasAligned = aligned
    }

    BoxWithConstraints(Modifier.fillMaxSize().clearAndSetSemantics {}) {
        val density = LocalDensity.current
        val width = with(density) { maxWidth.toPx() }
        val height = with(density) { maxHeight.toPx() }
        val side = FocusAidGeometry.width(width, height)
        val point = state.focusAidPoint
        val measured = state.focusTarget != null && !state.measuringFocus
        Box(
            Modifier
                .offset { IntOffset((point.x * width - side / 2).roundToInt(), (point.y * height - side / 2).roundToInt()) }
                .size(with(density) { side.toDp() })
                .drawBehind {
                    val path = framePath(state.focusAid, center, size.width, 4.dp.toPx())
                    // 水準器の線などと重なっても読めるように、少し暗くする
                    if (!measured) drawPath(path, Color.Black.copy(alpha = 0.45f))
                    val stroke = (if (aligned) 2.5.dp else 1.dp).toPx()
                    // 明るい所でも見えるように、外側に暗い縁を付ける
                    drawPath(path, Color.Black.copy(alpha = 0.35f), style = Stroke(stroke + 1.5.dp.toPx()))
                    drawPath(
                        path, if (aligned) Color.Green else Color.White.copy(alpha = 0.85f),
                        style = Stroke(
                            stroke,
                            pathEffect = if (measured) null
                                else PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
                        ),
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            if (state.measuringFocus) {
                CircularProgressIndicator(Modifier.size(22.dp), color = Color.White, strokeWidth = 2.dp)
            } else if (!measured) {
                Text(
                    stringResource(R.string.tap_subject), Modifier.padding(horizontal = 10.dp),
                    color = Color.White, fontSize = 11.sp, lineHeight = 14.sp,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                )
            }
        }
    }
}
