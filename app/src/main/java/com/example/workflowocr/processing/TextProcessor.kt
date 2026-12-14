package com.example.workflowocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import com.example.workflowocr.util.AppLog
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.opencv.core.Mat
import org.opencv.core.Rect
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/** Pure-Kotlin 2D point representing an OCR text quadrilateral corner. */
data class Point2D(val x: Float, val y: Float)

/** Represents a single OCR text element box with quadrilateral corner points. */
data class TextBox(val text: String, val corners: Array<Point2D>) {
    constructor(left: Double, top: Double, right: Double, bottom: Double, text: String = "") : this(
        text = text,
        corners = arrayOf(
            Point2D(left.toFloat(), top.toFloat()),
            Point2D(right.toFloat(), top.toFloat()),
            Point2D(right.toFloat(), bottom.toFloat()),
            Point2D(left.toFloat(), bottom.toFloat())
        )
    )

    val centerX get() = corners.map { it.x }.average()
    val centerY get() = corners.map { it.y }.average()
    val left get() = corners.minOf { it.x }.toDouble()
    val right get() = corners.maxOf { it.x }.toDouble()
    val top get() = corners.minOf { it.y }.toDouble()
    val bottom get() = corners.maxOf { it.y }.toDouble()

    /** Cleaned alphanumeric tokens for robust header matching (e.g. "POSITIONS", "GC", "START"). */
    val tokens get() = text.uppercase(Locale.ROOT).split(Regex("[^A-Z0-9]+")).filter(String::isNotBlank)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as TextBox
        if (text != other.text) return false
        if (!corners.contentEquals(other.corners)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = (31 * result) + corners.contentHashCode()
        return result
    }
}

object TextProcessor {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    class CouldNotDetermineDateException(message: String) : Exception(message)

    suspend fun extractTextFromCells(
        cells: Array<Array<TableDetector.TableCell>>,
        bitmap: Bitmap,
        specificCols: List<Int>? = null
    ): Array<Array<String>> = withContext(Dispatchers.IO) {
        if (cells.isEmpty()) return@withContext emptyArray()
        val results = Array<Array<String>>(cells.size) {Array<String>(cells[0].size) {""} }
        val matrix = Matrix().apply { postScale(2f, 2f) } // 2x Zoom

        val cols = specificCols ?: cells[0].indices
        for (row in cells.indices) {
            for (col in cols) {
                results[row][col] = extractTextFromCell(cells[row][col], bitmap, matrix)
            }
        }

        return@withContext results
    }

    /**
     * Recognizes each requested table column once at 1.5x scale, then falls back to
     * the established 2x per-cell OCR only when the column pass found no text for a cell.
     * A 2x column scale was another promising candidate during evaluation.
     */
    suspend fun extractTextFromColumns(
        cells: Array<Array<TableDetector.TableCell>>,
        bitmap: Bitmap,
        specificCols: List<Int>? = null
    ): Array<Array<String>> = withContext(Dispatchers.IO) {
        AppLog.iSafe("TextProcessor", "Column OCR start: cols=$specificCols, rows=${cells.size}, bitmap=${bitmap.width}x${bitmap.height}")
        // First do the inexpensive pass: ML Kit is invoked once per requested column.
        val results = extractTextFromColumnsAtScale(cells, bitmap, specificCols, 1.5f)
        if (cells.isEmpty()) return@withContext results

        val cols = specificCols ?: cells[0].indices
        val fallbackMatrix = Matrix().apply { postScale(2f, 2f) }
        var fallbackCount = 0
        cells.indices.forEach { row ->
            cols.forEach { col ->
                // A blank result means that the column-OCR found no Text element whose center
                // fell inside this cell. Try to recognize only that cell.
                if (results[row][col].isBlank()) {
                    fallbackCount++
                    results[row][col] = extractTextFromCell(cells[row][col], bitmap, fallbackMatrix)
                }
            }
        }
        AppLog.iSafe("TextProcessor", "Column OCR done: fallbackCells=$fallbackCount")
        return@withContext results
    }

