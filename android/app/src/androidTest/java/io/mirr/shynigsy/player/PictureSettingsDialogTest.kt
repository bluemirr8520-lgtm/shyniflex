package io.mirr.shynigsy.player

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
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

/** Real dialog focus and persistence in the isolated QA app, without media or an account. */
@RunWith(AndroidJUnit4::class)
class PictureSettingsDialogTest {
    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var helper: PictureSettingsDialog
    private lateinit var preferences: SharedPreferences
    private lateinit var store: PictureSettingsStore
    private var current = PictureSettings()
    private val applied = mutableListOf<PictureSettings>()
    private var originalTouchMode = true
    private var changedInputMode = false

    @Test fun removedControlsAreAbsentOnTvAndMobile() {
        for (television in listOf(true, false)) {
            show(television)
            scenario.onActivity {
                val decor = helper.dialog.window!!.decorView
                assertNull(decor.findViewWithTag<View>("picture-red-tone"))
                assertNull(decor.findViewWithTag<View>("picture-reset"))
                assertNull(decor.findViewWithTag<View>("picture-hdr-style"))
                assertNull(decor.findViewWithTag<View>("picture-balanced"))
                assertNull(decor.findViewWithTag<View>("picture-shader-realtime"))
                assertNull(decor.findViewWithTag<View>("picture-realtime-shader"))
                assertNull(decor.findViewWithTag<View>("picture-selected-preset"))
                assertNull(decor.findViewWithTag<View>("picture-presets"))
                assertNull(decor.findViewWithTag<View>("picture-save-current"))
                assertNull(decor.findViewWithTag<View>("hdr-enable"))
                assertNotNull(decor.findViewWithTag<View>("picture-optimized-default"))
                helper.dismiss()
            }
        }
    }

    @Test fun touchAdjustmentsPersistIndependentSharpnessAndContrast() {
        show(television = false)
        tap("picture-contrast")
        tap("picture-contrast-minus")
        tap("picture-sharpness")
        tap("picture-sharpness-plus")
        val look = PictureSettings(contrast = -1, sharpness = 1)
        scenario.onActivity {
            assertEquals(look, current)
            assertEquals(look, store.readCurrent())
            assertTrue(view("picture-contrast").contentDescription.toString().startsWith("명암"))
        }
        scenario.onActivity {
            helper.dismiss()
            current = PictureSettingsStore(preferences).readCurrent()
        }
        show(television = false)
        scenario.onActivity { assertEquals(look, current) }
        click("picture-optimized-default")
        scenario.onActivity { assertEquals(PictureSettings(), store.readCurrent()) }
    }

