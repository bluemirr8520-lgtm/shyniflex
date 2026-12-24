package io.mirr.shynigsy.player

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click as touchClick
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withTagValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.equalTo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Native dialog actions and remote navigation, using only isolated local preferences. */
@RunWith(AndroidJUnit4::class)
class ColorConsistencyDialogTest {
    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var helper: ColorConsistencyDialog
    private lateinit var preferences: SharedPreferences
    private lateinit var store: ColorConsistencyStore
    private var current = ColorConsistencySettings()
    private val applied = mutableListOf<ColorConsistencySettings>()
    private var reanalysisCount = 0
    private var status = "합성 맞춤 대기"
    private var originalTouchMode = true
    private var changedInputMode = false

    @Suppress("DEPRECATION")
    @Before fun launchIsolatedApplication() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue("Only isolated QA applications may open color fixtures", context.packageName in setOf(
            "io.mirr.shyniflex.spoilerqa", "io.mirr.shyniflex.renewed.spoilerqa",
            "io.mirr.shyniflex.plex.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        preferences = context.getSharedPreferences("color-consistency-dialog-fixture", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        store = ColorConsistencyStore(preferences)
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity {
            it.setTheme(io.mirr.shynigsy.R.style.Theme_ShyniFlix)
            originalTouchMode = it.window.decorView.isInTouchMode
        }
    }

    @Suppress("DEPRECATION")
    @After fun closeFixture() {
        try {
            if (::scenario.isInitialized) {
                scenario.onActivity { if (::helper.isInitialized) helper.dismiss() }
                scenario.close()
            }
        } finally {
            if (::preferences.isInitialized) preferences.edit().clear().commit()
            if (changedInputMode) InstrumentationRegistry.getInstrumentation().setInTouchMode(originalTouchMode)
        }
    }

    @Test fun mobileAutoAndDeviceChangesRemainIndependentAndSurviveReopening() {
        val device = DeviceColorCalibration(brightness = 2, saturation = -3, temperature = 4)
        current = ColorConsistencySettings(autoLevel = 2, deviceEnabled = true, device = device)
        show(television = false)
        scenario.onActivity { assertTrue(applied.isEmpty()) }
        tap("color-auto-0")
        scenario.onActivity {
            assertEquals(ColorConsistencySettings(0, true, device), current)
            assertFalse(view("color-reanalyze").isEnabled)
        }
        tap("color-device-open")
        tap("color-device-temperature")
        tap("color-device-temperature-plus")
        scenario.onActivity {
            assertEquals(0, current.autoLevel)
            assertEquals(device.copy(temperature = 5), current.device)
            assertEquals(current, store.read())
        }
        tap("color-device-back")
        tap("color-auto-1")
        scenario.onActivity {
            helper.dismiss()
            current = ColorConsistencyStore(preferences).read()
        }
        show(television = false)
        scenario.onActivity {
            assertEquals(1, current.autoLevel)
            assertEquals(device.copy(temperature = 5), current.device)
            assertEquals("✓ 약하게", (view("color-auto-1") as TextView).text.toString())
            assertEquals("기기 화면 맞춤 · 켬", (view("color-device-open") as TextView).text.toString())
        }
    }

    @Test fun deviceResetPreservesAutoAndReturnsReferenceGraysToNeutral() {
        current = ColorConsistencySettings(autoLevel = 2, deviceEnabled = true,
            device = DeviceColorCalibration(temperature = 20))
        show(television = false)
        tap("color-device-open")
        scenario.onActivity {
            val warm = referenceMidGray()
            assertTrue("The reference must display the device correction", Color.red(warm) > Color.blue(warm))
        }
        tap("color-device-reset")
        scenario.onActivity {
            assertEquals(ColorConsistencySettings(autoLevel = 2), current)
            assertEquals(current, store.read())
            assertFalse(view("color-device-brightness-plus").isEnabled)
            val neutral = referenceMidGray()
            assertEquals(Color.red(neutral), Color.green(neutral))
            assertEquals(Color.red(neutral), Color.blue(neutral))
            assertEquals(136, Color.red(neutral))
        }
    }

    @Test fun tvHorizontalAdjustmentKeepsRowAndDownLeavesItDuringStatusRefresh() {
        current = ColorConsistencySettings(autoLevel = 1, deviceEnabled = true)
        show()
        click("color-device-open")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        lateinit var brightness: View
        scenario.onActivity {
            brightness = view("color-device-brightness")
            assertTrue(brightness.hasFocus())
        }
        val window = helper.dialog.window
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        scenario.onActivity {
            assertEquals(1, current.device.brightness)
            assertEquals(1, current.autoLevel)
            assertSame(window, helper.dialog.window)
            assertSame(brightness, view("color-device-brightness"))
            assertTrue(brightness.hasFocus())
            status = "합성 맞춤 완료"
            helper.refreshStatus()
            assertEquals("합성 맞춤 완료", (view("color-status") as TextView).text.toString())
            assertSame(brightness, view("color-device-brightness"))
            assertTrue(brightness.hasFocus())
            assertEquals(1, applied.size)
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("color-device-contrast").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        scenario.onActivity { assertEquals(-1, current.device.contrast) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("color-device-saturation").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("color-device-temperature").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("color-device-tint").hasFocus()) }
        press(KeyEvent.KEYCODE_BACK)
        scenario.onActivity {
            assertEquals("색감 균일화", (view("color-page-title") as TextView).text.toString())
            assertTrue(view("color-device-open").hasFocus())
            assertEquals(2, applied.size)
        }
    }

    @Test fun openingConfirmAndFocusDoNotAccidentallyEnableAutoMatching() {
        val oldDown = SystemClock.uptimeMillis() - 100
        show()
        scenario.onActivity {
            assertTrue(view("color-auto-2").requestFocus())
            for ((action, repeat) in listOf(KeyEvent.ACTION_DOWN to 2, KeyEvent.ACTION_UP to 0)) {
                assertTrue(helper.dialog.dispatchKeyEvent(KeyEvent(oldDown, SystemClock.uptimeMillis(), action,
                    KeyEvent.KEYCODE_DPAD_CENTER, repeat, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)))
            }
            assertTrue(applied.isEmpty())
            assertEquals(ColorConsistencySettings(), current)
        }
        click("color-auto-2")
        scenario.onActivity {
            assertEquals(listOf(ColorConsistencySettings(autoLevel = 2)), applied)
            assertTrue(view("color-auto-2").hasFocus())
        }
    }

    @Test fun reanalysisRequiresAutoAndKeepsThePanelOpenWithoutChangingCalibration() {
        val device = DeviceColorCalibration(tint = 5)
        current = ColorConsistencySettings(deviceEnabled = true, device = device)
        show(television = false)
        scenario.onActivity {
            assertFalse(view("color-reanalyze").isEnabled)
            assertEquals(0, reanalysisCount)
        }
        tap("color-auto-1")
        tap("color-reanalyze")
        scenario.onActivity {
            assertEquals(1, reanalysisCount)
            assertTrue(helper.dialog.isShowing)
            assertEquals(0, helper.dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            assertEquals(0f, helper.dialog.window!!.attributes.dimAmount, 0f)
            assertEquals(ColorConsistencySettings(1, true, device), current)
            assertEquals(1, applied.size)
        }
    }

    @Test fun draggingTintPreviewsBeforeReleaseAndDoesNotTouchAutomaticMatching() {
        current = ColorConsistencySettings(autoLevel = 2, deviceEnabled = true)
        show(television = false)
        tap("color-device-open")
        tap("color-device-tint")
        scenario.onActivity {
            val bar = view("color-device-tint-slider") as SeekBar
            val start = SystemClock.uptimeMillis()
            val initial = referenceMidGray()
            fun move(action: Int, x: Float) {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    bar.width * x, bar.height / 2f, 0)
                try { assertTrue(bar.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            move(MotionEvent.ACTION_DOWN, .5f)
            move(MotionEvent.ACTION_MOVE, .8f)
            assertTrue(current.device.tint > 0)
            assertTrue(Color.green(referenceMidGray()) < Color.green(initial))
            move(MotionEvent.ACTION_MOVE, .2f)
            assertTrue(current.device.tint < 0)
            assertTrue(Color.green(referenceMidGray()) > Color.green(initial))
            move(MotionEvent.ACTION_UP, .2f)
            assertEquals(current, store.read())
            assertEquals(2, current.autoLevel)
            assertTrue(helper.dialog.isShowing)
        }
    }

    @Test fun hdrNeverShowsSdrSlidersAndOffersTheExistingMidtoneControl() {
        var opened = false
        scenario.onActivity {
            helper = ColorConsistencyDialog(it, false, { current }, { fail("Unexpected SDR edit") },
                onReanalyze = { fail("Unexpected analysis") },
                output = { PictureEditTarget(automatic = HdrMidtones.Profile(24)) },
                onOpenHdr = { opened = true })
            helper.show()
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("color-device-open"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("color-auto-1"))
        }
        click("color-hdr-open")
        assertTrue(opened)
    }

    private fun referenceMidGray(): Int {
        val chart = view("color-reference")
        assertTrue(chart.width > 0 && chart.height > 0)
        val bitmap = Bitmap.createBitmap(chart.width, chart.height, Bitmap.Config.ARGB_8888)
        return try {
            chart.draw(Canvas(bitmap))
            bitmap.getPixel((chart.width * 8.5f / 16).toInt(), (chart.height * .2f).toInt())
        } finally { bitmap.recycle() }
    }

    @Suppress("DEPRECATION")
    private fun show(television: Boolean = true) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!television)
        changedInputMode = true
        scenario.onActivity { activity ->
            store.write(current)
            helper = ColorConsistencyDialog(activity, television, { current }, { next ->
                current = next; applied += next; store.write(next)
            }, onReanalyze = { reanalysisCount++ }, statusNote = { status })
            helper.show()
        }
        idle()
        if (television) {
            val deadline = SystemClock.elapsedRealtime() + 4_000
            var ready = false
            while (SystemClock.elapsedRealtime() < deadline && !ready) {
                scenario.onActivity {
                    ready = helper.dialog.window!!.decorView.hasWindowFocus() &&
                        view("color-auto-${current.autoLevel}").hasFocus()
                }
                if (!ready) Thread.sleep(25)
            }
            assertTrue("The selected level must receive remote focus without applying", ready)
        }
    }

    private fun click(tag: String) {
        scenario.onActivity { assertTrue(view(tag).performClick()) }
        idle()
    }

    private fun tap(tag: String) {
        onView(withTagValue(equalTo<Any>(tag))).inRoot(isDialog()).perform(scrollTo(), touchClick())
        idle()
    }

    private fun press(key: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(key)
        idle()
    }

    private fun idle() = InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    private fun view(tag: String): View = requireNotNull(helper.dialog.window!!.decorView.findViewWithTag<View>(tag))
}
