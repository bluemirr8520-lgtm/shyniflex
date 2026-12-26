package io.mirr.shynigsy.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.compose.ui.graphics.toArgb
import io.mirr.shynigsy.ui.CinemaAppearancePreferences
import io.mirr.shynigsy.ui.cinemaColorScheme
import kotlin.math.roundToInt

/** Video matching and device calibration are independent; opening/focusing never applies either. */
internal class ColorConsistencyDialog(
    private val context: Context,
    private val television: Boolean,
    private val current: () -> ColorConsistencySettings,
    private val onApply: (ColorConsistencySettings) -> Unit,
    private val onReanalyze: () -> Unit,
    private val statusNote: () -> String? = { null },
    private val output: () -> PictureEditTarget = { PictureEditTarget() },
    private val onOpenHdr: () -> Unit = {},
    private val onClosed: (ColorConsistencyDialog) -> Unit = {},
) {
    private val colors = CinemaAppearancePreferences(context).read().let {
        cinemaColorScheme(androidx.compose.ui.graphics.Color(it.backgroundArgb), it.style)
    }
    private var value = current().normalized()
    private var target = PictureEditTarget()
    private var nextRefresh = 0L
    private var dismissed = false
    private var pageGeneration = 0
    private var pageShownAt = Long.MAX_VALUE
    private var back: (() -> Unit)? = null
    private var statusLabel: TextView? = null
    private var chart: ColorReferenceView? = null
    private val focusRows = mutableListOf<View>()
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    private val scroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = (context.resources.displayMetrics.heightPixels - dp(40)).coerceAtLeast(dp(120))
            val requested = View.MeasureSpec.getSize(heightMeasureSpec)
            val limit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                available else minOf(requested, available)
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
        }
    }.apply {
        tag = "color-consistency-panel"
        isVerticalScrollBarEnabled = false
        addView(content, FrameLayout.LayoutParams(-1, -2))
    }
    val dialog: AlertDialog = AlertDialog.Builder(context).setView(scroll).create()

    init {
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(0)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
        }
        dialog.setOnDismissListener { dismissed = true; pageGeneration++; onClosed(this) }
        dialog.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK && back != null) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) back?.invoke()
                true
            } else {
                val confirm = key in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER)
                confirm && event.downTime <= pageShownAt
            }
        }
    }

    fun show() {
        if (dismissed || dialog.isShowing) return
        target = output()
        showOverview()
        dialog.show()
        pageShownAt = SystemClock.uptimeMillis()
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout(minOf(dp(if (television) 510 else 472), context.resources.displayMetrics.widthPixels - dp(12)),
                WindowManager.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply { y = dp(if (television) 16 else 6) }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        focus(if (target == PictureEditTarget()) "color-auto-${value.autoLevel}" else "color-hdr-open")
    }

    fun dismiss() {
        dismissed = true
        pageGeneration++
        dialog.dismiss()
    }

    fun refreshOutput() {
        val now = SystemClock.uptimeMillis()
        if (dismissed || !dialog.isShowing || now < nextRefresh) return
        nextRefresh = now + 400L
        val next = output()
        if (target != next) {
            target = next
            showOverview()
        } else refreshStatus()
    }

    /** The status can change without moving the slider or taking focus. */
    fun refreshStatus() {
        if (dismissed) return
        val label = statusLabel ?: return
        val note = statusNote()?.takeIf { it.isNotBlank() }
            ?: if (value.autoLevel == 0) "영상별 자동 맞춤 꺼짐" else "영상 색감 분석 중"
        if (label.text != note) label.text = note
    }

    private fun surface() = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(this@ColorConsistencyDialog.colors.surface.copy(alpha = .94f).toArgb())
    }

    private fun beginPage() {
        pageGeneration++
        pageShownAt = SystemClock.uptimeMillis()
        back = null
        chart = null
        statusLabel = null
        focusRows.clear()
        content.removeAllViews()
        scroll.scrollTo(0, 0)
        content.background = surface()
        value = current().normalized()
    }

    private fun showOverview(preferred: String = "color-auto-${value.autoLevel}") {
        beginPage()
        val header = strip()
        header.addView(text("색감 균일화", 16f).apply {
            tag = "color-page-title"
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (target != PictureEditTarget()) {
            val hdr = target.hdr
            content.addView(text(if (hdr) "HDR 밝기와 색상은 영상 보정에서 조절할 수 있습니다."
                else target.unavailable.orEmpty(), 13f, secondary = true).apply {
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }, matchWrap())
            val actions = strip()
            if (hdr || target.displayOnly) action(actions, if (hdr) "HDR 영상 보정" else "화면 밝기", "color-hdr-open", weight = 2f) { onOpenHdr() }
            action(actions, "닫기", "color-close") { dismiss() }
            finishPage(if (hdr) "color-hdr-open" else "color-close")
            return
        }
        header.addView(text("영상별 자동 맞춤", 13f, secondary = true).apply { setPadding(0, 0, dp(8), 0) })
        val modes = strip()
        listOf("끔", "약하게", "표준").forEachIndexed { level, label ->
            val selected = value.autoLevel == level
            action(modes, (if (selected) "✓ " else "") + label, "color-auto-$level") {
                if (value.autoLevel != level) {
                    apply(value.copy(autoLevel = level))
                    showOverview("color-auto-$level")
                }
            }.isSelected = selected
        }
        addStatus(content)
        val actions = strip()
        action(actions, "다시 맞춤", "color-reanalyze", enabled = value.autoLevel > 0, weight = 1.3f) {
            onReanalyze()
            refreshStatus()
        }.contentDescription = "현재 영상 다시 맞춤"
        action(actions, "기기 화면 맞춤 · ${if (value.deviceEnabled) "켬" else "끔"}",
            "color-device-open", weight = 2.3f) { showDevice() }
        action(actions, "닫기", "color-close") { dismiss() }
        finishPage(preferred)
    }

    private fun showDevice(preferred: String = "color-device-enabled") {
        beginPage()
        content.background = null
        back = { showOverview("color-device-open") }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = surface()
            content.addView(this, matchWrap())
        }
        val row = strip(header)
        action(row, if (value.deviceEnabled) "기기 보정 · 켬" else "기기 보정 켜기", "color-device-enabled") {
            apply(value.copy(deviceEnabled = !value.deviceEnabled))
            showDevice(if (value.deviceEnabled) "color-device-brightness" else "color-device-enabled")
        }
        chart = ColorReferenceView(context).apply {
            tag = "color-reference"
            contentDescription = "기기 보정 기준 화면 · 회색 단계와 색상 막대"
            update(value.effectiveDevice())
            row.addView(this, LinearLayout.LayoutParams(0, dp(28), 1.45f).apply { marginEnd = dp(10) })
        }
        addStatus(header)
        val controls = PictureLiveControls(context, television, colors, focusRows, ::button)
        controls.support = header
        content.addView(controls, matchWrap())
        fun channel(label: String, key: String, range: IntRange, read: (DeviceColorCalibration) -> Int,
                    change: (DeviceColorCalibration, Int) -> DeviceColorCalibration) {
            val trackLabel = when (key) {
                "temperature" -> "색온도\n차갑게 ↔ 따뜻하게"
                "tint" -> "색조\n녹색 ↔ 자홍"
                else -> label
            }
            controls.addChannel(label, "color-device-$key", range, { read(value.device) }, ::signed,
                enabled = value.deviceEnabled, trackLabel = trackLabel) { amount ->
                if (value.deviceEnabled) apply(value.copy(device = change(value.device, amount)))
            }
        }
        channel("밝기", "brightness", -10..10, { it.brightness }) { c, n -> c.copy(brightness = n) }
        channel("대비", "contrast", -10..10, { it.contrast }) { c, n -> c.copy(contrast = n) }
        channel("채도", "saturation", -20..20, { it.saturation }) { c, n -> c.copy(saturation = n) }
        channel("색온도", "temperature", -20..20, { it.temperature }) { c, n -> c.copy(temperature = n) }
        channel("색조", "tint", -20..20, { it.tint }) { c, n -> c.copy(tint = n) }
        controls.addAction("기기 초기화", "color-device-reset", 1.4f) {
            apply(value.copy(deviceEnabled = false, device = DeviceColorCalibration()))
            showDevice("color-device-enabled")
        }
        controls.addAction("색감 균일화로", "color-device-back", 1.6f) { showOverview("color-device-open") }
        controls.addAction("닫기", "color-close") { dismiss() }
        finishPage(preferred)
    }

    private fun strip(host: LinearLayout = content) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        host.addView(this, matchWrap())
    }

    private fun addStatus(host: LinearLayout) {
        statusLabel = text("", 12f, secondary = true).apply {
            tag = "color-status"
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(3), dp(4), dp(5))
            host.addView(this, matchWrap())
        }
        refreshStatus()
    }

    private fun apply(settings: ColorConsistencySettings) {
        onApply(settings.normalized())
        value = current().normalized()
        chart?.update(value.effectiveDevice())
        refreshStatus()
    }

    private fun action(row: LinearLayout, label: String, tagName: String, enabled: Boolean = true,
                       weight: Float = 1f, onClick: () -> Unit): Button {
        val view = button(label, tagName, onClick).apply {
            isEnabled = enabled
            isFocusable = enabled
            alpha = if (enabled) 1f else .5f
        }
        row.addView(view, LinearLayout.LayoutParams(0, dp(48), weight))
        if (enabled) focusRows += view
        return view
    }

    private fun button(label: String, tagName: String, operation: () -> Unit) = Button(context).apply {
        id = View.generateViewId(); tag = tagName; text = label
        textSize = 13f; isAllCaps = false
        setTextColor(colors.onSurface.toArgb())
        minHeight = dp(44); minimumHeight = dp(44); minWidth = 0; minimumWidth = 0
        setPadding(0, 0, 0, 0)
        highlight(this)
        setOnClickListener { if (!dismissed) operation() }
    }

    private fun text(value: String, size: Float, secondary: Boolean = false) = TextView(context).apply {
        text = value; textSize = size
        setTextColor(if (secondary) colors.onSurfaceVariant.toArgb() else colors.onSurface.toArgb())
    }

    private fun highlight(view: View) {
        fun selected() = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(this@ColorConsistencyDialog.colors.surfaceVariant.toArgb())
            setStroke(dp(1), this@ColorConsistencyDialog.colors.primary.toArgb())
        }
        view.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), selected())
            addState(intArrayOf(android.R.attr.state_focused), selected())
            addState(intArrayOf(android.R.attr.state_selected), GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(this@ColorConsistencyDialog.colors.primary.copy(alpha = .16f).toArgb())
            })
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        view.backgroundTintList = null; view.stateListAnimator = null; view.elevation = 0f
    }

    private fun finishPage(preferred: String) {
        if (television) focusRows.forEachIndexed { index, view ->
            view.nextFocusUpId = focusRows.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusDownId = focusRows.getOrNull(index + 1)?.id ?: view.id
            val siblings = focusRows.filter { it.parent === view.parent }
            val column = siblings.indexOf(view)
            view.nextFocusLeftId = siblings.getOrNull(column - 1)?.id ?: view.id
            view.nextFocusRightId = siblings.getOrNull(column + 1)?.id ?: view.id
        }
        focus(preferred)
    }

    private fun focus(tagName: String) {
        val target = content.findViewWithTag<View>(tagName)?.takeIf { it.isFocusable && it.isEnabled }
            ?: focusRows.firstOrNull() ?: return
        val page = pageGeneration
        target.post { if (!dismissed && dialog.isShowing && pageGeneration == page) target.requestFocus() }
    }

    private fun signed(value: Int) = if (value > 0) "+$value" else "$value"
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
}

