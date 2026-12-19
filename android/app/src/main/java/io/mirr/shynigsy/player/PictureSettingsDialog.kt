package io.mirr.shynigsy.player

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.compose.ui.graphics.toArgb
import io.mirr.shynigsy.ui.CinemaAppearancePreferences
import io.mirr.shynigsy.ui.cinemaColorScheme

/** One window owns editing, preset management and remote focus; focus never applies a preset. */
internal class PictureSettingsDialog(
    private val context: Context,
    private val television: Boolean,
    private val store: PicturePresetStore,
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
    private var realtimeShader = false
    private var realtimeLabel: TextView? = null
    private var supportLabel: TextView? = null
    private var selectedPresetLabel: TextView? = null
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
            // The first page has no editor. Keep the same window IME-capable for the later name page.
            clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        focus("picture-brightness")
    }

    fun dismiss() {
        hideKeyboard()
        dismissed = true
        generation++
        dialog.dismiss()
    }

    private fun beginPage(title: String? = null, note: String? = null) {
        hideKeyboard()
        pageBack = null
        generation++
        pageShownAt = SystemClock.uptimeMillis()
        content.removeAllViews()
        focusRows.clear()
        supportLabel = null
        realtimeLabel = null
        selectedPresetLabel = null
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
        addRealtimeLabel()
        selectedPresetLabel = text("", 12f, secondary = true).apply {
            tag = "picture-selected-preset"; setPadding(dp(4), 0, dp(4), dp(8))
            content.addView(this, matchWrap())
        }
        refreshSelectedPreset()
        adjustment("밝기", "picture-brightness", -50..50, { it.brightness }) { next, amount -> next.copy(brightness = amount) }
        adjustment("명암", "picture-contrast", CONTRAST_RANGE, { it.contrast }) { next, amount -> next.copy(contrast = amount) }
        adjustment("채도", "picture-saturation", -100..100, { it.saturation }) { next, amount -> next.copy(saturation = amount) }
        adjustment("선명도", "picture-sharpness", SHARPNESS_RANGE, { it.sharpness }) { next, amount -> next.copy(sharpness = amount) }
        action("프리셋 불러오기·관리", "picture-presets") { showPresets() }
        action("현재 설정 저장", "picture-save-current") { showNameEditor(null, value) }
        val selected = value.libraryShaderId?.let { shaderCatalog.find(it) }
        action(selected?.let { shaderLabel(it, "셰이더 · ${it.label}") } ?: "셰이더 · 끔", "picture-library") { showShaderLibrary() }
        realtimeSwitch()
        content.addView(text("NVScaler에서 실시간 최적화를 켜면 가벼운 보정을 적용합니다. Android 화질 개선에는 영향을 주지 않습니다.",
            12f, secondary = true), matchWrap())
        action("어두운 화면 노이즈 · ${listOf("끔", "약하게", "강하게")[value.darkNoise]}", "picture-dark-noise") { showDarkNoise() }
        action("기본 설정 적용", "picture-optimized-default") {
            apply(defaultAndroidPicture, "builtin_original"); showControls("picture-optimized-default")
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
                apply(value.copy(darkNoise = level), store.currentPreset(value)?.id)
                showControls("picture-dark-noise")
            }
        }
        finishPage("picture-dark-noise-${value.darkNoise}")
    }

    private fun showShaderLibrary() {
        beginPage("셰이더", "한 번에 하나를 적용합니다. Android 화질 개선은 MPV와 ExoPlayer에서, NVScaler는 MPV에서 지원합니다. HDR·Dolby Vision·보호된 영상에는 적용하지 않습니다.")
        addRealtimeLabel()
        pageBack = { showControls("picture-library") }
        action(if (value.libraryShaderId == null) "✓ 끔" else "끔", "shader-off") {
            apply(value.copy(libraryShaderId = null), store.currentPreset(value)?.id)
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
                    apply(value.copy(libraryShaderId = shader.id), store.currentPreset(value)?.id)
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

    private fun showPresets(focusTag: String? = null) {
        beginPage()
        pageBack = { showControls("picture-presets") }
        val selectedId = store.currentPreset(value)?.id
        fun label(preset: PicturePreset): CharSequence {
            val title = if (preset.id == selectedId) "✓ ${preset.name}" else preset.name
            return SpannableString("$title\n${summary(preset.settings)}").apply {
                setSpan(RelativeSizeSpan(0.9f), title.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val builtIns = visibleBuiltInPicturePresets() + visibleLgInspiredPicturePresets()
        fun tag(id: String) = "picture-${id.substringBefore('_')}-$id"
        builtIns.forEach { preset ->
            action(label(preset), tag(preset.id)) { applyColorPreset(preset) }
        }
        content.addView(text("내 프리셋", 13f, secondary = true).apply {
            setPadding(dp(4), dp(12), dp(4), dp(4))
        }, matchWrap())
        val saved = store.list()
        if (saved.isEmpty()) content.addView(text("저장한 프리셋이 없습니다.", 12f, secondary = true).apply {
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }, matchWrap())
        saved.forEach { preset -> action(label(preset), tag(preset.id)) { showSavedPreset(preset) } }
        action("현재 설정 저장", "picture-save-current") { showNameEditor(null, value) }
        action("화면 설정으로", "picture-back") { showControls("picture-presets") }
        finishPage(focusTag ?: selectedId?.let(::tag))
    }

    private fun showSavedPreset(preset: PicturePreset) {
        beginPage(preset.name, summary(preset.settings))
        pageBack = { showPresets("picture-custom-${preset.id}") }
        action("적용", "picture-apply") { applyColorPreset(preset) }
        action("현재 설정으로 덮어쓰기", "picture-overwrite") {
            showConfirmation("프리셋 덮어쓰기", "‘${preset.name}’을 현재 영상 설정으로 바꿀까요?", "덮어쓰기") {
                store.save(preset.name, value, preset.id)
                store.selectAppliedPreset(preset.id, value)
                showPresets("picture-custom-${preset.id}")
            }
        }
        action("이름 변경", "picture-rename") { showNameEditor(preset, preset.settings) }
        action("삭제", "picture-delete") {
            showConfirmation("프리셋 삭제", "‘${preset.name}’을 삭제할까요?", "삭제") {
                store.delete(preset.id)
                showPresets()
            }
        }
        action("프리셋 목록으로", "picture-back") { showPresets("picture-custom-${preset.id}") }
        finishPage("picture-apply")
    }

    private fun showConfirmation(title: String, message: String, accept: String, operation: () -> Unit) {
        beginPage(title, message)
        pageBack = { showPresets() }
        val error = errorText()
        action(accept, "picture-confirm") {
            try { operation() } catch (failure: IllegalArgumentException) { showError(error, failure) }
        }
        action("취소", "picture-cancel") { showPresets() }
        finishPage("picture-cancel")
    }

    private fun showNameEditor(existing: PicturePreset?, snapshot: PictureSettings) {
        beginPage(if (existing == null) "현재 영상 설정 저장" else "프리셋 이름 변경", "이름은 30자까지 입력할 수 있습니다.")
        pageBack = { showPresets(existing?.let { "picture-custom-${it.id}" }) }
        val input = EditText(context).apply {
            id = View.generateViewId(); tag = "picture-preset-name"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE
            filters = arrayOf(InputFilter.LengthFilter(30))
            textSize = 14f; setTextColor(colors.onSurface.toArgb()); setHintTextColor(colors.onSurfaceVariant.toArgb())
            hint = "프리셋 이름"
            setText(existing?.name ?: "사용자 설정 ${store.list().size + 1}")
            selectAll()
        }
        content.addView(input, LinearLayout.LayoutParams(-1, dp(48)))
        focusRows.add(input)
        val error = errorText()
        fun save() {
            try {
                val saved = store.save(input.text.toString(), snapshot, existing?.id)
                if (existing == null) store.selectAppliedPreset(saved.id, value)
                showPresets("picture-custom-${saved.id}")
            } catch (failure: IllegalArgumentException) { showError(error, failure) }
        }
        action("저장", "picture-name-save") { save() }
        action("취소", "picture-cancel") { showPresets() }
        input.setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_DONE && event == null) { save(); true } else false
        }
        finishPage("picture-preset-name")
        val page = generation
        if (!television) input.post {
            if (!dismissed && dialog.isShowing && generation == page) {
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun applyColorPreset(preset: PicturePreset) {
        apply(preset.settings.copy(libraryShaderId = value.libraryShaderId, darkNoise = value.darkNoise,
            shaderRealtime = value.shaderRealtime), preset.id)
        showControls("picture-presets")
    }

    private fun apply(settings: PictureSettings, presetId: String? = null) {
        val next = settings.normalized()
        if (next != current().normalized()) {
            value = next
            store.clearSelectedPreset()
            onApply(next)
        } else value = next
        // onApply owns saving and engine handoff. Remember the identity only after it accepted these values.
        if (presetId != null && current().normalized() == value) store.selectAppliedPreset(presetId, value)
        refreshSupportNote()
        refreshSelectedPreset()
    }

    private fun refreshSelectedPreset() {
        selectedPresetLabel?.text = "현재 프리셋 · ${store.currentPreset(value)?.name ?: "사용자 조절"}"
    }

    fun setRealtimeShader(enabled: Boolean) {
        realtimeShader = enabled
        realtimeLabel?.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun addRealtimeLabel() {
        realtimeLabel = text("실시간 최적화 적용 중 · 원본 셰이더 대신 경량 보정으로 재생합니다.", 12f, secondary = true).apply {
            tag = "picture-realtime-shader"
            setPadding(dp(4), 0, dp(4), dp(8))
            visibility = if (realtimeShader) View.VISIBLE else View.GONE
            content.addView(this, matchWrap())
        }
    }

    private fun refreshSupportNote() {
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

    private fun realtimeSwitch() {
        val view = SwitchCompat(context).apply {
            id = View.generateViewId(); tag = "picture-shader-realtime"
            text = "실시간 최적화"; textOn = "켬"; textOff = "끔"; showText = true
            textSize = 13f; setTextColor(colors.onSurface.toArgb())
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            minHeight = dp(44); minimumHeight = dp(44)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            switchPadding = dp(12); thumbTextPadding = dp(6)
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(colors.primary.toArgb(), colors.onSurfaceVariant.copy(alpha = .45f).toArgb()))
            isFocusable = true
            isChecked = value.shaderRealtime
            highlight(this)
            setOnCheckedChangeListener { _, enabled ->
                if (!dismissed && enabled != value.shaderRealtime)
                    apply(value.copy(shaderRealtime = enabled), store.currentPreset(value)?.id)
            }
            setOnKeyListener { _, code, event ->
                if (!television || code !in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) false
                else {
                    if (!dismissed && event.action == KeyEvent.ACTION_DOWN && !event.isCanceled)
                        isChecked = code == KeyEvent.KEYCODE_DPAD_RIGHT
                    true
                }
            }
        }
        content.addView(view, matchWrap())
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

    private fun errorText(): TextView = text("", 12f).apply {
        tag = "picture-error"; visibility = View.GONE
        setTextColor(colors.error.toArgb()); setPadding(dp(4), dp(4), dp(4), dp(6))
        content.addView(this, matchWrap())
    }

    private fun showError(view: TextView, failure: IllegalArgumentException) {
        view.text = failure.message ?: "프리셋을 저장하지 못했습니다. 이름을 확인해 주세요."
        view.visibility = View.VISIBLE
    }

    private fun finishPage(preferredTag: String? = null) {
        if (television) focusRows.forEachIndexed { index, view ->
            view.nextFocusUpId = focusRows.getOrNull(index - 1)?.id ?: view.id
            view.nextFocusDownId = focusRows.getOrNull(index + 1)?.id ?: view.id
            if (view !is EditText) { view.nextFocusLeftId = view.id; view.nextFocusRightId = view.id }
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

    private fun hideKeyboard() {
        dialog.currentFocus?.windowToken?.let { token ->
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(token, 0)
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

    private fun summary(settings: PictureSettings) =
        "밝기 ${signed(settings.brightness)} · 명암 ${signed(settings.contrast)} · 채도 ${signed(settings.saturation)} · 선명도 ${settings.sharpness}"
    private fun signed(value: Int) = if (value > 0) "+$value" else "$value"
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
}
