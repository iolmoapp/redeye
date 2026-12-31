package com.iolmoapp.redeye

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.StatusBarManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
    internal lateinit var keepScreenOnRow: LinearLayout
    internal lateinit var keepScreenOnSwitch: RedEyeSwitchView
    internal lateinit var shizukuButton: TextView
    internal lateinit var shizukuStatusText: TextView
    internal lateinit var wakeScreenButton: TextView
    internal lateinit var screenOffHintText: TextView
    private lateinit var tileButton: TextView
    private lateinit var tileStatusText: TextView
    internal lateinit var widgetButton: TextView
    private lateinit var overlayLink: TextView
    private lateinit var batteryLink: TextView

    private var autoRequestedShizuku = false
    private var autoWhitelistedShizuku = false
    private var autoPromptedTileThisLaunch = false

    private val density: Float
        get() = resources.displayMetrics.density

    private val stateListener: (Boolean) -> Unit = { awake ->
        applyAwakeUi(awake, animate = true)
        refreshShizukuUi()
        refreshScreenOffUi()
    }

    private val keepScreenOnListener: (Boolean) -> Unit = { keepOn ->
        keepScreenOnSwitch.setChecked(keepOn, animate = true)
        applyAwakeUi(RedEyeState.isAwake, animate = false)
    }

    private val shizukuDozeListener: (Boolean) -> Unit = {
        refreshShizukuUi()
        refreshScreenOffUi()
        refreshTileAndBatteryHints()
    }

    private val displayBlankListener: (Boolean) -> Unit = {
        refreshScreenOffUi()
    }

    private val shizukuStatusListener: () -> Unit = {
        refreshShizukuUi()
        refreshScreenOffUi()
        refreshTileAndBatteryHints()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ShizukuController.init(this)
        setContentView(buildContentView())
        configureSystemBars()
        applyAwakeUi(RedEyeState.isAwake, animate = false)
        keepScreenOnSwitch.setChecked(RedEyeState.isKeepScreenOn(this), animate = false)
        refreshShizukuUi()
        refreshScreenOffUi()
        refreshTileAndBatteryHints()
        maybeRequestNotificationPermission()
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4002) }
    }

    override fun onStart() {
        super.onStart()
        RedEyeState.addListener(stateListener)
        RedEyeState.addKeepScreenOnListener(keepScreenOnListener)
        RedEyeState.addShizukuListener(shizukuDozeListener)
        RedEyeState.addDisplayBlankListener(displayBlankListener)
        ShizukuController.addStatusListener(shizukuStatusListener)
        applyAwakeUi(RedEyeState.isAwake, animate = false)
        keepScreenOnSwitch.setChecked(RedEyeState.isKeepScreenOn(this), animate = false)
        refreshShizukuUi()
        refreshScreenOffUi()
        refreshTileAndBatteryHints()
    }

    override fun onResume() {
        super.onResume()
        refreshScreenOffUi()
        refreshTileAndBatteryHints()
        maybeAutoPromptQuickSettingsTile()
    }

    override fun onStop() {
        RedEyeState.removeListener(stateListener)
        RedEyeState.removeKeepScreenOnListener(keepScreenOnListener)
        RedEyeState.removeShizukuListener(shizukuDozeListener)
        RedEyeState.removeDisplayBlankListener(displayBlankListener)
        ShizukuController.removeStatusListener(shizukuStatusListener)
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
            setPadding(dp(28), 0, dp(28), dp(64))
        }

        // Hero Mug matching desktop rounded tile + rim border
        val mugSize = dp(136)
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
                    outline.setRoundRect(0, 0, view.width, view.height, dp(28).toFloat())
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
            ).apply { topMargin = dp(18) }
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
            LinearLayout.LayoutParams(dp(112), dp(56)).apply { topMargin = dp(24) }
        )

        // Secondary Setting: Keep Screen On while RedEye is enabled
        keepScreenOnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(14), dp(12))
            background = createSettingCardBackground()
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleKeepScreenOnSetting() }
        }
        val keepScreenTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val keepScreenTitle = TextView(this).apply {
            text = getString(R.string.keep_screen_on_title)
            setTextColor(Color.argb(235, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val keepScreenSub = TextView(this).apply {
            text = getString(R.string.keep_screen_on_subtitle)
            setTextColor(Color.argb(128, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        keepScreenTextCol.addView(keepScreenTitle)
        keepScreenTextCol.addView(
            keepScreenSub,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        )
        keepScreenOnRow.addView(
            keepScreenTextCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        )
        keepScreenOnSwitch = RedEyeSwitchView(
            context = this,
            widthDp = 50f,
            heightDp = 28f,
            a11yEnableRes = R.string.a11y_enable_keep_screen_on,
            a11yDisableRes = R.string.a11y_disable_keep_screen_on
        ).apply {
            onToggle = { toggleKeepScreenOnSetting() }
        }
        keepScreenOnRow.addView(
            keepScreenOnSwitch,
            LinearLayout.LayoutParams(dp(50), dp(28))
        )
        centerCol.addView(
            keepScreenOnRow,
            LinearLayout.LayoutParams(dp(300), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(22)
            }
        )

        // Shizuku ADB permission / status control
        shizukuButton = TextView(this).apply {
            setTextColor(Color.rgb(255, 196, 102))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = createPillBackground(highlight = true)
            isClickable = true
            isFocusable = true
            setOnClickListener { handleShizukuButtonClick() }
        }
        centerCol.addView(
            shizukuButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        )

        shizukuStatusText = TextView(this).apply {
            setTextColor(Color.argb(140, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
        }
        centerCol.addView(
            shizukuStatusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        )

        // Safety fallback wake button shown only while display is actively blanked
        wakeScreenButton = TextView(this).apply {
            text = getString(R.string.wake_screen_button)
            setTextColor(Color.rgb(255, 196, 102))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = createPillBackground(highlight = true)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { RedEyeService.wakeScreen(this@MainActivity) }
        }
        centerCol.addView(
            wakeScreenButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        )

        screenOffHintText = TextView(this).apply {
            text = getString(R.string.screen_off_hint)
            setTextColor(Color.argb(120, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        centerCol.addView(
            screenOffHintText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        // Quick Settings Tile 1-tap setup button (hides once added)
        tileButton = TextView(this).apply {
            text = getString(R.string.add_tile_button)
            setTextColor(Color.rgb(255, 196, 102))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = createPillBackground(highlight = true)
            isClickable = true
            isFocusable = true
            setOnClickListener { requestAddQuickSettingsTile() }
        }
        centerCol.addView(
            tileButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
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
            ).apply { topMargin = dp(10) }
        )

        // Home Screen switch widget 1-tap pin button (Android 8+, hides once pinned)
        widgetButton = TextView(this).apply {
            text = getString(R.string.add_widget_button)
            setTextColor(Color.argb(210, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = createPillBackground(highlight = false)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { requestPinHomeWidget() }
        }
        centerCol.addView(
            widgetButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )

        content.addView(
            centerCol,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        // Quiet footer links (Pocket Touch Shield & Battery unrestricted; each hides once granted)
        val footerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), 0, dp(16), dp(14))
        }

        overlayLink = TextView(this).apply {
            text = getString(R.string.pocket_shield_hint)
            setTextColor(Color.argb(135, 255, 196, 102))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { openOverlayPermissionPrompt() }
        }
        footerCol.addView(overlayLink)

        batteryLink = TextView(this).apply {
            text = getString(R.string.battery_unrestricted_hint)
            setTextColor(Color.argb(120, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { openBatteryOptimizationPrompt() }
        }
        footerCol.addView(batteryLink)

        content.addView(
            footerCol,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        return root
    }

    private fun toggleKeepScreenOnSetting() {
        val next = !RedEyeState.isKeepScreenOn(this)
        RedEyeService.setKeepScreenOn(this, next)
        keepScreenOnSwitch.setChecked(next, animate = true)
        applyAwakeUi(RedEyeState.isAwake, animate = false)
    }

    private fun createSettingCardBackground(): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(Color.argb(14, 255, 255, 255))
            setStroke(dp(1), Color.argb(26, 255, 255, 255))
        }

    private fun createPillBackground(highlight: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            if (highlight) {
                setColor(Color.argb(28, 255, 171, 46))
                setStroke(dp(1), Color.argb(115, 255, 171, 46))
            } else {
                setColor(Color.argb(16, 255, 255, 255))
                setStroke(dp(1), Color.argb(46, 255, 255, 255))
            }
        }

    private fun applyAwakeUi(awake: Boolean, animate: Boolean) {
        toggleSwitch.setChecked(awake, animate)
        ambientBg.setAwake(awake, animate)

        val amber = Color.rgb(255, 171, 46)
        val keepScreenOn = RedEyeState.isKeepScreenOn(this)
        statusLabel.text = getString(
            when {
                awake && keepScreenOn -> R.string.status_awake_screen_on
                awake -> R.string.status_awake
                else -> R.string.status_sleep
            }
        )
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
            cornerRadius = dp(28).toFloat()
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

    private fun refreshScreenOffUi() {
        val shizukuGranted = ShizukuController.getStatus(this) == ShizukuStatus.GRANTED
        wakeScreenButton.visibility = if (RedEyeState.isDisplayBlanked) View.VISIBLE else View.GONE
        screenOffHintText.text = getString(
            if (RedEyeState.isPowerKeyGrabbed) R.string.screen_off_hint_power else R.string.screen_off_hint
        )
        screenOffHintText.visibility = if (shizukuGranted) View.VISIBLE else View.GONE
    }

    private fun refreshShizukuUi() {
        val status = ShizukuController.getStatus(this)
        val amber = Color.rgb(255, 196, 102)
        val muted = Color.argb(140, 255, 255, 255)

        when (status) {
            ShizukuStatus.GRANTED -> {
                shizukuButton.visibility = View.GONE
                val rootMode = ShizukuController.isRootMode()
                val dozeOff = RedEyeState.isShizukuDozeDisabled
                val powerGrabbed = RedEyeState.isPowerKeyGrabbed
                shizukuStatusText.text = getString(
                    when {
                        powerGrabbed && rootMode -> R.string.shizuku_status_root_power_active
                        powerGrabbed -> R.string.shizuku_status_adb_power_active
                        dozeOff && rootMode -> R.string.shizuku_status_root_active
                        dozeOff -> R.string.shizuku_status_adb_active
                        rootMode -> R.string.shizuku_status_root_ready
                        else -> R.string.shizuku_status_adb_ready
                    }
                )
                shizukuStatusText.setTextColor(if (dozeOff || powerGrabbed) amber else muted)
                shizukuStatusText.visibility = View.VISIBLE

                if (!autoWhitelistedShizuku) {
                    val pm = getSystemService(PowerManager::class.java)
                    if (pm?.isIgnoringBatteryOptimizations(packageName) != true) {
                        autoWhitelistedShizuku = true
                        ShizukuController.ensureWhitelisted(this)
                    }
                }
            }

            ShizukuStatus.PERMISSION_REQUIRED -> {
                if (!autoRequestedShizuku) {
                    autoRequestedShizuku = true
                    ShizukuController.requestPermission(this)
                }
                shizukuButton.text = getString(R.string.shizuku_grant_button)
                shizukuButton.setTextColor(amber)
                shizukuButton.background = createPillBackground(highlight = true)
                shizukuButton.visibility = View.VISIBLE
                shizukuStatusText.text = getString(R.string.shizuku_hint_permission)
                shizukuStatusText.setTextColor(muted)
                shizukuStatusText.visibility = View.VISIBLE
            }

            ShizukuStatus.PERMISSION_DENIED -> {
                shizukuButton.text = getString(R.string.shizuku_open_permissions_button)
                shizukuButton.setTextColor(amber)
                shizukuButton.background = createPillBackground(highlight = true)
                shizukuButton.visibility = View.VISIBLE
                shizukuStatusText.text = getString(R.string.shizuku_hint_denied)
                shizukuStatusText.setTextColor(muted)
                shizukuStatusText.visibility = View.VISIBLE
            }

            ShizukuStatus.NOT_RUNNING -> {
                shizukuButton.text = getString(R.string.shizuku_start_button)
                shizukuButton.setTextColor(amber)
                shizukuButton.background = createPillBackground(highlight = true)
                shizukuButton.visibility = View.VISIBLE
                shizukuStatusText.text = getString(R.string.shizuku_hint_not_running)
                shizukuStatusText.setTextColor(muted)
                shizukuStatusText.visibility = View.VISIBLE
            }

            ShizukuStatus.NOT_INSTALLED -> {
                shizukuButton.text = getString(R.string.shizuku_install_button)
                shizukuButton.setTextColor(Color.argb(190, 255, 255, 255))
                shizukuButton.background = createPillBackground(highlight = false)
                shizukuButton.visibility = View.VISIBLE
                shizukuStatusText.visibility = View.GONE
            }

            ShizukuStatus.UNSUPPORTED_VERSION -> {
                shizukuButton.visibility = View.GONE
                shizukuStatusText.text = getString(R.string.shizuku_hint_unsupported)
                shizukuStatusText.setTextColor(muted)
                shizukuStatusText.visibility = View.VISIBLE
            }
        }
    }

    private fun handleShizukuButtonClick() {
        when (ShizukuController.getStatus(this)) {
            ShizukuStatus.PERMISSION_REQUIRED -> {
                ShizukuController.requestPermission(this)
            }
            ShizukuStatus.PERMISSION_DENIED,
            ShizukuStatus.NOT_RUNNING -> {
                val launch = packageManager.getLaunchIntentForPackage(ShizukuController.SHIZUKU_PACKAGE)
                if (launch != null) {
                    runCatching { startActivity(launch) }
                } else {
                    openShizukuDownloadPage()
                }
            }
            ShizukuStatus.NOT_INSTALLED -> {
                openShizukuDownloadPage()
            }
            else -> Unit
        }
    }

    private fun openShizukuDownloadPage() {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ShizukuController.SHIZUKU_DOWNLOAD_URL)))
        }
    }

    private fun refreshTileAndBatteryHints() {
        val tileAdded = RedEyeState.isTileAdded(this)
        val shizukuGranted = ShizukuController.getStatus(this) == ShizukuStatus.GRANTED

        if (tileAdded) {
            tileButton.visibility = View.GONE
            tileStatusText.text = getString(R.string.tile_added_hint)
            tileStatusText.visibility = View.VISIBLE
        } else {
            tileButton.visibility = View.VISIBLE
            tileStatusText.visibility = View.GONE
        }

        val canPinWidget = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            runCatching { AppWidgetManager.getInstance(this)?.isRequestPinAppWidgetSupported == true }
                .getOrDefault(false)
        val widgetPinned = RedEyeAppWidgetProvider.hasPinnedWidgets(this)
        widgetButton.visibility = if (canPinWidget && !widgetPinned) View.VISIBLE else View.GONE

        val hasOverlay = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)
        overlayLink.visibility = if (shizukuGranted && !hasOverlay) View.VISIBLE else View.GONE

        val pm = getSystemService(PowerManager::class.java)
        val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        batteryLink.visibility = if (unrestricted) View.GONE else View.VISIBLE
    }

    private fun maybeAutoPromptQuickSettingsTile() {
        if (autoPromptedTileThisLaunch) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (RedEyeState.isTileAdded(this) || RedEyeState.wasTileAutoPrompted(this)) return
        autoPromptedTileThisLaunch = true
        RedEyeState.setTileAutoPrompted(this, true)
        requestAddQuickSettingsTile()
    }

    private fun requestPinHomeWidget() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = AppWidgetManager.getInstance(this) ?: return
        if (!manager.isRequestPinAppWidgetSupported) return
        val provider = ComponentName(this, RedEyeAppWidgetProvider::class.java)
        runCatching {
            manager.requestPinAppWidget(provider, null, null)
        }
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

    private fun openOverlayPermissionPrompt() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }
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