    /**
     * Performs the column part of [extractTextFromColumns]. The cells keep coordinates
     * relative to the original bitmap throughout; only the temporary column crop is scaled.
     */
    private suspend fun extractTextFromColumnsAtScale(
        cells: Array<Array<TableDetector.TableCell>>,
        bitmap: Bitmap,
        specificCols: List<Int>?,
        scale: Float
    ): Array<Array<String>> = withContext(Dispatchers.IO) {
        if (cells.isEmpty()) return@withContext emptyArray()
        val results = Array(cells.size) { Array(cells[0].size) { "" } }
        val cols = (specificCols ?: cells[0].indices).toSet()
        val detectionsByCell = mutableMapOf<Pair<Int, Int>, MutableList<PositionedText>>()
        val upscaleMatrix = Matrix().apply { postScale(scale, scale) }

        cols.forEach { col ->
            // One rectangular crop covers every row in this column. The small inset keeps
            // the surrounding table borders out of the OCR input.
            val bounds = cells.map { getRectForCell(it[col]) }
            val padding = 3
            val left = (bounds.minOf { it.x } + padding).coerceIn(0, bitmap.width - 1)
            val top = (bounds.minOf { it.y } + padding).coerceIn(0, bitmap.height - 1)
            val right = (bounds.maxOf { it.x + it.width } - padding).coerceIn(left + 1, bitmap.width)
            val bottom = (bounds.maxOf { it.y + it.height } - padding).coerceIn(top + 1, bitmap.height)
            val columnBitmap = ensureMinMlKitSize(
                Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top, upscaleMatrix, true)
            )
            try {
                recognize(InputImage.fromBitmap(columnBitmap, 0))?.let { visionText ->
                    // ML Kit reports positions inside the scaled crop. Convert them back to
                    // original-bitmap coordinates before deciding which table cell owns them.
                    addRecognizedElements(
                        visionText, cells, setOf(col), detectionsByCell,
                        xOffset = left.toDouble(), yOffset = top.toDouble(), scale = scale.toDouble()
                    )
                }
            } finally {
                columnBitmap.recycle()
            }
        }

