package io.mirr.shynigsy.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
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

/** Live SDR controls, with shared TV and touch navigation. */
internal class PictureSettingsDialog(
    private val context: Context,
    private val television: Boolean,
    private val current: () -> PictureSettings,
    private val onApply: (PictureSettings) -> Unit,
    private val supportNote: () -> String? = { null },
) {
    private val colors = CinemaAppearancePreferences(context).read().let {
        cinemaColorScheme(androidx.compose.ui.graphics.Color(it.backgroundArgb), it.style)
    }
    private var value = current().normalized()
    private var pageShownAt = Long.MAX_VALUE
    private var generation = 0
    private var dismissed = false
    private var pageBack: (() -> Unit)? = null
    private val shaderCatalog by lazy { BundledShaderCatalog.from(context) }
    private var supportLabel: TextView? = null
    private val focusRows = mutableListOf<View>()
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }
    private val scroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = (context.resources.displayMetrics.heightPixels - dp(40)).coerceAtLeast(dp(120))
            val offered = View.MeasureSpec.getSize(heightMeasureSpec)
            val height = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) limit
                else minOf(offered, limit)
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
        }
    }.apply {
        tag = "picture-settings-panel"
        setBackgroundColor(colors.surface.toArgb())
        addView(content, FrameLayout.LayoutParams(-1, -2))
    }
    val dialog: AlertDialog = AlertDialog.Builder(context).setView(scroll).create()

    init {
        dialog.setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_BACK && pageBack != null) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) pageBack?.invoke()
                return@setOnKeyListener true
            }
            // The opening settings button may still have a confirm release/repeat in flight.
            val confirm = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER
            confirm && event.downTime <= pageShownAt
        }
        dialog.setOnDismissListener { dismissed = true; generation++ }
    }

    fun show() {
        if (dialog.isShowing || dismissed) return
        showControls()
        dialog.show()
        pageShownAt = SystemClock.uptimeMillis()
        dialog.window?.apply {
            setGravity(if (television) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM)
            setLayout(minOf(dp(360), context.resources.displayMetrics.widthPixels - dp(24)),
                WindowManager.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawableResource(android.R.color.transparent)
        }
        focus("picture-brightness")
    }

    fun dismiss() {
        dismissed = true
        generation++
        dialog.dismiss()
    }

    private fun beginPage(title: String? = null, note: String? = null) {
        pageBack = null
        generation++
        pageShownAt = SystemClock.uptimeMillis()
        content.removeAllViews()
        focusRows.clear()
        supportLabel = null
        scroll.scrollTo(0, 0)
        title?.let { content.addView(text(it, 16f).apply {
            tag = "picture-page-title"
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }, matchWrap()) }
        note?.let { content.addView(text(it, 12f, secondary = true).apply {
            setPadding(dp(4), 0, dp(4), dp(8))
        }, matchWrap()) }
    }

    private fun showControls(focusTag: String = "picture-brightness") {
        value = current().normalized()
        beginPage("영상 보정", if (television) "좌우로 조절 · 위아래로 이동" else "조절한 값은 이 기기에 저장됩니다.")
        adjustment("밝기", "picture-brightness", -50..50, { it.brightness }) { next, amount -> next.copy(brightness = amount) }
        adjustment("명암", "picture-contrast", CONTRAST_RANGE, { it.contrast }) { next, amount -> next.copy(contrast = amount) }
        adjustment("채도", "picture-saturation", -100..100, { it.saturation }) { next, amount -> next.copy(saturation = amount) }
        adjustment("선명도", "picture-sharpness", SHARPNESS_RANGE, { it.sharpness }) { next, amount -> next.copy(sharpness = amount) }
        val selected = value.libraryShaderId?.let { shaderCatalog.find(it) }
        action(selected?.let { shaderLabel(it, "셰이더 · ${it.label}") } ?: "셰이더 · 끔", "picture-library") { showShaderLibrary() }
        action("어두운 화면 노이즈 · ${listOf("끔", "약하게", "강하게")[value.darkNoise]}", "picture-dark-noise") { showDarkNoise() }
        action("기본 설정 적용", "picture-optimized-default") {
            apply(defaultAndroidPicture)
            showControls("picture-optimized-default")
        }
        supportLabel = text("", 12f, secondary = true).apply {
            tag = "picture-support-note"; setPadding(dp(4), 0, dp(4), dp(8))
            content.addView(this, matchWrap())
        }
        refreshSupportNote()
        action("닫기", "picture-close") { dismiss() }
        finishPage(focusTag)
    }

    private fun showDarkNoise() {
        beginPage("어두운 화면 노이즈", "어두운 부분의 노이즈를 줄입니다. 세부 묘사가 흐려지거나 재생이 느려지면 끄세요. 보호된 영상에는 적용할 수 없습니다.")
        pageBack = { showControls("picture-dark-noise") }
        listOf("끔", "약하게", "강하게").forEachIndexed { level, label ->
            action((if (value.darkNoise == level) "✓ " else "") + label, "picture-dark-noise-$level") {
                apply(value.copy(darkNoise = level))
                showControls("picture-dark-noise")
            }
        }
        finishPage("picture-dark-noise-${value.darkNoise}")
    }

    private fun showShaderLibrary() {
        beginPage("셰이더", "MPV와 ExoPlayer에서 한 번에 하나를 적용합니다. HDR·Dolby Vision·보호된 영상에는 적용하지 않습니다.")
        pageBack = { showControls("picture-library") }
        action(if (value.libraryShaderId == null) "✓ 끔" else "끔", "shader-off") {
            apply(value.copy(libraryShaderId = null))
            showControls("picture-library")
        }
        for (group in shaderCatalog.groups) {
            content.addView(text(group.name, 14f, secondary = true).apply {
                setPadding(dp(4), dp(12), dp(4), dp(4))
            }, matchWrap())
            for (shader in group.entries) {
                val name = if (value.libraryShaderId == shader.id) "✓ ${shader.label}" else shader.label
                action(shaderLabel(shader, name), shader.id) {
                    val previous = shaderCatalog.find(value.libraryShaderId)
                    apply(value.copy(libraryShaderId = shader.id))
                    val previousTag = previous?.id ?: "shader-off"
                    content.findViewWithTag<TextView>(previousTag)?.text = previous?.let { shaderLabel(it, it.label) } ?: "끔"
                    content.findViewWithTag<TextView>(shader.id)?.text = shaderLabel(shader, "✓ ${shader.label}")
                    if (television) focus(shader.id)
                }
            }
        }
        action("영상 화면 설정으로", "shader-back") { showControls("picture-library") }
        finishPage(value.libraryShaderId ?: "shader-off")
    }

    private fun shaderLabel(shader: BundledShader, title: String): CharSequence =
        SpannableString("$title\n${shader.descriptionKo}").apply {
            setSpan(RelativeSizeSpan(0.92f), title.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

    fun refreshShaderSelection() {
        if (dialog.isShowing && !dismissed) showControls("picture-library")
    }

    private fun adjustment(label: String, tagName: String, range: IntRange,
        read: (PictureSettings) -> Int, enabled: Boolean = true, change: (PictureSettings, Int) -> PictureSettings) {
        val valueText = text(signed(read(value)), 14f).apply { gravity = Gravity.CENTER; tag = "$tagName-value" }
        val row = LinearLayout(context).apply {
            id = View.generateViewId(); tag = tagName
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            isFocusable = television && enabled
            isEnabled = enabled
            setPadding(dp(4), 0, 0, 0)
            highlight(this)
        }
        fun updateDescription() { row.contentDescription = "$label, ${signed(read(value))}, 좌우로 조절" }
        fun changeBy(delta: Int) {
            val next = (read(value) + delta).coerceIn(range)
            if (next == read(value)) return
            apply(change(value, next))
            valueText.text = signed(read(value))
            updateDescription()
        }
        row.addView(text(label, 14f), LinearLayout.LayoutParams(0, -2, 1f))
        val minus = button("−", "$tagName-minus") { changeBy(-1) }.apply {
            contentDescription = "$label 낮추기"; isFocusable = !television && enabled; isEnabled = enabled
        }
        val plus = button("+", "$tagName-plus") { changeBy(1) }.apply {
            contentDescription = "$label 높이기"; isFocusable = !television && enabled; isEnabled = enabled
        }
        row.addView(minus, LinearLayout.LayoutParams(dp(44), dp(44)))
        row.addView(valueText, LinearLayout.LayoutParams(dp(40), -2))
        row.addView(plus, LinearLayout.LayoutParams(dp(44), dp(44)))
        if (television) {
            row.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            row.setOnKeyListener { _, code, event ->
                if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) false
                else {
                    if (event.action == KeyEvent.ACTION_DOWN) changeBy(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    true
                }
            }
            if (enabled) focusRows.add(row)
        } else if (enabled) { focusRows.add(minus); focusRows.add(plus) }
        updateDescription()
        content.addView(row, LinearLayout.LayoutParams(-1, dp(48)))
    }

    private fun apply(settings: PictureSettings) {
        value = settings.normalized()
        if (value != current().normalized()) onApply(value)
        refreshSupportNote()
    }

    fun refreshSupportNote() {
        val note = supportNote()?.takeIf { it.isNotBlank() }
        supportLabel?.apply { text = note.orEmpty(); visibility = if (note == null) View.GONE else View.VISIBLE }
    }

    private fun action(label: CharSequence, tagName: String, onClick: () -> Unit) {
        val view = button(label, tagName, onClick).apply {
            setSingleLine(false)
            ellipsize = null
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        content.addView(view, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        focusRows.add(view)
    }

    private fun button(label: CharSequence, tagName: String, onClick: () -> Unit) = Button(context).apply {
        id = View.generateViewId(); tag = tagName; text = label
        textSize = 13f; isAllCaps = false; setTextColor(colors.onSurface.toArgb())
        minHeight = dp(44); minimumHeight = dp(44); minWidth = 0; minimumWidth = 0
        setPadding(0, 0, 0, 0)
        highlight(this)
        setOnClickListener { if (!dismissed) onClick() }
    }

    private fun text(value: String, size: Float, secondary: Boolean = false) = TextView(context).apply {
        text = value; textSize = size
        setTextColor(if (secondary) colors.onSurfaceVariant.toArgb() else colors.onSurface.toArgb())
    }

    private fun finishPage(preferredTag: String? = null) {
        if (television) focusRows.forEachIndexed { index, view ->
            view.nextFocusUpId = focusRows.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusDownId = focusRows.getOrNull(index + 1)?.id ?: view.id
            view.nextFocusLeftId = view.id
            view.nextFocusRightId = view.id
        }
        focus(preferredTag)
    }

    private fun focus(tagName: String?) {
        val target = tagName?.let { content.findViewWithTag<View>(it) }?.takeIf { it.isFocusable }
            ?: focusRows.firstOrNull() ?: return
        val page = generation
        target.post {
            if (!dismissed && dialog.isShowing && generation == page) target.requestFocus()
        }
    }

    private fun highlight(view: View) {
        fun selected() = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(this@PictureSettingsDialog.colors.surfaceVariant.toArgb())
            setStroke(dp(1), this@PictureSettingsDialog.colors.primary.toArgb())
        }
        view.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), selected())
            addState(intArrayOf(android.R.attr.state_focused), selected())
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        view.backgroundTintList = null; view.stateListAnimator = null; view.elevation = 0f
    }

    private fun signed(value: Int) = if (value > 0) "+$value" else "$value"
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
}
