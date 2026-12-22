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
import android.view.animation.AccelerateDecelerateInterpolator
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
    private var vpnActive = false
    private var vpnConnecting = false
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
        vpnActive = active
        vpnConnecting = connecting
        val target = if (active) 0f else if (connecting) 0.18f else 1f
        if (target != targetFrostProgress) {
            targetFrostProgress = target
            frostAnimator?.cancel()
            frostAnimator = ValueAnimator.ofFloat(powerFrost.frostProgress, target).apply {
                duration = if (active) 3200L else if (connecting) 2600L else 3600L
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { powerFrost.setFrostProgress(it.animatedValue as Float) }
                start()
            }
        }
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
        drawPowerGarland(canvas)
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

    /** Снег не сплошной полосой: несколько отдельных мягких снежных наплывов по краю карточки. */
    private fun drawSurfaceSnow(canvas: Canvas, target: View) {
        val r = boundsOnOverlay(target) ?: return
        if (r.right < 0f || r.left > width || r.bottom < 0f || r.top > height) return
        val left = r.left + 15f * density
        val right = r.right - 15f * density
        if (right - left < 34f * density) return

        val centers = floatArrayOf(0.10f, 0.27f, 0.52f, 0.76f, 0.91f)
        val widths = floatArrayOf(7f, 10f, 8f, 11f, 6f)
        val heights = floatArrayOf(2.2f, 3.0f, 2.0f, 2.8f, 1.8f)
        paint.style = Paint.Style.FILL
        paint.color = if (Ui.theme.light) 0xAFC9D9EA.toInt() else 0xBFEAF5FF.toInt()
        for (i in centers.indices) {
            val cx = left + (right - left) * centers[i]
            val cy = r.top + 1.4f * density + (i % 2) * 0.7f * density
            val half = widths[i] * density
            val h = heights[i] * density
            val cap = Path().apply {
                moveTo(cx - half, cy + h)
                cubicTo(cx - half * 0.82f, cy + h * 0.05f, cx - half * 0.22f, cy - h * 0.25f, cx, cy + h * 0.12f)
                cubicTo(cx + half * 0.30f, cy - h * 0.12f, cx + half * 0.78f, cy + h * 0.10f, cx + half, cy + h)
                close()
            }
            canvas.drawPath(cap, paint)
        }
        paint.color = 0x66FFFFFF
        paint.strokeWidth = 0.65f * density
        paint.style = Paint.Style.STROKE
        for (i in intArrayOf(1, 3)) {
            val cx = left + (right - left) * centers[i]
            canvas.drawLine(cx - widths[i] * 0.45f * density, r.top + 1.5f * density,
                cx + widths[i] * 0.25f * density, r.top + 1.35f * density, paint)
        }
        paint.style = Paint.Style.FILL
    }

    /** Небольшая гирлянда повторяет форму круглой кнопки и загорается только при активном VPN. */
    private fun drawPowerGarland(canvas: Canvas) {
        val r = boundsOnOverlay(power) ?: return
        val cx = r.centerX()
        val cy = r.centerY()
        val radius = minOf(r.width(), r.height()) * 0.5f + 7f * density
        if (radius <= 0f) return
        val elapsed = (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L) / 1000f
        val lit = if (vpnActive) 1f else if (vpnConnecting) 0.38f else 0.10f

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.15f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (Ui.theme.light) 0x665D7184 else 0x668DA4B9
        val wire = Path()
        for (i in 0..96) {
            val a = Math.toRadians((-90.0 + i * 360.0 / 96.0))
            val x = cx + kotlin.math.cos(a).toFloat() * radius
            val y = cy + kotlin.math.sin(a).toFloat() * radius
            if (i == 0) wire.moveTo(x, y) else wire.lineTo(x, y)
        }
        canvas.drawPath(wire, paint)

        val colors = intArrayOf(0xFFFF7777.toInt(), 0xFFFFD477.toInt(), 0xFF80D9AD.toInt(), 0xFF82BEFF.toInt())
        paint.style = Paint.Style.FILL
        for (i in 0 until 12) {
            val a = Math.toRadians((-90.0 + i * 30.0))
            val x = cx + kotlin.math.cos(a).toFloat() * radius
            val y = cy + kotlin.math.sin(a).toFloat() * radius
            val pulse = (0.62f + 0.38f * sin(elapsed * 1.15f - i * 0.72f)).coerceIn(0f, 1f)
            val color = colors[i % colors.size]
            paint.color = color
            paint.alpha = (if (vpnActive) 225f else if (vpnConnecting) 105f else 42f).toInt()
            if (lit > 0.5f) {
                paint.alpha = (paint.alpha * pulse).toInt()
                canvas.drawCircle(x, y, (4.8f + pulse * 1.8f) * density, paint)
            }
            paint.alpha = (if (vpnActive) 245f * pulse else if (vpnConnecting) 135f else 76f).toInt()
            canvas.drawCircle(x, y, (1.7f + if (vpnActive) pulse * 0.55f else 0f) * density, paint)
        }
        paint.alpha = 255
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
