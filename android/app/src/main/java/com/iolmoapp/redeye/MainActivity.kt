package com.iolmoapp.redeye

import android.animation.ValueAnimator
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var ambientBg: AmbientBackgroundView
    private lateinit var mugFrame: FrameLayout
    private lateinit var mugImage: ImageView
    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    internal lateinit var toggleSwitch: RedEyeSwitchView
    private lateinit var tileButton: TextView
    private lateinit var tileStatusText: TextView
    private lateinit var batteryLink: TextView

    private val density: Float
        get() = resources.displayMetrics.density

    private val stateListener: (Boolean) -> Unit = { awake ->
        applyAwakeUi(awake, animate = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContentView())
        configureSystemBars()
        applyAwakeUi(RedEyeState.isAwake, animate = false)
        refreshTileAndBatteryHints()
    }

    override fun onStart() {
        super.onStart()
        RedEyeState.addListener(stateListener)
        applyAwakeUi(RedEyeState.isAwake, animate = false)
        refreshTileAndBatteryHints()
    }

    override fun onStop() {
        RedEyeState.removeListener(stateListener)
        super.onStop()
    }

    private fun configureSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                @Suppress("DEPRECATION")
                window.setDecorFitsSystemWindows(false)
            }
            window.insetsController?.setSystemBarsAppearance(
                0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private fun buildContentView(): View {
        val root = FrameLayout(this)

        ambientBg = AmbientBackgroundView(this)
        root.addView(
            ambientBg,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val content = FrameLayout(this)
        content.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insets
        }
        root.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val centerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), 0, dp(28), dp(24))
        }

        // Hero Mug matching desktop rounded tile + rim border
        val mugSize = dp(148)
        mugFrame = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { RedEyeService.toggle(this@MainActivity) }
        }
        mugImage = ImageView(this).apply {
            setImageResource(R.drawable.redeye_hero)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(30).toFloat())
                }
            }
        }
        mugFrame.addView(
            mugImage,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        centerCol.addView(mugFrame, LinearLayout.LayoutParams(mugSize, mugSize))

        // App Title
        val titleView = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        centerCol.addView(
            titleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        )

        // Status row (glowing dot + label)
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this)
        statusRow.addView(
            statusDot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
        )
        statusLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusRow.addView(statusLabel)
        centerCol.addView(
            statusRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        // Primary Toggle Switch
        toggleSwitch = RedEyeSwitchView(this).apply {
            onToggle = { RedEyeService.toggle(this@MainActivity) }
        }
        centerCol.addView(
            toggleSwitch,
            LinearLayout.LayoutParams(dp(112), dp(56)).apply { topMargin = dp(26) }
        )

        // Quick Settings Tile 1-tap setup button (hides once added)
        tileButton = TextView(this).apply {
            text = getString(R.string.add_tile_button)
            setTextColor(Color.rgb(255, 196, 102))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.argb(28, 255, 171, 46))
                setStroke(dp(1), Color.argb(115, 255, 171, 46))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { requestAddQuickSettingsTile() }
        }
        centerCol.addView(
            tileButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(34) }
        )

        tileStatusText = TextView(this).apply {
            setTextColor(Color.argb(115, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
        }
        centerCol.addView(
            tileStatusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        )

        content.addView(
            centerCol,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Quiet footer hint to exempt from battery optimization (hides once granted)
        batteryLink = TextView(this).apply {
            text = getString(R.string.battery_unrestricted_hint)
            setTextColor(Color.argb(120, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(18))
            isClickable = true
            isFocusable = true
            setOnClickListener { openBatteryOptimizationPrompt() }
        }
        content.addView(
            batteryLink,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        return root
    }

    private fun applyAwakeUi(awake: Boolean, animate: Boolean) {
        toggleSwitch.setChecked(awake, animate)
        ambientBg.setAwake(awake, animate)

        if (awake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val amber = Color.rgb(255, 171, 46)
        statusLabel.text = getString(if (awake) R.string.status_awake else R.string.status_sleep)
        statusLabel.setTextColor(if (awake) amber else Color.argb(140, 255, 255, 255))

        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (awake) amber else Color.argb(72, 255, 255, 255))
        }

        val matrix = ColorMatrix().apply {
            setSaturation(if (awake) 1.12f else 0.15f)
        }
        mugImage.colorFilter = ColorMatrixColorFilter(matrix)
        mugImage.alpha = if (awake) 1.0f else 0.62f

        mugFrame.foreground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(30).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(
                dp(1),
                if (awake) Color.argb(120, 255, 174, 56) else Color.argb(28, 255, 255, 255)
            )
        }
        mugFrame.contentDescription = getString(
            if (awake) R.string.a11y_disable_awake else R.string.a11y_enable_awake
        )
    }

    private fun refreshTileAndBatteryHints() {
        val tileAdded = RedEyeState.isTileAdded(this)
        if (tileAdded) {
            tileButton.visibility = View.GONE
            tileStatusText.text = getString(R.string.tile_added_hint)
            tileStatusText.visibility = View.VISIBLE
        } else {
            tileButton.visibility = View.VISIBLE
            tileStatusText.visibility = View.GONE
        }

        val pm = getSystemService(PowerManager::class.java)
        val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        batteryLink.visibility = if (unrestricted) View.GONE else View.VISIBLE
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = getSystemService(StatusBarManager::class.java) ?: return
            sbm.requestAddTileService(
                ComponentName(this, RedEyeTileService::class.java),
                getString(R.string.app_name),
                Icon.createWithResource(this, R.drawable.ic_tile_awake),
                mainExecutor
            ) { resultCode ->
                when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                        RedEyeState.setTileAdded(this, true)
                        refreshTileAndBatteryHints()
                    }
                    else -> {
                        tileStatusText.text = getString(R.string.tile_manual_hint)
                        tileStatusText.visibility = View.VISIBLE
                    }
                }
            }
        } else {
            tileStatusText.text = getString(R.string.tile_manual_hint)
            tileStatusText.visibility = View.VISIBLE
        }
    }

    private fun openBatteryOptimizationPrompt() {
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        val opened = runCatching { startActivity(directIntent) }.isSuccess
        if (!opened) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private class AmbientBackgroundView(context: Context) : View(context) {
        private val bgTop = Color.rgb(28, 29, 36)
        private val bgBottom = Color.rgb(17, 18, 22)
        private val bgPaint = Paint()
        private val glowPaint = Paint()
        private var glowAlpha: Float = 0f
        private var animator: ValueAnimator? = null

        fun setAwake(awake: Boolean, animate: Boolean) {
            val target = if (awake) 1f else 0f
            animator?.cancel()
            if (!animate || width == 0) {
                glowAlpha = target
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(glowAlpha, target).apply {
                duration = 380L
                addUpdateListener {
                    glowAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            bgPaint.shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                bgTop, bgBottom, Shader.TileMode.CLAMP
            )
            val radius = (minOf(w, h) * 0.65f).coerceAtLeast(1f)
            glowPaint.shader = RadialGradient(
                w * 0.5f, h * 0.35f, radius,
                Color.argb(72, 255, 171, 46),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
            if (glowAlpha > 0.001f) {
                glowPaint.alpha = (glowAlpha * 255f).toInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), glowPaint)
            }
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            super.onDetachedFromWindow()
        }
    }
}
