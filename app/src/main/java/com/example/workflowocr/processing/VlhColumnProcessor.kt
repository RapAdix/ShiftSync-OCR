package com.example.workflowocr.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.example.workflowocr.TextProcessor
import com.example.workflowocr.VlhColumnConfig
import com.example.workflowocr.util.AppLog
import com.google.mlkit.vision.text.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * VLH column-level OCR extraction, monotonic validation helpers, and second-pass ML Kit
 * re-OCR over cropped ephemeral VLH GC-cell snippets.
 *
 * Second-pass re-OCR targets missed (`0`) cells and both sides of any non-monotonic drop
 * (catching both dropped cells and misread spikes above a drop). Valid positive integer
 * reads are accepted unconditionally without rejecting against neighbors, since a neighbor
 * row may itself have been misread; any remaining discrepancy is still highlighted in the
 * VLH column editor alongside its snippet.
 */
object VlhColumnProcessor {

    private const val TAG = "VLH_REOCR"
    private const val FALLBACK_SCALE = 2
    private const val FALLBACK_PADDING_PX = 48
    private const val MAX_VALID_GC_VALUE = 9999

    data class ReOcrResult(
        val columns: List<VlhColumnConfig>,
        val checkedCells: Int,
        val updatedCells: Int,
        val elapsedMs: Long
    )

    // A lightweight helper class to pair data with physical image coordinates
    private data class SpatialDetection(
        val value: Int,
        val centerY: Float,
        val boxHeight: Int
    )

    fun isValueDropping(previousValue: Int?, currentValue: Int): Boolean =
        previousValue != null && previousValue > currentValue

    fun isRowDropping(rows: List<Int>, index: Int): Boolean =
        index > 0 && index < rows.size && isValueDropping(rows[index - 1], rows[index])

