package io.mirr.shynigsy.player

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb

/** Never present SDR controls on an HDR or secure surface. */
internal data class PictureEditTarget(
    val automatic: HdrMidtones.Profile? = null,
    val unavailable: String? = null,
    val hdr: Boolean = automatic != null,
    val displayOnly: Boolean = false,
)

/** The track stays in place while dragging. Only its neighbours fade, never the video surface. */
internal class PictureLiveControls(
    context: Context,
    private val television: Boolean,
    private val colors: ColorScheme,
    private val focusRows: MutableList<View>,
    private val makeButton: (String, String, () -> Unit) -> Button,
) : LinearLayout(context) {
    private val tabs = strip()
    private val sliders = FrameLayout(context)
    private val actions = strip()
    private val restore = Runnable { showChrome(true) }
    var support: View? = null
    private var selected = 0
    private var dragging = false
    private val secondary = colors.onSurfaceVariant.toArgb()
    private val accent = colors.primary.toArgb()

    init {
        orientation = VERTICAL
        tag = "picture-live-controls"
        addView(tabs, LayoutParams(-1, -2))
        addView(sliders, LayoutParams(-1, -2))
        addView(actions, LayoutParams(-1, -2))
    }

    private fun strip() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = panel()
    }

    private fun panel() = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(this@PictureLiveControls.colors.surface.copy(alpha = 0.94f).toArgb())
    }

    private fun showChrome(visible: Boolean) {
        removeCallbacks(restore)
        val opacity = if (visible) 1f else 0f
        tabs.alpha = opacity
        actions.alpha = opacity
        support?.alpha = opacity
        if (!visible && !dragging) postDelayed(restore, 650L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(restore)
        super.onDetachedFromWindow()
    }

    private fun select(index: Int) {
        selected = index
        showChrome(true)
        for (i in 0 until tabs.childCount) {
            val tab = tabs.getChildAt(i) as Button
            tab.isSelected = i == index
            tab.setTextColor(if (i == index) accent else secondary)
            sliders.getChildAt(i).visibility = if (i == index) VISIBLE else GONE
        }
    }

    private fun navigate(view: View, key: Int, event: KeyEvent): Boolean {
        val delta = when (key) {
            KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            KeyEvent.KEYCODE_DPAD_LEFT -> if (view.parent === actions) -1 else return false
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (view.parent === actions) 1 else return false
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            showChrome(true)
            focusRows.getOrNull(focusRows.indexOf(view) + delta)?.requestFocus()
        }
        return true
    }

    fun addAction(label: String, key: String, weight: Float = 1f, click: () -> Unit): Button {
        val button = makeButton(label, key, click).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            textSize = if (television) 14f else 13f
            if (television) {
                setOnKeyListener(::navigate)
                setOnFocusChangeListener { _, focused -> if (focused) showChrome(true) }
            }
        }
        actions.addView(button, LayoutParams(0, dp(48), weight))
        focusRows.add(button)
        return button
    }

    /** Keep the same view and SeekBar during all increments, including key repeats. */
    fun addChannel(label: String, key: String, range: IntRange, read: () -> Int,
                   format: (Int) -> String, enabled: Boolean = true, trackLabel: String = label,
                   change: (Int) -> Unit) {
        val index = tabs.childCount
        val row = strip().apply { setPadding(dp(8), 0, dp(4), 0) }
        val value = TextView(context).apply {
            tag = "$key-value"
            setTextColor(accent)
            textSize = 15f
            gravity = Gravity.CENTER
            setSingleLine()
        }
        val slider = SeekBar(context).apply {
            tag = "$key-slider"
            isEnabled = enabled
            max = range.last - range.first
            isFocusable = false
            contentDescription = trackLabel
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(colors.outlineVariant.toArgb())
            thumbTintList = ColorStateList.valueOf(accent)
        }
        val tab = makeButton(label, key) { select(index) }.apply {
            isEnabled = enabled
            isFocusable = enabled
            textSize = if (television) 15f else 14f
            setSingleLine()
            if (television) setOnFocusChangeListener { _, focused -> if (focused) select(index) }
        }
        fun render() {
            val amount = read().coerceIn(range)
            val display = format(amount)
            value.text = display
            tab.contentDescription = "$trackLabel, $display" + if (television) ", 좌우로 조절" else ""
            val offset = amount - range.first
            if (slider.progress != offset) slider.progress = offset
        }
        fun update(amount: Int) {
            if (!enabled) return
            val clamped = amount.coerceIn(range)
            if (read() != clamped) change(clamped)
            render()
        }
        fun step(delta: Int) = update(read() + delta)
        if (television) {
            tab.setOnKeyListener { view, code, event ->
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        step(if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
                        showChrome(false)
                    }
                    true
                } else navigate(view, code, event)
            }
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) update(range.first + progress)
            }
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                showChrome(false)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                showChrome(true)
            }
        })
        fun stepButton(caption: String, suffix: String, delta: Int) =
            makeButton(caption, "$key-$suffix") { step(delta) }.apply {
                isEnabled = enabled
                isFocusable = enabled && !television
                textSize = 21f
                contentDescription = "$label " + if (delta < 0) "낮추기" else "높이기"
            }
        row.addView(TextView(context).apply {
            text = trackLabel
            textSize = if (television) 15f else if (trackLabel == label) 13f else 12f
            setTextColor(colors.onSurface.toArgb())
            gravity = Gravity.CENTER
        }, LayoutParams(-2, -2))
        row.addView(value, LayoutParams(dp(46), -2))
        row.addView(stepButton("−", "minus", -1), LayoutParams(dp(44), dp(48)))
        row.addView(slider, LayoutParams(0, dp(48), 1f))
        row.addView(stepButton("+", "plus", 1), LayoutParams(dp(44), dp(48)))
        tabs.addView(tab, LayoutParams(0, dp(48), 1f))
        sliders.addView(row, FrameLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(3)
            bottomMargin = dp(3)
        })
        if (enabled) focusRows.add(tab) else {
            tab.alpha = .5f
            row.alpha = .5f
        }
        render()
        select(selected)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
