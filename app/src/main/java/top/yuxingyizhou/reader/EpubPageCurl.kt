package top.yuxingyizhou.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as BitmapCanvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import kotlinx.coroutines.CompletableDeferred
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class PageDrag(val left: Boolean, val startY: Float) {
    var progress by mutableFloatStateOf(0f)
    var touchY by mutableFloatStateOf(startY)
    val release = CompletableDeferred<Boolean>()
}

internal class CurlGestureHost(context: Context) : FrameLayout(context) {
    var curlEnabled = false
    var begin: (PageDrag) -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var drag: PageDrag? = null
    private var multipleFingers = false
    var lastTapFraction: Float? = null
        private set

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                multipleFingers = false
                drag?.release?.complete(false)
                drag = null
                lastTapFraction = null
            }
            MotionEvent.ACTION_POINTER_DOWN -> multipleFingers = true
            MotionEvent.ACTION_UP -> {
                if (drag == null && !multipleFingers && abs(event.x - downX) < slop &&
                    abs(event.y - downY) < slop && width > 0) {
                    lastTapFraction = event.x / width
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (curlEnabled && !multipleFingers && event.actionMasked == MotionEvent.ACTION_MOVE &&
            (downX < width * .16f || downX > width * .84f || event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout())) {
            val horizontal = abs(event.x - downX)
            if (horizontal > slop * 1.5f && horizontal > abs(event.y - downY) * (if (downY < height*.22f || downY > height*.78f) .65f else 1.35f)) {
                val gesture = PageDrag(event.x < downX, downY / height.coerceAtLeast(1))
                drag = gesture
                track(gesture, event)
                begin(gesture)
                return true
            }
        }
        return super.onInterceptTouchEvent(event)
    }

    private fun track(gesture: PageDrag, event: MotionEvent) {
        val distance = (event.x - downX) * if (gesture.left) -1f else 1f
        gesture.progress = (distance / width.coerceAtLeast(1)).coerceIn(0f, 1f) * .5f
        gesture.touchY = (event.y / height.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val gesture = drag ?: return super.onTouchEvent(event)
        if (!multipleFingers) track(gesture, event)
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gesture.release.complete(!multipleFingers && event.actionMasked == MotionEvent.ACTION_UP &&
                    gesture.progress >= .12f)
                drag = null
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        drag?.release?.complete(false)
        drag = null
        super.onDetachedFromWindow()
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

internal fun captureReadingPage(view: View, top: Int, bottom: Int): Bitmap? {
    val width = view.width
    val height = view.height - top - bottom
    if (width < 2 || height < 2 || !view.isAttachedToWindow) return null
    val scale = min(1f, 2048f / maxOf(width, height))
    val snapshot = Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    return try {
        val canvas = BitmapCanvas(snapshot)
        canvas.scale(scale, scale)
        canvas.translate(0f, -top.toFloat())
        view.draw(canvas)
        snapshot
    } catch (_: IllegalArgumentException) {
        snapshot.recycle()
        null
    }
}

// Sample one adjacent column in a single UI frame. Restore the viewport before yielding to Readium.
internal fun previewColumn(host: View, web: WebView, left: Boolean, top: Int, bottom: Int, page: Bitmap): Bitmap? {
    val direction = if (left) 1 else -1
    if (!web.canScrollHorizontally(direction) || web.width < 1) return null
    val origin = IntArray(2)
    val child = IntArray(2)
    host.getLocationInWindow(origin)
    web.getLocationInWindow(child)
    val next = Bitmap.createBitmap(page.width,page.height,Bitmap.Config.ARGB_8888)
    val canvas = BitmapCanvas(next)
    canvas.scale(page.width.toFloat()/host.width,page.height.toFloat()/(host.height-top-bottom))
    val x = web.scrollX
    val y = web.scrollY
    try {
        web.scrollTo(x+direction*web.width,y)
        canvas.translate((child[0]-origin[0]-web.scrollX).toFloat(),(child[1]-origin[1]-top-web.scrollY).toFloat())
        web.draw(canvas)
    } finally {
        web.scrollTo(x,y)
    }
    return next
}

internal data class CurlFrame(val page: Bitmap, val turnsLeft: Boolean, val gesture: PageDrag? = null,
                              val preview: Bitmap? = null)

@Composable
internal fun PaperTurn(frame: CurlFrame, progress: Float, paper: Color, holding: Boolean, modifier: Modifier) {
    val paint = androidx.compose.runtime.remember { Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG) }
    val buffer = androidx.compose.runtime.remember(frame.page) {
        Bitmap.createBitmap(frame.page.width, frame.page.height, Bitmap.Config.ARGB_8888)
    }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (w < 1 || h < 1 || progress >= 1f) return@Canvas
        val lift = sin(progress * PI).toFloat()
        // The fold bisects the segment between the original and dragged corner.
        val start = frame.gesture?.startY ?: .88f
        val touch = frame.gesture?.touchY ?: start
        val corner = if (start > .5f) 1f else 0f
        val dx = (2f * progress * w).coerceAtLeast(.1f)
        val dragWeight = ((1f-progress)/.52f).coerceIn(0f,1f)
        val bias = ((abs(start-.5f)-.06f)*3.8f).coerceIn(0f,1f)
        val dy = ((corner-touch)*h*bias + (start-touch)*h*(1f-bias))
            .coerceIn(-dx*.95f,dx*.95f) * dragWeight
        val slope = dy/dx
        val fold = w - (dx + slope*dy)/2 + slope*h*(corner-.5f)
        val radius = w * (.012f + .048f * lift)
        val reach = w + 2*h
        drawIntoCanvas { target ->
            buffer.eraseColor(android.graphics.Color.TRANSPARENT)
            val c = BitmapCanvas(buffer)
            c.scale(buffer.width / w, buffer.height / h)
            val sheet = RectF(0f, 0f, w, h)
            c.save()
            c.clipRect(sheet)
            if (holding) {
                c.drawColor(paper.toArgb())
                frame.preview?.let { c.drawBitmap(it,null,sheet,paint) }
            }
            if (!frame.turnsLeft) c.scale(-1f, 1f, w / 2, 0f)
            val top = fold + slope * h / 2
            val bottom = fold - slope * h / 2
            fun region(x0: Float, x1: Float) = android.graphics.Path().apply {
                moveTo(x0, 0f)
                lineTo(top, 0f)
                lineTo(bottom, h)
                lineTo(x1, h)
                close()
            }
            fun shade(x: Float, dx: Float, colors: IntArray) {
                paint.color = android.graphics.Color.WHITE
                paint.shader = android.graphics.LinearGradient(x, 0f, x + dx, dx * slope, colors, null,
                    android.graphics.Shader.TileMode.CLAMP)
                c.drawRect(sheet, paint)
                paint.shader = null
            }
            fun texture(back: Boolean) {
                c.save()
                if (!frame.turnsLeft) c.scale(-1f, 1f, w / 2, 0f)
                paint.alpha = if (back) 44 else 255
                c.drawBitmap(frame.page, null, sheet, paint)
                paint.alpha = 255
                c.restore()
            }
            c.save()
            c.clipPath(region(-reach, -reach))
            texture(false)
            c.restore()
            shade(top, radius * 1.3f, intArrayOf(0, 0x57000000, 0x19000000, 0))
            // Reflect the lifted side around the angled crease through (top, 0).
            val k = 2f / (1 + slope * slope)
            val reflection = android.graphics.Matrix().apply {
                setValues(floatArrayOf(1-k, -k*slope, k*top,
                    -k*slope, 1-k*slope*slope, k*top*slope, 0f, 0f, 1f))
            }
            val back = region(reach, reach).apply {
                op(android.graphics.Path().apply { addRoundRect(sheet, radius*.6f, radius*.6f, android.graphics.Path.Direction.CW) },
                    android.graphics.Path.Op.INTERSECT)
                transform(reflection)
            }
            paint.setShadowLayer(radius*.62f, -radius*.14f, -slope*radius*.15f, 0x66000000)
            paint.color = paper.toArgb()
            c.drawPath(back,paint)
            paint.clearShadowLayer()
            paint.color = android.graphics.Color.WHITE
            c.save()
            c.clipPath(back)
            c.drawColor(paper.toArgb())
            c.save()
            c.concat(reflection)
            texture(true)
            c.restore()
            shade(top, -radius, intArrayOf(0x55000000, 0x28000000, 0x08ffffff, 0x38ffffff, 0))
            c.restore()
            c.restore()
            target.nativeCanvas.drawBitmap(buffer, null, sheet, paint)
        }
    }
}
