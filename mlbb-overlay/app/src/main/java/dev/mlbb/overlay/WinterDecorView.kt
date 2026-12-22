package dev.mlbb.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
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
    private val powerFrost = PowerFrostDrawable(density)
    private val powerLayoutListener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        powerFrost.setBounds(0, 0, view.width, view.height)
    }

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
        power.addOnLayoutChangeListener(powerLayoutListener)
        powerFrost.setBounds(0, 0, power.width, power.height)
        power.overlay.add(powerFrost)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        power.overlay.remove(powerFrost)
        power.removeOnLayoutChangeListener(powerLayoutListener)
        super.onDetachedFromWindow()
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
        surfaces.forEach { if (it.isShown && it.width > 0 && it.height > 0) drawSurfaceSnow(canvas, it) }
        drawFallingSnow(canvas)
        if (isShown && windowVisibility == VISIBLE) postInvalidateDelayed(34L)
    }

    /** Минималистичная плоская гирлянда: тонкий провод и маленькие мягко переливающиеся лампы. */
    private fun drawGarland(canvas: Canvas) {
        val w = width.toFloat()
        if (w <= 0f || height <= 0f) return
        val left = 14f * density
        val right = w - 14f * density
        if (right <= left) return

        val elapsed = (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L) / 1000f
        val top = 9f * density
        val sag = 8f * density
        val wire = Path().apply {
            moveTo(left, top)
            cubicTo(w * 0.30f, top + sag * 1.7f, w * 0.70f, top + sag * 1.7f, right, top)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (Ui.theme.light) 0x805B6875.toInt() else 0x809BAFC4.toInt()
        canvas.drawPath(wire, paint)

        val colors = intArrayOf(
            0xFFFF7777.toInt(), 0xFFFFD477.toInt(),
            0xFF80D9AD.toInt(), 0xFF82BEFF.toInt()
        )
        paint.style = Paint.Style.FILL
        for (i in 0 until 9) {
            val t = (i + 0.5f) / 9f
            val normalized = (t - 0.5f) * 2f
            val x = left + (right - left) * t
            val y = top + sag * 1.7f * (1f - normalized * normalized)
            val pulse = (0.5f + 0.5f * sin(elapsed * 0.72f - i * 0.58f)).coerceIn(0f, 1f)
            val alpha = (105f + pulse * 125f).toInt()
            val color = colors[i % colors.size]
            val bulbW = 2.1f * density
            val bulbH = 3.2f * density

            paint.color = color
            paint.alpha = (alpha * 0.18f).toInt()
            canvas.drawCircle(x, y + 1.7f * density, 4.2f * density, paint)
            paint.alpha = alpha
            canvas.drawRoundRect(
                x - bulbW, y, x + bulbW, y + bulbH,
                bulbW, bulbW, paint
            )
            paint.color = 0xDFFFFFFF.toInt()
            paint.alpha = (75f + pulse * 125f).toInt()
            canvas.drawCircle(x - 0.55f * density, y + 0.75f * density, 0.55f * density, paint)
        }
        paint.alpha = 255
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
        // Столкновение с верхней кромкой: снежинка задерживается на сугробе,
        // а затем скрывается за самим элементом, не пролетая сквозь него.
        val obstacles = (listOf(power) + surfaces + exclusionViews).distinct()
            .mapNotNull { target ->
                if (!target.isShown || target.width <= 0 || target.height <= 0) null
                else boundsOnOverlay(target)
            }
        for(i in 0 until particleCount) {
            val seed=i*0.6180339f
            val baseX=((seed*1.731f)%1f)*w
            val speed=13f+(i%5)*4.2f
            val rawY=((seed*h+elapsed*speed)%(h+18f*density))-9f*density
            val drift=sin(elapsed*(0.55f+(i%4)*0.13f)+seed*9f)*(5f+(i%3)*2f)*density
            val x=baseX+drift
            val radius=(0.75f+(i%3)*0.32f)*density
            var y = rawY
            var blocked = false
            for (area in obstacles) {
                if (x < area.left || x > area.right || rawY < area.top - radius) continue
                if (rawY >= area.bottom) { blocked = true; break }
                y = area.top - radius
                break
            }
            if (blocked) continue
            canvas.drawCircle(x,y,radius,paint)
        }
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

    private fun snowColor(): Int = if (Ui.theme.light) 0xD9C9DFF0.toInt() else 0xD9F4FAFF.toInt()
    private fun flakeColor(): Int = if(Ui.theme.light) 0xA6A9C6DE.toInt() else 0xA6EAF6FF.toInt()
}


/** Декор рисуется в локальных координатах самой кнопки и наследует её анимацию 1:1. */
private class PowerFrostDrawable(private val density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val radius = minOf(b.width(), b.height()) * 0.5f - 3.5f * density
        if (radius <= 0f) return
        paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 2.2f * density
        paint.color = if (Ui.theme.light) 0xA65AABF0.toInt() else 0xA66DDCFF.toInt()
        paint.setShadowLayer(8f * density, 0f, 0f, if (Ui.theme.light) 0x8062B7F4.toInt() else 0xA044CFFF.toInt())
        canvas.drawCircle(cx, cy, radius, paint); paint.clearShadowLayer()
        paint.strokeWidth = 0.9f * density
        paint.color = if (Ui.theme.light) 0xBFEAF8FF.toInt() else 0xD9E9FAFF.toInt()
        canvas.drawCircle(cx, cy, radius, paint)
        val arc = RectF(cx-radius+1.5f*density, cy-radius+1.5f*density, cx+radius-1.5f*density, cy+radius-1.5f*density)
        paint.strokeWidth = 5f*density
        paint.color = if (Ui.theme.light) 0xE2C9DFF0.toInt() else 0xE2F4FAFF.toInt()
        paint.setShadowLayer(2.5f*density, 0f, 0f, 0x8899DFFF.toInt())
        canvas.drawArc(arc, 211f, 118f, false, paint); paint.clearShadowLayer()
        paint.strokeWidth = 1.2f*density; paint.color = 0xF2FFFFFF.toInt()
        canvas.drawArc(arc, 214f, 112f, false, paint); paint.style = Paint.Style.FILL
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
