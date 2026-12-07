package com.example.workflowocr

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class CellAnalyzerDirectionalDpInstrumentedTest {

    /**
     * Exact reference implementation of the original 3D-array directionalDp + max reduction
     * to verify bit-for-bit equivalence of the 6-row ring-buffer optimization.
     */
    private fun referenceDirectionalDpMaxLength(pixels: ByteArray, rows: Int, cols: Int): Double {
        if (rows <= 0 || cols <= 0) return 0.0
        val dp = Array(rows) { Array(cols) { DoubleArray(11) } }
        for (row in 0 until rows) for (col in 0 until cols) for (direction in 1 until 11) {
            val (dr, dc) = if (direction <= 5) 5 to direction else 4 - (direction - 6) to 5
            val endRow = row - dr
            val endCol = col + dc
            if (endRow < 0 || endCol >= cols) continue
            val (whitePixels, directLength) = referenceWhiteRun(pixels, rows, cols, row, col, endRow, endCol)
            val stepCount = maxOf(abs(dr), abs(dc))
            val stepLength = hypot(dr.toDouble(), dc.toDouble())
            val continued = if (whitePixels == stepCount + 1) {
                when (direction) {
                    1 -> maxOf(dp[endRow][endCol][1], dp[endRow][endCol][2])
                    10 -> maxOf(dp[endRow][endCol][9], dp[endRow][endCol][10])
                    else -> maxOf(
                        dp[endRow][endCol][direction - 1],
                        dp[endRow][endCol][direction],
                        dp[endRow][endCol][direction + 1]
                    )
                }
            } else 0.0
            dp[row][col][direction] = maxOf(directLength, continued + stepLength)
        }
        return (1..9).maxOf { direction ->
            dp.maxOf { row -> row.maxOf { values -> values[direction] } }
        }
    }

    private fun referenceWhiteRun(
        pixels: ByteArray,
        rows: Int,
        cols: Int,
        row: Int,
        col: Int,
        endRow: Int,
        endCol: Int
    ): Pair<Int, Double> {
        val steps = maxOf(abs(endRow - row), abs(endCol - col))
        var count = 0
        for (step in 0..steps) {
            val r = row + (endRow - row) * step / steps.coerceAtLeast(1)
            val c = col + (endCol - col) * step / steps.coerceAtLeast(1)
            var isWhite = false
            for (nr in (r - 1).coerceAtLeast(0)..(r + 1).coerceAtMost(rows - 1)) {
                for (nc in (c - 1).coerceAtLeast(0)..(c + 1).coerceAtMost(cols - 1)) {
                    if ((pixels[nr * cols + nc].toInt() and 0xFF) == 255) isWhite = true
                }
            }
            if (isWhite) count++ else break
        }
        val geometricStep = hypot((endRow - row).toDouble(), (endCol - col).toDouble()) / steps.coerceAtLeast(1)
        return count to (count - 1).coerceAtLeast(0) * geometricStep
    }

    @Test
    fun ringBufferMatchesReferenceOnRandomGridsAcrossRingWraparound() {
        val rng = Random(42)
        val sizes = listOf(
            0 to 0,
            1 to 1,
            5 to 5,
            6 to 6,
            7 to 7,
            12 to 18,
            25 to 40,
            64 to 130
        )
        val densities = listOf(0.0, 0.08, 0.25, 0.6, 1.0)
        for ((rows, cols) in sizes) {
            for (density in densities) {
                val pixels = ByteArray(rows * cols) {
                    if (rng.nextDouble() < density) 0xFF.toByte() else 0
                }
                val expected = referenceDirectionalDpMaxLength(pixels, rows, cols)
                val actual = CellAnalyzer.directionalDpMaxLength(pixels, rows, cols)
                assertEquals(
                    "Mismatch for ${rows}x${cols} at density=$density",
                    expected,
                    actual,
                    1e-12
                )
            }
        }
    }

    @Test
    fun detectsLongDiagonalCrossingAcrossMultipleRingCycles() {
        val rows = 60
        val cols = 120
        val pixels = ByteArray(rows * cols)
        // Draw a bottom-left to top-right diagonal stroke spanning 50 rows
        for (i in 0 until 50) {
            val r = 55 - i
            val c = 10 + i * 2
            pixels[r * cols + c] = 0xFF.toByte()
        }
        val expected = referenceDirectionalDpMaxLength(pixels, rows, cols)
        val actual = CellAnalyzer.directionalDpMaxLength(pixels, rows, cols)
        assertEquals(expected, actual, 1e-12)
        assertTrue("Expected long diagonal run, got $actual", actual > 90.0)
    }

    @Test
    fun staleRingBufferValuesDoNotLeakIntoEmptyLowerRows() {
        val rows = 24
        val cols = 40
        val pixels = ByteArray(rows * cols)
        // Fill top 6 rows with white, leave remaining rows completely blank
        for (r in 0 until 6) {
            for (c in 0 until cols) {
                pixels[r * cols + c] = 0xFF.toByte()
            }
        }
        val expected = referenceDirectionalDpMaxLength(pixels, rows, cols)
        val actual = CellAnalyzer.directionalDpMaxLength(pixels, rows, cols)
        assertEquals(expected, actual, 1e-12)
    }
}
