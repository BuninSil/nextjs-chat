package dev.mlbb.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import android.os.SystemClock
import android.view.View
import kotlin.math.sin
import kotlin.math.pow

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

    /** Верхняя гирлянда в духе праздничного оформления VK: провисающий кабель, патроны и стеклянные лампы. */
    private fun drawGarland(canvas: Canvas) {
        val w = width.toFloat()
        if (w <= 0f || height <= 0f) return
        val left = 13f * density
        val right = w - 13f * density
        if (right <= left) return

        val elapsed = (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L) / 1000f
        val top = 7f * density
        val sag = 7.5f * density
        val wire = Path().apply {
            moveTo(left, top)
            cubicTo(w * 0.28f, top + sag * 1.8f, w * 0.72f, top + sag * 1.8f, right, top)
        }
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.15f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (Ui.theme.light) 0xFF536171.toInt() else 0xFFB4C4D5.toInt()
        canvas.drawPath(wire, paint)

        paint.style = Paint.Style.FILL
        for (i in 0 until 13) {
            val t = (i + 0.5f) / 13f
            val normalized = (t - 0.5f) * 2f
            val x = left + (right - left) * t
            val y = top + sag * 1.8f * (1f - normalized * normalized)
            val hue = ((elapsed * 13f + i * 31f) % 360f)
            val color = Color.HSVToColor(255, floatArrayOf(hue, 0.76f, 1f))
            drawBulb(canvas, x, y, color, 0.92f, 1f)
        }
        paint.shader = null
        paint.alpha = 255
    }

    /** Лампочка с небольшим патроном, стеклянным бликом и без искусственного светящегося ореола. */
    private fun drawBulb(canvas: Canvas, x: Float, y: Float, color: Int, brightness: Float, scale: Float) {
        val save = canvas.save()
        canvas.translate(x, y)
        canvas.scale(scale, scale)
        val stem = 2.0f * density
        val bodyW = 2.65f * density
        val bodyH = 5.2f * density

        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.8f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (Ui.theme.light) 0xFF394553.toInt() else 0xFF8293A5.toInt()
        canvas.drawLine(0f, 0f, 0f, stem, paint)

        paint.style = Paint.Style.FILL
        paint.color = if (Ui.theme.light) 0xFF697584.toInt() else 0xFFBAC6D2.toInt()
        canvas.drawRoundRect(-1.65f * density, stem - 0.2f * density, 1.65f * density,
            stem + 1.8f * density, 0.7f * density, 0.7f * density, paint)

        // Едва заметное цветное свечение вплотную к стеклу, без большого мутного пятна.
        val haloColor = Color.argb((48f * brightness).toInt().coerceIn(0, 48),
            Color.red(color), Color.green(color), Color.blue(color))
        paint.shader = RadialGradient(0f, (stem + 4.7f * density), 7.2f * density,
            intArrayOf(haloColor, Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(0f, stem + 4.7f * density, 7.2f * density, paint)
        paint.shader = null

        val bulb = Path().apply {
            moveTo(-1.45f * density, stem + 1.3f * density)
            cubicTo(-1.55f * density, stem + 3.2f * density, -2.85f * density, stem + 3.6f * density,
                -2.45f * density, stem + 5.1f * density)
            cubicTo(-2.2f * density, stem + 7.1f * density, 2.2f * density, stem + 7.1f * density,
                2.45f * density, stem + 5.1f * density)
            cubicTo(2.85f * density, stem + 3.6f * density, 1.55f * density, stem + 3.2f * density,
                1.45f * density, stem + 1.3f * density)
            close()
        }
        val alpha = (255f * brightness).toInt().coerceIn(0, 255)
        paint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawPath(bulb, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.55f * density
        paint.color = Color.argb((145f * brightness).toInt(), 25, 34, 45)
        canvas.drawPath(bulb, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.argb((190f * brightness).toInt(), 255, 255, 255)
        canvas.drawOval(-1.35f * density, stem + 2.7f * density, -0.45f * density,
            stem + 4.7f * density, paint)
        canvas.restoreToCount(save)
        paint.shader = null
        paint.alpha = 255
    }

    /** Снег лежит снаружи верхней границы карточки, а не поверх её содержимого. */
    private fun drawSurfaceSnow(canvas: Canvas, target: View) {
        val r = boundsOnOverlay(target) ?: return
        if (r.right < 0f || r.left > width || r.bottom < 0f || r.top > height) return
        val left = r.left + 18f * density
        val right = r.right - 18f * density
        if (right - left < 38f * density) return

        val span = right - left
        val top = r.top
        val snow = Path().apply {
            // Неровная цельная снежная шапка, а не четыре отдельные крошки.
            moveTo(left, top + 0.8f * density)
            cubicTo(left + span * 0.05f, top - 1.8f * density, left + span * 0.10f, top - 5.8f * density, left + span * 0.17f, top - 5.1f * density)
            cubicTo(left + span * 0.23f, top - 8.2f * density, left + span * 0.30f, top - 6.4f * density, left + span * 0.36f, top - 4.5f * density)
            cubicTo(left + span * 0.43f, top - 8.8f * density, left + span * 0.51f, top - 7.4f * density, left + span * 0.56f, top - 5.0f * density)
            cubicTo(left + span * 0.64f, top - 7.7f * density, left + span * 0.71f, top - 5.4f * density, left + span * 0.76f, top - 4.2f * density)
            cubicTo(left + span * 0.84f, top - 7.3f * density, left + span * 0.91f, top - 5.8f * density, right, top - 1.0f * density)
            lineTo(right, top + 1.0f * density)
            // Небольшие мягкие наплывы по кромке, будто снег слегка свисает с края.
            cubicTo(right - 5f * density, top + 2.2f * density, right - 7f * density, top + 3.8f * density, right - 10f * density, top + 1.0f * density)
            cubicTo(right - span * 0.28f, top + 1.8f * density, right - span * 0.55f, top + 2.5f * density, right - span * 0.73f, top + 0.8f * density)
            cubicTo(left + 15f * density, top + 2.0f * density, left + 10f * density, top + 3.2f * density, left + 7f * density, top + 0.8f * density)
            close()
        }
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = if (Ui.theme.light) 0xE6DCE8F5.toInt() else 0xEAF3FAFF.toInt()
        canvas.drawPath(snow, paint)

        // Тонкая холодная кромка сверху и несколько бликов на снежной поверхности.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 0.75f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xA6FFFFFF.toInt()
        val ridge = Path().apply {
            moveTo(left + span * 0.06f, top - 1.2f * density)
            cubicTo(left + span * 0.12f, top - 6.0f * density, left + span * 0.15f, top - 5.5f * density, left + span * 0.19f, top - 4.6f * density)
            cubicTo(left + span * 0.31f, top - 7.2f * density, left + span * 0.34f, top - 5.4f * density, left + span * 0.39f, top - 4.0f * density)
            cubicTo(left + span * 0.53f, top - 7.8f * density, left + span * 0.56f, top - 5.0f * density, left + span * 0.61f, top - 4.2f * density)
            cubicTo(left + span * 0.78f, top - 6.8f * density, left + span * 0.82f, top - 4.7f * density, right - span * 0.04f, top - 2.0f * density)
        }
        canvas.drawPath(ridge, paint)
        paint.style = Paint.Style.FILL
    }

    /** Круговая гирлянда из тех же лампочек; при активном VPN они плавно переливаются. */
    private fun drawPowerGarland(canvas: Canvas) {
        val r = boundsOnOverlay(power) ?: return
        val cx = r.centerX()
        val cy = r.centerY()
        val radius = minOf(r.width(), r.height()) * 0.5f + 7f * density
        if (radius <= 0f) return
        val elapsed = (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L) / 1000f
        val brightness = if (vpnActive) 0.96f else if (vpnConnecting) 0.48f else 0.24f

        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.25f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = if (Ui.theme.light) 0xFF536171.toInt() else 0xFFB4C4D5.toInt()
        val wire = Path()
        for (i in 0..96) {
            val a = Math.toRadians((-90.0 + i * 360.0 / 96.0))
            val x = cx + kotlin.math.cos(a).toFloat() * radius
            val y = cy + kotlin.math.sin(a).toFloat() * radius
            if (i == 0) wire.moveTo(x, y) else wire.lineTo(x, y)
        }
        canvas.drawPath(wire, paint)

        for (i in 0 until 12) {
            val angle = -90.0 + i * 30.0
            val a = Math.toRadians(angle)
            val x = cx + kotlin.math.cos(a).toFloat() * radius
            val y = cy + kotlin.math.sin(a).toFloat() * radius
            val hue = ((elapsed * 13f + i * 31f) % 360f)
            val color = Color.HSVToColor(255, floatArrayOf(hue, 0.76f, 1f))
            val pulse = if (vpnActive) (0.86f + 0.14f * sin(elapsed * 1.1f - i * 0.55f)) else 1f
            val save = canvas.save()
            canvas.rotate((angle - 90.0).toFloat(), x, y)
            drawBulb(canvas, x, y, color, brightness * pulse, 0.78f)
            canvas.restoreToCount(save)
        }
        paint.alpha = 255
        paint.shader = null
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
        if (p <= 0.005f) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val radius = minOf(b.width(), b.height()) * 0.5f - 3.5f * density
        if (radius <= 0f) return

        // При выключении VPN прозрачная область растёт от центра к краям.
        // Кромка инея остаётся последней, поэтому исчезновение не выглядит как резкий обрыв.
        val front = (1f - p).coerceIn(0f, 1f) * 0.94f
        val edge = (front + 0.16f).coerceAtMost(1f)
        val ice = if (Ui.theme.light) 0xFF72C8F5.toInt() else 0xFF83E4FF.toInt()
        val fillAlpha = (p * 72f).toInt().coerceIn(0, 72)
        val transparent = Color.argb(0, Color.red(ice), Color.green(ice), Color.blue(ice))
        val tinted = Color.argb(fillAlpha, Color.red(ice), Color.green(ice), Color.blue(ice))
        val shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(transparent, transparent, tinted, tinted),
            floatArrayOf(0f, front, edge, 1f),
            Shader.TileMode.CLAMP
        )
        paint.shader = shader
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null

        // Кристаллы и тонкий контур затухают медленнее, сохраняя иней по внешней дуге.
        val edgeAlpha = (190f * p.coerceAtLeast(0f).pow(0.62f)).toInt().coerceIn(0, 190)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = ice
        paint.alpha = (edgeAlpha * 0.24f).toInt()
        paint.strokeWidth = 9f * density
        canvas.drawCircle(cx, cy, radius, paint)
        paint.alpha = (edgeAlpha * 0.55f).toInt()
        paint.strokeWidth = 3.2f * density
        canvas.drawCircle(cx, cy, radius, paint)
        paint.alpha = edgeAlpha
        paint.strokeWidth = 1.15f * density
        canvas.drawCircle(cx, cy, radius, paint)

        paint.strokeWidth = 1.35f * density
        paint.color = 0xFFF3FCFF.toInt()
        paint.alpha = edgeAlpha
        val angles = floatArrayOf(226f, 250f, 278f, 306f, 330f)
        for ((i, angle) in angles.withIndex()) {
            val a = Math.toRadians(angle.toDouble())
            val x = cx + kotlin.math.cos(a).toFloat() * (radius - density)
            val y = cy + kotlin.math.sin(a).toFloat() * (radius - density)
            val len = (3.4f + (i % 2) * 1.2f) * density
            val crystal = Path().apply {
                moveTo(x, y + len); lineTo(x, y - len)
                moveTo(x - len * 0.72f, y - len * 0.35f); lineTo(x, y)
                lineTo(x + len * 0.72f, y - len * 0.35f)
            }
            canvas.drawPath(crystal, paint)
        }
        val arc = RectF(cx - radius + density, cy - radius + density, cx + radius - density, cy + radius - density)
        paint.strokeWidth = 1.6f * density
        paint.alpha = (edgeAlpha * 0.78f).toInt()
        canvas.drawArc(arc, 224f, 112f, false, paint)

        // Тонкие веточки инея, почти как гравировка на стекле. Видны только по краю.
        paint.strokeWidth = 0.72f * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xFFEAF9FF.toInt()
        paint.alpha = (edgeAlpha * 0.30f).toInt()
        val veinAngles = floatArrayOf(238f, 258f, 282f, 302f, 322f)
        for ((i, angle) in veinAngles.withIndex()) {
            val a = Math.toRadians(angle.toDouble())
            val ux = kotlin.math.cos(a).toFloat()
            val uy = kotlin.math.sin(a).toFloat()
            val bx = cx + ux * (radius - 1.5f * density)
            val by = cy + uy * (radius - 1.5f * density)
            val inward = (5.0f + (i % 2) * 1.4f) * density
            val ex = bx - ux * inward
            val ey = by - uy * inward
            canvas.drawLine(bx, by, ex, ey, paint)
            val branch = 2.2f * density
            val sideX = -uy
            val sideY = ux
            canvas.drawLine(ex + ux * branch, ey + uy * branch,
                ex + ux * branch * 0.35f + sideX * branch, ey + uy * branch * 0.35f + sideY * branch, paint)
            canvas.drawLine(ex + ux * branch, ey + uy * branch,
                ex + ux * branch * 0.35f - sideX * branch, ey + uy * branch * 0.35f - sideY * branch, paint)
        }
        paint.alpha = 255
        paint.style = Paint.Style.FILL
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