/** sRGB reference colors pass through exactly the same device matrix as video. */
internal class ColorReferenceView(context: Context) : View(context) {
    private val paint = Paint()
    private var matrix = deviceColorMatrix(DeviceColorCalibration())

    fun update(calibration: DeviceColorCalibration) {
        matrix = deviceColorMatrix(calibration)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val upperEnd = height * .46f
        repeat(16) { index ->
            val shade = index * 17
            paint.color = transformed(Color.rgb(shade, shade, shade))
            canvas.drawRect(width * index / 16f, 0f, width * (index + 1) / 16f, upperEnd, paint)
        }
        val palette = intArrayOf(0xffb34d4d.toInt(), 0xff4db34d.toInt(), 0xff4d4db3.toInt(),
            0xff4db3b3.toInt(), 0xffb34db3.toInt(), 0xffb3b34d.toInt(), 0xffbf9279.toInt(), 0xff808080.toInt())
        palette.forEachIndexed { index, color ->
            paint.color = transformed(color)
            canvas.drawRect(width * index / palette.size.toFloat(), height * .54f,
                width * (index + 1) / palette.size.toFloat(), height.toFloat(), paint)
        }
    }

    private fun transformed(color: Int): Int {
        val rgb = applyColorMatrix(matrix, Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f)
        fun channel(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
        return Color.rgb(channel(rgb[0]), channel(rgb[1]), channel(rgb[2]))
    }
}
