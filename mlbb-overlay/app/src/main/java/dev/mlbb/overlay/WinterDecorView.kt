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
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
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
    private var frostAnimator: ValueAnimator? = null
    private var targetFrostProgress = Float.NaN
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
        frostAnimator?.cancel()
        frostAnimator = null
        power.overlay.remove(powerFrost)
        power.removeOnLayoutChangeListener(powerLayoutListener)
        super.onDetachedFromWindow()
    }

    fun setVpnState(active: Boolean, connecting: Boolean) {
        val target = if (active) 0f else if (connecting) 0.28f else 1f
        if (target == targetFrostProgress) return
        targetFrostProgress = target
        frostAnimator?.cancel()
        frostAnimator = ValueAnimator.ofFloat(powerFrost.frostProgress, target).apply {
            duration = if (connecting || active) 1250L else 1750L
            interpolator = DecelerateInterpolator()
            addUpdateListener { powerFrost.setFrostProgress(it.animatedValue as Float) }
            start()
        }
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
        val left = r.left + 12f*density
        val right = r.right - 12f*density
        if (right <= left) return
        val top = r.top + 1.2f*density
        val base = top + 2.4f*density
        val path = Path().apply {
            moveTo(left, base)
            lineTo(left + 3f*density, top + 0.8f*density)
            lineTo(left + 6f*density, base)
            lineTo(left + 10f*density, top + 0.2f*density)
            lineTo(left + 14f*density, base)
            cubicTo(left+(right-left)*0.34f,base+0.5f*density,left+(right-left)*0.42f,top+0.3f*density,left+(right-left)*0.52f,base)
            lineTo(right-13f*density,top+0.5f*density)
            lineTo(right-9f*density,base)
            lineTo(right-5f*density,top+0.6f*density)
            lineTo(right-2f*density,base)
            lineTo(right,base+0.8f*density)
            lineTo(left,base+0.8f*density)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = snowColor()
        canvas.drawPath(path,paint)
        paint.color = 0xDFFFFFFF.toInt()
        paint.strokeWidth = 0.8f*density
        paint.style = Paint.Style.STROKE
        canvas.drawLine(left+4f*density,top+0.8f*density,right-5f*density,top+0.8f*density,paint)
        paint.style = Paint.Style.FILL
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
                if (x < area.left || x > area.right || rawY + radius < area.top) continue
                blocked = true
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


/** Морозный слой в координатах кнопки: кристаллы и тонкий контур вместо бесформенного сугроба. */
private class PowerFrostDrawable(private val density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var frostProgress: Float = 1f
        private set
    fun setFrostProgress(value: Float) { frostProgress = value.coerceIn(0f, 1f); invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val p = frostProgress
        if (p <= 0.01f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val radius = minOf(b.width(), b.height()) * 0.5f - 3.5f * density
        if (radius <= 0f) return
        val alpha = (p * 210f).toInt().coerceIn(0, 210)
        val ice = if (Ui.theme.light) 0xFF72C8F5.toInt() else 0xFF83E4FF.toInt()

        // Многослойное холодное свечение по всей окружности.
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = ice
        paint.alpha = (alpha * 0.16f).toInt()
        paint.strokeWidth = 13f * density
        paint.setShadowLayer(12f * density, 0f, 0f, 0x6044CFFF)
        canvas.drawCircle(cx, cy, radius, paint)
        paint.clearShadowLayer()
        paint.alpha = (alpha * 0.34f).toInt()
        paint.strokeWidth = 5f * density
        canvas.drawCircle(cx, cy, radius, paint)
        paint.alpha = alpha
        paint.strokeWidth = 1.25f * density
        canvas.drawCircle(cx, cy, radius, paint)

        // Отдельные маленькие кристаллы вдоль верхней дуги.
        paint.strokeWidth = 1.45f * density
        paint.color = 0xFFF3FCFF.toInt()
        paint.alpha = alpha
        val angles = floatArrayOf(226f, 250f, 278f, 306f, 330f)
        for ((i, angle) in angles.withIndex()) {
            val a = Math.toRadians(angle.toDouble())
            val x = cx + kotlin.math.cos(a).toFloat() * (radius - density)
            val y = cy + kotlin.math.sin(a).toFloat() * (radius - density)
            val len = (3.4f + (i % 2) * 1.2f) * density * p
            val crystal = Path().apply {
                moveTo(x, y + len); lineTo(x, y - len)
                moveTo(x - len*0.72f, y - len*0.35f); lineTo(x, y)
                lineTo(x + len*0.72f, y - len*0.35f)
            }
            canvas.drawPath(crystal, paint)
        }
        val arc = RectF(cx-radius+density, cy-radius+density, cx+radius-density, cy+radius-density)
        paint.strokeWidth = 1.8f * density
        paint.alpha = (alpha * 0.72f).toInt()
        canvas.drawArc(arc, 224f, 112f, false, paint)
        paint.alpha = 255
        paint.style = Paint.Style.FILL
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
