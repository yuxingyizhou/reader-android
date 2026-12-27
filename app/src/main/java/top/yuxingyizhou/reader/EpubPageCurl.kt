package top.yuxingyizhou.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as BitmapCanvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.VelocityTracker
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
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class PageDrag(val left: Boolean, val startY: Float) {
    var progress by mutableFloatStateOf(0f)
    var touchY by mutableFloatStateOf(startY)
    var speed = 0f
    val release = CompletableDeferred<Boolean>()
}

internal class CurlGestureHost(context: Context) : FrameLayout(context) {
    var curlEnabled = false
    var settling = false
    private var blockedStream = false
    var begin: (PageDrag) -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var drag: PageDrag? = null
    private var velocity: VelocityTracker? = null
    private var multipleFingers = false
    var lastTapFraction: Float? = null
        private set

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Do not pass a second gesture to Readium while the first page is settling.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) blockedStream = settling
        if (blockedStream) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        velocity?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressTime = event.downTime
                downX = event.x
                downY = event.y
                multipleFingers = false
                drag?.release?.complete(false)
                drag = null
                lastTapFraction = null
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multipleFingers = true
                drag?.release?.complete(false)
            }
            MotionEvent.ACTION_UP -> {
                if (drag == null && !multipleFingers && abs(event.x - downX) < slop &&
                    abs(event.y - downY) < slop && width > 0) {
                    lastTapFraction = event.x / width
                }
            }
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            velocity?.recycle()
            velocity = null
        }
        return handled
    }

    // Keep the opportunity to claim a horizontal drag before the embedded pager does.
    // Once a selection or multi-touch gesture has started, leave it to the child.
    private var pressTime = 0L

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept && curlEnabled && !multipleFingers && drag == null &&
            android.os.SystemClock.uptimeMillis() - pressTime < ViewConfiguration.getLongPressTimeout()) return
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (curlEnabled && !multipleFingers && event.actionMasked == MotionEvent.ACTION_MOVE &&
            event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
            val horizontal = abs(event.x - downX)
            if (horizontal > slop && horizontal > abs(event.y - downY) * (if (downY < height*.22f || downY > height*.78f) .65f else 1.35f)) {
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
                velocity?.computeCurrentVelocity(1000)
                gesture.speed = (velocity?.xVelocity ?: 0f) * (if (gesture.left) -1 else 1) / width.coerceAtLeast(1)
                val distance = gesture.progress * 2
                val projected = distance + gesture.speed.coerceIn(-2f, 2f) * .12f
                gesture.release.complete(!multipleFingers && event.actionMasked == MotionEvent.ACTION_UP &&
                    distance > .055f && projected >= .32f && gesture.speed > -1f)
                drag = null
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        drag?.release?.complete(false)
        drag = null
        velocity?.recycle()
        velocity = null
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

// Only draw the visible viewport and its immediate neighbors. No WebView scrolls or DOM changes.
internal class CurlPages {
    private val pool = arrayOfNulls<Bitmap>(3)
    private var source: WebView? = null
    private var x = 0
    private var y = 0
    private var width = 0
    private var height = 0
    private var url: String? = null
    private val ready = BooleanArray(3)

    fun invalidate() {
        source = null
        ready.fill(false)
    }

    private fun matches(host: View, web: WebView) = source === web && web.url == url &&
        x == web.scrollX && y == web.scrollY && width == host.width && height == host.height

    fun page(host: View, web: WebView, direction: Int): Bitmap? =
        if (ready[direction + 1] && matches(host, web)) pool[direction + 1] else null

    fun prepare(host: View, web: WebView, direction: Int, paper: Int) {
        if (host.width < 2 || host.height < 2 || web.width < 2 || !web.isAttachedToWindow) return
        if (direction == 0) {
            invalidate()
            source = web
            url = web.url
            width = host.width
            height = host.height
            x = web.scrollX
            y = web.scrollY
        } else if (!matches(host, web) || !web.canScrollHorizontally(direction)) return
        val scale = min(1f, 2048f / maxOf(width, height))
        val w = (width * scale).roundToInt()
        val h = (height * scale).roundToInt()
        if (w < 2 || h < 2) return
        val slot = direction + 1
        val bitmap = pool[slot]?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { pool[slot] = it }
        bitmap.eraseColor(paper)
        val canvas = BitmapCanvas(bitmap)
        canvas.scale(w.toFloat()/width, h.toFloat()/height)
        try {
            if (direction == 0) host.draw(canvas)
            else {
                val origin = IntArray(2)
                val child = IntArray(2)
                host.getLocationInWindow(origin)
                web.getLocationInWindow(child)
                canvas.translate((child[0]-origin[0]-x-direction*web.width).toFloat(), (child[1]-origin[1]-y).toFloat())
                web.draw(canvas)
            }
            // Some WebView implementations omit offscreen tiles. Never present a blank sample.
            val base = bitmap.getPixel(0, 0)
            for (row in 1..64) for (col in 1..48) {
                if (bitmap.getPixel(col*w/49, row*h/65) != base) {
                    bitmap.prepareToDraw()
                    ready[slot] = true
                    return
                }
            }
        } catch (_: IllegalArgumentException) {
            ready[slot] = false
        }
    }
}

internal data class CurlFrame(val page: Bitmap, val turnsLeft: Boolean, val gesture: PageDrag? = null,
                              val preview: Bitmap? = null)

private class FoldDrawing {
    val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    val sheet = RectF()
    val front = android.graphics.Path()
    val reflection = android.graphics.Matrix()
    val values = FloatArray(9)
    private val gradientMatrix = android.graphics.Matrix()
    private fun gradient(vararg colors: Int) = android.graphics.LinearGradient(0f, 0f, 1f, 0f,
        colors, null, android.graphics.Shader.TileMode.CLAMP)
    val shadow = gradient(0, 0x34000000, 0x12000000, 0)
    val sheen = gradient(0x38000000, 0x18000000, 0x08ffffff, 0x27ffffff, 0)

    fun shade(canvas: BitmapCanvas, shader: android.graphics.Shader, top: Float, dx: Float, slope: Float) {
        gradientMatrix.setSinCos(slope, 1f)
        gradientMatrix.preScale(dx, dx)
        gradientMatrix.postTranslate(top, 0f)
        shader.setLocalMatrix(gradientMatrix)
        paint.shader = shader
        canvas.drawRect(sheet, paint)
        paint.shader = null
    }
}

@Composable
internal fun PaperTurn(frame: CurlFrame, progress: () -> Float, paper: Color, showBase: Boolean, modifier: Modifier) {
    val drawing = androidx.compose.runtime.remember { FoldDrawing() }
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val p = progress().coerceIn(0f, 1f)
        if (w < 1 || h < 1) return@Canvas
        val c = drawContext.canvas.nativeCanvas
        val paint = drawing.paint
        val sheet = drawing.sheet
        sheet.set(0f, 0f, w, h)
        c.save()
        c.clipRect(sheet)
        if (showBase) {
            c.drawColor(paper.toArgb())
            frame.preview?.let { c.drawBitmap(it, null, sheet, paint) }
        }
        // A chapter boundary has no adjacent column. Keep folding the same sheet over
        // the paper until Readium paints the destination underneath it.
        if (p < 1f) {
            if (!frame.turnsLeft) c.scale(-1f, 1f, w / 2, 0f)
            val start = frame.gesture?.startY ?: .88f
            val touch = frame.gesture?.touchY ?: start
            val corner = if (start > .5f) 1f else 0f
            val dx = (2f * p * w).coerceAtLeast(.1f)
            val bias = ((abs(start-.5f)-.06f)*3.8f).coerceIn(0f,1f)
            val anchor = start + (corner - start) * bias
            val dy = ((anchor-touch)*h).coerceIn(-dx*.95f,dx*.95f) * ((1f-p)/.5f).coerceAtMost(1f)
            val slope = dy/dx
            val top = w - (dx + slope*dy)/2 + slope*h*anchor
            val radius = w * (.008f + .034f * sin(p * PI).toFloat())
            val front = drawing.front
            front.rewind()
            front.moveTo(0f, 0f)
            front.lineTo(top, 0f)
            front.lineTo(top - slope*h, h)
            front.lineTo(0f, h)
            front.close()
            c.save()
            c.clipPath(front)
            if (!frame.turnsLeft) c.scale(-1f, 1f, w / 2, 0f)
            c.drawBitmap(frame.page, null, sheet, paint)
            c.restore()
            drawing.shade(c, drawing.shadow, top, radius, slope)
            // Clip the reflected page to the near side of the crease instead of intersecting paths.
            val k = 2f / (1 + slope*slope)
            val m = drawing.values
            m[0] = 1-k; m[1] = -k*slope; m[2] = k*top
            m[3] = m[1]; m[4] = 1-k*slope*slope; m[5] = k*top*slope
            m[8] = 1f
            drawing.reflection.setValues(m)
            c.save()
            c.clipPath(front)
            c.concat(drawing.reflection)
            // A narrow penumbra separates the lifted edges from the flat sheet.
            paint.color = 0x10000000
            c.drawRoundRect(-radius*.18f, -radius*.18f, w+radius*.18f, h+radius*.18f,
                radius*.5f, radius*.5f, paint)
            paint.color = paper.toArgb()
            c.drawRoundRect(sheet, radius*.35f, radius*.35f, paint)
            paint.color = android.graphics.Color.WHITE
            c.save()
            if (!frame.turnsLeft) c.scale(-1f, 1f, w / 2, 0f)
            paint.alpha = 31
            c.drawBitmap(frame.page, null, sheet, paint)
            paint.alpha = 255
            c.restore()
            c.clipRect(sheet)
            drawing.shade(c, drawing.sheen, top, radius, slope)
            c.restore()
        }
        c.restore()
    }
}
