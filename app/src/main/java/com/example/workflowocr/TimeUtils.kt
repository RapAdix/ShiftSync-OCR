package com.example.workflowocr

import java.util.Locale

import com.example.workflowocr.util.AppLog
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

object TimeUtils {
    // Helper to convert "HH:mm" to minutes
    fun timeToMinutes(startTime: String, finishTime: String): Pair<Int, Int> {
        val startMins = parseTimeOrNull(startTime)
        val finishMins = parseTimeOrNull(finishTime)
        if (startMins == null || finishMins == null)
            return Pair(0, 0)

        return if (finishMins >= startMins) {
            Pair(startMins, finishMins)
        } else {
            // It's after midnight (e.g., start 18:00 and finish 01:00
            Pair(startMins, 24 * 60 + finishMins)
        }
    }

    fun parseTimeOrNull(time: String): Int? {
        // Strict format: "exactly 2 digits : exactly 2 digits"
        val regex = Regex("""^(\d{2}):(\d{2})$""")
        val match = regex.matchEntire(time) ?: return null

        val (hStr, mStr) = match.destructured
        val hours = hStr.toInt()
        val minutes = mStr.toInt()

        // Validate ranges
        if (hours !in 0..23 || minutes !in 0..59) return null

        return hours * 60 + minutes
    }

    fun minutesToTimeString(mins: Int): String {
        val h = (mins / 60) % 24
        val m = mins % 60
        return String.format(Locale.ROOT, "%02d:%02d", h, m)
    }

    fun currentTimeMinutes(): Int {
        val now = java.time.LocalTime.now()
        return now.hour * 60 + now.minute
    }

    fun round15(mins: Int): Int {
        return ((mins + 7) / 15) * 15
    }

    fun getClosestFullDate(dateStr: String, currentLocalDate: LocalDate = LocalDate.now()): LocalDate? {
        val parts = dateStr.split("-")
        val day = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val month = parts.getOrNull(1)?.toIntOrNull() ?: return null

        // 1. Resolve which absolute calendar year this string naturally belongs to
        val parsedDateInCurrentYear = try {
            LocalDate.of(currentLocalDate.year, month, day)
        } catch (e: Exception) {
            return null // Skip corrupt or impossible calendar combinations (e.g., 31-02)
        }

        // Project candidate options for boundaries calculation adjustments
        val relativePastYearDate = parsedDateInCurrentYear.minusYears(1)
        val relativeFutureYearDate = parsedDateInCurrentYear.plusYears(1)

        // Find which absolute year choice is closest to today's real target timeframe
        return listOf(relativePastYearDate, parsedDateInCurrentYear, relativeFutureYearDate)
            .minByOrNull { abs(ChronoUnit.DAYS.between(currentLocalDate, it)) } ?: run {
            AppLog.wSafe("Storage", "purgeExpiredSensitiveData: bestFitTrueDate is null") { "purgeExpiredSensitiveData: bestFitTrueDate is null for $dateStr" }
            parsedDateInCurrentYear
        }
    }

    /**
     * Solves the "ABC" ambiguity: Is it AB-C or A-BC?
     * Returns `null` if neither split yields a valid calendar date.
     */
    fun resolveThreeDigitDate(winner: String, now: LocalDate = LocalDate.now()): String? {
        if (winner.length != 3) return null
        val currentYear = now.year

        // Option A: Split 2-1 (Day AB, Month C)
        val dayA = winner.substring(0, 2).toIntOrNull() ?: return null
        val monthA = winner.substring(2, 3).toIntOrNull() ?: return null

        // Option B: Split 1-2 (Day A, Month BC)
        val dayB = winner.substring(0, 1).toIntOrNull() ?: return null
        val monthB = winner.substring(1, 3).toIntOrNull() ?: return null

        /** Helper to check if a (day, month) combo is a real calendar date */
        fun tryParse(d: Int, m: Int): LocalDate? {
            return try {
                if (m !in 1..12) return null
                LocalDate.of(currentYear, m, d)
            } catch (_: Exception) {
                null
            }
        }

        val dateA = tryParse(dayA, monthA)
        val dateB = tryParse(dayB, monthB)

        val formatter = StorageManager.storageDateFormatter()
        return when {
            // Only one is a valid calendar date
            dateA != null && dateB == null -> dateA.format(formatter)
            dateA == null && dateB != null -> dateB.format(formatter)

            // Both are valid (e.g. "112" -> 11-Feb or 1-Dec). Pick the one closer to today.
            dateA != null && dateB != null -> {
                val diffA = abs(ChronoUnit.DAYS.between(now, dateA))
                val diffB = abs(ChronoUnit.DAYS.between(now, dateB))

                if (diffA <= diffB) dateA.format(formatter) else dateB.format(formatter)
            }

            // Neither is a valid date (e.g. "329" -> 32-9 is impossible, 3-29 is impossible)
            else -> null
        }
    }
}
