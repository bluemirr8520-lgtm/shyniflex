package io.mirr.shynigsy.player

import org.junit.Assert.assertEquals
import org.junit.Test

class HlsLeaseTimingTest {
    @Test fun advertisedShorterLeaseAdvancesBothHeartbeatAndResumeRenewal() {
        val default = HlsLeaseTiming(90)
        assertEquals(30_000L, default.keepaliveMs)
        assertEquals(56_000L, default.backgroundRenewAfterMs)
        val shorter = HlsLeaseTiming(30)
        assertEquals(10_000L, shorter.keepaliveMs)
        assertEquals(16_000L, shorter.backgroundRenewAfterMs)
    }

    @Test fun impossibleShortLeaseRenewsOnEveryReturnAndInvalidValuesStayBounded() {
        assertEquals(1_000L, HlsLeaseTiming(1).keepaliveMs)
        assertEquals(0L, HlsLeaseTiming(1).backgroundRenewAfterMs)
        assertEquals(30_000L, HlsLeaseTiming(Int.MAX_VALUE).keepaliveMs)
        assertEquals(56_000L, HlsLeaseTiming(0).backgroundRenewAfterMs)
    }
}
