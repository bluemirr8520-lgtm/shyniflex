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
import androidx.appcompat.widget.SwitchCompat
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
        val expected = PictureSettings(6, 3, -2, darkNoise = 1, shaderRealtime = false)
        val preset = store.save("유지할 색상", expected)
        store.writeCurrent(expected)
        assertTrue(store.selectAppliedPreset(preset.id, expected))
        val legacy = org.json.JSONObject(encodePictureSettings(expected))
            .put("libraryShaderId", "plezy/artcnn_c4f16_ds")
        preferences.edit().putString("picture_settings_v1", legacy.toString())
            .putBoolean("picture_smooth_playback_migrated_v1", true).apply()
        current = PicturePresetStore(preferences).readCurrent()
        assertEquals(expected, current)
        assertEquals(preset, store.currentPreset())
        show(television = false)
        scenario.onActivity {
            assertEquals("셰이더 · 끔", (view("picture-library") as TextView).text.toString())
            assertFalse((view("picture-shader-realtime") as SwitchCompat).isChecked)
            assertTrue(applied.isEmpty())
        }
    }

    @Test fun shaderOptimizationSwitchKeepsSelectedShaderColorsAndPresetAcrossReopen() {
        current = PictureSettings(8, 2, -3, libraryShaderId = "plezy/nvscaler", darkNoise = 1)
        val original = current
        val saved = store.save("현재 색상", current)
        store.writeCurrent(current)
        store.selectAppliedPreset(saved.id, current)
        show()
        val originalControl = onMainView("picture-shader-realtime") as SwitchCompat
        val originalWindow = helper.dialog.window
        scenario.onActivity {
            helper.setRealtimeShader(true)
            assertTrue(originalControl.isChecked)
            assertEquals("실시간 최적화", originalControl.text.toString())
            assertEquals("켬", originalControl.textOn.toString())
            assertEquals("끔", originalControl.textOff.toString())
            assertTrue(originalControl.showText)
            assertTrue(originalControl.requestFocus())
        }
        click("picture-shader-realtime")
        scenario.onActivity {
            assertEquals(original.copy(shaderRealtime = false), current)
            assertEquals(saved, store.currentPreset())
            assertFalse(originalControl.isChecked)
            assertSame(originalControl, view("picture-shader-realtime"))
            assertSame(originalWindow, helper.dialog.window)
            assertTrue(originalControl.hasFocus())
            helper.dismiss()
            current = PicturePresetStore(preferences).readCurrent()
        }
        show()
        scenario.onActivity { assertFalse((view("picture-shader-realtime") as SwitchCompat).isChecked) }
        click("picture-shader-realtime")
        scenario.onActivity {
            assertEquals(original, current)
            assertTrue((view("picture-shader-realtime") as SwitchCompat).isChecked)
            assertEquals(saved, store.currentPreset())
            helper.setRealtimeShader(true)
            assertTrue(view("picture-realtime-shader").isShown)
            assertTrue((view("picture-realtime-shader") as TextView).text.contains("원본 셰이더 대신 경량"))
        }
    }

    @Test fun optimizedDefaultAndOriginalResetRequireExplicitActionsAndKeepSavedPresets() {
        current = PictureSettings(20, -3, 10, libraryShaderId = "plezy/nvscaler", redTone = -8, darkNoise = 2)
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
        val saved = store.save("사용자 설정", PictureSettings(3, 4, -2, libraryShaderId = "plezy/nvscaler", darkNoise = 2))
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

    @Test fun remoteOptimizationSwitchHandlesCenterAndDirectionalKeysWithoutReplacingTheRow() {
        current = PictureSettings(8, 2, -3, libraryShaderId = "plezy/nvscaler", darkNoise = 1)
        val original = current
        store.writeCurrent(current)
        show()
        repeat(7) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        val control = onMainView("picture-shader-realtime") as SwitchCompat
        val originalWindow = helper.dialog.window
        scenario.onActivity {
            assertTrue(control.hasFocus())
            assertTrue(control.isChecked)
            assertTrue(applied.isEmpty())
        }
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        scenario.onActivity {
            assertFalse(control.isChecked)
            assertEquals(listOf(original.copy(shaderRealtime = false)), applied)
        }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        scenario.onActivity {
            assertTrue(control.isChecked)
            assertEquals(listOf(original.copy(shaderRealtime = false), original), applied)
        }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        scenario.onActivity {
            assertFalse(control.isChecked)
            assertEquals(original.copy(shaderRealtime = false), store.readCurrent())
            assertEquals(3, applied.size)
            assertSame(originalWindow, helper.dialog.window)
            assertSame(control, view("picture-shader-realtime"))
            assertTrue(control.hasFocus())
        }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-dark-noise").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_UP)
        scenario.onActivity {
            assertTrue(control.hasFocus())
            assertEquals(3, applied.size)
            helper.dismiss()
            current = PicturePresetStore(preferences).readCurrent()
        }
        show()
        scenario.onActivity { assertFalse((view("picture-shader-realtime") as SwitchCompat).isChecked) }
    }

    @Test fun touchscreenOptimizationSwitchTogglesTheWholeRowAndPersistsAcrossReopen() {
        current = PictureSettings(5, 2, 8, libraryShaderId = "plezy/nvscaler", darkNoise = 2)
        val original = current
        store.writeCurrent(current)
        show(television = false)
        val control = onMainView("picture-shader-realtime") as SwitchCompat
        val originalWindow = helper.dialog.window
        tap("picture-shader-realtime")
        scenario.onActivity {
            assertFalse(control.isChecked)
            assertSame(control, view("picture-shader-realtime"))
            assertSame(originalWindow, helper.dialog.window)
            assertEquals(listOf(original.copy(shaderRealtime = false)), applied)
            assertEquals(original.copy(shaderRealtime = false), store.readCurrent())
            helper.dismiss()
            current = PicturePresetStore(preferences).readCurrent()
        }
        show(television = false)
        scenario.onActivity { assertFalse((view("picture-shader-realtime") as SwitchCompat).isChecked) }
        tap("picture-shader-realtime")
        scenario.onActivity {
            assertTrue((view("picture-shader-realtime") as SwitchCompat).isChecked)
            assertEquals(original, store.readCurrent())
            assertEquals(listOf(original.copy(shaderRealtime = false), original), applied)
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
        scenario.onActivity { assertTrue(view("picture-shader-realtime").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-dark-noise").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-optimized-default").hasFocus()) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        scenario.onActivity { assertTrue(view("picture-close").hasFocus()) }
    }

    @Test fun darkNoiseSelectionPreservesTheExistingShaderAndCanBeTurnedOff() {
        current = PictureSettings(libraryShaderId = "plezy/nvscaler")
        show()
        click("picture-dark-noise")
        click("picture-dark-noise-1")
        scenario.onActivity {
            assertEquals("plezy/nvscaler", current.libraryShaderId)
            assertEquals(1, store.readCurrent().darkNoise)
        }
        click("picture-dark-noise")
        click("picture-dark-noise-0")
        scenario.onActivity { assertEquals(PictureSettings(libraryShaderId = "plezy/nvscaler"), current) }
    }

    @Test fun browsingTheLibraryAppliesOnlyTheConfirmedSelection() {
        show()
        click("picture-library")
        val id = "plezy/nvscaler"
        scenario.onActivity {
            assertTrue(applied.isEmpty())
            val labels = arrayListOf<View>()
            for (family in listOf("Anime4K", "ArtCNN")) {
                helper.dialog.window!!.decorView.findViewsWithText(labels, family, View.FIND_VIEWS_WITH_TEXT)
                assertTrue("$family must be absent from the library menu", labels.isEmpty())
            }
        }
        click(id)
        scenario.onActivity {
            assertEquals(id, store.readCurrent().libraryShaderId)
            assertTrue(view(id).hasFocus())
            val lines = (view(id) as TextView).text.lines()
            assertEquals("✓ NVScaler", lines.first())
            assertTrue(lines[1].contains("확대"))
            assertEquals("셰이더", (view("picture-page-title") as TextView).text.toString())
        }
        click("shader-off")
        scenario.onActivity { assertNull(store.readCurrent().libraryShaderId) }
    }

    @Test fun touchscreenSelectsPlezyPresetsAndRestoresTheSavedSelection() {
        val baseline = PictureSettings(brightness = 5, saturation = 8)
        val scaler = "plezy/nvscaler"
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
        tap(scaler)
        scenario.onActivity { assertEquals(listOf(baseline.copy(libraryShaderId = scaler)), applied) }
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
        current = PictureSettings(libraryShaderId = "plezy/nvscaler")
        show()
        click("picture-presets")
        click("picture-lg-lg_vivid")
        scenario.onActivity {
            val vivid = lgInspiredPicturePresets().single { it.id == "lg_vivid" }
            assertEquals(vivid.settings.copy(libraryShaderId = "plezy/nvscaler"), current)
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

    @Suppress("DEPRECATION")
    private fun show(television: Boolean = true) {
        // A phone consumes the first DPAD event when leaving touch mode. Set the input mode
        // before showing each fixture so remote and touchscreen tests exercise their normal paths.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!television)
        changedInputMode = true
        scenario.onActivity { activity ->
            helper = PictureSettingsDialog(activity, television, store, { current }, { value ->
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
        scenario.onActivity {
            val control = view(tag)
            if (control is SwitchCompat) {
                // A checked-change listener toggles the switch without an OnClickListener.
                val previous = control.isChecked
                control.performClick()
                assertEquals(!previous, control.isChecked)
            } else assertTrue(control.performClick())
        }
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