    /**
     * Extracts text from a cropped bitmap column using ML Kit, calculates the true
     * structural row spacing using median distance analysis, fills missing intermediate
     * rows with 0s, and pads empty space at the top of the image with leading zeros.
     */
    suspend fun extractAndExtrapolateIntRows(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        totalConfiguredMaxRows: Int = 100 // Safeguard limit to avoid over-allocating lines
    ): List<Int> = withContext(Dispatchers.IO) {

        val targetX = x.coerceIn(0, bitmap.width - 1)
        val targetY = y.coerceIn(0, bitmap.height - 1)
        val targetW = w.coerceIn(1, bitmap.width - targetX)
        val targetH = h.coerceIn(1, bitmap.height - targetY)

        val croppedColumn = Bitmap.createBitmap(bitmap, targetX, targetY, targetW, targetH)
        val visionText = try {
            TextProcessor.recognizeBitmap(croppedColumn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.eSafe("VlhColumnProcessor", "OCR Processing crashed", e)
            null
        } finally {
            if (croppedColumn != bitmap) {
                croppedColumn.recycle()
            }
        }

        if (visionText == null || visionText.textBlocks.isEmpty()) {
            AppLog.wSafe("VlhColumnProcessor", "extractAndExtrapolateIntRows: visionText is empty, exiting early")
            return@withContext emptyList()
        }

        // Collect digits and harvest their absolute central Y pixel coordinates
        val rawDetections = mutableListOf<SpatialDetection>()

        visionText.textBlocks.flatMap { it.lines }.forEach { visionLine ->
            val rawLineText = visionLine.text.trim()
            val neutralizedText = TextProcessor.coerceDigits(rawLineText)
                .filter { it.isDigit() }

            val parsedInt = neutralizedText.toIntOrNull()
            val boundingBox = visionLine.boundingBox

            if (parsedInt != null && boundingBox != null) {
                val centerY = boundingBox.top + (boundingBox.height() / 2f)
                rawDetections.add(SpatialDetection(parsedInt, centerY, boundingBox.height()))
            }
        }

        // Sort rows strictly from the top of the image to the bottom
        val sortedDetections = rawDetections.sortedBy { it.centerY }
        if (sortedDetections.isEmpty()) return@withContext emptyList()

        // Calculate the MEDIAN distance between sequential rows
        val distances = mutableListOf<Float>()
        for (i in 0 until sortedDetections.size - 1) {
            val deltaY = sortedDetections[i + 1].centerY - sortedDetections[i].centerY
            if (deltaY > 5f) { // Ignore overlapping detections of the same line text bubble
                distances.add(deltaY)
            }
        }

        // Establish the calculated baseline stride height of a single cell grid row
        val medianRowStrideHeight = if (distances.isNotEmpty()) {
            distances.sorted()[distances.size / 2]
        } else {
            AppLog.wSafe("VlhColumnProcessor", "Cannot extrapolate IntRows because there is only one number in the whole column")
            return@withContext List(1) { sortedDetections[0].value }
        }

        AppLog.iSafe("VlhColumnProcessor", "Calculated Median Row Stride Height: $medianRowStrideHeight px")

        // Filling Part One: Calculate how many missing 0s fit between top of image (Y=0) and first detected item
        val firstDetection = sortedDetections.first()

        // Image should be cropped tightly, dividing the space by the row stride reveals skipped leading lines
        val leadingZerosCount = (firstDetection.centerY / medianRowStrideHeight).toInt()

        val finalExtrapolatedRows = mutableListOf<Int>()
        repeat(leadingZerosCount) {
            finalExtrapolatedRows.add(0)
        }

        // Filling Part Two: Reconstruct intermediate gaps down the column chain sequentially
        var expectedVirtualY = firstDetection.centerY

        for (i in sortedDetections.indices) {
            val currentDetection = sortedDetections[i]

            // Calculate if a gap exists between our rolling virtual position tracker and the current detection
            val pixelGap = currentDetection.centerY - expectedVirtualY

            if (pixelGap >= (medianRowStrideHeight * 1.5f)) {
                // Determine exactly how many zero slots were skipped over
                val missingRowsCount = (pixelGap / medianRowStrideHeight).roundToInt()
                repeat(missingRowsCount) {
                    if (finalExtrapolatedRows.size < totalConfiguredMaxRows) {
                        finalExtrapolatedRows.add(0)
                    }
                }
            }

            // Append the actual number ML Kit read successfully
            if (finalExtrapolatedRows.size < totalConfiguredMaxRows) {
                finalExtrapolatedRows.add(currentDetection.value)
            }

            // Lock tracking center directly onto the item we just processed
            expectedVirtualY = currentDetection.centerY + medianRowStrideHeight
        }

        AppLog.d("DEBUG") { "Final Processed Column List: $finalExtrapolatedRows" }
        return@withContext finalExtrapolatedRows
    }

    /**
     * Identifies row indices in a VLH GC column that warrant a 2nd-pass OCR check:
     * 1. Every `0` cell (missed OCR or printed `0`).
     * 2. Both endpoints `(r, nextNonZero)` whenever a non-zero cell is strictly greater
     *    than the next non-zero cell below it — this catches both dropped cells and
     *    misread spikes (even when separated by one or more `0` cells) without touching
     *    healthy monotonic cells before a `0`.
     */
    fun findSuspiciousRowIndices(rows: List<Int>): Set<Int> {
        if (rows.isEmpty()) return emptySet()
        val targets = linkedSetOf<Int>()
        var lastNonZeroIdx = -1

        for (r in rows.indices) {
            val value = rows[r]
            if (value == 0) {
                targets.add(r)
            } else {
                if (lastNonZeroIdx >= 0 && rows[lastNonZeroIdx] > value) {
                    targets.add(lastNonZeroIdx)
                    targets.add(r)
                }
                lastNonZeroIdx = r
            }
        }
        return targets
    }

    /**
     * Parses a single-cell OCR string into a non-negative GC integer (`0..9999`),
     * applying conservative single-character OCR digit coercion (`O/o -> 0`,
     * `l/I/| -> 1`, `S/s -> 5`, `B -> 8`) and ignoring spaces.
     */
    fun parseCoercedInt(text: String): Int? {
        val compact = text.filter { !it.isWhitespace() }
        if (compact.isEmpty()) return null
        val coerced = buildString(compact.length) {
            for (ch in compact) {
                when (ch) {
                    in '0'..'9' -> append(ch)
                    'O', 'o' -> append('0')
                    'l', 'I', '|' -> append('1')
                    'S', 's' -> append('5')
                    'B' -> append('8')
                    else -> return null
                }
            }
        }
        val parsed = coerced.toIntOrNull() ?: return null
        return parsed.takeIf { it in 0..MAX_VALID_GC_VALUE }
    }

    /**
     * Given `(parsedValue, verticalCenterY)` candidates extracted from a cell snippet,
     * selects the candidate closest to [imageCenterY] so any accidental top/bottom row
     * bleed is ignored.
     */
    fun selectCentermostInt(candidates: List<Pair<Int, Float>>, imageCenterY: Float): Int? {
        return candidates.minByOrNull { (_, centerY) -> abs(centerY - imageCenterY) }?.first
    }

    /**
     * Runs 2nd-pass ML Kit OCR on suspicious cells across [columns] using their saved
     * ephemeral snippet files. Runs raw cropped bitmaps first and only falls back to a
     * 2x upscaled + white-padded bitmap when the raw pass returns no valid integer.
     */
    suspend fun refineColumns(
        columns: List<VlhColumnConfig>,
        snippetPathsByColumn: List<List<String?>>
    ): ReOcrResult = withContext(Dispatchers.Default) {
        val startTime = System.currentTimeMillis()
        var checkedCells = 0
        var updatedCells = 0

        val refinedColumns = columns.mapIndexed { colIdx, column ->
            val snippetPaths = snippetPathsByColumn.getOrNull(colIdx).orEmpty()
            if (column.scannedRows.isEmpty() || snippetPaths.isEmpty()) {
                return@mapIndexed column
            }

            val targetRows = findSuspiciousRowIndices(column.scannedRows)
            if (targetRows.isEmpty()) {
                return@mapIndexed column
            }

            val updatedRows = column.scannedRows.toMutableList()
            for (rowIdx in targetRows) {
                val snippetPath = snippetPaths.getOrNull(rowIdx) ?: continue
                val rawBitmap = BitmapFactory.decodeFile(snippetPath) ?: continue
                checkedCells++
                try {
                    val recognized = recognizeCellBitmap(rawBitmap)
                    if (recognized != null && recognized > 0 && recognized != updatedRows[rowIdx]) {
                        updatedRows[rowIdx] = recognized
                        updatedCells++
                    }
                } finally {
                    rawBitmap.recycle()
                }
            }
            column.copy(scannedRows = updatedRows)
        }

        val elapsedMs = System.currentTimeMillis() - startTime
        ReOcrResult(
            columns = refinedColumns,
            checkedCells = checkedCells,
            updatedCells = updatedCells,
            elapsedMs = elapsedMs
        )
    }

    private suspend fun recognizeCellBitmap(rawBitmap: Bitmap): Int? {
        val rawResult = runMlKitAndParse(rawBitmap)
        if (rawResult != null) return rawResult

        val paddedBitmap = createUpscaledPaddedBitmap(rawBitmap)
        return try {
            runMlKitAndParse(paddedBitmap)
        } finally {
            paddedBitmap.recycle()
        }
    }

    private suspend fun runMlKitAndParse(bitmap: Bitmap): Int? {
        return try {
            val visionText = TextProcessor.recognizeBitmap(bitmap)
            extractBestInt(visionText, bitmap.height / 2f)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.wSafe(TAG, "Second-pass ML Kit call failed for snippet", e)
            null
        }
    }

    private fun extractBestInt(visionText: Text, imageCenterY: Float): Int? {
        val candidates = mutableListOf<Pair<Int, Float>>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val parsed = parseCoercedInt(line.text) ?: continue
                val centerY = line.boundingBox?.exactCenterY() ?: imageCenterY
                candidates.add(parsed to centerY)
            }
        }
        if (candidates.isNotEmpty()) {
            return selectCentermostInt(candidates, imageCenterY)
        }
        return parseCoercedInt(visionText.text)
    }

    private fun createUpscaledPaddedBitmap(source: Bitmap): Bitmap {
        val scaledW = (source.width * FALLBACK_SCALE).coerceAtLeast(1)
        val scaledH = (source.height * FALLBACK_SCALE).coerceAtLeast(1)
        val outW = scaledW + FALLBACK_PADDING_PX * 2
        val outH = scaledH + FALLBACK_PADDING_PX * 2
        val outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val destRect = Rect(
            FALLBACK_PADDING_PX,
            FALLBACK_PADDING_PX,
            FALLBACK_PADDING_PX + scaledW,
            FALLBACK_PADDING_PX + scaledH
        )
        canvas.drawBitmap(source, null, destRect, paint)
        return outBitmap
    }
}
