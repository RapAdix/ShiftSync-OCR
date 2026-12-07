package com.example.workflowocr

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.workflowocr.processing.VlhTableExtractor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.apache.poi.ss.usermodel.Cell
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Universal VLH Stage-1 evaluation test runner.
 *
 * Discovers `vlh_eval.json` manifests from both:
 * - `test_fixtures_public/vlh_eval/vlh_eval.json` (committed public fixtures)
 * - `test_fixtures_secret/vlh_eval/vlh_eval.json` (git-ignored private fixtures)
 *
 * Missing manifests or missing individual assets are skipped gracefully so the runner works in
 * both public CI environments and local environments with private fixtures.
 *
 * Manifest format (`vlh_eval.json`): JSON array of objects with fields:
 * - `name` (String): Base case identifier.
 * - `workbook` (String): Relative path (supports `../`) to the expected `.xlsx` workbook.
 * - `image` (String?, optional): Relative path to a single test image.
 * - `images` (List<String>, optional): Relative paths to multiple test images evaluated against
 *   the same workbook (expanded into `<name>/<filenameWithoutExt>` cases).
 * - `headerRowCount` (Int?, optional): Override header row count; auto-detected when omitted by
 *   finding the first row whose leading cell is an integer.
 * - `expectedColumnCount` (Int?, optional): Override expected column count; defaults to max row width.
 * - `ignoredRegions` (List<IgnoredRegion>, optional): `[{ column, startRow, endRow }]` data-row
 *   ranges (0-based after header rows) excluded from edit-distance scoring.
 *
 * Privacy guarantee: Only aggregate numeric metrics, dimensions, column indices, deskew angles,
 * and exception class/messages are logged or written to `vlh_eval_summary.txt`. No cell text,
 * header text, or raw OCR text is ever printed or persisted.
 */
@RunWith(AndroidJUnit4::class)
class VlhEvaluationTest {

    @Serializable
    private data class IgnoredRegion(val column: Int, val startRow: Int, val endRow: Int)

    @Serializable
    private data class EvalSpec(
        val name: String,
        val workbook: String,
        val image: String? = null,
        val images: List<String> = emptyList(),
        val headerRowCount: Int? = null,
        val expectedColumnCount: Int? = null,
        val ignoredRegions: List<IgnoredRegion> = emptyList()
    )

