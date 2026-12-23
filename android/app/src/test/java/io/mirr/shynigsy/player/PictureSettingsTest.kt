package io.mirr.shynigsy.player

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PictureSettingsTest {
    @Test fun oldPictureFilesPreserveContrastAndStartWithoutSharpening() {
        val settings = PictureSettings(7, -9, 11, darkNoise = 2)
        val legacy = JSONObject(encodePictureSettings(settings)).apply { remove("sharpness") }
        assertEquals(settings, decodePictureSettings(legacy.toString()))
    }

    @Test fun sharpnessIsIndependentBoundedAndPersisted() {
        val adjusted = PictureSettings(4, 11, -6, libraryShaderId = "plezy/quality_detail", darkNoise = 2,
            sharpness = 40)
        assertEquals(adjusted, decodePictureSettings(encodePictureSettings(adjusted)))
        assertEquals(0, adjusted.copy(sharpness = -4).normalized().sharpness)
        assertEquals(50, adjusted.copy(sharpness = 51).normalized().sharpness)
        assertFalse(PictureSettings(sharpness = 1).isNeutral)
        assertTrue(PictureSettings(sharpness = 1).hasSpatialEffects)
    }

    @Test fun retiredShaderModeIsIgnoredAndNeverWrittenBack() {
        val original = PictureSettings(4, 2, -3, libraryShaderId = "plezy/quality_detail", darkNoise = 2)
        val encoded = JSONObject(encodePictureSettings(original))
        assertFalse(encoded.has("shaderRealtime"))
        for (flag in listOf(true, false, "false", 0, JSONObject.NULL)) {
            assertEquals(original, decodePictureSettings(encoded.put("shaderRealtime", flag).toString()))
        }
    }

    @Test fun retiredBalancedFlagIsIgnoredWithoutDiscardingManualValuesShaderOrNoise() {
        val expected = PictureSettings(4, 3, -8, libraryShaderId = "plezy/quality_detail", redTone = -8,
            darkNoise = 2)
        val legacy = JSONObject(encodePictureSettings(expected))
        for (flag in listOf<Any>(true, false, "true", 1, JSONObject.NULL)) {
            assertEquals(expected, decodePictureSettings(legacy.put("balanced", flag).toString()))
        }
        val requested = expected.copy(balanced = true)
        assertEquals(expected, requested.normalized())
        assertFalse(JSONObject(encodePictureSettings(requested)).getBoolean("balanced"))
        assertEquals(expected, decodePictureSettings(encodePictureSettings(requested)))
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

    @Test fun legacySettingsIgnoreRetiredHdrStyle() {
        val old = """{"schema":1,"brightness":4,"contrast":3,"saturation":-8,"redTone":0,"hdrStyle":true}"""
        assertEquals(PictureSettings(4, 3, -8), decodePictureSettings(old))
        assertFalse(JSONObject(encodePictureSettings(decodePictureSettings(old))).has("hdrStyle"))
    }

    @Test fun darkNoiseIsOptionalPersistedAndIndependentFromTheShader() {
        val selected = PictureSettings(libraryShaderId = "plezy/quality_detail", darkNoise = 2)
        assertEquals(selected, decodePictureSettings(encodePictureSettings(selected)))
        assertFalse(selected.isNeutral)
        assertEquals(0, decodePictureSettings("{\"schema\":1,\"brightness\":0,\"contrast\":0,\"saturation\":0}").darkNoise)
        assertEquals(2, PictureSettings(darkNoise = 100).normalized().darkNoise)
    }

    @Test fun noiseAloneNeverRequestsExoPictureRouting() {
        assertFalse(PictureSettings(darkNoise = 2).requiresExoPictureHandling)
        assertTrue(PictureSettings(darkNoise = 2, brightness = 1).requiresExoPictureHandling)
        assertTrue(PictureSettings(darkNoise = 2, libraryShaderId = "plezy/quality_detail").requiresExoPictureHandling)
    }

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

    @Test fun shaderSelectionPersistsIndependently() {
        val settings = PictureSettings(libraryShaderId = "plezy/quality_upscale")
        assertEquals(settings, decodePictureSettings(encodePictureSettings(settings)))
        assertFalse(settings.hasBuiltInEffects)
        assertFalse(settings.isNeutral)
    }

    @Test fun catalogIncludesOnlyAvailableShadersAndExcludesRetiredAssets() {
        val root = java.io.File("src/main/assets")
        val catalog = BundledShaderCatalog.parse(root.resolve("shaders/plezy/catalog.json").readText())
        assertEquals(listOf(3), catalog.groups.map { it.entries.size })
        assertEquals(listOf("plezy/quality_upscale", "plezy/quality_detail", "plezy/quality_deband"),
            catalog.groups.flatMap { group -> group.entries.map { it.id } })
        for (shader in catalog.groups.flatMap { it.entries }) {
            assertEquals(shader, catalog.find(shader.id))
            assertTrue(shader.descriptionKo.any { it in '가'..'힣' })
            for (path in shader.assetPaths) assertTrue(path, root.resolve(path).isFile)
        }
        assertNull(catalog.find("plezy/nvscaler"))
        assertFalse(root.resolve("shaders/plezy/nvscaler").walk().any { it.isFile })
        assertNull(catalog.find("plezy/anime4k_fast_modeAA"))
        assertFalse(root.resolve("shaders/plezy/anime4k").walk().any { it.isFile })
        assertFalse(root.resolve("shaders/plezy/artcnn").walk().any { it.isFile })
    }

    @Test fun removedShaderDoesNotRequestPlaybackEffectsAfterRestore() {
        for (id in listOf("plezy/artcnn_c4f32_dn", "plezy/nvscaler")) {
            val old = PictureSettings(libraryShaderId = id)
            val encoded = JSONObject(encodePictureSettings(old))
            assertFalse(encoded.has("libraryShaderId"))
            val restored = decodePictureSettings(encoded.put("libraryShaderId", id).put("shaderRealtime", false).toString())
            assertEquals(PictureSettings(), restored)
            assertTrue(restored.isNeutral)
            assertFalse(restored.requiresExoPictureHandling)
        }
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
}
