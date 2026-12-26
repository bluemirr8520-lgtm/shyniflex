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

/** Live picture controls, with shared TV and touch navigation. */
internal class PictureSettingsDialog(
    private val context: Context,
    private val television: Boolean,
    private val current: () -> PictureSettings,
    private val onApply: (PictureSettings) -> Unit,
    private val supportNote: () -> String? = { null },
    private val output: () -> PictureEditTarget = { PictureEditTarget() },
    private val hdrAmount: () -> Int? = { null },
    private val onHdrChange: (Int?) -> Unit = {},
    private val hdrCurrent: () -> PictureSettings = { PictureSettings() },
    private val onHdrApply: (PictureSettings) -> Unit = {},
    private val onClosed: (PictureSettingsDialog) -> Unit = {},
) {
    private val colors = CinemaAppearancePreferences(context).read().let {
        cinemaColorScheme(androidx.compose.ui.graphics.Color(it.backgroundArgb), it.style)
    }
    private var value = current().normalized()
    private var pageShownAt = Long.MAX_VALUE
    private var generation = 0
    private var dismissed = false
    private var pageBack: (() -> Unit)? = null
    private var target = PictureEditTarget()
    private var nextOutputRead = 0L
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
        isVerticalScrollBarEnabled = false
        addView(content, FrameLayout.LayoutParams(-1, -2))
    }
    val dialog: AlertDialog = AlertDialog.Builder(context).setView(scroll).create()

    init {
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(0)
        }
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
        dialog.setOnDismissListener {
            dismissed = true
            generation++
            onClosed(this)
        }
    }

    fun show() {
        if (dialog.isShowing || dismissed) return
        target = output()
        showControls()
        dialog.show()
        pageShownAt = SystemClock.uptimeMillis()
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout(minOf(dp(if (television) 510 else 472), context.resources.displayMetrics.widthPixels - dp(12)),
                WindowManager.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply { y = dp(if (television) 16 else 6) }
        }
        focus(focusRows.firstOrNull()?.tag as? String)
    }

    fun dismiss() {
        dismissed = true
        generation++
        dialog.dismiss()
    }

    private fun beginPage(title: String? = null, note: String? = null) {
        pageBack = null
        scroll.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(this@PictureSettingsDialog.colors.surface.copy(alpha = 0.94f).toArgb())
        }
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

    /** Watch only while open, including changes of track, engine and HDR fallback. */
    fun refreshOutput() {
        if (dismissed || !dialog.isShowing || SystemClock.uptimeMillis() < nextOutputRead) return
        nextOutputRead = SystemClock.uptimeMillis() + 400
        val next = output()
        if (next == target) return
        target = next
        showControls()
    }

    private fun showControls(focusTag: String = "picture-brightness") {
        if (target.displayOnly) {
            showDisplayOnly()
            return
        }
        value = if (target.hdr) hdrCurrent().hdrControls() else current().normalized()
        val blocked = target.unavailable
        if (blocked != null) {
            beginPage("영상 보정", blocked)
            action("닫기", "picture-close") { dismiss() }
            finishPage("picture-close")
            return
        }
        beginPage(if (target.hdr) "HDR 영상 보정" else null)
        if (!target.hdr) scroll.background = null
        val controls = PictureLiveControls(context, television, colors, focusRows, ::button)
        content.addView(controls, matchWrap())
        val auto = target.automatic
        if (auto != null) {
            fun amount() = HdrMidtones.withOverride(auto, hdrAmount()).gainPercent
            fun title() = if (hdrAmount() == null) "중간톤 자동" else "중간톤"
            controls.addChannel(title(), "picture-hdr-midtone", HdrMidtones.manualRange,
                ::amount, { "$it%" }, trackLabel = "중간 밝기") {
                onHdrChange(it)
                content.findViewWithTag<Button>("picture-hdr-midtone")?.text = title()
            }
        }
        val key = if (target.hdr) "picture-hdr" else "picture"
        controls.addChannel("밝기", "$key-brightness", -50..50, { value.brightness }, ::signed) {
            apply(value.copy(brightness = it))
        }
        controls.addChannel("명암", "$key-contrast", CONTRAST_RANGE, { value.contrast }, ::signed) {
            apply(value.copy(contrast = it))
        }
        controls.addChannel("채도", "$key-saturation", -100..100, { value.saturation }, ::signed) {
            apply(value.copy(saturation = it))
        }
        controls.addChannel("선명도", "$key-sharpness", SHARPNESS_RANGE, { value.sharpness }, ::signed) {
            apply(value.copy(sharpness = it))
        }
        if (target.hdr) {
            controls.addAction("노이즈 · ${listOf("끔", "약", "강")[value.darkNoise]}",
                "picture-hdr-noise", 1.45f) { showNoiseOptions() }
            if (auto != null) controls.addAction("중간톤 자동", "picture-hdr-auto", 1.35f) {
                onHdrChange(null)
                showControls()
            }
            controls.addAction("기본값", "picture-hdr-reset") {
                apply(PictureSettings())
                showControls()
            }
            controls.addAction("닫기", "picture-close") { dismiss() }
            finishPage(focusTag)
            return
        }
        val selected = value.libraryShaderId?.let { shaderCatalog.find(it) }
        controls.addAction("셰이더 · ${selected?.label ?: "끔"}", "picture-library", 1.65f) { showShaderLibrary() }
        controls.addAction("노이즈 · ${listOf("끔", "약", "강")[value.darkNoise]}", "picture-dark-noise", 1.45f) {
            showNoiseOptions()
        }
        controls.addAction("기본값", "picture-optimized-default", 1.05f) {
            apply(defaultAndroidPicture)
            showControls("picture-optimized-default")
        }.contentDescription = "기본 설정 적용"
        controls.addAction("닫기", "picture-close", 0.85f) { dismiss() }
        supportLabel = text("", 12f, secondary = true).apply {
            tag = "picture-support-note"
            setPadding(dp(8), dp(4), dp(8), dp(4))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(this@PictureSettingsDialog.colors.surface.copy(alpha = 0.91f).toArgb())
            }
            // A load warning must not shift the drag target in a bottom-anchored window.
            content.addView(this, 0, matchWrap())
        }
        controls.support = supportLabel
        refreshSupportNote()
        finishPage(focusTag)
    }

    // A window-level override works independently of the decoder. Never sample secure frames
    // or write global display settings. The system default is restored when the player closes.
    private fun showDisplayOnly() {
        beginPage("화면 밝기", target.unavailable)
        val host = (context as? android.app.Activity)?.window
        val controls = PictureLiveControls(context, television, colors, focusRows, ::button)
        content.addView(controls, matchWrap())
        if (host != null) {
            val system = runCatching {
                android.provider.Settings.System.getInt(context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
            }.getOrDefault(0.5f)
            fun brightness() = host.attributes.screenBrightness.takeIf { it >= 0f } ?: system
            fun update(amount: Float) {
                host.attributes = host.attributes.apply { screenBrightness = amount }
                dialog.window?.let { it.attributes = it.attributes.apply { screenBrightness = amount } }
            }
            controls.addChannel("재생 화면 밝기", "picture-display", 2..100,
                { (brightness() * 100f + 0.5f).toInt() }, { "$it%" }) { update(it / 100f) }
            controls.addAction("시스템 기본값", "picture-display-reset", 1.4f) {
                update(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                showControls()
            }
        }
        controls.addAction("기기 화면 설정", "picture-display-settings", 1.5f) {
            try {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS))
            } catch (_: android.content.ActivityNotFoundException) {
                displaySettingsHint()
            } catch (_: SecurityException) {
                displaySettingsHint()
            }
        }
        controls.addAction("닫기", "picture-close") { dismiss() }
        finishPage()
    }

    private fun displaySettingsHint() {
        android.widget.Toast.makeText(context, "기기나 TV의 화면 설정을 직접 열어 주세요.",
            android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun showNoiseOptions() {
        val key = if (target.hdr) "picture-hdr-noise" else "picture-dark-noise"
        if (target.hdr) {
            beginPage("HDR 노이즈 감소", "잔노이즈와 색 잡음을 줄입니다. 세부 묘사가 흐려지면 단계를 낮춰 주세요.")
        } else {
            beginPage("어두운 화면 노이즈", "어두운 부분의 노이즈를 줄입니다. 세부 묘사가 흐려지거나 재생이 느려지면 끄세요. 보호된 영상에는 적용할 수 없습니다.")
        }
        pageBack = { showControls(key) }
        listOf("끔", "약하게", "강하게").forEachIndexed { level, label ->
            action((if (value.darkNoise == level) "✓ " else "") + label, "$key-$level") {
                apply(value.copy(darkNoise = level))
                showControls(key)
            }
        }
        finishPage("$key-${value.darkNoise}")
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
        if (dialog.isShowing && !dismissed && target == PictureEditTarget()) showControls("picture-library")
    }

    private fun apply(settings: PictureSettings) {
        value = settings.normalized()
        if (target.hdr) {
            if (value != hdrCurrent().hdrControls()) onHdrApply(value.hdrControls())
            return
        }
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
            addState(intArrayOf(android.R.attr.state_selected), GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(this@PictureSettingsDialog.colors.primary.copy(alpha = 0.14f).toArgb())
            })
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        view.backgroundTintList = null; view.stateListAnimator = null; view.elevation = 0f
    }

    private fun signed(value: Int) = if (value > 0) "+$value" else "$value"
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
}
