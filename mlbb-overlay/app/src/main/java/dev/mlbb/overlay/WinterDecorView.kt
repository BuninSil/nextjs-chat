package dev.mlbb.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.sin

/** Лёгкий зимний декор: не меняет фон, не перехватывает касания и спит вместе с экраном. */
class WinterDecorView(
    context: Context,
    private val power: View,
    private val surfaces: List<View> = emptyList(),
    private val exclusionViews: List<View> = surfaces
) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var startedAt = 0L
    private val particleCount = 22

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        drawGarland(canvas)
        drawPowerSnow(canvas)
        surfaces.forEach { if (it.isShown && it.width > 0 && it.height > 0) drawSurfaceSnow(canvas, it) }
        drawFallingSnow(canvas)
        if (isShown && windowVisibility == VISIBLE) postInvalidateDelayed(34L)
    }

    private fun drawPowerSnow(canvas: Canvas) {
        if (!power.isShown || power.width <= 0 || power.height <= 0) return
        val r = boundsOnOverlay(power) ?: return
        val radius = minOf(r.width(), r.height()) * 0.5f
        val cx = r.centerX()
        val cy = r.centerY()
        val arc = RectF(cx-radius+2f*density, cy-radius+2f*density, cx+radius-2f*density, cy+radius-2f*density)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 5f*density
        paint.color = snowColor()
        canvas.drawArc(arc, 211f, 118f, false, paint)
        paint.strokeWidth = 1.3f*density
        paint.color = 0xDFFFFFFF.toInt()
        canvas.drawArc(arc, 214f, 112f, false, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawSurfaceSnow(canvas: Canvas, target: View) {
        val r = boundsOnOverlay(target) ?: return
        if (r.right < 0f || r.left > width || r.bottom < 0f || r.top > height) return
        val left = r.left + 11f*density
        val right = r.right - 11f*density
        if (right <= left) return
        val top = r.top + 1.5f*density
        val thick = 3.2f*density
        val path = Path().apply {
            moveTo(left, top+thick)
            cubicTo(left+8f*density,top-1f*density,left+14f*density,top+1f*density,left+22f*density,top+thick*0.55f)
            cubicTo(left+(right-left)*0.42f,top+thick*1.1f,left+(right-left)*0.58f,top-0.4f*density,left+(right-left)*0.72f,top+thick*0.65f)
            cubicTo(right-15f*density,top+thick*0.2f,right-8f*density,top-0.8f*density,right,top+thick)
            lineTo(right,top+thick+1f*density)
            lineTo(left,top+thick+1f*density)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = snowColor()
        canvas.drawPath(path,paint)
        canvas.drawCircle(left+7f*density,top+1f*density,2.2f*density,paint)
        canvas.drawCircle(right-8f*density,top+0.8f*density,1.8f*density,paint)
    }

    private fun drawFallingSnow(canvas: Canvas) {
        val w=width.toFloat()
        val h=height.toFloat()
        if(w<=0f || h<=0f) return
        val elapsed=(SystemClock.uptimeMillis()-startedAt).coerceAtLeast(0L)/1000f
        paint.style=Paint.Style.FILL
        paint.color=flakeColor()
        // Снежинки не рисуются поверх элементов интерфейса и декоративных сугробов.
        val protectedAreas = (listOf(power) + surfaces + exclusionViews).distinct()
            .mapNotNull { target ->
                if (!target.isShown || target.width <= 0 || target.height <= 0) null
                else boundsOnOverlay(target)?.apply { inset(-4f * density, -4f * density) }
            }
        for(i in 0 until particleCount) {
            val seed=i*0.6180339f
            val baseX=((seed*1.731f)%1f)*w
            val speed=13f+(i%5)*4.2f
            val y=((seed*h+elapsed*speed)%(h+18f*density))-9f*density
            val drift=sin(elapsed*(0.55f+(i%4)*0.13f)+seed*9f)*(5f+(i%3)*2f)*density
            val x=baseX+drift
            val radius=(0.75f+(i%3)*0.32f)*density
            if (protectedAreas.any { it.contains(x, y) }) continue
            canvas.drawCircle(x,y,radius,paint)
        }
    }

    /** Тонкая гирлянда у верхнего края: провисший провод и маленькие разноцветные лампы. */
    private fun drawGarland(canvas: Canvas) {
        val w = width.toFloat()
        if (w <= 0f || height <= 0f) return
        val left = 12f * density
        val right = w - 12f * density
        if (right <= left) return
        val y = 13f * density
        val drop = 13f * density
        val wire = Path().apply {
            moveTo(left, y)
            cubicTo(w * 0.28f, y + drop * 1.65f, w * 0.70f, y + drop * 1.65f, right, y)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.35f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (Ui.theme.light) 0xA65A6674.toInt() else 0xA6D8E2ED.toInt()
        canvas.drawPath(wire, paint)
        paint.style = Paint.Style.FILL
        val colors = intArrayOf(0xFFFF6B6B.toInt(), 0xFFFFD166.toInt(), 0xFF72D6A0.toInt(), 0xFF72B7FF.toInt())
        for (i in 0 until 11) {
            val t = (i + 0.5f) / 11f
            val x = left + (right - left) * t
            val normalized = (t - 0.5f) * 2f
            val bulbY = y + drop * 1.65f * (1f - normalized * normalized)
            val radius = (2.35f + (i % 3) * 0.25f) * density
            paint.color = colors[i % colors.size]
            paint.alpha = 42
            canvas.drawCircle(x, bulbY, radius * 2.25f, paint)
            paint.alpha = 235
            canvas.drawCircle(x, bulbY, radius, paint)
            paint.color = 0xDFFFFFFF.toInt()
            canvas.drawCircle(x - radius * 0.28f, bulbY - radius * 0.3f, radius * 0.27f, paint)
        }
        paint.alpha = 255
    }

    /** getGlobalVisibleRect учитывает scale-анимацию, pivot и translation самой кнопки. */
    private fun boundsOnOverlay(target: View): RectF? {
        if (target.width <= 0 || target.height <= 0) return null
        val visible = Rect()
        if (!target.getGlobalVisibleRect(visible)) return null
        val ownPos = IntArray(2)
        getLocationOnScreen(ownPos)
        val left = (visible.left - ownPos[0]).toFloat()
        val top = (visible.top - ownPos[1]).toFloat()
        return RectF(left, top, left + visible.width(), top + visible.height())
    }

    private fun snowColor(): Int = if(Ui.theme.light) 0xD9C9DFF0.toInt() else 0xD9F4FAFF.toInt()
    private fun flakeColor(): Int = if(Ui.theme.light) 0xA6A9C6DE.toInt() else 0xA6EAF6FF.toInt()
}
