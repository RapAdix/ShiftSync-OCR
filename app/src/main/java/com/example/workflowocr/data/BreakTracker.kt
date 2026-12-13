package com.example.workflowocr

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale

@Serializable
data class EmployeeBreakRecord(
    val completedBreaks: Int = 0,
    val activeBreakStartEpochMs: Long? = null
)

@Serializable
data class DailyBreakState(
    val businessDate: String,
    val records: Map<String, EmployeeBreakRecord> = emptyMap()
)

object BreakTracker {
    const val MAX_BREAKS_PER_EMPLOYEE = 2
    const val OVERDUE_BREAK_MINUTES = 30
    const val FIRST_BREAK_MIN_SHIFT_MINUTES = 6 * 60 // 6.0h (inclusive)
    const val SECOND_BREAK_THRESHOLD_MINUTES = 9 * 60 + 15 // 9.25h
    /**
     * When true, the 2nd break is granted only for shifts strictly LONGER than
     * [SECOND_BREAK_THRESHOLD_MINUTES] (> 9.25h). Set to false to grant it at >= 9.25h.
     */
    const val SECOND_BREAK_REQUIRES_STRICTLY_LONGER = true

    /**
     * Resolves the active business date for a store operating from [openingHour] to [closingHour],
     * or `null` if [now] falls outside the active operating span.
     */
    fun resolveActiveBusinessDate(
        openingHour: Int,
        closingHour: Int,
        now: LocalDateTime = LocalDateTime.now()
    ): LocalDate? {
        return when {
            closingHour > openingHour -> {
                if (now.hour in openingHour until closingHour) now.toLocalDate() else null
            }
            closingHour < openingHour -> {
                when {
                    now.hour >= openingHour -> now.toLocalDate()
                    now.hour < closingHour -> now.toLocalDate().minusDays(1)
                    else -> null
                }
            }
            else -> now.toLocalDate()
        }
    }

    /**
     * Returns true iff [currentWorkingDate] matches the active business date at [now].
     */
    fun isWithinActiveBusinessSpan(
        currentWorkingDate: String?,
        openingHour: Int,
        closingHour: Int,
        now: LocalDateTime = LocalDateTime.now()
    ): Boolean {
        val activeDate = resolveActiveBusinessDate(openingHour, closingHour, now) ?: return false
        return currentWorkingDate == activeDate.format(StorageManager.storageDateFormatter())
    }

    /**
     * Computes break entitlement from shift duration using [FIRST_BREAK_MIN_SHIFT_MINUTES]
     * and [SECOND_BREAK_THRESHOLD_MINUTES] (strictly `>` when [SECOND_BREAK_REQUIRES_STRICTLY_LONGER]).
     */
    fun entitledBreakCount(startTime: String, finishTime: String): Int {
        if (TimeUtils.parseTimeOrNull(startTime) == null ||
            TimeUtils.parseTimeOrNull(finishTime) == null
        ) {
            return 0
        }
        val (startMins, finishMins) = TimeUtils.timeToMinutes(startTime, finishTime)
        val durationMins = finishMins - startMins
        val qualifiesForSecondBreak = if (SECOND_BREAK_REQUIRES_STRICTLY_LONGER) {
            durationMins > SECOND_BREAK_THRESHOLD_MINUTES
        } else {
            durationMins >= SECOND_BREAK_THRESHOLD_MINUTES
        }
        return when {
            durationMins < FIRST_BREAK_MIN_SHIFT_MINUTES -> 0
            qualifiesForSecondBreak -> 2
            else -> 1
        }
    }

    fun remainingBreakCount(entitled: Int, completed: Int): Int =
        (entitled - completed).coerceAtLeast(0)

    /**
     * Returns true if [now] falls within `[startTime, finishTime)` normalized onto the active business-day timeline.
     */
    fun isShiftActiveNow(
        startTime: String,
        finishTime: String,
        openingHour: Int,
        closingHour: Int,
        now: LocalDateTime = LocalDateTime.now()
    ): Boolean {
        if (TimeUtils.parseTimeOrNull(startTime) == null ||
            TimeUtils.parseTimeOrNull(finishTime) == null
        ) {
            return false
        }
        val (startMins, finishMins) = TimeUtils.timeToMinutes(startTime, finishTime)
        if (startMins == finishMins) return false

        var nowMins = now.hour * 60 + now.minute
        var adjStart = startMins
        var adjFinish = finishMins
        if (closingHour < openingHour) {
            if (now.hour < closingHour) {
                nowMins += 24 * 60
            }
            if (adjStart < closingHour * 60) {
                adjStart += 24 * 60
                adjFinish += 24 * 60
            }
        }
        return nowMins in adjStart until adjFinish
    }

    fun formatElapsedBreak(startEpochMs: Long, nowEpochMs: Long): String {
        val elapsedSec = ((nowEpochMs - startEpochMs) / 1000L).coerceAtLeast(0L)
        val hrs = elapsedSec / 3600L
        val mins = (elapsedSec % 3600L) / 60L
        val secs = elapsedSec % 60L
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    fun isBreakOverdue(startEpochMs: Long, nowEpochMs: Long): Boolean =
        (nowEpochMs - startEpochMs) >= OVERDUE_BREAK_MINUTES * 60_000L
}
