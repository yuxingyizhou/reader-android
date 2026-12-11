package top.yuxingyizhou.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as BitmapCanvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class CurlGestureHost(context: Context) : FrameLayout(context) {
    var curlEnabled = false
    var swipe: (Boolean) -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var drag = false
    private var multipleFingers = false
    var lastTapFraction: Float? = null
        private set

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                multipleFingers = false
                drag = false
                lastTapFraction = null
            }
            MotionEvent.ACTION_POINTER_DOWN -> multipleFingers = true
            MotionEvent.ACTION_UP -> {
                if (!drag && !multipleFingers && abs(event.x - downX) < slop &&
                    abs(event.y - downY) < slop && width > 0) {
                    lastTapFraction = event.x / width
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (curlEnabled && !multipleFingers && event.actionMasked == MotionEvent.ACTION_MOVE &&
            event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
            val horizontal = abs(event.x - downX)
            if (horizontal > slop * 1.5f && horizontal > abs(event.y - downY) * 1.5f) {
                drag = true
                return true
            }
        }
        return super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!drag) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val dx = event.x - downX
            if (!multipleFingers && abs(dx) > slop * 3f) swipe(dx < 0)
            drag = false
        } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            drag = false
        }
        return true
    }
}

internal fun findBookWebView(view: View): WebView? {
    if (!view.isShown || !view.getGlobalVisibleRect(Rect())) return null
    if (view is WebView && view.width > 0) return view
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            findBookWebView(view.getChildAt(i))?.let { return it }
        }
    }
    return null
}

internal suspend fun captureReadingPage(window: Window, view: View, top: Int, bottom: Int): Bitmap? {
    val width = view.width
    val height = view.height - top - bottom
    if (width < 2 || height < 2 || !view.isAttachedToWindow) return null
    val location = IntArray(2)
    view.getLocationInWindow(location)
    val bounds = Rect(location[0], location[1] + top, location[0] + width, location[1] + top + height)
    val scale = min(1f, 1200f / maxOf(width, height))
    return suspendCancellableCoroutine { continuation ->
        val bitmap = Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(window, bounds, bitmap, { result ->
                if (!continuation.isActive || result != PixelCopy.SUCCESS) {
                    bitmap.recycle()
                    if (continuation.isActive) continuation.resume(null)
                } else {
                    continuation.resume(bitmap)
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: IllegalArgumentException) {
            bitmap.recycle()
            continuation.resume(null)
        }
    }
}

internal data class CurlFrame(val page: Bitmap, val turnsLeft: Boolean)

@Composable
internal fun PaperTurn(frame: CurlFrame, progress: Float, paper: Color, modifier: Modifier) {
    val paint = androidx.compose.runtime.remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    Canvas(modifier) {
        if (size.width < 1f || size.height < 1f || progress >= 1f) return@Canvas
        val w = size.width
        val h = size.height
        val fold = (w * (1f - progress * 1.17f)).coerceIn(-w * .17f, w)
        val width = (sin(progress * PI).toFloat() * .24f * w + .012f * w).coerceAtLeast(2f)
        val shadow = w * .065f
        fun mirror(x: Float) = if (frame.turnsLeft) x else w - x
        val edge = mirror(fold)
        val shadowEdge = mirror(fold + shadow)
        val shadowStart = min(edge, shadowEdge)
        val shadowEnd = maxOf(edge, shadowEdge)
        drawRect(Brush.horizontalGradient(
            if (frame.turnsLeft) listOf(Color.Black.copy(alpha = .26f), Color.Transparent)
            else listOf(Color.Transparent, Color.Black.copy(alpha = .26f)),
            startX = shadowStart, endX = shadowEnd),
            topLeft = Offset(shadowStart, 0f), size = Size(shadowEnd - shadowStart, h))
        drawIntoCanvas { canvas ->
            val native: BitmapCanvas = canvas.nativeCanvas
            native.save()
            val clip = fold.coerceIn(0f, w)
            if (frame.turnsLeft) native.clipRect(0f, 0f, clip, h)
            else native.clipRect(w - clip, 0f, w, h)
            native.drawBitmap(frame.page, null, RectF(0f, 0f, w, h), paint)
            native.restore()

            // Narrow curved strips keep the printed page visible at the fold.
            native.save()
            val bitmapWidth = frame.page.width
            for (strip in 0 until 14) {
                val fraction = strip / 14f
                val end = (strip + 1) / 14f
                val sourceStart = fold.coerceAtLeast(0f) + width * fraction
                val sourceEnd = (fold.coerceAtLeast(0f) + width * end).coerceAtMost(w)
                if (sourceStart >= sourceEnd) continue
                val s1 = mirror(sourceStart) / w * bitmapWidth
                val s2 = mirror(sourceEnd) / w * bitmapWidth
                val d1 = mirror(fold - width * sin(fraction * PI * .5).toFloat())
                val d2 = mirror(fold - width * sin(end * PI * .5).toFloat())
                val src = Rect(min(s1, s2).roundToInt(), 0, maxOf(s1, s2).roundToInt(), frame.page.height)
                if (src.width() > 0) native.drawBitmap(frame.page, src,
                    RectF(min(d1, d2), h * fraction * .012f, maxOf(d1, d2), h * (1f - fraction * .012f)), paint)
            }
            native.restore()
        }
        val backStart = min(mirror(fold - width), edge)
        val backEnd = maxOf(mirror(fold - width), edge)
        drawRect(Brush.horizontalGradient(
            listOf(paper.copy(alpha = .82f), paper.copy(alpha = .42f), Color.Black.copy(alpha = .18f)),
            startX = backStart, endX = backEnd),
            topLeft = Offset(backStart, 0f), size = Size(backEnd - backStart, h))
    }
}
