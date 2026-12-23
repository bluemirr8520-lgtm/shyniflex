package io.mirr.shynigsy.player.mpv

import org.junit.Assert.*
import org.junit.Test

class MpvPlaybackProfileTest {
    private fun device(
        sdk: Int = 35, memoryClass: Int = 256, total: Long = 4096, available: Long = 2048,
        lowRam: Boolean = false, pressure: Boolean = false,
        mimes: Set<String> = setOf("video/avc", "video/hevc", "video/av01")
    ) = MpvPlaybackProfile.Device(sdk, memoryClass, total, available, lowRam, pressure, mimes)

    @Test fun lowRamDevicesKeepDemuxerBudgetSmall() {
        val profile = MpvPlaybackProfile.choose(device(lowRam = true))
        assertEquals(20, profile.forwardCacheMiB + profile.backCacheMiB)
        assertEquals("auto", profile.mpvOptions()["cache"])
    }

    @Test fun availableSystemMemoryCanReduceAnOtherwiseRoomyBudget() {
        val normal = MpvPlaybackProfile.choose(device(memoryClass = 512, total = 8192, available = 4096))
        val pressured = MpvPlaybackProfile.choose(device(memoryClass = 512, total = 8192, available = 128, pressure = true))
        assertEquals(120, normal.forwardCacheMiB + normal.backCacheMiB)
        assertTrue(pressured.forwardCacheMiB + pressured.backCacheMiB <= 8)
        assertTrue(pressured.forwardCacheMiB > 0 && pressured.backCacheMiB > 0)
    }

    @Test fun budgetsStayBoundedEvenForBadOrHugeDeviceReports() {
        for (memoryClass in listOf(0, 16, 128, 256, 512, Int.MAX_VALUE)) {
            for (available in listOf(0L, 16L, 128L, 4096L, Long.MAX_VALUE)) {
                val profile = MpvPlaybackProfile.choose(device(memoryClass = memoryClass, total = Long.MAX_VALUE, available = available))
                assertTrue(profile.forwardCacheMiB + profile.backCacheMiB in 4..120)
            }
        }
    }

    @Test fun onlyReportedKnownHardwareCodecsAreProbed() {
        val profile = MpvPlaybackProfile.choose(device(mimes = setOf("video/avc", "video/x-unknown")))
        assertEquals(listOf("h264"), profile.hardwareCodecs)
        assertEquals("mediacodec-copy", profile.hardwareDecoder)
        assertFalse(profile.mpvOptions().values.contains("all"))
    }

    @Test fun decoderAndFramePresentationUseBundledMpvDefaults() {
        val nativeOptions = setOf("hwdec-software-fallback", "vd-lavc-check-hw-profile", "vd-lavc-threads",
            "video-sync", "framedrop", "interpolation", "display-fps", "display-fps-override")
        for (device in listOf(device(lowRam = true), device(), device(mimes = emptySet()))) {
            val options = MpvPlaybackProfile.choose(device).mpvOptions()
            assertTrue(options.keys.intersect(nativeOptions).isEmpty())
            assertNotNull(options["hwdec"])
        }
    }

    @Test fun hevcRetriesWithSurfaceBeforeSoftwareWithoutReplacingWorkingDecoders() {
        val chain = "mediacodec-copy,hevc_mediacodec-mediacodec"
        for (sdk in listOf(30, 36)) {
            val profile = MpvPlaybackProfile.choose(device(sdk = sdk))
            assertEquals(chain, profile.hardwareDecoder)
            assertEquals(chain, profile.mpvOptions()["hwdec"])
            assertEquals("h264,hevc,av1", profile.mpvOptions()["hwdec-codecs"])
        }
        assertEquals("mediacodec-copy", MpvPlaybackProfile.choose(device(sdk = 29)).hardwareDecoder)
        assertEquals("mediacodec-copy", MpvPlaybackProfile.choose(
            device(mimes = setOf("video/avc", "video/av01"))).hardwareDecoder)
        assertEquals("no", MpvPlaybackProfile.choose(device(), preferSoftwareDecode = true).mpvOptions()["hwdec"])
    }

    @Test fun softwareHintAndMissingHardwareKeepBundledSoftwareDecoderAvailable() {
        assertEquals("no", MpvPlaybackProfile.choose(device(), preferSoftwareDecode = true).hardwareDecoder)
        val missing = MpvPlaybackProfile.choose(device(mimes = emptySet()))
        assertEquals("no", missing.hardwareDecoder)
        assertFalse(missing.mpvOptions().containsKey("hwdec-codecs"))
    }

    @Test fun oldAndroidDoesNotProbeAv1HardwareAndCodecOrderIsStable() {
        val old = MpvPlaybackProfile.choose(device(sdk = 28))
        assertEquals(listOf("h264", "hevc"), old.hardwareCodecs)
        val modern = MpvPlaybackProfile.choose(device(mimes = linkedSetOf("video/av01", "video/hevc", "video/avc")))
        assertEquals(listOf("h264", "hevc", "av1"), modern.hardwareCodecs)
    }

    @Test fun networkCacheRefillsWithoutWaitingForNearEmptyOrDelayingTheFirstFrame() {
        for (device in listOf(device(lowRam = true), device(), device(memoryClass = 512, total = 8192, available = 4096))) {
            val profile = MpvPlaybackProfile.choose(device)
            val options = profile.mpvOptions()
            assertEquals("0", options["demuxer-hysteresis-bytes"])
            assertEquals("yes", options["cache-pause"])
            assertEquals("no", options["cache-pause-initial"])
            assertTrue(profile.forwardCacheMiB > 0 && profile.backCacheMiB > 0)
            assertTrue(profile.forwardCacheMiB + profile.backCacheMiB <= 120)
        }
    }

    @Test fun initialLoadAvoidsZeroSeekButPreservesExactOriginalResumePosition() {
        assertEquals("none", MpvPlaybackProfile.initialStartOption(0, serverConversion = false))
        assertEquals("none", MpvPlaybackProfile.initialStartOption(-1, serverConversion = false))
        assertEquals("1.001", MpvPlaybackProfile.initialStartOption(1_001, serverConversion = false))
        assertEquals("7200.125", MpvPlaybackProfile.initialStartOption(7_200_125, serverConversion = false))
        // Converted URLs already reopen at the requested source-clock start_ms.
        assertEquals("none", MpvPlaybackProfile.initialStartOption(7_200_125, serverConversion = true))
    }
}
