package io.mirr.shynigsy.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackNetworkQualityTest {
    private fun stream(height: Int? = null, explicit: Boolean = false) = PlaybackSpec(
        "Fixture", "https://fixture.invalid/stream/30", itemId = 10, libraryId = 20, partId = 30,
        resumeMs = 45_000, durationMs = 100_000, conversionHeight = height,
        qualitySelectionExplicit = explicit, navigationQuery = "fixture-query")

    @Test fun transportIncludingVpnIdentifiesCellularWithoutUsingMetering() {
        assertEquals(PlaybackNetwork.CELLULAR, playbackNetwork(true, true, true, true, false))
        assertEquals(PlaybackNetwork.CELLULAR, playbackNetwork(true, true, true, true, false, vpn = true))
        assertEquals(PlaybackNetwork.WIFI, playbackNetwork(true, true, true, false, true))
        assertEquals(PlaybackNetwork.WIFI, playbackNetwork(true, true, true, false, true, vpn = true))
        assertEquals(PlaybackNetwork.OTHER, playbackNetwork(true, true, true, false, false, ethernet = true))
    }

    @Test fun offlineUnknownVpnAndAmbiguousRoutesDoNotClaimMobileData() {
        for (network in listOf(
            playbackNetwork(false, true, true, true, false),
            playbackNetwork(true, false, true, true, false),
            playbackNetwork(true, true, false, true, false),
            playbackNetwork(true, true, true, false, false, vpn = true),
            playbackNetwork(true, true, true, true, true, vpn = true),
        )) assertEquals(PlaybackNetwork.UNKNOWN, network)
    }

    @Test fun cellularRequestsReal480ConversionAtResolvedResumePosition() = runBlocking {
        val original = stream()
        var calls = 0
        val result = applyPlaybackNetworkQuality(original, PlaybackNetwork.CELLULAR) { source, height, position ->
            calls++
            assertEquals(original, source)
            assertEquals(480, height)
            assertEquals(45_000L, position)
            source.copy(url = "https://fixture.invalid/transcode/30", conversionHeight = height,
                streamStartPositionMs = position, navigationQuery = "")
        }
        assertEquals(1, calls)
        assertEquals(480, result.conversionHeight)
        assertEquals(45_000L, result.streamStartPositionMs)
        assertEquals(original.navigationQuery, result.navigationQuery)
        assertFalse(result.qualitySelectionExplicit)
    }

    @Test fun wifiUnknownOtherAndExisting480NeedNoExtraConversion() = runBlocking {
        for (network in listOf(PlaybackNetwork.WIFI, PlaybackNetwork.OTHER, PlaybackNetwork.UNKNOWN)) {
            val original = stream()
            assertEquals(original, applyPlaybackNetworkQuality(original, network) { _, _, _ -> error("Unexpected conversion") })
        }
        val converted = stream(480)
        assertEquals(converted, applyPlaybackNetworkQuality(converted, PlaybackNetwork.CELLULAR) { _, _, _ -> error("Duplicate conversion") })
    }

    @Test fun manualOriginalAndManualResolutionOverrideMobileDefault() = runBlocking {
        for (height in listOf(null, 720, 1080)) {
            val chosen = stream(height, explicit = true)
            assertEquals(chosen, applyPlaybackNetworkQuality(chosen, PlaybackNetwork.CELLULAR) { _, _, _ -> error("Manual override lost") })
        }
    }

    @Test fun explicitQualityFollowsNextFileIncludingOriginal() = runBlocking {
        val next = stream().copy(itemId = 11, partId = 31, resumeMs = 0)
        val original = applyPlaybackNetworkQuality(next, PlaybackNetwork.CELLULAR, stream(explicit = true)) { _, _, _ ->
            error("Manual original changed")
        }
        assertNull(original.conversionHeight)
        assertTrue(original.qualitySelectionExplicit)
        val converted = applyPlaybackNetworkQuality(next, PlaybackNetwork.CELLULAR, stream(720, true)) { source, height, position ->
            assertEquals(720, height)
            assertEquals(31, source.partId)
            assertEquals(0L, position)
            source.copy(conversionHeight = height)
        }
        assertEquals(720, converted.conversionHeight)
        assertTrue(converted.qualitySelectionExplicit)
    }

    @Test fun automaticMobileDefaultIsReevaluatedOnlyForTheNextFile() = runBlocking {
        val next = stream().copy(partId = 31, resumeMs = 0)
        val priorAuto = stream(480)
        assertEquals(next, applyPlaybackNetworkQuality(next, PlaybackNetwork.WIFI, priorAuto) { _, _, _ -> error("Wi-Fi converted") })
        val mobile = applyPlaybackNetworkQuality(next, PlaybackNetwork.CELLULAR, stream()) { source, height, _ ->
            source.copy(conversionHeight = height)
        }
        assertEquals(480, mobile.conversionHeight)
        assertFalse(mobile.qualitySelectionExplicit)
    }

    @Test fun refusalAndIncorrectServerQualityNeverFallBackToOriginal() = runBlocking {
        val refused = runCatching {
            applyPlaybackNetworkQuality(stream(), PlaybackNetwork.CELLULAR) { _, _, _ -> throw ApiException("Denied", 403) }
        }.exceptionOrNull()
        assertTrue(refused is ApiException)
        assertEquals(403, (refused as ApiException).status)
        assertTrue(refused.message!!.contains("480p"))
        assertTrue(runCatching {
            applyPlaybackNetworkQuality(stream(), PlaybackNetwork.CELLULAR) { source, _, _ -> source }
        }.exceptionOrNull() is ApiException)
    }

    @Test fun mobileFailuresKeepStatusAndCauseWithoutLeakingServerDetails() = runBlocking {
        for ((status, hint) in listOf(401 to "로그인", 403 to "권한", 504 to "시간", 503 to "변환 상태")) {
            val original = ApiException("https://private.invalid/?ticket=secret", status)
            val error = runCatching {
                applyPlaybackNetworkQuality(stream(), PlaybackNetwork.CELLULAR) { _, _, _ -> throw original }
            }.exceptionOrNull() as ApiException
            assertEquals(status, error.status)
            assertSame(original, error.cause)
            assertTrue(error.message!!.contains(hint))
            assertTrue(error.message!!.contains("HTTP $status"))
            assertFalse(error.message!!.contains("secret"))
        }
    }

    @Test fun cancellationIsNotTurnedIntoAUserError() = runBlocking {
        val cancel = CancellationException("cancel")
        val result = runCatching {
            applyPlaybackNetworkQuality(stream(), PlaybackNetwork.CELLULAR) { _, _, _ -> throw cancel }
        }.exceptionOrNull()
        assertSame(cancel, result)
    }

    @Test fun localFilesAreUnaffectedButInvalidServerIdentityCannotUseOriginalOnMobile() = runBlocking {
        val local = stream().copy(url = "content://fixture/video")
        assertEquals(local, applyPlaybackNetworkQuality(local, PlaybackNetwork.CELLULAR) { _, _, _ -> error("Local conversion") })
        for (invalid in listOf(stream().copy(partId = 0), stream().copy(libraryId = 0), stream().copy(itemId = 0))) {
            assertTrue(runCatching {
                applyPlaybackNetworkQuality(invalid, PlaybackNetwork.CELLULAR) { _, _, _ -> error("Invalid conversion") }
            }.exceptionOrNull() is ApiException)
        }
    }

    @Test fun explicitChoiceSurvivesRecreationButLegacyStateIsAutomatic() {
        for (height in listOf(null, 480, 720)) {
            val saved = stream(height, true)
            val restored = PlaybackSpec.fromJson(saved.toJson())
            assertEquals(saved, restored)
        }
        val legacy = JSONObject(stream().toJson()).apply { remove("qualitySelectionExplicit") }
        assertFalse(PlaybackSpec.fromJson(legacy.toString()).qualitySelectionExplicit)
    }
}
