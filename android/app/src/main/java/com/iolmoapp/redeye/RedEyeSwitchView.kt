package com.iolmoapp.redeye

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.OvershootInterpolator

/**
 * Tactile capsule switch matching the desktop RedEye dashboard switch.
 */
class RedEyeSwitchView @JvmOverloads constructor(
    context: Context,
    widthDp: Float = 112f,
    heightDp: Float = 56f,
    private val a11yEnableRes: Int = R.string.a11y_enable_awake,
    private val a11yDisableRes: Int = R.string.a11y_disable_awake
) : View(context) {

    private val density = resources.displayMetrics.density
    private val defaultWidthPx = (widthDp * density).toInt()
    private val defaultHeightPx = (heightDp * density).toInt()
    private val thumbPadRatio = 5f / 56f

    private val amberLight = Color.rgb(255, 171, 46)
    private val amberDeep = Color.rgb(245, 107, 15)
    private val trackOffColor = Color.rgb(43, 46, 56)

    private val trackRect = RectF()
    private val offTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = trackOffColor
        style = Paint.Style.FILL
    }
    private val onTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(64, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private var progress: Float = 0f
    private var animator: ValueAnimator? = null

    var isChecked: Boolean = false
        private set

    var onToggle: (() -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(a11yEnableRes)
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onToggle?.invoke()
        }
    }

    fun setChecked(checked: Boolean, animate: Boolean) {
        val target = if (checked) 1f else 0f
        isChecked = checked
        contentDescription = context.getString(
            if (checked) a11yDisableRes else a11yEnableRes
        )

        animator?.cancel()
        if (!animate || width == 0) {
            progress = target
            invalidate()
            return
        }

        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 260L
            interpolator = OvershootInterpolator(0.9f)
            addUpdateListener { anim ->
                progress = (anim.animatedValue as Float).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(defaultWidthPx, widthMeasureSpec)
        val h = resolveSize(defaultHeightPx, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        onTrackPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            amberLight, amberDeep, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = h / 2f
        val inset = borderPaint.strokeWidth / 2f
        trackRect.set(inset, inset, w - inset, h - inset)

        // Base dark track + animated amber gradient overlay
        canvas.drawRoundRect(trackRect, radius, radius, offTrackPaint)
        if (progress > 0.001f) {
            onTrackPaint.alpha = (progress * 255f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(trackRect, radius, radius, onTrackPaint)
        }

        // Subtle glass rim
        val borderAlpha = (26 + (46 * progress)).toInt().coerceIn(0, 255)
        borderPaint.color = Color.argb(borderAlpha, 255, 255, 255)
        canvas.drawRoundRect(trackRect, radius, radius, borderPaint)

        // Sliding white circular thumb
        val thumbPad = (h * thumbPadRatio).coerceAtLeast(2.5f * density)
        val thumbRadius = (h - thumbPad * 2f) / 2f
        val startCx = thumbPad + thumbRadius
        val endCx = w - thumbPad - thumbRadius
        val cx = startCx + (endCx - startCx) * progress
        val cy = h / 2f

        canvas.drawCircle(cx, cy + 1.5f * density, thumbRadius, thumbShadowPaint)
        canvas.drawCircle(cx, cy, thumbRadius, thumbPaint)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = isChecked
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
