package io.mirr.shynigsy.player

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PictureSettingsTest {
    @Test fun oldPictureFilesPreserveContrastAndStartWithoutSharpening() {
        val settings = PictureSettings(7, -9, 11, darkNoise = 2)
        val legacy = JSONObject(encodePictureSettings(settings)).apply { remove("sharpness") }
        assertEquals(settings, decodePictureSettings(legacy.toString()))
        val old = preset(1, "기존 영화", settings.colorsOnly())
        val recent = preset(2, "새 영화", PictureSettings(contrast = 14, sharpness = 17))
        val mixed = JSONObject(encodePicturePresets(listOf(old, recent)))
        mixed.getJSONArray("presets").getJSONObject(0).getJSONObject("settings").remove("sharpness")
        assertEquals(listOf(old, recent), decodePicturePresets(mixed.toString()))
    }

    @Test fun sharpnessIsIndependentBoundedAndIncludedInBothStorageFormats() {
        val adjusted = PictureSettings(4, 11, -6, libraryShaderId = "plezy/nvscaler", darkNoise = 2,
            shaderRealtime = false, sharpness = 40)
        assertEquals(adjusted, decodePictureSettings(encodePictureSettings(adjusted)))
        assertEquals(PictureSettings(4, 11, -6, sharpness = 40), adjusted.colorsOnly())
        assertEquals(0, adjusted.copy(sharpness = -4).normalized().sharpness)
        assertEquals(50, adjusted.copy(sharpness = 51).normalized().sharpness)
        assertFalse(PictureSettings(sharpness = 1).isNeutral)
        assertTrue(PictureSettings(sharpness = 1).hasSpatialEffects)
        val looks = visibleBuiltInPicturePresets() + visibleLgInspiredPicturePresets()
        assertEquals(listOf(0, -8, 10, 5, 6, 3, 2, -2, 0), looks.map { it.settings.contrast })
        assertEquals(listOf(0, 0, 18, 5, 12, 8, 6, 2, 0), looks.map { it.settings.sharpness })
        assertTrue(looks.all { it.settings == it.settings.normalized() })
    }

    @Test fun realtimeShaderModeDefaultsOnForLegacyValuesAndRoundTripsOnlyWithCurrentSettings() {
        val original = PictureSettings(4, 2, -3, libraryShaderId = "plezy/nvscaler", darkNoise = 2,
            shaderRealtime = false)
        assertEquals(original, decodePictureSettings(encodePictureSettings(original)))
        val legacy = JSONObject(encodePictureSettings(original)).apply { remove("shaderRealtime") }
        assertEquals(original.copy(shaderRealtime = true), decodePictureSettings(legacy.toString()))
        assertEquals(PictureSettings(4, 2, -3), original.colorsOnly())
        assertTrue(PictureSettings(shaderRealtime = false).isNeutral)
    }

    @Test fun retiredBalancedFlagIsIgnoredWithoutDiscardingManualValuesShaderOrNoise() {
        val expected = PictureSettings(4, 3, -8, libraryShaderId = "plezy/nvscaler", redTone = -8,
            darkNoise = 2, shaderRealtime = false)
        val legacy = JSONObject(encodePictureSettings(expected))
        for (flag in listOf<Any>(true, false, "true", 1, JSONObject.NULL)) {
            assertEquals(expected, decodePictureSettings(legacy.put("balanced", flag).toString()))
        }
        val requested = expected.copy(balanced = true)
        assertEquals(expected, requested.normalized())
        assertFalse(JSONObject(encodePictureSettings(requested)).getBoolean("balanced"))
        assertEquals(expected, decodePictureSettings(encodePictureSettings(requested)))
    }

    @Test fun retiredBalancedPresetFlagsKeepNamesIdentityOrderAndManualValues() {
        val saved = listOf(preset(1, "기존 균형 설정", PictureSettings(4, 3, -8)),
            preset(2, "다른 설정", PictureSettings(-4, 6, 12)))
        val legacy = JSONObject(encodePicturePresets(saved))
        for (flag in listOf<Any>(true, false, "true", 1, JSONObject.NULL)) {
            legacy.getJSONArray("presets").getJSONObject(0).getJSONObject("settings").put("balanced", flag)
            assertEquals(saved, decodePicturePresets(legacy.toString()))
        }
        val requested = saved.map { it.copy(settings = it.settings.copy(balanced = true)) }
        assertEquals(saved, decodePicturePresets(encodePicturePresets(requested)))
        assertEquals(saved[0].settings, requested[0].settings.colorsOnly())
    }

    @Test fun retiredBalancedFlagCannotActivateSpatialEffectsOrChangeColorConsistency() {
        val balanced = PictureSettings(balanced = true)
        assertFalse(balanced.hasSpatialEffects)
        assertFalse(balanced.hasBuiltInEffects)
        assertFalse(balanced.requiresExoPictureHandling)
        assertTrue(balanced.isNeutral)
        assertEquals(PictureSettings(), balanced.normalized())
        assertTrue(PictureSettings(darkNoise = 1).hasSpatialEffects)
        val calibrated = balanced.copy(deviceColor = DeviceColorCalibration(2, -3, 4, 5, -6), colorMatching = true)
        assertEquals(calibrated.copy(balanced = false), calibrated.normalized())
    }

    @Test fun legacyCurrentAndPresetJsonHaveNoBalancedCorrectionAndIgnoreRetiredHdrStyle() {
        val old = """{"schema":1,"brightness":4,"contrast":3,"saturation":-8,"redTone":0,"hdrStyle":true}"""
        assertEquals(PictureSettings(4, 3, -8), decodePictureSettings(old))
        assertFalse(JSONObject(encodePictureSettings(decodePictureSettings(old))).has("hdrStyle"))
        val saved = preset(1)
        val legacy = JSONObject(encodePicturePresets(listOf(saved)))
        legacy.getJSONArray("presets").getJSONObject(0).getJSONObject("settings").remove("balanced")
        assertEquals(listOf(saved), decodePicturePresets(legacy.toString()))
        assertFalse(decodePicturePresets(legacy.toString()).single().settings.balanced)
    }

    @Test fun darkNoiseIsOptionalPersistedAndIndependentFromTheShader() {
        val selected = PictureSettings(libraryShaderId = "plezy/nvscaler", darkNoise = 2)
        assertEquals(selected, decodePictureSettings(encodePictureSettings(selected)))
        assertFalse(selected.isNeutral)
        assertTrue(selected.colorsOnly().isNeutral)
        assertEquals(0, decodePictureSettings("{\"schema\":1,\"brightness\":0,\"contrast\":0,\"saturation\":0}").darkNoise)
        assertEquals(2, PictureSettings(darkNoise = 100).normalized().darkNoise)
    }

    @Test fun noiseAloneNeverRequestsExoPictureRouting() {
        assertFalse(PictureSettings(darkNoise = 2).requiresExoPictureHandling)
        assertTrue(PictureSettings(darkNoise = 2, brightness = 1).requiresExoPictureHandling)
        assertTrue(PictureSettings(darkNoise = 2, libraryShaderId = "plezy/nvscaler").requiresExoPictureHandling)
    }
    private fun id(number: Int) = "custom_00000000-0000-0000-0000-${number.toString().padStart(12, '0')}"
    private fun preset(number: Int, name: String = "설정 $number", settings: PictureSettings = PictureSettings(number, -number, 10)) =
        PicturePreset(id(number), name, settings)

    @Test fun neutralAndBoundedAdjustmentsRetainIndependentAxes() {
        assertTrue(PictureSettings().isNeutral)
        assertFalse(PictureSettings(saturation = -1).isNeutral)
        assertTrue(PictureSettings(redTone = -8).isNeutral)
        assertFalse(PictureSettings(redTone = -8).requiresExoPictureHandling)
        assertEquals(30, PictureSettings(redTone = 99).normalized().redTone)
        val tinted = PictureSettings(8, 2, 3, redTone = -8)
        assertEquals(tinted, decodePictureSettings(encodePictureSettings(tinted)))
        assertEquals(PictureSettings(50, -50, 100), PictureSettings(Int.MAX_VALUE, Int.MIN_VALUE, 101).normalized())
        assertEquals(PictureSettings(-50, 50, -100), PictureSettings(-51, 51, -101).normalized())
        assertEquals(PictureSettings(12, -5, 0), PictureSettings(12, -5, 0).normalized())
    }

    @Test fun retiredShadersAreClearedWithoutChangingColors() {
        val colors = PictureSettings(5, -4, 8)
        val legacy = JSONObject(encodePictureSettings(colors))
            .put("sharpen", true).put("denoise", true).put("chromaDenoise", true)
        for (id in listOf("anime4k/anime4k-mode-c-fast", "plezy/anime4k_fast_modeA", "plezy/anime4k_hq_modeCA", 4, "hongyue/profile-hd", "../../other")) {
            assertEquals(colors, decodePictureSettings(legacy.put("libraryShaderId", id).toString()))
        }
    }

    @Test fun plezySelectionPersistsSeparatelyFromColorPresets() {
        val settings = PictureSettings(libraryShaderId = "plezy/quality_upscale")
        assertEquals(settings, decodePictureSettings(encodePictureSettings(settings)))
        assertFalse(settings.hasBuiltInEffects)
        assertFalse(settings.isNeutral)
        assertEquals(PictureSettings(), settings.colorsOnly())
    }

    @Test fun catalogIncludesOnlyAvailableShadersAndExcludesRetiredAssets() {
        val root = java.io.File("src/main/assets")
        val catalog = BundledShaderCatalog.parse(root.resolve("shaders/plezy/catalog.json").readText())
        assertEquals(listOf(3, 1), catalog.groups.map { it.entries.size })
        assertEquals(listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband", "plezy/nvscaler"),
            catalog.groups.flatMap { group -> group.entries.map { it.id } })
        for (shader in catalog.groups.flatMap { it.entries }) {
            assertEquals(shader, catalog.find(shader.id))
            assertTrue(shader.descriptionKo.any { it in '가'..'힣' })
            for (path in shader.assetPaths) assertTrue(path, root.resolve(path).isFile)
        }
        assertEquals("shaders/plezy/nvscaler/NVScaler.glsl", catalog.find("plezy/nvscaler")!!.assetPaths.single())
        assertNull(catalog.find("plezy/anime4k_fast_modeAA"))
        assertFalse(root.resolve("shaders/plezy/anime4k").walk().any { it.isFile })
        assertFalse(root.resolve("shaders/plezy/artcnn").walk().any { it.isFile })
    }

    @Test fun removedShaderDoesNotRequestPlaybackEffectsAfterRestore() {
        val old = PictureSettings(libraryShaderId = "plezy/artcnn_c4f32_dn", shaderRealtime = false)
        val restored = decodePictureSettings(JSONObject(encodePictureSettings(old))
            .put("libraryShaderId", old.libraryShaderId).toString())
        assertEquals(PictureSettings(shaderRealtime = false), restored)
        assertTrue(restored.isNeutral)
        assertFalse(restored.requiresExoPictureHandling)
        assertFalse(JSONObject(encodePictureSettings(old)).has("libraryShaderId"))
    }

    @Test fun builtInsOfferOneNeutralResetAndFourDistinctVideoLooks() {
        val values = builtInPicturePresets()
        assertEquals(listOf("원본", "밝게", "시네마", "선명하게", "부드럽게"), values.map { it.name })
        assertEquals(5, values.map { it.id }.distinct().size)
        assertEquals(5, values.map { it.settings }.distinct().size)
        assertEquals(listOf("원본"), values.filter { it.settings.isNeutral }.map { it.name })
        assertTrue(values.all { it.settings == it.settings.normalized() })
        assertTrue(values.first { it.name == "밝게" }.settings.brightness > 0)
    }

    @Test fun lgReferenceModesUseBoundedColorOnlyApproximationsAndNeutralFilmmaker() {
        val presets = lgInspiredPicturePresets()
        assertEquals(listOf("표준", "선명한 영상", "영화", "스포츠", "게임", "밝은 공간", "어두운 공간", "필름메이커"),
            presets.map { it.name })
        assertEquals(13, (builtInPicturePresets() + presets).map { it.id }.distinct().size)
        assertTrue(presets.all { it.settings.brightness in -10..10 && it.settings.contrast in -15..15 &&
            it.settings.saturation in -20..20 })
        assertTrue(presets.first { it.id == "lg_standard" }.settings.isNeutral)
        assertTrue(presets.first { it.id == "lg_filmmaker" }.settings.isNeutral)
        assertTrue(presets.first { it.id == "lg_bright_room" }.settings.brightness >
            presets.first { it.id == "lg_dark_room" }.settings.brightness)
    }

    @Test fun visiblePresetsKeepNineLooksWhileLegacySelectionsRetainTheirValues() {
        val visible = visibleBuiltInPicturePresets() + visibleLgInspiredPicturePresets()
        assertEquals(listOf("원본", "부드럽게", "선명한 영상", "영화", "스포츠", "게임", "밝은 공간", "어두운 공간", "필름메이커"),
            visible.map { it.name })
        assertEquals(9, visible.map { it.id }.distinct().size)
        val legacyValues = mapOf(
            "builtin_bright" to PictureSettings(12, -5, 0),
            "builtin_cinema" to PictureSettings(-3, 10, -5),
            "builtin_vivid" to PictureSettings(0, 12, 18),
            "lg_standard" to PictureSettings(),
        )
        val all = builtInPicturePresets() + lgInspiredPicturePresets()
        assertEquals(legacyValues, all.filter { it.id !in visible.map(PicturePreset::id) }
            .associate { it.id to it.settings })
        assertEquals(PictureSettings(), visible.single { it.id == "lg_filmmaker" }.settings)
    }

    @Test fun currentSettingsRoundTripAndMalformedValuesReturnToOriginal() {
        val expected = PictureSettings(-23, 44, -100)
        assertEquals(expected, decodePictureSettings(encodePictureSettings(expected)))
        assertEquals(PictureSettings(50, -50, 100), decodePictureSettings(encodePictureSettings(PictureSettings(300, -300, 300))))
        val valid = encodePictureSettings(expected)
        val invalid = listOf(null, "", "{", "[]", "x".repeat(513),
            JSONObject(valid).put("schema", 2).toString(),
            JSONObject(valid).put("brightness", "20").toString(),
            JSONObject(valid).put("contrast", 2.5).toString(),
            JSONObject(valid).put("saturation", 2_147_483_648L).toString(),
            JSONObject(valid).apply { remove("brightness") }.toString())
        invalid.forEach { assertEquals(PictureSettings(), decodePictureSettings(it)) }
    }

    @Test fun namedPresetsRoundTripWithoutChangingOrderIdentityOrNegativeValues() {
        val saved = listOf(preset(1, "밤 영화", PictureSettings(-4, 5, -10)), preset(2, "스포츠", PictureSettings(8, 12, 30)))
        assertEquals(saved, decodePicturePresets(encodePicturePresets(saved)))
        assertTrue(decodePicturePresets(encodePicturePresets(emptyList())).isEmpty())
    }

    @Test fun damagedPresetIsSkippedWhileOtherSavedPresetsRemainUsable() {
        val saved = listOf(preset(1), preset(2), preset(3))
        val root = JSONObject(encodePicturePresets(saved))
        root.getJSONArray("presets").getJSONObject(1).getJSONObject("settings").put("brightness", true)
        assertEquals(listOf(saved[0], saved[2]), decodePicturePresets(root.toString()))
        root.getJSONArray("presets").getJSONObject(1).put("id", "../../private/file")
        assertEquals(listOf(saved[0], saved[2]), decodePicturePresets(root.toString()))
    }

    @Test fun duplicateIdentitiesAndNamesCannotProduceAmbiguousSelections() {
        val saved = listOf(preset(1, "Cinema"), preset(2, "두 번째"), preset(3, "세 번째"))
        val root = JSONObject(encodePicturePresets(saved))
        root.getJSONArray("presets").getJSONObject(1).put("name", "ＣＩＮＥＭＡ")
        root.getJSONArray("presets").getJSONObject(2).put("id", id(1))
        assertEquals(listOf(saved[0]), decodePicturePresets(root.toString()))
    }

    @Test fun invalidSchemaOrOversizedPayloadCannotRestoreUnboundedLists() {
        val one = JSONObject(encodePicturePresets(listOf(preset(1))))
        assertTrue(decodePicturePresets(null).isEmpty())
        assertTrue(decodePicturePresets("x".repeat(16_385)).isEmpty())
        assertTrue(decodePicturePresets(one.put("schema", "1").toString()).isEmpty())
        assertTrue(decodePicturePresets(one.put("schema", 2).toString()).isEmpty())
        val many = JSONArray()
        repeat(21) { many.put(JSONObject()) }
        assertTrue(decodePicturePresets(JSONObject().put("schema", 1).put("presets", many).toString()).isEmpty())
    }

    @Test fun namesTrimAndNormalizeButRejectBlankOversizedOrControlInput() {
        assertEquals("나만의 색감", normalizedPicturePresetName("  나만의 색감  "))
        assertEquals("é", normalizedPicturePresetName("e\u0301"))
        assertEquals("가".repeat(30), normalizedPicturePresetName("가".repeat(30)))
        listOf("", "  ", "가".repeat(31), "이름\n", "이름\t다음", "이름\u202e").forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { normalizedPicturePresetName(name) }
        }
    }

    @Test fun savingSameNameRequiresAnExplicitReplacementAndKeepsOriginalUntouched() {
        val original = listOf(preset(1, "Cinema"), preset(2, "다른 설정"))
        assertThrows(IllegalArgumentException::class.java) {
            updatedPicturePresets(original, " cinema ", PictureSettings(), null, id(3))
        }
        val updated = updatedPicturePresets(original, "시네마 새 설정", PictureSettings(12, 8, -4), id(1), id(3))
        assertEquals(listOf(id(1), id(2)), updated.map { it.id })
        assertEquals(PictureSettings(12, 8, -4), updated[0].settings)
        assertEquals("시네마 새 설정", updated[0].name)
        assertEquals(original[1], updated[1])
        assertEquals("Cinema", original[0].name)
        assertThrows(IllegalArgumentException::class.java) {
            updatedPicturePresets(original, "다른 설정", PictureSettings(), id(1), id(3))
        }
    }

    @Test fun savingBeyondLimitFailsButReplacingOneOfTwentyStillWorks() {
        val full = (1..20).map { preset(it) }
        assertThrows(IllegalArgumentException::class.java) {
            updatedPicturePresets(full, "추가", PictureSettings(), null, id(21))
        }
        val updated = updatedPicturePresets(full, "변경", PictureSettings(500, -500, -500), id(20), id(21))
        assertEquals(20, updated.size)
        assertEquals(PictureSettings(50, -50, -100), updated.last().settings)
        assertEquals(id(20), updated.last().id)
        assertEquals(full.dropLast(1), updated.dropLast(1))
    }

    @Test fun unknownOrBuiltinReplacementCannotOverwriteACustomPreset() {
        val original = listOf(preset(1))
        for (replace in listOf(id(2), "builtin_original")) {
            assertThrows(IllegalArgumentException::class.java) {
                updatedPicturePresets(original, "새 설정", PictureSettings(), replace, id(3))
            }
        }
    }
}
