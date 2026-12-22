package io.mirr.shynigsy.player

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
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
    private lateinit var store: PicturePresetStore
    private var current = PictureSettings()
    private val applied = mutableListOf<PictureSettings>()
    private var originalTouchMode = true
    private var changedInputMode = false

    @Test fun touchAdjustmentsAndCustomPresetsRestoreIndependentSharpnessAndContrast() {
        show(television = false)
        tap("picture-contrast-minus")
        tap("picture-sharpness-plus")
        val look = PictureSettings(contrast = -1, sharpness = 1)
        scenario.onActivity {
            assertEquals(look, current)
            assertEquals(look, store.readCurrent())
            assertTrue(view("picture-contrast").contentDescription.toString().startsWith("명암"))
        }
        click("picture-save-current")
        click("picture-name-save")
        val saved = store.list().single()
        scenario.onActivity {
            val label = (view("picture-custom-${saved.id}") as TextView).text.toString()
            assertTrue(label.contains("명암 -1"))
            assertTrue(label.contains("선명도 1"))
            assertEquals(saved, store.currentPreset())
        }
        click("picture-lg-lg_vivid")
        scenario.onActivity { assertEquals(18, current.sharpness) }
        click("picture-presets")
        click("picture-custom-${saved.id}")
        click("picture-apply")
        scenario.onActivity { assertEquals(look, current) }
        click("picture-optimized-default")
        scenario.onActivity { assertEquals(PictureSettings(), store.readCurrent()) }
    }

    @Test fun retiredShaderReopensOffWithTheSelectedPresetAndManualOptionsIntact() {
        val expected = PictureSettings(6, 3, -2, darkNoise = 1)
        val preset = store.save("유지할 색상", expected)
        store.writeCurrent(expected)
        assertTrue(store.selectAppliedPreset(preset.id, expected))
        val legacy = org.json.JSONObject(encodePictureSettings(expected))
            .put("libraryShaderId", "plezy/nvscaler").put("shaderRealtime", false)
        preferences.edit().putString("picture_settings_v1", legacy.toString()).apply()
        current = PicturePresetStore(preferences).readCurrent()
        assertEquals(expected, current)
        assertEquals(preset, store.currentPreset())
        show(television = false)
        scenario.onActivity {
            assertEquals("셰이더 · 끔", (view("picture-library") as TextView).text.toString())
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-shader-realtime"))
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-realtime-shader"))
            assertTrue(applied.isEmpty())
        }
    }

    @Test fun optimizedDefaultAndOriginalResetRequireExplicitActionsAndKeepSavedPresets() {
        current = PictureSettings(20, -3, 10, libraryShaderId = "plezy/quality_detail", redTone = -8, darkNoise = 2)
        val original = current
        val saved = store.save("사용자 설정", current)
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
            assertEquals(listOf(saved), store.list())
            assertTrue(view("picture-optimized-default").hasFocus())
        }
    }

    @Test fun applyingSavedCustomLookRestoresItAfterDialogReopen() {
        val saved = store.save("사용자 설정", PictureSettings(3, 4, -2, libraryShaderId = "plezy/quality_detail", darkNoise = 2))
        show()
        click("picture-presets")
        click("picture-custom-${saved.id}")
        click("picture-apply")
        scenario.onActivity {
            assertEquals(saved.settings, current)
            assertEquals(saved, store.currentPreset())
            helper.dismiss()
            current = PicturePresetStore(preferences).readCurrent()
        }
        show()
        scenario.onActivity {
            assertEquals(saved.settings, current)
            assertEquals("현재 프리셋 · ${saved.name}", (view("picture-selected-preset") as TextView).text.toString())
            assertEquals(saved, PicturePresetStore(preferences).currentPreset())
        }
    }

    @Suppress("DEPRECATION")
    @Before fun launchIsolatedApplication() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue("Only an isolated QA application may show picture fixtures", context.packageName in setOf(
            "io.mirr.shyniflex.spoilerqa", "io.mirr.shyniflex.renewed.spoilerqa",
            "io.mirr.shyniflex.plex.spoilerqa", "io.mirr.shyniflex.plex.renewed.spoilerqa"))
        preferences = context.getSharedPreferences("picture-dialog-fixture", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        store = PicturePresetStore(preferences)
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
        scenario.onActivity { assertTrue(view("picture-presets").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-save-current").hasFocus()) }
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

    @Test fun touchscreenSelectsPlezyPresetsAndRestoresTheSavedSelection() {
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
            current = PicturePresetStore(preferences).readCurrent()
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
            assertEquals(baseline, PicturePresetStore(preferences).readCurrent())
            assertEquals(3, applied.size)
        }
    }

    @Test fun colorPresetsPreserveTheSelectedPlezyShader() {
        current = PictureSettings(libraryShaderId = "plezy/quality_detail")
        show()
        click("picture-presets")
        click("picture-lg-lg_vivid")
        scenario.onActivity {
            val vivid = lgInspiredPicturePresets().single { it.id == "lg_vivid" }
            assertEquals(vivid.settings.copy(libraryShaderId = "plezy/quality_detail"), current)
            assertEquals(vivid, store.currentPreset())
        }
        scenario.onActivity { assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-reset")) }
    }

    @Test fun staleOpeningConfirmAndPresetFocusNeverApplyAnImageChange() {
        val oldDown = SystemClock.uptimeMillis() - 100
        show()
        click("picture-presets")
        val first = visibleBuiltInPicturePresets()[1]
        scenario.onActivity {
            assertTrue(view("picture-builtin-${first.id}").requestFocus())
            for ((action, repeat) in listOf(KeyEvent.ACTION_DOWN to 2, KeyEvent.ACTION_UP to 0)) {
                assertTrue(helper.dialog.dispatchKeyEvent(KeyEvent(oldDown, SystemClock.uptimeMillis(), action,
                    KeyEvent.KEYCODE_DPAD_CENTER, repeat, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD)))
            }
            assertTrue(applied.isEmpty())
            assertTrue(helper.dialog.isShowing)
        }
        click("picture-builtin-${first.id}")
        scenario.onActivity { assertEquals(listOf(first.settings), applied) }
    }

    @Test fun visibleModesKeepTheirNamesAndRelatedLegacyModesAreHidden() {
        val saved = store.save("보관할 프리셋", PictureSettings(9, 3, -8))
        show()
        click("picture-presets")
        scenario.onActivity {
            for (tag in listOf("picture-page-title", "picture-lg-section", "picture-lg-note")) {
                assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>(tag))
            }
            for (tag in listOf("picture-builtin-builtin_bright", "picture-builtin-builtin_cinema",
                "picture-builtin-builtin_vivid", "picture-lg-lg_standard")) {
                assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>(tag))
            }
            assertTrue(view("picture-lg-lg_game").requestFocus())
            assertTrue(applied.isEmpty())
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity {
            assertTrue(view("picture-lg-lg_bright_room").hasFocus())
            assertTrue(applied.isEmpty())
        }
        for (preset in visibleLgInspiredPicturePresets()) {
            click("picture-lg-${preset.id}")
            scenario.onActivity {
                assertEquals(preset.settings, current)
                assertEquals(preset, PicturePresetStore(preferences).currentPreset())
                assertEquals("현재 프리셋 · ${preset.name}", (view("picture-selected-preset") as TextView).text.toString())
            }
            click("picture-presets")
        }
        click("picture-back")
        scenario.onActivity { helper.dismiss() }
        show()
        scenario.onActivity {
            assertEquals("현재 프리셋 · 필름메이커", (view("picture-selected-preset") as TextView).text.toString())
            assertEquals(listOf(saved), store.list())
        }
        click("picture-presets")
        click("picture-builtin-builtin_original")
        scenario.onActivity {
            assertEquals(PictureSettings(), current)
            assertEquals("builtin_original", store.currentPreset()?.id)
            assertEquals("현재 프리셋 · 원본", (view("picture-selected-preset") as TextView).text.toString())
            assertEquals(listOf(saved), store.list())
        }
    }

    @Test fun adjustingAnAppliedLgModeChangesTheNameToCustomWithoutChangingSavedPresets() {
        show()
        click("picture-presets")
        click("picture-lg-lg_vivid")
        scenario.onActivity { assertTrue(view("picture-brightness").requestFocus()) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        scenario.onActivity {
            assertEquals(lgInspiredPicturePresets().first { it.id == "lg_vivid" }.settings.copy(brightness = 4), current)
            assertNull(store.currentPreset())
            assertEquals("현재 프리셋 · 사용자 조절", (view("picture-selected-preset") as TextView).text.toString())
        }
    }

    @Test fun invalidAndDuplicateNamesKeepTheEditorAndNeverOverwriteTheExistingPreset() {
        val existing = store.save("기존 설정", PictureSettings(8, 9, 10))
        current = PictureSettings(3, 4, 5)
        show()
        click("picture-save-current")
        val originalWindow = helper.dialog.window
        val editor = onMainView("picture-preset-name") as EditText
        scenario.onActivity {
            assertEquals(0, helper.dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            editor.setText(" ")
        }
        click("picture-name-save")
        scenario.onActivity {
            assertSame(editor, view("picture-preset-name"))
            assertSame(originalWindow, helper.dialog.window)
            assertEquals(View.VISIBLE, view("picture-error").visibility)
            editor.setText("기존 설정")
        }
        click("picture-name-save")
        scenario.onActivity {
            assertSame(editor, view("picture-preset-name"))
            assertEquals(listOf(existing), store.list())
            editor.setText("새 설정")
        }
        click("picture-name-save")
        scenario.onActivity {
            assertEquals(listOf("기존 설정", "새 설정"), store.list().map { it.name })
            assertEquals(current, store.list().last().settings)
            assertEquals(listOf(existing, store.list().last()), PicturePresetStore(preferences).list())
            assertTrue(applied.isEmpty())
        }
    }

    @Test fun savedPresetActionsRequireExplicitConfirmationAndDismissNeverSavesTypedText() {
        val saved = store.save("내 영상", PictureSettings(7, 8, 9))
        current = PictureSettings(1, 2, 3)
        show()
        click("picture-presets")
        click("picture-custom-${saved.id}")
        scenario.onActivity { assertTrue(applied.isEmpty()) }
        click("picture-overwrite")
        click("picture-cancel")
        scenario.onActivity { assertEquals(saved, store.list().single()) }
        click("picture-custom-${saved.id}")
        click("picture-overwrite")
        click("picture-confirm")
        scenario.onActivity { assertEquals(current, store.list().single().settings) }
        click("picture-custom-${saved.id}")
        click("picture-delete")
        click("picture-cancel")
        scenario.onActivity { assertEquals(1, store.list().size) }
        click("picture-custom-${saved.id}")
        click("picture-delete")
        click("picture-confirm")
        scenario.onActivity { assertTrue(store.list().isEmpty()) }
        click("picture-save-current")
        scenario.onActivity {
            (view("picture-preset-name") as EditText).setText("저장하지 않을 이름")
            helper.dismiss()
            assertFalse(helper.dialog.isShowing)
            assertTrue(store.list().isEmpty())
        }
    }

    @Test fun hdrRemoteCanAdjustFullRangeAndDisableWithoutLosingChanges() {
        current = PictureSettings(brightness = 20)
        show(hdr = true)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(21, current.brightness)
        press(KeyEvent.KEYCODE_DPAD_UP)
        scenario.onActivity { assertTrue(view("hdr-enable").hasFocus()) }
        click("hdr-enable")
        scenario.onActivity {
            assertNull(helper.dialog.window!!.decorView.findViewWithTag<View>("picture-brightness"))
            assertEquals(21, store.readCurrent().brightness)
        }
        click("hdr-enable")
        scenario.onActivity { assertTrue(view("picture-brightness").hasFocus()) }
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(PictureSettings(brightness = 21, sharpness = 1), store.readCurrent())
    }

    @Test fun hdrTouchPresetsLeaveHdrShaderAndNoiseAlone() {
        show(television = false, hdr = true)
        tap("picture-sharpness-plus")
        assertEquals(1, current.sharpness)
        click("picture-dark-noise")
        click("picture-dark-noise-1")
        click("picture-library")
        click("plezy/quality_detail")
        scenario.onActivity {
            assertFalse((view("plezy/quality_detail") as TextView).text.contains("SDR"))
        }
        click("shader-back")
        click("picture-presets")
        click("picture-lg-lg_vivid")
        assertEquals(18, current.sharpness)
        assertEquals(1, current.darkNoise)
        assertEquals("plezy/quality_detail", current.libraryShaderId)
        click("picture-optimized-default")
        assertEquals(PictureSettings(), store.readCurrent())
    }

    @Suppress("DEPRECATION")
    private fun show(television: Boolean = true, hdr: Boolean = false) {
        // A phone consumes the first DPAD event when leaving touch mode. Set the input mode
        // before showing each fixture so remote and touchscreen tests exercise their normal paths.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!television)
        changedInputMode = true
        scenario.onActivity { activity ->
            var enabled = true
            helper = PictureSettingsDialog(activity, television, store, { current }, { value ->
                current = value; applied += value; store.writeCurrent(value)
            }, supportNote = { "적용 값 ${current.brightness}" },
                hdrEnabled = if (hdr) ({ enabled }) else null, onHdrEnabledChange = { enabled = it })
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
