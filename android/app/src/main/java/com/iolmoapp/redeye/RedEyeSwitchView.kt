package com.iolmoapp.redeye

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.OvershootInterpolator

/**
 * Tactile 3-step segmented capsule selector (Off · Kernel · + Screen) matching the desktop RedEye
 * dashboard and Control Center / Quick Settings 3-step toggle.
 */
class RedEyeSwitchView @JvmOverloads constructor(
    context: Context,
    widthDp: Float = 300f,
    heightDp: Float = 52f
) : View(context) {

    private val density = resources.displayMetrics.density
    private val defaultWidthPx = (widthDp * density).toInt()
    private val defaultHeightPx = (heightDp * density).toInt()

    private val labels = arrayOf(
        context.getString(R.string.mode_step_off),
        context.getString(R.string.mode_step_kernel),
        context.getString(R.string.mode_step_screen)
    )

    private val trackRect = RectF()
    private val thumbRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 36, 45)
        style = Paint.Style.FILL
    }
    private val trackBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(30, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
    }
    private val thumbOffPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(40, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val thumbKernelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbScreenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 13.5f * density
    }

    private var position: Float = 0f
    private var animator: ValueAnimator? = null
    private var lastTouchX: Float = -1f

    /** 0 = Off (Sleep Enabled), 1 = Kernel Awake, 2 = Kernel + Screen */
    var selectedMode: Int = MODE_OFF
        private set

    var onModeSelected: ((Int) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.a11y_cycle_mode)
    }

    fun setMode(mode: Int, animate: Boolean) {
        val clamped = mode.coerceIn(MODE_OFF, MODE_SCREEN)
        selectedMode = clamped
        val target = clamped.toFloat()

        contentDescription = when (clamped) {
            MODE_SCREEN -> context.getString(R.string.mode_kernel_screen_awake)
            MODE_KERNEL -> context.getString(R.string.mode_kernel_awake)
            else -> context.getString(R.string.status_sleep)
        }

        animator?.cancel()
        if (!animate || width == 0) {
            position = target
            invalidate()
            return
        }

        animator = ValueAnimator.ofFloat(position, target).apply {
            duration = 250L
            interpolator = OvershootInterpolator(0.75f)
            addUpdateListener { anim ->
                position = (anim.animatedValue as Float).coerceIn(0f, 2f)
                invalidate()
            }
            start()
        }
    }

    fun selectMode(mode: Int) {
        val clamped = mode.coerceIn(MODE_OFF, MODE_SCREEN)
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onModeSelected?.invoke(clamped)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                lastTouchX = event.x
            }
            MotionEvent.ACTION_UP -> {
                lastTouchX = event.x
                val targetMode = if (width > 0) {
                    ((event.x / width.toFloat()) * 3f).toInt().coerceIn(MODE_OFF, MODE_SCREEN)
                } else {
                    (selectedMode + 1) % 3
                }
                performClickForMode(targetMode)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        // Accessibility / programmatic performClick cycles Off -> Kernel -> + Screen -> Off.
        selectMode((selectedMode + 1) % 3)
        return true
    }

    private fun performClickForMode(targetMode: Int) {
        super.performClick()
        selectMode(targetMode)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(defaultWidthPx, widthMeasureSpec)
        val h = resolveSize(defaultHeightPx, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        thumbKernelPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            Color.rgb(255, 171, 46), Color.rgb(245, 107, 15), Shader.TileMode.CLAMP
        )
        thumbScreenPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            Color.rgb(255, 214, 64), Color.rgb(255, 165, 34), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = h / 2f
        val borderInset = trackBorderPaint.strokeWidth / 2f
        trackRect.set(borderInset, borderInset, w - borderInset, h - borderInset)

        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
        canvas.drawRoundRect(trackRect, radius, radius, trackBorderPaint)

        val pad = 4f * density
        val segWidth = (w - pad * 2f) / 3f
        val thumbLeft = pad + position * segWidth
        val thumbRadius = (h - pad * 2f) / 2f
        thumbRect.set(thumbLeft, pad, thumbLeft + segWidth, h - pad)

        // Blend thumb fill smoothly across Off (0) -> Kernel amber (1) -> + Screen gold (2)
        if (position <= 1f) {
            canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbOffPaint)
            if (position > 0.001f) {
                thumbKernelPaint.alpha = (position * 255f).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbKernelPaint)
            }
        } else {
            thumbKernelPaint.alpha = 255
            canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbKernelPaint)
            val t = (position - 1f).coerceIn(0f, 1f)
            if (t > 0.001f) {
                thumbScreenPaint.alpha = (t * 255f).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbScreenPaint)
            }
        }

        thumbBorderPaint.color = Color.argb(if (position > 0.5f) 76 else 42, 255, 255, 255)
        canvas.drawRoundRect(thumbRect, thumbRadius, thumbRadius, thumbBorderPaint)

        val fm = textPaint.fontMetrics
        val baseline = h / 2f - (fm.ascent + fm.descent) / 2f
        for (i in 0..2) {
            val cx = pad + segWidth * (i + 0.5f)
            val isSelected = selectedMode == i
            textPaint.typeface = if (isSelected) {
                Typeface.create("sans-serif-medium", Typeface.BOLD)
            } else {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            textPaint.color = when {
                isSelected && i == MODE_OFF -> Color.WHITE
                isSelected -> Color.rgb(20, 15, 8)
                else -> Color.argb(150, 255, 255, 255)
            }
            canvas.drawText(labels[i], cx, baseline, textPaint)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.RadioGroup"
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        const val MODE_OFF = 0
        const val MODE_KERNEL = 1
        const val MODE_SCREEN = 2
    }
}
