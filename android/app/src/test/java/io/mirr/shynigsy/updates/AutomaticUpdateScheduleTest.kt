package io.mirr.shynigsy.updates

import org.junit.Assert.*
import org.junit.Test

class AutomaticUpdateScheduleTest {
    private val schedule = AutomaticUpdateSchedule()
    private val current = UpdateState(UpdatePhase.CURRENT)
    private val error = UpdateState(UpdatePhase.ERROR)

    @Test fun freshSessionChecksAndFrequentActivityReturnsReuseTheLastResult() {
        assertEquals(0L, schedule.waitMs(UpdateState(), nowMs = 100L, resumedAt = 0L))
        schedule.finished(1_000, success = true)
        assertEquals(119_000L, schedule.waitMs(current, nowMs = 2_000, resumedAt = 1_999))
        assertEquals(0L, schedule.waitMs(current, nowMs = 121_000, resumedAt = 120_000))
        assertEquals(0L, schedule.waitMs(current, nowMs = 4_000_000, resumedAt = 3_999_000))
    }

    @Test fun uninterruptedBrowsingDoesNotPollEveryTwoMinutes() {
        schedule.finished(1_000, success = true)
        assertEquals(1_680_000L, schedule.waitMs(current, nowMs = 121_000, resumedAt = 0))
        assertEquals(0L, schedule.waitMs(current, nowMs = 1_801_000, resumedAt = 0))
    }

    @Test fun failureBackoffSurvivesForegroundTransitionsAndIsResetBySuccess() {
        var now = 100L
        for (backoff in listOf(30_000L, 120_000L, 600_000L, 1_800_000L, 1_800_000L)) {
            schedule.finished(now, success = false)
            assertEquals(backoff, schedule.waitMs(error, now, now))
            now += backoff
            assertEquals(1L, schedule.waitMs(error, now - 1, now - 1))
            assertEquals(0L, schedule.waitMs(error, now, now))
        }
        schedule.finished(now, success = true)
        schedule.finished(now + 1, success = false)
        assertEquals(30_000L, schedule.waitMs(error, now + 1, now))
    }

    @Test fun noAutomaticRestartDuringManualCheckDownloadOrAfterInstallerWasDismissed() {
        for (phase in UpdatePhase.values()) {
            assertNull(schedule.waitMs(UpdateState(phase, visible = true), Long.MAX_VALUE, 0))
        }
        for (phase in listOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.READY, UpdatePhase.INSTALLING)) {
            assertNull(schedule.waitMs(UpdateState(phase, visible = false), Long.MAX_VALUE, 0))
        }
    }

    @Test fun manualErrorsDistinguishLookupFromApkTransferWithoutExposingExceptionText() {
        assertTrue(updateFailureMessage(UpdatePhase.CHECKING).contains("버전 정보"))
        assertTrue(updateFailureMessage(UpdatePhase.DOWNLOADING).contains("설치 파일"))
    }
}