        // A cell may receive several words. Reassemble them into the same reading order
        // in which they appeared within its ML Kit lines.
        detectionsByCell.forEach { (position, detections) ->
            val (row, col) = position
            results[row][col] = joinDetectedText(detections)
        }
        return@withContext results
    }

    private suspend fun extractTextFromCell(
        cell: TableDetector.TableCell,
        bitmap: Bitmap,
        upscaleMatrix: Matrix
    ): String = withContext(Dispatchers.IO) {
        val rect = getRectForCell(cell)

        // Inset to avoid table lines
        val padding = 3
        val x = (rect.x + padding).coerceIn(0, bitmap.width - 1)
        val y = (rect.y + padding).coerceIn(0, bitmap.height - 1)
        val w = (rect.width - 2 * padding).coerceIn(1, bitmap.width - x)
        val h = (rect.height - 2 * padding).coerceIn(1, bitmap.height - y)

        try {
            // Upscale for better recognition and pad if smaller than ML Kit's 32x32 minimum
            val upscaled = ensureMinMlKitSize(
                Bitmap.createBitmap(bitmap, x, y, w, h, upscaleMatrix, true)
            )
            return@withContext try {
                val inputImage = InputImage.fromBitmap(upscaled, 0)
                recognize(inputImage)?.text ?: ""
            } finally {
                upscaled.recycle()
            }
        } catch (_: Exception) {
            return@withContext ""
        }
    }

    /** A recognized word plus enough original-bitmap position data to rebuild its text order. */
    private data class PositionedText(
        val text: String,
        val lineId: Int,
        val lineTop: Int,
        val lineLeft: Int,
        val elementLeft: Int
    )

    /**
     * Keep words detected in one ML Kit line together, then order lines top-to-bottom
     * and words left-to-right. Sorting each word solely by Y would mix words from one
     * line when ML Kit gives their boxes slightly different vertical positions.
     */
    private fun joinDetectedText(detections: List<PositionedText>): String = detections
        .groupBy { it.lineId }
        .values
        .sortedWith(compareBy<List<PositionedText>> { it.first().lineTop }.thenBy { it.first().lineLeft })
        .joinToString("\n") { line ->
            line.sortedBy { it.elementLeft }.joinToString(" ") { it.text }
        }

    private fun addRecognizedElements(
        visionText: Text,
        cells: Array<Array<TableDetector.TableCell>>,
        targetCols: Set<Int>,
        detectionsByCell: MutableMap<Pair<Int, Int>, MutableList<PositionedText>>,
        xOffset: Double = 0.0,
        yOffset: Double = 0.0,
        scale: Double = 1.0
    ) {
        // ML Kit's Elements are used rather than whole Lines because one detected line can
        // extend across adjacent table cells, while individual elements have separate boxes.
        fun assignText(text: String, box: android.graphics.Rect, lineId: Int, lineBox: android.graphics.Rect) {
            // The element centre is a stable rule for assigning text that touches a cell edge.
            val centerX = xOffset + (box.left + box.width() / 2.0) / scale
            val centerY = yOffset + (box.top + box.height() / 2.0) / scale
            val target = findContainingCell(cells, targetCols, centerX, centerY) ?: return
            detectionsByCell.getOrPut(target) { mutableListOf() } += PositionedText(
                text,
                lineId,
                (yOffset + lineBox.top / scale).roundToInt(),
                (xOffset + lineBox.left / scale).roundToInt(),
                (xOffset + box.left / scale).roundToInt()
            )
        }

        visionText.textBlocks.flatMap { it.lines }.forEachIndexed { lineId, line ->
            val lineBox = line.boundingBox ?: return@forEachIndexed
            if (line.elements.isEmpty()) {
                assignText(line.text, lineBox, lineId, lineBox)
            } else {
                line.elements.forEach { element ->
                    element.boundingBox?.let { assignText(element.text, it, lineId, lineBox) }
                }
            }
        }
    }

    private const val MIN_MLKIT_DIMENSION = 32

    private fun ensureMinMlKitSize(source: Bitmap): Bitmap {
        if (source.width >= MIN_MLKIT_DIMENSION && source.height >= MIN_MLKIT_DIMENSION) {
            return source
        }
        val padded = Bitmap.createBitmap(
            maxOf(source.width, MIN_MLKIT_DIMENSION),
            maxOf(source.height, MIN_MLKIT_DIMENSION),
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, null)
        source.recycle()
        return padded
    }

    /**
     * Runs ML Kit text recognition on [bitmap] using the shared long-lived [recognizer].
     * Throws on ML Kit failure so callers can handle or report errors explicitly.
     */
    suspend fun recognizeBitmap(bitmap: Bitmap): Text = suspendCancellableCoroutine { continuation ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { continuation.resume(it) }
            .addOnFailureListener { continuation.resumeWithException(it) }
    }

    /**
     * Recognizes text boxes inside a small [region] of [gray] (avoiding full-page bitmap allocation),
     * upscales the crop 1.5x for reliable recognition, and maps element boxes back to [gray] coordinates.
     */
    fun detectTextBoxes(gray: Mat, region: Rect): List<TextBox> {
        if (region.width <= 0 || region.height <= 0 || gray.empty()) return emptyList()
        val x = region.x.coerceIn(0, gray.cols() - 1)
        val y = region.y.coerceIn(0, gray.rows() - 1)
        val w = region.width.coerceIn(1, gray.cols() - x)
        val h = region.height.coerceIn(1, gray.rows() - y)
        val scale = 1.5f
        val subMat = gray.submat(Rect(x, y, w, h))
        var rawBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        return try {
            rawBitmap = ImageProcessor.matToBitmap(subMat)
            val matrix = Matrix().apply { postScale(scale, scale) }
            scaledBitmap = ensureMinMlKitSize(
                Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
            )
            val visionText = runBlocking { recognize(InputImage.fromBitmap(scaledBitmap, 0)) }
                ?: return emptyList()

            val boxes = mutableListOf<TextBox>()
            fun addBox(text: String, cornerPoints: Array<android.graphics.Point>?, boundingBox: android.graphics.Rect?) {
                if (cornerPoints != null && cornerPoints.size == 4) {
                    boxes += TextBox(
                        text = text,
                        corners = Array(4) { i ->
                            Point2D(
                                (x + cornerPoints[i].x / scale.toDouble()).toFloat(),
                                (y + cornerPoints[i].y / scale.toDouble()).toFloat()
                            )
                        }
                    )
                } else if (boundingBox != null) {
                    boxes += TextBox(
                        left = x + boundingBox.left / scale.toDouble(),
                        top = y + boundingBox.top / scale.toDouble(),
                        right = x + boundingBox.right / scale.toDouble(),
                        bottom = y + boundingBox.bottom / scale.toDouble(),
                        text = text
                    )
                }
            }
            visionText.textBlocks.flatMap { it.lines }.forEach { line ->
                if (line.elements.isEmpty()) {
                    addBox(line.text, line.cornerPoints, line.boundingBox)
                } else {
                    line.elements.forEach { element ->
                        addBox(element.text, element.cornerPoints, element.boundingBox)
                    }
                }
            }
            boxes
        } catch (e: Exception) {
            AppLog.wSafe("TextProcessor", "Spurious-line OCR box check failed: ${e.message}")
            emptyList()
        } finally {
            scaledBitmap?.recycle()
            rawBitmap?.recycle()
            subMat.release()
        }
    }

    private suspend fun recognize(inputImage: InputImage): Text? =
        suspendCancellableCoroutine { cont ->
            recognizer.process(inputImage)
                .addOnSuccessListener { cont.resume(it) {} }
                .addOnFailureListener { error ->
                    val details = if (error is MlKitException) {
                        "OCR processing failed (code=${error.errorCode}, size=${inputImage.width}x${inputImage.height})"
                    } else {
                        "OCR processing failed (size=${inputImage.width}x${inputImage.height})"
                    }
                    AppLog.eSafe("TextProcessor", details, error)
                    cont.resume(null) {}
                }
        }

    private fun findContainingCell(
        cells: Array<Array<TableDetector.TableCell>>,
        targetCols: Set<Int>,
        x: Double,
        y: Double
    ): Pair<Int, Int>? {
        // Only requested columns participate, so text in other columns cannot be assigned here.
        cells.forEachIndexed { row, rowCells ->
            rowCells.forEachIndexed { col, cell ->
                if (col in targetCols && isPointInsideCell(x, y, cell)) return row to col
            }
        }
        return null
    }

    private fun isPointInsideCell(x: Double, y: Double, cell: TableDetector.TableCell): Boolean {
        // A point is inside a convex four-corner cell when it stays on the same side of
        // every edge. This also works for a slightly skewed table cell.
        val corners = arrayOf(cell.topLeft, cell.topRight, cell.bottomRight, cell.bottomLeft)
        var hasPositive = false
        var hasNegative = false
        corners.indices.forEach { index ->
            val first = corners[index]
            val second = corners[(index + 1) % corners.size]
            val cross = (second.x - first.x) * (y - first.y) - (second.y - first.y) * (x - first.x)
            if (cross > 0.0) hasPositive = true
            if (cross < 0.0) hasNegative = true
        }
        return !(hasPositive && hasNegative)
    }

    private fun getRectForCell(cell: TableDetector.TableCell) : Rect {
        val cellW = (Math.abs(cell.topRight.x - cell.topLeft.x) +
                Math.abs(cell.bottomRight.x - cell.bottomLeft.x)) / 2.0
        val cellH = (Math.abs(cell.bottomLeft.y - cell.topLeft.y) +
                Math.abs(cell.bottomRight.y - cell.topRight.y)) / 2.0
        return Rect(
            cell.topLeft.x.toInt(),
            cell.topLeft.y.toInt(),
            cellW.toInt(),
            cellH.toInt()
        )
    }

    fun refineTableData(rawGrid: Array<Array<String>>, settings: TableLayout): Array<Array<String>> {
        if (rawGrid.isEmpty()) return emptyArray()
        val refinedGrid = Array(rawGrid.size) { row ->
            Array(rawGrid[row].size) { col ->
                rawGrid[row][col]
            }
        }

        for (row in refinedGrid.indices) {
            // Skip header row
            if (row == 0) {
                continue
            }
            else {
                for (col in refinedGrid[row].indices) {
                    val ocrText = refinedGrid[row][col]
                    if (col == settings.timeStartCol || col == settings.timeEndCol) {
                        val time = repairTimeCols(ocrText)
                        val minutes = TimeUtils.parseTimeOrNull(time)
                        if (minutes != null && TimeUtils.round15(minutes) != minutes)
                            refinedGrid[row][col] = "X"
                        else
                            refinedGrid[row][col] = time
                    }
                }
            }
        }

        return refinedGrid
    }

    fun coerceDigits(text: String): String {
        return text.replace("g", "9")
            .replace("G", "6")
            .replace("S", "5")
            .replace("s", "5")
            .replace("z", "2")
            .replace("Z", "2")
            .replace("p", "0")
            .replace("O", "0")
            .replace("o", "0")
            .replace("Q", "0")
            .replace("D", "0")
            .replace("B", "8")
            .replace("b", "0")
            .replace("I", "1")
            .replace("i", "1")
            .replace("L", "1")
            .replace("l", "1")
    }

    @JvmName("coerceDigitsExt")
    fun String.coerceDigits(): String = coerceDigits(this)

    private fun repairTimeCols(text: String): String {
        // 1. Clean whitespace
        var cleaned = text.replace(" ", "").trim()

        // 2. Common hallucinations
        cleaned = cleaned.coerceDigits().replace(".", ":") // Common for ':' to be seen as '.'

        // 3. Force format logic (example: 12:00)
        val digits = cleaned.filter { it.isDigit() }
        if (digits.length == 4) { // the time is always written as 07:05 so anything other than 4 digits is not time
            val hh = digits.substring(0, 2).toInt()
            val mm = digits.substring(2, 4).toInt()
            if (hh in 0..23 && mm in 0..59) {
                return "${digits.substring(0, 2)}:${digits.substring(2)}"
            } else {
                return "X"
            }
        }

        // Check if UW/UWP/UBP/W/4N was written in this cell instead of the time
        val holidayLetters = "UWPMN"
        if (cleaned.any { it.uppercaseChar() in holidayLetters })
            return "W"
        return "X"
    }

    suspend fun determineDate(
        cells: Array<Array<TableDetector.TableCell>>,
        bitmap: Bitmap,
        settings: TableLayout
    ): String = withContext(Dispatchers.IO) {
        if (cells.isEmpty() || cells[0].size <= 4) {
            AppLog.wSafe("TextProcessor", "determineDate: Date detection impossible. cells array is (nearly) empty")
            throw CouldNotDetermineDateException("Cells array is empty")
        }
        val matrix = Matrix().apply { postScale(2f, 2f) } // 2x Zoom
        val text1 = extractTextFromCell(cells[0][settings.timeStartCol], bitmap, matrix)
        val text2 = extractTextFromCell(cells[0][settings.timeEndCol], bitmap, matrix)
        val text3 = extractTextFromCell(cells[0][settings.timeEndCol + 1], bitmap, matrix)
        val d1 = text1.take(6).filter { it.isDigit() }.take(4)
        val d2 = text2.take(6).filter { it.isDigit() }.take(4)
        val d3 = text3.take(6).filter { it.isDigit() }.take(4)

        val candidates = listOf(d1, d2, d3)

        val winner = candidates.groupBy { it }
            .entries
            .firstOrNull { it.value.size >= 2 }
            ?.key

        if (winner == null)
            throw CouldNotDetermineDateException("Date unknown. The candidates were [$d1] [$d2] [$d3]")

        val date = when (winner.length) {
            2, 4 -> {
                val half = winner.length / 2
                val day = winner.take(half).toIntOrNull()
                val month = winner.substring(half).toIntOrNull()
                if (day == null || month == null) {
                    throw CouldNotDetermineDateException("Date voting malfunction. The winner was $winner")
                }
                try {
                    java.time.MonthDay.of(month, day).format(StorageManager.storageDateFormatter())
                } catch (_: Exception) {
                    throw CouldNotDetermineDateException("Invalid calendar date from winner $winner")
                }
            }
            3 -> TimeUtils.resolveThreeDigitDate(winner)
                ?: throw CouldNotDetermineDateException("Could not resolve 3-digit date: $winner")
            else -> throw CouldNotDetermineDateException("Date voting malfunction. The winner was $winner")
        }
        return@withContext date
    }
}
