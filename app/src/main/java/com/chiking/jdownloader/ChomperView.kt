package com.chiking.jdownloader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat

/**
 * The download progress bar: a chomper runs along a neon maze lane and eats the
 * row of dots as the download advances. The last dot is a bigger power pellet.
 *
 * Drawn entirely on a Canvas (no bitmaps), so the whole theme can be swapped by
 * changing colors and this one file.
 *
 * [progress] is 0..1; a negative value means "working, amount unknown" (resolving
 * a link, merging tracks): the chomper stays put and keeps chomping.
 */
class ChomperView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private val wallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.maze)
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.dot)
    }
    private val chomperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent)
        setShadowLayer(10f * density, 0f, 0f, ContextCompat.getColor(context, R.color.accentShade))
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.bg)
    }

    private val dotSpacing = 26f * density
    private val dotRadius = 3.2f * density
    private val pelletRadius = 7f * density
    private val arc = RectF()

    /** Where the chomper is drawn; eases toward [target] so jumps in progress look smooth. */
    private var shown = 0f
    private var target = 0f
    private var indeterminate = true

    /** 0..1 mouth opening, driven by [chomp]. */
    private var mouth = 0f

    private val chomp = ValueAnimator.ofFloat(0f, 1f, 0f).apply {
        duration = 260
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            mouth = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        // Shadow layers (the chomper glow) need software rendering on older devices.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    /** Sets progress 0..1, or a negative value for "working, amount unknown". */
    fun setProgress(value: Float) {
        if (value < 0f) {
            indeterminate = true
        } else {
            indeterminate = false
            target = value.coerceIn(0f, 1f)
            if (target < shown) shown = target // a new download starts back at the left
        }
        invalidate()
    }

    /** Puts every dot back and parks the chomper at the start. */
    fun reset() {
        shown = 0f
        target = 0f
        indeterminate = true
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) chomp.start()
    }

    override fun onDetachedFromWindow() {
        chomp.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!isAttachedToWindow) return
        if (visibility == VISIBLE && isShown) chomp.start() else chomp.cancel()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wanted = (64 * density).toInt()
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(wanted, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cy = h / 2f
        val radius = h * 0.30f
        val pad = wallPaint.strokeWidth

        // Maze lane: a wall above and below.
        canvas.drawLine(pad, pad, w - pad, pad, wallPaint)
        canvas.drawLine(pad, h - pad, w - pad, h - pad, wallPaint)

        // Ease the chomper toward the real progress.
        if (!indeterminate && shown != target) {
            shown += (target - shown) * 0.18f
            if (kotlin.math.abs(target - shown) < 0.002f) shown = target
            postInvalidateOnAnimation()
        }

        val startX = radius + pad
        val endX = w - radius - pad
        val chomperX = startX + (endX - startX) * shown

        // Dots: everything behind the chomper's mouth has been eaten.
        val firstDot = startX + dotSpacing
        val count = ((endX - firstDot) / dotSpacing).toInt().coerceAtLeast(1)
        for (i in 0..count) {
            val x = firstDot + i * dotSpacing
            if (x > endX) break
            if (x <= chomperX + radius * 0.2f) continue
            val isPellet = i == count
            canvas.drawCircle(x, cy, if (isPellet) pelletRadius else dotRadius, dotPaint)
        }

        // Chomper: a circle with a wedge mouth facing right, opening and closing.
        val mouthDeg = 4f + 42f * mouth
        arc.set(chomperX - radius, cy - radius, chomperX + radius, cy + radius)
        canvas.drawArc(arc, mouthDeg, 360f - 2f * mouthDeg, true, chomperPaint)
        canvas.drawCircle(chomperX + radius * 0.12f, cy - radius * 0.5f, radius * 0.13f, eyePaint)
    }
}