    @Test fun undimmedTouchTrackPreviewsBeforeTheFingerLifts() {
        show(television = false)
        scenario.onActivity {
            val window = helper.dialog.window!!
            assertEquals(0f, window.attributes.dimAmount, 0f)
            assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val bar = view("picture-brightness-slider") as SeekBar
            val start = SystemClock.uptimeMillis()
            fun send(action: Int, fraction: Float) {
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    bar.width * fraction, bar.height / 2f, 0)
                try { assertTrue(bar.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, .50f)
            send(MotionEvent.ACTION_MOVE, .85f)
            assertTrue("drag must preview before UP", current.brightness > 0)
            send(MotionEvent.ACTION_MOVE, .15f)
            assertTrue(current.brightness < 0)
            send(MotionEvent.ACTION_UP, .15f)
            assertTrue(helper.dialog.isShowing)
            assertEquals(current, store.readCurrent())
            assertEquals(0, current.contrast)
        }
    }

    @Test fun hdrSlidersApplyAndResetWithoutSdrOrMidtoneWrites() {
        var hdr = PictureSettings()
        scenario.onActivity {
            helper = PictureSettingsDialog(it, false, { current }, { fail("SDR") },
                output = { PictureEditTarget(hdr = true) }, hdrCurrent = { hdr },
                onHdrApply = { value -> hdr = value }, onHdrChange = { fail("midtone") })
            helper.show()
        }
        for (name in listOf("brightness", "contrast", "saturation", "sharpness")) {
            click("picture-hdr-$name")
            click("picture-hdr-$name-plus")
        }
        assertEquals(PictureSettings(1, 1, 1, sharpness = 1), hdr)
        for (level in listOf(1, 0, 2)) {
            click("picture-hdr-noise")
            click("picture-hdr-noise-$level")
            assertEquals(PictureSettings(1, 1, 1, sharpness = 1, darkNoise = level), hdr)
        }
        click("picture-hdr-reset")
        assertTrue(hdr.isNeutral)
    }

    @Test fun hdrNoiseOnTvRestoresButtonFocusWithoutChangingMidtones() {
        var hdr = PictureSettings()
        scenario.onActivity {
            helper = PictureSettingsDialog(it, true, { current }, { fail("SDR") },
                output = { PictureEditTarget(HdrMidtones.Profile(24)) }, hdrCurrent = { hdr },
                onHdrApply = { value -> hdr = value }, onHdrChange = { fail("midtone") })
            helper.show()
        }
        click("picture-hdr-noise")
        click("picture-hdr-noise-1")
        assertEquals(1, hdr.darkNoise)
        scenario.onActivity { assertTrue(view("picture-hdr-noise").hasFocus()) }
    }

    @Test fun restrictedOutputOnlyAdjustsTheWindow() {
        scenario.onActivity {
            it.window.attributes = it.window.attributes.apply { screenBrightness = 0.5f }
            helper = PictureSettingsDialog(it, true, { current }, { fail("SDR") },
                output = { PictureEditTarget(displayOnly = true) }, onHdrApply = { fail("HDR") })
            helper.show()
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-hdr-sharpness"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-hdr-noise"))
        }
        click("picture-display-plus")
        scenario.onActivity { assertEquals(0.51f, it.window.attributes.screenBrightness, 0.01f) }
        click("picture-display-reset")
        scenario.onActivity { assertEquals(-1f, it.window.attributes.screenBrightness, 0.001f) }
    }

    @Test fun hdrControlsKeepSdrSeparateAndFollowOutputChanges() {
        var target = PictureEditTarget(HdrMidtones.Profile(24))
        var overridePercent: Int? = null
        scenario.onActivity { activity ->
            helper = PictureSettingsDialog(activity, false, { current }, { fail("unexpected SDR edit") },
                output = { target }, hdrAmount = { overridePercent }, onHdrChange = { overridePercent = it })
            helper.show()
        }
        awaitTouchWindow()
        scenario.onActivity {
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-brightness"))
            assertEquals(24, (view("picture-hdr-midtone-slider") as SeekBar).progress)
        }
        click("picture-hdr-midtone-plus")
        assertEquals(25, overridePercent)
        click("picture-hdr-auto")
        assertNull(overridePercent)
        scenario.onActivity {
            assertEquals(24, (view("picture-hdr-midtone-slider") as SeekBar).progress)
            target = PictureEditTarget(unavailable = "직접 출력")
            helper.refreshOutput()
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-hdr-midtone"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-brightness"))
            assertNotNull(view("picture-close"))
        }
    }

    @Test fun retiredShaderReopensOffWithManualOptionsIntact() {
        val expected = PictureSettings(6, 3, -2, darkNoise = 1)
        store.writeCurrent(expected)
        val legacy = org.json.JSONObject(encodePictureSettings(expected))
            .put("libraryShaderId", "plezy/nvscaler").put("shaderRealtime", false)
        preferences.edit().putString("picture_settings_v1", legacy.toString()).apply()
        current = PictureSettingsStore(preferences).readCurrent()
        assertEquals(expected, current)
        show(television = false)
        scenario.onActivity {
            assertEquals("셰이더 · 끔", (view("picture-library") as TextView).text.toString())
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-shader-realtime"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-realtime-shader"))
            assertTrue(applied.isEmpty())
        }
    }

    @Test fun optimizedDefaultRequiresExplicitAction() {
        current = PictureSettings(20, -3, 10, libraryShaderId = "plezy/quality_detail", redTone = -8, darkNoise = 2)
        val original = current
        store.writeCurrent(current)
        show()
        scenario.onActivity {
            assertEquals(original, current)
            assertTrue(applied.isEmpty())
        }
        click("picture-optimized-default")
        scenario.onActivity {
            assertEquals(PictureSettings(), current)
            assertEquals(defaultAndroidPicture, store.readCurrent())
            assertTrue(view("picture-optimized-default").hasFocus())
        }
    }

    @Before fun launchIsolatedApplication() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue("Only an isolated QA application may show picture fixtures", context.packageName in setOf(
            "io.mirr.shyniflex.spoilerqa", "io.mirr.shyniflex.renewed.spoilerqa",
            "io.mirr.shyniflex.plex.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        preferences = context.getSharedPreferences("picture-dialog-fixture", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        store = PictureSettingsStore(preferences)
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

    @Test fun remoteAdjustmentsPreserveFocusAndSupportNoteWhileDownNavigates() {
        show()
        val originalWindow = helper.dialog.window
        assertEquals(Gravity.BOTTOM, originalWindow!!.attributes.gravity)
        assertEquals(0f, originalWindow.attributes.dimAmount, 0f)
        val originalRow = onMainView("picture-brightness")
        scenario.onActivity {
            assertNull(originalWindow!!.decorView.findViewWithTag<View>("picture-red-tone"))
            assertNull(originalWindow.decorView.findViewWithTag<View>("picture-reset"))
            assertNull(originalWindow.decorView.findViewWithTag<View>("picture-hdr-style"))
            assertNull(originalWindow.decorView.findViewWithTag<View>("picture-balanced"))
        }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        scenario.onActivity {
            assertEquals(PictureSettings(1, 0, 0), current)
            assertEquals(current, store.readCurrent())
            assertSame(originalWindow, helper.dialog.window)
            assertSame(originalRow, view("picture-brightness"))
            assertTrue(originalRow.hasFocus())
            assertEquals("적용 값 1", (view("picture-support-note") as TextView).text.toString())
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-contrast").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        scenario.onActivity { assertEquals(PictureSettings(1, -1, 0), current) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-saturation").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-sharpness").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        scenario.onActivity {
            assertEquals(PictureSettings(1, -1, 0, sharpness = 1), store.readCurrent())
            assertTrue(view("picture-sharpness").hasFocus())
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-library").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-dark-noise").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-optimized-default").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-close").hasFocus()) }
    }

    @Test fun darkNoiseSelectionPreservesTheExistingShaderAndCanBeTurnedOff() {
        current = PictureSettings(libraryShaderId = "plezy/quality_detail")
        show()
        click("picture-dark-noise")
        click("picture-dark-noise-1")
        scenario.onActivity {
            assertEquals("plezy/quality_detail", current.libraryShaderId)
            assertEquals(1, store.readCurrent().darkNoise)
        }
        click("picture-dark-noise")
        click("picture-dark-noise-0")
        scenario.onActivity { assertEquals(PictureSettings(libraryShaderId = "plezy/quality_detail"), current) }
    }

    @Test fun browsingTheLibraryAppliesOnlyTheConfirmedSelection() {
        show()
        click("picture-library")
        val id = "plezy/quality_detail"
        scenario.onActivity {
            assertTrue(applied.isEmpty())
            val labels = arrayListOf<View>()
            for (family in listOf("Anime4K", "ArtCNN", "NVScaler")) {
                helper.dialog.window!!.decorView.findViewsWithText(labels, family, View.FIND_VIEWS_WITH_TEXT)
                assertTrue("$family must be absent from the library menu", labels.isEmpty())
            }
        }
        click(id)
        scenario.onActivity {
            assertEquals(id, store.readCurrent().libraryShaderId)
            assertTrue(view(id).hasFocus())
            val lines = (view(id) as TextView).text.lines()
            assertEquals("✓ 윤곽 선명도", lines.first())
            assertTrue(lines[1].contains("윤곽"))
            assertEquals("셰이더", (view("picture-page-title") as TextView).text.toString())
        }
        click("shader-off")
        scenario.onActivity { assertNull(store.readCurrent().libraryShaderId) }
    }

    @Test fun touchscreenSelectsShadersAndRestoresTheSavedSelection() {
        val baseline = PictureSettings(brightness = 5, saturation = 8)
        val upscale = "plezy/quality_upscale"
        val deband = "plezy/quality_deband"
        assertEquals(defaultAndroidPicture, store.readCurrent())
        current = baseline
        store.writeCurrent(baseline)
        show(television = false)
        scenario.onActivity {
            assertTrue(helper.dialog.window!!.decorView.isInTouchMode)
            assertEquals(Gravity.BOTTOM, helper.dialog.window!!.attributes.gravity)
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-red-tone"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-reset"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-balanced"))
        }

        tap("picture-library")
        scenario.onActivity { assertTrue(applied.isEmpty()) }
        tap(upscale)
        scenario.onActivity { assertEquals(listOf(baseline.copy(libraryShaderId = upscale)), applied) }
        tap(deband)
        scenario.onActivity {
            assertEquals(baseline.copy(libraryShaderId = deband), store.readCurrent())
            helper.dismiss()
            current = PictureSettingsStore(preferences).readCurrent()
        }

        show(television = false)
        tap("picture-library")
        scenario.onActivity {
            assertTrue((view(deband) as TextView).text.startsWith("✓"))
            assertEquals(2, applied.size)
        }
        tap("shader-off")
        scenario.onActivity {
            assertEquals(baseline, current)
            assertEquals(baseline, PictureSettingsStore(preferences).readCurrent())
            assertEquals(3, applied.size)
        }
    }

    @Test fun staleOpeningConfirmAndShaderFocusNeverApplyAnImageChange() {
        val oldDown = SystemClock.uptimeMillis() - 100
        show()
        click("picture-library")
        val shader = "plezy/quality_detail"
        scenario.onActivity {
            assertTrue(view(shader).requestFocus())
            for ((action, repeat) in listOf(KeyEvent.ACTION_DOWN to 2, KeyEvent.ACTION_UP to 0)) {
                assertTrue(helper.dialog.dispatchKeyEvent(KeyEvent(oldDown, SystemClock.uptimeMillis(), action,
                    KeyEvent.KEYCODE_DPAD_CENTER, repeat, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)))
            }
            assertTrue(applied.isEmpty())
            assertTrue(helper.dialog.isShowing)
        }
        click(shader)
        scenario.onActivity { assertEquals(listOf(PictureSettings(libraryShaderId = shader)), applied) }
    }

    @Suppress("DEPRECATION")
    private fun show(television: Boolean = true) {
        // A phone consumes the first DPAD event when leaving touch mode. Set the input mode
        // before showing each fixture so remote and touchscreen tests exercise their normal paths.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!television)
        changedInputMode = true
        scenario.onActivity { activity ->
            helper = PictureSettingsDialog(activity, television, { current }, { value ->
                current = value; applied += value; store.writeCurrent(value)
            }, supportNote = { "적용 값 ${current.brightness}" })
            helper.show()
        }
        idle()
        if (television) awaitInitialRemoteFocus() else awaitTouchWindow()
    }

    private fun awaitTouchWindow() {
        val deadline = SystemClock.elapsedRealtime() + 4_000
        var ready = false
        while (!ready && SystemClock.elapsedRealtime() < deadline) {
            scenario.onActivity {
                val decor = helper.dialog.window!!.decorView
                ready = helper.dialog.isShowing && decor.hasWindowFocus() &&
                    decor.width > 0 && decor.height > 0 && !decor.isLayoutRequested
            }
            if (!ready) Thread.sleep(25)
        }
        assertTrue("The mobile dialog must own focus and have a layout before touch injection", ready)
        // IdleSync does not wait for WindowManager's opening animation; its moving
        // surface can otherwise receive a tap at the pre-animation coordinates.
        Thread.sleep(300)
        idle()
    }

    private fun awaitInitialRemoteFocus() {
        val deadline = SystemClock.elapsedRealtime() + 4_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity {
                val decor = helper.dialog.window!!.decorView
                ready = helper.dialog.isShowing && decor.hasWindowFocus() && !decor.isInTouchMode &&
                    view("picture-brightness").hasFocus()
            }
            if (ready) return
            Thread.sleep(25)
        }
        scenario.onActivity {
            val decor = helper.dialog.window!!.decorView
            assertFalse("The TV fixture must enter remote input mode before dispatching keys", decor.isInTouchMode)
            assertTrue("The actual dialog window must own input focus", decor.hasWindowFocus())
            assertTrue("The production dialog must focus brightness without a synthetic key or forced focus",
                view("picture-brightness").hasFocus())
        }
    }

    private fun click(tag: String) {
        scenario.onActivity { assertTrue(view(tag).performClick()) }
        idle()
    }

    private fun tap(tag: String) {
        onView(withTagValue(equalTo<Any>(tag))).inRoot(isDialog()).perform(scrollTo())
        idle()
        Thread.sleep(100)
        idle()
        onView(withTagValue(equalTo<Any>(tag))).inRoot(isDialog()).perform(touchClick())
        idle()
    }

    private fun press(key: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(key)
        idle()
    }

    private fun idle() = InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    private fun view(tag: String): View = requireNotNull(helper.dialog.window!!.decorView.findViewWithTag<View>(tag))
    private fun onMainView(tag: String): View {
        var result: View? = null
        scenario.onActivity { result = view(tag) }
        return requireNotNull(result)
    }
}
