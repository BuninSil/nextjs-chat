package dev.mlbb.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.min

/** Минималистичный праздничный декор. Не меняет фон и пропускает все касания. */
class WinterDecorView(context: Context, private val logo: View, private val power: View) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flakes = arrayOf(
        0.045f to 0.16f, 0.94f to 0.12f, 0.035f to 0.34f, 0.965f to 0.39f,
        0.055f to 0.58f, 0.945f to 0.63f, 0.035f to 0.82f, 0.965f to 0.88f,
        0.18f to 0.24f, 0.83f to 0.27f, 0.15f to 0.73f, 0.86f to 0.76f
    )

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        paint.color = 0x668FA3B8
        paint.strokeWidth = 1.15f * density
        paint.strokeCap = Paint.Cap.ROUND
        flakes.forEachIndexed { index, point ->
            drawSnowflake(canvas, point.first * w, point.second * h,
                (if (index % 3 == 0) 4.2f else 2.8f) * density)
        }
        drawHatOn(canvas, logo, 1.05f)
        drawHatOn(canvas, power, 0.30f)
        drawGift(canvas, w - 24f * density, h - 28f * density, 15f * density)
    }

    private fun drawSnowflake(canvas: Canvas, x: Float, y: Float, r: Float) {
        for (i in 0 until 3) {
            val angle = Math.PI * i / 3.0
            val dx = (kotlin.math.cos(angle) * r).toFloat()
            val dy = (kotlin.math.sin(angle) * r).toFloat()
            canvas.drawLine(x - dx, y - dy, x + dx, y + dy, paint)
        }
    }

    private fun drawHatOn(canvas: Canvas, target: View, scale: Float) {
        if (target.width == 0 || target.height == 0 || !target.isShown) return
        val targetPos = IntArray(2)
        val ownPos = IntArray(2)
        target.getLocationOnScreen(targetPos)
        getLocationOnScreen(ownPos)
        val targetX = (targetPos[0] - ownPos[0]).toFloat()
        val targetY = (targetPos[1] - ownPos[1]).toFloat()
        val size = min(target.width.toFloat(), target.height.toFloat()).coerceAtLeast(24f * density)
        val hatW = size * 0.78f * scale
        val hatH = size * 0.58f * scale
        val x = targetX + target.width * 0.52f
        val y = targetY - hatH * 0.22f
        val cap = Path().apply {
            moveTo(x, y + hatH)
            cubicTo(x + hatW * 0.12f, y + hatH * 0.55f, x + hatW * 0.55f, y + hatH * 0.25f, x + hatW * 0.86f, y)
            lineTo(x + hatW * 0.77f, y + hatH)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = 0xFFE53935.toInt()
        canvas.drawPath(cap, paint)
        paint.color = 0xFFF4F2EE.toInt()
        canvas.drawRoundRect(RectF(x - density, y + hatH * 0.76f, x + hatW * 0.84f, y + hatH),
            hatH * 0.18f, hatH * 0.18f, paint)
        canvas.drawCircle(x + hatW * 0.86f, y + hatH * 0.05f, hatH * 0.13f, paint)
    }

    private fun drawGift(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val left = cx - size * 0.5f
        val top = cy - size * 0.45f
        paint.style = Paint.Style.FILL
        paint.color = 0xFFE53935.toInt()
        canvas.drawRoundRect(RectF(left, top + size * 0.22f, left + size, top + size),
            size * 0.08f, size * 0.08f, paint)
        paint.color = 0xFFFFD166.toInt()
        canvas.drawRect(left + size * 0.43f, top + size * 0.22f, left + size * 0.57f, top + size, paint)
        canvas.drawRect(left, top + size * 0.36f, left + size, top + size * 0.49f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f * density
        val bow = Path().apply {
            moveTo(cx, top + size * 0.24f)
            cubicTo(cx - size * 0.55f, top - size * 0.18f, cx - size * 0.42f, top + size * 0.42f, cx, top + size * 0.28f)
            moveTo(cx, top + size * 0.24f)
            cubicTo(cx + size * 0.55f, top - size * 0.18f, cx + size * 0.42f, top + size * 0.42f, cx, top + size * 0.28f)
        }
        canvas.drawPath(bow, paint)
        paint.style = Paint.Style.FILL
    }
}
