package io.mirr.shynigsy.updates

/** A monotonic, in-memory schedule for one app session. Manual checks bypass this schedule. */
internal class AutomaticUpdateSchedule {
    private var finishedAt: Long? = null
    private var failures = 0

    fun finished(nowMs: Long, success: Boolean) {
        finishedAt = nowMs
        failures = if (success) 0 else (failures + 1).coerceAtMost(4)
    }

    /** null means the current dialog, request or Android installer owns the flow. */
    fun waitMs(state: UpdateState, nowMs: Long, resumedAt: Long): Long? {
        if (state.visible) return null
        val last = finishedAt ?: 0L
        val interval = when (state.phase) {
            UpdatePhase.IDLE -> return 0L
            UpdatePhase.CURRENT -> if (last < resumedAt) 2 * MINUTE else 30 * MINUTE
            UpdatePhase.ERROR -> when (failures) {
                1 -> 30_000L
                2 -> 2 * MINUTE
                3 -> 10 * MINUTE
                else -> 30 * MINUTE
            }
            else -> return null
        }
        return (interval - (nowMs - last)).coerceAtLeast(0L)
    }

    private companion object { const val MINUTE = 60_000L }
}

internal fun updateFailureMessage(phase: UpdatePhase): String =
    if (phase == UpdatePhase.DOWNLOADING)
        "새 버전의 설치 파일을 받거나 검증하지 못했습니다. 연결과 저장 공간을 확인한 뒤 다시 시도해 주세요."
    else "새 버전 정보를 불러오지 못했습니다. 연결을 확인하고 잠시 후 다시 시도해 주세요."
