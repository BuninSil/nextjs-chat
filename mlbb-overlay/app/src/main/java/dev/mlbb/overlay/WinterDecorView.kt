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
        surfaces.forEachIndexed { index, view ->
            if (view.isShown && view.width > 0 && view.height > 0) drawSurfaceSnow(canvas, view, index)
        }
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

        // Цветной ореол вокруг стекла: мягкий, но различимый на тёмном и светлом фоне.
        val haloCenter = Color.argb((92f * brightness).toInt().coerceIn(0, 92),
            Color.red(color), Color.green(color), Color.blue(color))
        val haloMid = Color.argb((38f * brightness).toInt().coerceIn(0, 38),
            Color.red(color), Color.green(color), Color.blue(color))
        paint.shader = RadialGradient(0f, stem + 4.5f * density, 11.5f * density,
            intArrayOf(haloCenter, haloMid, Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))),
            floatArrayOf(0f, 0.38f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(0f, stem + 4.5f * density, 11.5f * density, paint)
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

    /** Естественный снежный нанос: неровная линия гребня и разная толщина слоя. */
    private fun drawSurfaceSnow(canvas: Canvas, target: View, variant: Int) {
        val r = boundsOnOverlay(target) ?: return
        if (r.right < 0f || r.left > width || r.bottom < 0f || r.top > height) return
        val left = r.left + 8f * density
        val right = r.right - 8f * density
        if (right - left < 38f * density) return

        val span = right - left
        val top = r.top
        // Стабильный псевдослучайный шум: форма не мерцает при перерисовке,
        // но у каждой карточки свой неповторяющийся рельеф.
        fun noise(index: Int, salt: Int): Float {
            val v = sin((index * 127.1f + variant * 311.7f + target.width * 0.17f + salt * 74.7f)) * 43758.5453f
            return v - kotlin.math.floor(v)
        }

        val count = (10 + (noise(3, 1) * 4f).toInt()).coerceIn(10, 13)
        val weights = FloatArray(count + 1) { i -> 0.58f + noise(i, 2) * 0.92f }
        val total = weights.sum()
        val points = ArrayList<Pair<Float, Float>>(count + 2)
        points.add(left to (top + (0.2f + noise(0, 3) * 1.3f) * density))
        var travelled = 0f
        for (i in 1..count) {
            travelled += weights[i - 1] / total
            val x = left + span * travelled
            val broadShape = (noise(i, 4) * 2f - 1f)
            val local = (noise(i, 5) * 2f - 1f)
            // Несколько широких наносов перемежаются почти плоскими участками.
            val mound = if (noise(i, 6) > 0.66f) 1.0f else 0.48f
            val height = (0.35f + (2.0f + (broadShape * 1.65f + local * 1.35f + 2.0f) * mound) *
                (0.72f + noise(i, 7) * 0.5f)).coerceIn(0.35f, 5.9f)
            points.add(x to (top - height * density))
        }
        points.add(right to (top + (0.1f + noise(count, 8) * 1.2f) * density))

        val snow = Path().apply {
            moveTo(points.first().first, points.first().second)
            // Сглаживание Catmull-Rom: переходы органичные, без одинаковых дуг и зубцов.
            for (i in 0 until points.size - 1) {
                val p0 = points[(i - 1).coerceAtLeast(0)]
                val p1 = points[i]
                val p2 = points[i + 1]
                val p3 = points[(i + 2).coerceAtMost(points.lastIndex)]
                val dx = (p2.first - p1.first) / 6f
                cubicTo(
                    p1.first + dx, p1.second + (p2.second - p0.second) / 6f,
                    p2.first - dx, p2.second - (p3.second - p1.second) / 6f,
                    p2.first, p2.second
                )
            }
            // Нижний край тоже неодинаковый: снег лежит рыхлым слоем, а не лентой.
            val bottomRight = top + (2.0f + noise(2, 9) * 2.5f) * density
            lineTo(right, bottomRight)
            cubicTo(
                right - span * 0.10f, top + (1.2f + noise(4, 9) * 2.2f) * density,
                right - span * 0.19f, top + (2.0f + noise(5, 9) * 3.0f) * density,
                right - span * 0.31f, top + (1.0f + noise(6, 9) * 2.4f) * density
            )
            cubicTo(
                left + span * 0.58f, top + (1.4f + noise(7, 9) * 2.8f) * density,
                left + span * 0.35f, top + (1.0f + noise(8, 9) * 2.5f) * density,
                left + span * 0.21f, top + (1.5f + noise(9, 9) * 2.2f) * density
            )
            cubicTo(
                left + span * 0.11f, top + (2.0f + noise(10, 9) * 2.5f) * density,
                left + span * 0.05f, top + (0.8f + noise(11, 9) * 2.0f) * density,
                points.first().first, points.first().second
            )
            close()
        }

        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = if (Ui.theme.light) 0xE6DCE8F5.toInt() else 0xEAF3FAFF.toInt()
        canvas.drawPath(snow, paint)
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

        // Вместо крупных снежинок: тончайшие разветвлённые прожилки по всей площади инея.
        // Рисунок слегка асимметричный, как естественные морозные дендриты на стекле.
        val patternAlpha = (p * 26f).toInt().coerceIn(0, 26)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = 0.48f * density
        paint.color = 0xFFEAF9FF.toInt()
        paint.alpha = patternAlpha
        val clip = Path().apply { addCircle(cx, cy, radius - 1.0f * density, Path.Direction.CW) }
        val save = canvas.save()
        canvas.clipPath(clip)

        // Короткие ледяные ветви распределены по всей окружности, а не собраны в один нижний ряд.
        for (i in 0 until 22) {
            val angle = (i * 137.5f + 11f) * (Math.PI.toFloat() / 180f)
            val radial = radius * (0.16f + ((i * 37) % 71) / 100f)
            val sx = cx + kotlin.math.cos(angle.toDouble()).toFloat() * radial
            val sy = cy + kotlin.math.sin(angle.toDouble()).toFloat() * radial
            val direction = angle + (if (i % 2 == 0) 0.82f else -0.82f) +
                ((i % 5) - 2) * 0.075f
            val length = (5.5f + (i % 4) * 1.8f) * density
            val ex = sx + kotlin.math.cos(direction.toDouble()).toFloat() * length
            val ey = sy + kotlin.math.sin(direction.toDouble()).toFloat() * length
            canvas.drawLine(sx, sy, ex, ey, paint)

            for (j in 1..3) {
                val t = j / 4f
                val bx = sx + (ex - sx) * t
                val by = sy + (ey - sy) * t
                val branchLen = length * (0.27f - j * 0.035f)
                val side = if ((i + j) % 2 == 0) 0.92f else -0.92f
                val ba = direction + side
                val mx = bx + kotlin.math.cos(ba.toDouble()).toFloat() * branchLen
                val my = by + kotlin.math.sin(ba.toDouble()).toFloat() * branchLen
                canvas.drawLine(bx, by, mx, my, paint)
                val twigLen = branchLen * 0.42f
                val ta = ba + if (side > 0f) -0.72f else 0.72f
                canvas.drawLine(mx, my,
                    mx + kotlin.math.cos(ta.toDouble()).toFloat() * twigLen,
                    my + kotlin.math.sin(ta.toDouble()).toFloat() * twigLen, paint)
            }
        }

        // Ещё несколько почти невидимых микроветвей заполняют пустоты между основными прожилками.
        paint.strokeWidth = 0.36f * density
        paint.alpha = (patternAlpha * 0.62f).toInt()
        for (i in 0 until 18) {
            val angle = (i * 97f + 23f) * (Math.PI.toFloat() / 180f)
            val radial = radius * (0.12f + ((i * 29) % 76) / 100f)
            val x = cx + kotlin.math.cos(angle.toDouble()).toFloat() * radial
            val y = cy + kotlin.math.sin(angle.toDouble()).toFloat() * radial
            val len = (2.8f + (i % 3) * 1.2f) * density
            val a = angle + 1.1f
            canvas.drawLine(x, y, x + kotlin.math.cos(a.toDouble()).toFloat() * len,
                y + kotlin.math.sin(a.toDouble()).toFloat() * len, paint)
        }
        canvas.restoreToCount(save)

        paint.alpha = 255
        paint.style = Paint.Style.FILL
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
