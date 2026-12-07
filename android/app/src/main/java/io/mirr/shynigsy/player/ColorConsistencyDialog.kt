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
import android.view.ViewGroup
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
) {
    private val colors = CinemaAppearancePreferences(context).read().let {
        cinemaColorScheme(androidx.compose.ui.graphics.Color(it.backgroundArgb), it.style)
    }
    private var value = current().normalized()
    private var dismissed = false
    private var pageGeneration = 0
    private var pageShownAt = Long.MAX_VALUE
    private var back: (() -> Unit)? = null
    private var statusLabel: TextView? = null
    private var chart: ColorReferenceView? = null
    private val focusRows = mutableListOf<View>()
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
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
        setBackgroundColor(colors.surface.toArgb())
        addView(content, FrameLayout.LayoutParams(-1, -2))
    }
    val dialog: AlertDialog = AlertDialog.Builder(context).setView(scroll).create()

    init {
        dialog.setOnDismissListener { dismissed = true; pageGeneration++ }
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
        showOverview()
        dialog.show()
        pageShownAt = SystemClock.uptimeMillis()
        dialog.window?.apply {
            setGravity(if (television) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM)
            setLayout(minOf(dp(380), context.resources.displayMetrics.widthPixels - dp(24)),
                WindowManager.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawableResource(android.R.color.transparent)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        focus("color-auto-${value.autoLevel}")
    }

    fun dismiss() {
        dismissed = true
        pageGeneration++
        dialog.dismiss()
    }

    /** Analysis notifications must not recreate rows or steal the remote's current focus. */
    fun refreshStatus() {
        if (!dismissed) statusLabel?.text = statusNote()?.takeIf { it.isNotBlank() }
            ?: if (value.autoLevel == 0) "영상별 자동 맞춤이 꺼져 있습니다." else "재생 중인 영상의 맞춤 상태를 확인합니다."
    }

    private fun beginPage(title: String, description: String) {
        pageGeneration++
        pageShownAt = SystemClock.uptimeMillis()
        back = null
        chart = null
        statusLabel = null
        focusRows.clear()
        content.removeAllViews()
        scroll.scrollTo(0, 0)
        content.addView(text(title, 16f).apply {
            tag = "color-page-title"
            setPadding(dp(4), 0, dp(4), dp(8))
        }, matchWrap())
        content.addView(text(description, 12f, secondary = true).apply {
            setPadding(dp(4), 0, dp(4), dp(8))
        }, matchWrap())
    }

    private fun showOverview(preferred: String = "color-auto-${value.autoLevel}") {
        value = current().normalized()
        beginPage("색감 균일화", "영상별 자동 맞춤과 기기별 화면 보정을 따로 저장합니다. SDR 영상에 적용하며 HDR 색감은 변경하지 않습니다.")
        content.addView(text("영상별 자동 맞춤", 14f).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }, matchWrap())
        listOf("끔", "약하게", "표준").forEachIndexed { level, label ->
            action((if (value.autoLevel == level) "✓ " else "") + label, "color-auto-$level") {
                apply(value.copy(autoLevel = level))
                showOverview("color-auto-$level")
            }
        }
        content.addView(text("설정창을 닫은 뒤 잠시 분석하여 밝기·채도 차이를 줄입니다. 분석이 끝나면 같은 보정값을 유지합니다.",
            12f, secondary = true).apply { setPadding(dp(4), dp(4), dp(4), dp(8)) }, matchWrap())
        addStatus()
        action("현재 영상 다시 맞춤", "color-reanalyze", enabled = value.autoLevel > 0) {
            onReanalyze()
            dismiss()
        }
        val deviceDescription = if (value.deviceEnabled) "켬" else "끔"
        action("기기 화면 맞춤 · $deviceDescription", "color-device-open") { showDevice() }
        action("닫기", "color-close") { dismiss() }
        finishPage(preferred)
    }

    private fun showDevice(preferred: String = "color-device-enabled") {
        value = current().normalized()
        beginPage("기기 화면 맞춤", "같은 기준 화면을 다른 기기와 비교해 회색과 색감을 맞추세요. 패널 차이를 줄이는 수동 보정이며 설정은 이 기기에 저장됩니다.")
        back = { showOverview("color-device-open") }
        action("기기 보정 · ${if (value.deviceEnabled) "켬" else "끔"}", "color-device-enabled") {
            apply(value.copy(deviceEnabled = !value.deviceEnabled))
            showDevice("color-device-enabled")
        }
        chart = ColorReferenceView(context).apply {
            tag = "color-reference"
            contentDescription = "기기 보정 기준 화면: 검정부터 흰색까지의 회색 단계와 색상 막대"
            update(value.effectiveDevice())
            content.addView(this, LinearLayout.LayoutParams(-1, dp(100)).apply {
                setMargins(dp(4), dp(8), dp(4), dp(8))
            })
        }
        content.addView(text("회색 단계가 구분되고 회색에 붉거나 푸른 기운이 덜 보이도록 조절합니다." +
            if (television) "\n좌우로 조절 · 위아래로 이동" else "\n− / + 버튼으로 조절",
            12f, secondary = true).apply { setPadding(dp(4), 0, dp(4), dp(8)) }, matchWrap())
        adjustment("밝기", "color-device-brightness", -10..10, { it.brightness }) { c, n -> c.copy(brightness = n) }
        adjustment("대비", "color-device-contrast", -10..10, { it.contrast }) { c, n -> c.copy(contrast = n) }
        adjustment("채도", "color-device-saturation", -20..20, { it.saturation }) { c, n -> c.copy(saturation = n) }
        adjustment("색온도", "color-device-temperature", -20..20, { it.temperature }) { c, n -> c.copy(temperature = n) }
        adjustment("녹색·자홍 균형", "color-device-tint", -20..20, { it.tint }) { c, n -> c.copy(tint = n) }
        content.addView(text("색온도: − 차갑게 / + 따뜻하게\n녹색·자홍 균형: − 녹색 / + 자홍",
            12f, secondary = true).apply { setPadding(dp(4), dp(4), dp(4), dp(8)) }, matchWrap())
        addStatus()
        action("기기 보정 초기화", "color-device-reset") {
            apply(value.copy(deviceEnabled = false, device = DeviceColorCalibration()))
            showDevice("color-device-reset")
        }
        action("색감 균일화로", "color-device-back") { showOverview("color-device-open") }
        action("닫기", "color-close") { dismiss() }
        finishPage(preferred)
    }

    private fun adjustment(label: String, tagName: String, range: IntRange,
        read: (DeviceColorCalibration) -> Int, change: (DeviceColorCalibration, Int) -> DeviceColorCalibration) {
        val enabled = value.deviceEnabled
        val amount = text(signed(read(value.device)), 13f).apply { tag = "$tagName-value"; gravity = Gravity.CENTER }
        val row = LinearLayout(context).apply {
            id = View.generateViewId(); tag = tagName
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            isFocusable = television && enabled; isEnabled = enabled
            alpha = if (enabled) 1f else .5f
            setPadding(dp(4), 0, 0, 0)
            highlight(this)
        }
        fun updateDescription() { row.contentDescription = "$label, ${signed(read(value.device))}, 좌우로 조절" }
        fun changeBy(delta: Int) {
            if (!value.deviceEnabled) return
            val next = (read(value.device) + delta).coerceIn(range)
            if (next == read(value.device)) return
            apply(value.copy(device = change(value.device, next)))
            amount.text = signed(read(value.device))
            updateDescription()
        }
        row.addView(text(label, 13f), LinearLayout.LayoutParams(0, -2, 1f))
        val minus = button("−", "$tagName-minus") { changeBy(-1) }.apply {
            contentDescription = "$label 낮추기"; isFocusable = !television && enabled; isEnabled = enabled
        }
        val plus = button("+", "$tagName-plus") { changeBy(1) }.apply {
            contentDescription = "$label 높이기"; isFocusable = !television && enabled; isEnabled = enabled
        }
        row.addView(minus, LinearLayout.LayoutParams(dp(44), dp(44)))
        row.addView(amount, LinearLayout.LayoutParams(dp(34), dp(44)))
        row.addView(plus, LinearLayout.LayoutParams(dp(44), dp(44)))
        if (television) {
            row.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            row.setOnKeyListener { _, key, event ->
                if (key !in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) false
                else {
                    if (event.action == KeyEvent.ACTION_DOWN) changeBy(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    true
                }
            }
            if (enabled) focusRows += row
        } else if (enabled) { focusRows += minus; focusRows += plus }
        updateDescription()
        content.addView(row, LinearLayout.LayoutParams(-1, dp(48)))
    }

    private fun addStatus() {
        statusLabel = text("", 12f, secondary = true).apply {
            tag = "color-status"
            setPadding(dp(4), dp(4), dp(4), dp(8))
            content.addView(this, matchWrap())
        }
        refreshStatus()
    }

    private fun apply(settings: ColorConsistencySettings) {
        value = settings.normalized()
        onApply(value)
        value = current().normalized()
        chart?.update(value.effectiveDevice())
        refreshStatus()
    }

    private fun action(label: String, tagName: String, enabled: Boolean = true, onClick: () -> Unit) {
        val view = button(label, tagName, onClick).apply {
            isEnabled = enabled; isFocusable = enabled
            setSingleLine(false)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            alpha = if (enabled) 1f else .5f
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        content.addView(view, matchWrap())
        if (enabled) focusRows += view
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
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        view.backgroundTintList = null; view.stateListAnimator = null; view.elevation = 0f
    }

    private fun finishPage(preferred: String) {
        if (television) focusRows.forEachIndexed { index, view ->
            view.nextFocusUpId = focusRows.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusDownId = focusRows.getOrNull(index + 1)?.id ?: view.id
            view.nextFocusLeftId = view.id; view.nextFocusRightId = view.id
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