    private data class EvalCase(
        val name: String,
        val workbookAsset: String,
        val imageAsset: String,
        val headerRowCount: Int?,
        val expectedColumnCount: Int?,
        val ignoredRegions: List<IgnoredRegion>
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun resolveAssetPath(baseDir: String, relativePath: String): String {
        val stack = ArrayDeque<String>()
        for (segment in "$baseDir/$relativePath".split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        return stack.joinToString("/")
    }

    private fun discoverCases(assets: AssetManager): List<EvalCase> {
        val directories = listOf("test_fixtures_public/vlh_eval", "test_fixtures_secret/vlh_eval")
        val cases = mutableListOf<EvalCase>()
        for (dir in directories) {
            val jsonText = try {
                assets.open("$dir/vlh_eval.json").bufferedReader().use { it.readText() }
            } catch (_: FileNotFoundException) {
                continue
            }
            val specs = json.decodeFromString<List<EvalSpec>>(jsonText)
            for (spec in specs) {
                val workbookAsset = resolveAssetPath(dir, spec.workbook)
                val imageList = buildList {
                    spec.image?.let(::add)
                    addAll(spec.images)
                }
                for (imgPath in imageList) {
                    val fileNameWithoutExt = imgPath.substringAfterLast('/').substringBeforeLast('.')
                    val caseName = if (imageList.size == 1 && spec.image != null) {
                        spec.name
                    } else {
                        "${spec.name}/$fileNameWithoutExt"
                    }
                    cases += EvalCase(
                        name = caseName,
                        workbookAsset = workbookAsset,
                        imageAsset = resolveAssetPath(dir, imgPath),
                        headerRowCount = spec.headerRowCount,
                        expectedColumnCount = spec.expectedColumnCount,
                        ignoredRegions = spec.ignoredRegions
                    )
                }
            }
        }
        return cases
    }

    private fun assetExists(assets: AssetManager, path: String): Boolean = try {
        assets.open(path).use { true }
    } catch (_: FileNotFoundException) {
        false
    }

    private fun cellText(cell: Cell?): String = cell?.let {
        if (it.cellType == CellType.NUMERIC && it.numericCellValue % 1.0 == 0.0) {
            it.numericCellValue.toLong().toString()
        } else {
            it.toString().trim()
        }
    }.orEmpty()

    private fun normalize(text: String): String =
        text.lowercase(Locale.ROOT).replace(Regex("\\s+"), "").replace("o", "0")

    private fun levenshtein(first: String, second: String): Int {
        var previous = IntArray(second.length + 1) { it }
        first.forEachIndexed { row, firstChar ->
            val current = IntArray(second.length + 1)
            current[0] = row + 1
            second.forEachIndexed { column, secondChar ->
                current[column + 1] = minOf(
                    current[column] + 1,
                    previous[column + 1] + 1,
                    previous[column] + if (firstChar == secondChar) 0 else 1
                )
            }
            previous = current
        }
        return previous.last()
    }

    @Test
    fun evaluateAllVlhCases(): Unit = runBlocking {
        assertTrue("OpenCV initialization failed", OpenCVLoader.initLocal())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val cases = discoverCases(assets)
        val summaryLines = mutableListOf<String>()

        fun emit(line: String) {
            println("VLH_EVAL $line")
            summaryLines += line
        }

        if (cases.isEmpty()) {
            emit("STATUS=NO_MANIFESTS_FOUND")
        }

        for (evalCase in cases) {
            if (!assetExists(assets, evalCase.workbookAsset) || !assetExists(assets, evalCase.imageAsset)) {
                emit("[${evalCase.name}] STATUS=MISSING_ASSET")
                continue
            }

            try {
                val (headerRows, expectedCols, gcExpectedCols, expectedRows) =
                    assets.open(evalCase.workbookAsset).use { stream ->
                        WorkbookFactory.create(stream).use { workbook ->
                            val sheet = workbook.getSheetAt(0)
                            val allRows = (0..sheet.lastRowNum).map { r ->
                                val row = sheet.getRow(r)
                                val width = row?.lastCellNum?.toInt()?.coerceAtLeast(0) ?: 0
                                (0 until width).map { c -> cellText(row?.getCell(c)) }
                            }
                            val detectedHeaderRows = evalCase.headerRowCount
                                ?: allRows.indexOfFirst { it.firstOrNull()?.toIntOrNull() != null }
                                    .coerceAtLeast(1)
                            val cols = evalCase.expectedColumnCount
                                ?: allRows.maxOfOrNull { it.size }
                                ?: 0
                            val gcCols = (0 until cols).filter { c ->
                                (0 until detectedHeaderRows).any { r ->
                                    "GC" in allRows.getOrNull(r)
                                        ?.getOrElse(c) { "" }
                                        .orEmpty()
                                        .uppercase(Locale.ROOT)
                                        .split(Regex("[^A-Z0-9]+"))
                                }
                            }
                            val dataRows = allRows.drop(detectedHeaderRows)
                                .dropLastWhile { row -> row.all(String::isBlank) }
                            WorkbookData(detectedHeaderRows, cols, gcCols, dataRows)
                        }
                    }

                val bitmap = assets.open(evalCase.imageAsset).use(BitmapFactory::decodeStream)
                    ?: error("Could not decode bitmap")
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    val imgWidth = bitmap.width
                    val imgHeight = bitmap.height
                    val visionText = suspendCancellableCoroutine { continuation ->
                        recognizer.process(InputImage.fromBitmap(bitmap, 0))
                            .addOnSuccessListener { continuation.resume(it) }
                            .addOnFailureListener { continuation.resumeWithException(it) }
                    }

                    val extracted = VlhTableExtractor.extract(visionText)
                    val table = extracted.rows
                    val actualCols = table.firstOrNull()?.size ?: 0
                    val maxRows = maxOf(expectedRows.size, table.size)

                    var fullEditDistance = 0
                    var fullDiffCells = 0
                    var fullExpectedChars = 0
                    val distanceByColumn = IntArray(expectedCols)

                    for (row in 0 until maxRows) {
                        val expectedRow = expectedRows.getOrNull(row).orEmpty()
                        val actualRow = table.getOrNull(row) ?: emptyArray()
                        for (col in 0 until expectedCols) {
                            if (evalCase.ignoredRegions.any { it.column == col && row in it.startRow..it.endRow }) {
                                continue
                            }
                            val expectedNorm = normalize(expectedRow.getOrElse(col) { "" })
                            val actualNorm = normalize(actualRow.getOrNull(col) ?: "")
                            val d = levenshtein(expectedNorm, actualNorm)
                            fullEditDistance += d
                            distanceByColumn[col] += d
                            fullExpectedChars += expectedNorm.length
                            if (d > 0) fullDiffCells++
                        }
                    }

                    var gcEditDistance = 0
                    var gcDiffCells = 0
                    var gcExpectedChars = 0
                    var gcBadRowCount = 0
                    val gcColDistances = mutableListOf<Int>()
                    val gcBadRowsSummary = mutableListOf<String>()

                    gcExpectedCols.forEachIndexed { gcOrdinal, expectedCol ->
                        val actualCol = extracted.gcColumnIndices.getOrNull(gcOrdinal)
                        var colDist = 0
                        val badRows = mutableListOf<Int>()
                        for (row in 0 until maxRows) {
                            if (evalCase.ignoredRegions.any { it.column == expectedCol && row in it.startRow..it.endRow }) {
                                continue
                            }
                            val expectedNorm = normalize(expectedRows.getOrNull(row)?.getOrNull(expectedCol).orEmpty())
                            val actualNorm = normalize(actualCol?.let { table.getOrNull(row)?.getOrNull(it) }.orEmpty())
                            val d = levenshtein(expectedNorm, actualNorm)
                            colDist += d
                            gcExpectedChars += expectedNorm.length
                            if (d > 0) {
                                gcDiffCells++
                                badRows += row + 1
                            }
                        }
                        gcEditDistance += colDist
                        gcBadRowCount += badRows.size
                        gcColDistances += colDist
                        gcBadRowsSummary += "gc$gcOrdinal(n=${badRows.size},rows=${badRows.take(15)})"
                    }

                    val deskewFormatted = "%.3f".format(Locale.ROOT, extracted.deskewAngleDegrees)
                    emit("[${evalCase.name}] image=${imgWidth}x$imgHeight STATUS=OK")
                    emit("  expected=${expectedRows.size}x$expectedCols (headerRows=$headerRows, gcCols=$gcExpectedCols)")
                    emit(
                        "  actual=${table.size}x$actualCols (gcCols=${extracted.gcColumnIndices}, " +
                            "deskew=$deskewFormatted, tilted=${extracted.usedTiltedSeparators}, " +
                            "seps=${extracted.columnSeparatorLines.size})"
                    )
                    emit(
                        "  fullTable: editDistance=$fullEditDistance, diffCells=$fullDiffCells, " +
                            "expectedChars=$fullExpectedChars, colDist=${distanceByColumn.toList()}"
                    )
                    emit(
                        "  gcOnly: editDistance=$gcEditDistance, diffCells=$gcDiffCells, " +
                            "expectedChars=$gcExpectedChars, gcColDist=$gcColDistances, " +
                            "gcBadRowCount=$gcBadRowCount, gcBadRows=$gcBadRowsSummary"
                    )
                } finally {
                    recognizer.close()
                    bitmap.recycle()
                }
            } catch (t: Throwable) {
                emit("[${evalCase.name}] STATUS=ERROR (${t::class.java.simpleName}: ${t.message})")
            }
        }

        val summary = summaryLines.joinToString("\n")
        File(instrumentation.targetContext.filesDir, "vlh_eval_summary.txt").writeText(summary)
        File(File(instrumentation.targetContext.filesDir, "vlh_debug").apply { mkdirs() }, "vlh_eval_summary.txt")
            .writeText(summary)
        instrumentation.targetContext.getExternalFilesDir(null)?.let {
            File(File(it, "vlh_debug").apply { mkdirs() }, "vlh_eval_summary.txt").writeText(summary)
        }
    }

    private data class WorkbookData(
        val headerRows: Int,
        val expectedCols: Int,
        val gcExpectedCols: List<Int>,
        val expectedRows: List<List<String>>
    )
}
