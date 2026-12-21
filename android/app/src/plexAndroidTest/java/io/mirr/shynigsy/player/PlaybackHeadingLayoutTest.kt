package io.mirr.shynigsy.player

import android.content.res.Configuration
import android.text.Layout
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mirr.shynigsy.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaybackHeadingLayoutTest {
    @Test fun aLongSeriesNameLeavesTheEpisodeVisibleOnTouchAndTv() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        val widths = listOf(560 to Configuration.UI_MODE_TYPE_NORMAL, 900 to Configuration.UI_MODE_TYPE_NORMAL,
            960 to Configuration.UI_MODE_TYPE_TELEVISION)
        for ((widthDp, mode) in widths) {
            val config = Configuration(base.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or mode
                fontScale = 1.3f
            }
            val context = ContextThemeWrapper(base.createConfigurationContext(config), R.style.Theme_ShyniFlix)
            val width = (widthDp * context.resources.displayMetrics.density).toInt()
            val height = width * 9 / 16
            lateinit var title: TextView
            lateinit var episode: TextView
            instrumentation.runOnMainSync {
                val controls = LayoutInflater.from(context).inflate(R.layout.shyniflix_controls, null)
                title = controls.findViewById(R.id.player_title)
                episode = controls.findViewById(R.id.player_episode)
                title.text = "매우 긴 시리즈 작품명 ".repeat(24)
                episode.text = "시즌 12 345화"
                episode.visibility = View.VISIBLE
                controls.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                controls.layout(0, 0, width, height)
            }
            assertTrue(title.width > 0 && requireNotNull(title.layout).getEllipsisCount(0) > 0)
            assertTrue(episode.width >= Layout.getDesiredWidth(episode.text, episode.paint).toInt())
            assertTrue(episode.right <= (episode.parent as View).width)
        }
    }
}
