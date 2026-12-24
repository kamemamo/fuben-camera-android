package com.mamoru.procam

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/** 画面に出す画像の、長い辺の上限。大きすぎるとメモリーを使いすぎる */
private const val MAX_IMAGE_SIDE = 4096

/** 最後に撮った写真か、一覧で選んだ写真を画面いっぱいに出す。指で広げるか 2 回タップすると拡大する */
@Composable
fun PhotoViewer(state: CameraUiState, toast: String?, onMessage: (Int) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var picked by remember { mutableStateOf<Photo?>(null) }
    // 一覧で選んだ写真を見ているあいだは、撮った写真の保存を待たない
    val saving = picked == null && state.savesInFlight > 0
    val photo = picked ?: state.lastPhoto
    var loaded by remember { mutableStateOf<Pair<Photo, Bitmap?>?>(null) }
    LaunchedEffect(photo) {
        if (photo != null) loaded = photo to withContext(Dispatchers.IO) { loadImage(context.contentResolver, photo) }
    }

    // 写真を読む許可は要らない。端末の写真の選択画面で選んだ 1 枚だけがアプリに渡る
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) picked = Photo(listOf(PhotoFile(uri, context.contentResolver.getType(uri) ?: "image/*")), null)
    }
    BackHandler(onBack = onClose)

    // 下の画面のボタンやダイヤルに、指の操作を通さない
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures {} }) {
        val current = loaded?.takeIf { it.first === photo }
        val image = current?.second
        when {
            saving || (photo != null && current == null) -> {
                val description = stringResource(R.string.loading_photo)
                CircularProgressIndicator(
                    Modifier.align(Alignment.Center).semantics { contentDescription = description }, color = Color.White,
                )
            }
            image != null -> ZoomableImage(image)
            else -> Text(
                stringResource(R.string.photo_unavailable), Modifier.align(Alignment.Center),
                color = Color.White.copy(alpha = 0.8f), fontSize = 15.sp, lineHeight = 22.sp, textAlign = TextAlign.Center,
            )
        }
        Row(
            Modifier.fillMaxWidth().safeDrawingPadding().padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            ViewerButton(stringResource(R.string.close), onClose)
            Spacer(Modifier.weight(1f))
            ViewerButton(stringResource(R.string.all_photos)) {
                try {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (e: ActivityNotFoundException) {
                    onMessage(R.string.no_picker)
                }
            }
            // 保存中は、前の写真を渡さないように出さない
            if (photo != null && !saving) {
                ViewerButton(stringResource(R.string.share)) {
                    if (!share(context, photo)) onMessage(R.string.no_share_target)
                }
            }
        }
        if (toast != null) ToastText(toast, Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 64.dp))
    }
}

@Composable
private fun ViewerButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier.height(44.dp).clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.55f))
            .clickable(onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** RAW+JPEG では 2 つとも渡す */
private fun share(context: Context, photo: Photo): Boolean {
    val uris = ArrayList(photo.files.map { it.uri })
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).setType(photo.files[0].mime).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    // 送り先のアプリに、この写真だけを読む許可を渡す
    intent.clipData = ClipData.newUri(context.contentResolver, null, uris[0]).apply {
        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(Intent.createChooser(intent, null))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

/** 画面に出す画像を読む。RAW を開けない端末では、小さな画像で代わりにする */
private fun loadImage(resolver: ContentResolver, photo: Photo): Bitmap? {
    val uri: Uri = photo.preview.uri
    try {
        val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            var sample = 1
            while (max(info.size.width, info.size.height) / sample > MAX_IMAGE_SIDE) sample++
            decoder.setTargetSampleSize(sample)
        }
        return if (photo.preview.mime == Photo.RAW_MIME) upright(image, resolver, uri) else image
    } catch (e: Exception) {
        // 消された写真や、開けない形式
        Log.w("ProCam", "写真を開けない", e)
    } catch (e: OutOfMemoryError) {
        Log.w("ProCam", "写真が大きすぎる", e)
    }
    return try {
        resolver.loadThumbnail(uri, Size(1600, 1600), null)
    } catch (e: Exception) {
        null
    }
}

/** RAW は、撮ったときの向きに直されずに出てくる（JPEG は直されている）ので、ここで回す */
fun upright(image: Bitmap, resolver: ContentResolver, uri: Uri): Bitmap {
    val orientation = resolver.openInputStream(uri)?.use {
        ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }
    val degrees = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return image
    }
    // センサーの画像は横長なので、縦長で出てきたら、もう直されている
    if (degrees != 180f && image.height > image.width) return image
    return Bitmap.createBitmap(image, 0, 0, image.width, image.height, Matrix().apply { setRotate(degrees) }, false)
}

@Composable
private fun ZoomableImage(image: Bitmap) {
    var box by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember(image, box) { mutableFloatStateOf(1f) }
    var offset by remember(image, box) { mutableStateOf(Offset.Zero) }
    // 全体が見える大きさを 1 とした倍率。写真の 1 画素が画面の 1 画素になる倍率は 1 / whole
    val whole = if (box == IntSize.Zero) 1f
        else min(box.width.toFloat() / image.width, box.height.toFloat() / image.height)
    val largest = max(3f, 2 / whole)

    /** 指（focus、画面の真ん中から測る）の下の所を動かさずに倍率を変え、写真が画面から離れないように収める */
    fun zoom(to: Float, focus: Offset, pan: Offset = Offset.Zero) {
        val next = to.coerceIn(1f, largest)
        val moved = focus + (offset - focus) * (next / scale) + pan
        val maxX = max(0f, (image.width * whole * next - box.width) / 2)
        val maxY = max(0f, (image.height * whole * next - box.height) / 2)
        scale = next
        offset = Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY))
    }

    val description = stringResource(R.string.photo)
    Box(
        Modifier.fillMaxSize().clipToBounds().onSizeChanged { box = it }
            .pointerInput(image, box) {
                val middle = Offset(size.width / 2f, size.height / 2f)
                detectTapGestures(onDoubleTap = {
                    // 写真の 1 画素が画面の 1 画素になる大きさ（ピントを確かめやすい）
                    zoom(if (scale > 1.01f) 1f else max(2f, 1 / whole), it - middle)
                })
            }
            .pointerInput(image, box) {
                val middle = Offset(size.width / 2f, size.height / 2f)
                detectTransformGestures { centroid, pan, factor, _ -> zoom(scale * factor, centroid - middle, pan) }
            },
    ) {
        Image(
            image.asImageBitmap(), description,
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
            contentScale = ContentScale.Fit,
        )
    }
}
