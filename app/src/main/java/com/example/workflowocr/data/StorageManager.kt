package com.example.workflowocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import com.example.workflowocr.processing.VlhTableExtractor
import com.example.workflowocr.util.AppLog
import kotlin.math.roundToInt
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.opencv.core.Point
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.DateTimeException
import java.time.LocalDate
import java.time.MonthDay
import java.time.format.DateTimeFormatter

private val Context.dataStore by preferencesDataStore(name = "app_preferences")

class StorageManager(private val context: Context) {
    private val PRESET_TYPE_KEY = stringPreferencesKey("preset_type")
    private val LAYOUT_JSON_KEY = stringPreferencesKey("layout_json")
    private val UNIVERSAL_JSON_KEY = stringPreferencesKey("universal_json")
    private val WEEKDAY_TABLE_KEY = stringPreferencesKey("vlh_weekday_table")
    private val WEEKEND_TABLE_KEY = stringPreferencesKey("vlh_weekend_table")
    private val PROCESSOR_ROW_FILE_NAME = "rows.json"
    private val PROJECTION_FILE_NAME = "projection.json"
    private val BREAKS_FILE_NAME = "current_breaks.json"

    // Configured to ignore unknown keys - in case fields are added to ProcessorRow later
    private val json = Json { ignoreUnknownKeys = true }

    init {
        // Clean up outdated tracking data instantly upon manager initialization
        try {
            val cleanup = cleanStoredSchedules(getDataDir(), PROCESSOR_ROW_FILE_NAME, PROJECTION_FILE_NAME)
            AppLog.iSafe("StorageCleanup", "Removed ${cleanup.filesRemoved} loose files and ${cleanup.foldersRemoved} broken folders; failures=${cleanup.failures}")
            purgeExpiredSensitiveData()
            purgeTempCameraCache()
            purgeVlhSnippetCache()
        } catch (e: Exception) {
            AppLog.eSafe("Storage", "Initialization data purge failed", e)
        }
    }

    // Dynamic, safe reading pipeline
    val settingsStateFlow: Flow<Triple<PresetType, TableLayout, UniversalSettings>> = context.dataStore.data.map { preferences ->
        // 1. Parse Universal Settings (or use factory defaults if missing)
        val universalJson = preferences[UNIVERSAL_JSON_KEY]
        val universal = if (universalJson != null) {
            Json.decodeFromString<UniversalSettings>(universalJson)
        } else {
            UniversalSettings()
        }

        // 2. Parse Preset Type
        val presetTypeStr = preferences[PRESET_TYPE_KEY] ?: PresetType.DEFAULT_12_COL.name
        val presetType = PresetType.valueOf(presetTypeStr)

        // 3. Parse Layout
        val layout = when (presetType) {
            PresetType.DEFAULT_13_COL -> PresetDefaults.layout13Col
            PresetType.DEFAULT_12_COL -> PresetDefaults.layout12Col
            PresetType.CUSTOM -> {
                val layoutJson = preferences[LAYOUT_JSON_KEY]
                if (layoutJson != null) {
                    Json.decodeFromString<TableLayout>(layoutJson)
                } else {
                    PresetDefaults.layout13Col.copy(isCustom = true)
                }
            }
        }

        Triple(presetType, layout, universal)
    }

    suspend fun saveUniversalSettings(settings: UniversalSettings) {
        context.dataStore.edit { preferences ->
            preferences[UNIVERSAL_JSON_KEY] = Json.encodeToString(settings)
        }
    }

    // Conditional savings rules
    suspend fun saveLayoutPreset(type: PresetType, layout: TableLayout? = null) {
        context.dataStore.edit { preferences ->
            preferences[PRESET_TYPE_KEY] = type.name
            if (type == PresetType.CUSTOM && layout != null) {
                preferences[LAYOUT_JSON_KEY] = Json.encodeToString(layout)
            }
        }
    }

    val vlhTablesFlow: Flow<Pair<VlhTableState, VlhTableState>> = context.dataStore.data.map { preferences ->
        val weekdayJson = preferences[WEEKDAY_TABLE_KEY]
        val weekendJson = preferences[WEEKEND_TABLE_KEY]

        val weekdayData = if (weekdayJson != null) {
            json.decodeFromString<VlhTableState>(weekdayJson)
        } else {
            // Fallback factory generation defaults if disk sectors are unallocated
            VlhTableState(DayType.WEEKDAY)
        }

        val weekendData = if (weekendJson != null) {
            json.decodeFromString<VlhTableState>(weekendJson)
        } else {
            VlhTableState(DayType.WEEKEND)
        }

        Pair(weekdayData, weekendData)
    }

    // Asynchronous atomic write mechanics
    suspend fun saveVlhTable(tableData: VlhTableState) {
        context.dataStore.edit { preferences ->
            val targetKey = if (tableData.type == DayType.WEEKDAY) WEEKDAY_TABLE_KEY else WEEKEND_TABLE_KEY
            preferences[targetKey] = json.encodeToString(tableData)
        }
    }

    private fun writeTextAtomically(targetFile: File, content: String) {
        val parent = targetFile.parentFile ?: throw IOException("Missing parent directory for ${targetFile.name}")
        val tmpFile = File(parent, "${targetFile.name}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(targetFile)) {
                AppLog.wSafe("Storage", "Atomic rename failed for ${targetFile.name}; falling back to direct write")
                targetFile.writeText(content)
                tmpFile.delete()
            }
        } catch (e: Exception) {
            tmpFile.delete()
            throw e
        }
    }

    fun saveRowsToDisk(rows: Map<String, ProcessorRow>, subDir: String?) {
        if (subDir.isNullOrBlank()) {
            AppLog.wSafe("Storage", "Save aborted: subDir is null or blank.")
            return
        }

        try {
            val folder = File(getDataDir(), subDir)
            if (!folder.exists()) folder.mkdirs()

            val file = File(folder, PROCESSOR_ROW_FILE_NAME)
            val jsonString = json.encodeToString(rows.values.toList())
            writeTextAtomically(file, jsonString)
        } catch (e: Exception) {
            AppLog.eSafe("Storage", "Error saving rows", e) { "Error saving rows to $subDir" }
        }
    }

    fun loadRowsFromDisk(subDir: String): Map<String, ProcessorRow> {
        val file = File(getDataDir(), "$subDir/$PROCESSOR_ROW_FILE_NAME")
        if (!file.exists()) return emptyMap()

        return try {
            val list: List<ProcessorRow> = json.decodeFromString(file.readText())
            list.associateBy { it.id }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun getAvailableDates(): List<String> {
        val dataDir = getDataDir()
        if (!dataDir.exists() || !dataDir.isDirectory) return emptyList()

        return dataDir.listFiles { file ->
            file.isDirectory && File(file, PROCESSOR_ROW_FILE_NAME).exists()
        }
            ?.map { it.name }
            ?.sortedWith(
                compareByDescending<String> { it.split("-").getOrNull(1)?.toIntOrNull() ?: 0 } // Month
                    .thenByDescending { it.split("-").getOrNull(0)?.toIntOrNull() ?: 0 } // Day
            ) ?: emptyList()
    }

    fun deleteDataForDate(date: String) {
        deleteDirectoryRecursively(getDataDir(), date)
    }

    private fun getBreaksFile(): File = File(context.filesDir, BREAKS_FILE_NAME)

    fun loadBreakState(expectedBusinessDate: String): DailyBreakState {
        val file = getBreaksFile()
        if (!file.exists()) return DailyBreakState(expectedBusinessDate)

        return try {
            val decoded = json.decodeFromString<DailyBreakState>(file.readText())
            if (decoded.businessDate != expectedBusinessDate) {
                file.delete()
                DailyBreakState(expectedBusinessDate)
            } else {
                decoded
            }
        } catch (e: Exception) {
            AppLog.wSafe("Storage", "Failed to load break state; resetting file", e)
            if (file.exists()) file.delete()
            DailyBreakState(expectedBusinessDate)
        }
    }

    fun saveBreakState(state: DailyBreakState) {
        try {
            val file = getBreaksFile()
            file.parentFile?.mkdirs()
            writeTextAtomically(file, json.encodeToString(state))
        } catch (e: Exception) {
            AppLog.eSafe("Storage", "Error saving break state", e) {
                "Error saving break state for ${state.businessDate}"
            }
        }
    }

    fun clearBreakState() {
        val file = getBreaksFile()
        if (file.exists()) {
            file.delete()
        }
    }

    /**
     * Wipes all user-generated schedules, snippets, projections, and scanned VLH tables when rolling
     * back to Demo Mode, while keeping UniversalSettings, PresetType, and TableLayout intact.
     */
    suspend fun clearAllUserDataExceptSettings() {
        // 1. Delete all date directories and loose files under files/data/
        val dataDir = getDataDir()
        if (dataDir.exists() && dataDir.isDirectory && !Files.isSymbolicLink(dataDir.toPath())) {
            val root = dataDir.canonicalFile
            root.listFiles().orEmpty().forEach { entry ->
                try {
                    if (Files.isSymbolicLink(entry.toPath()) || entry.canonicalFile.parentFile != root) return@forEach
                    if (entry.isDirectory) {
                        deleteDirectoryRecursively(root, entry.name)
                    } else if (entry.isFile) {
                        Files.delete(entry.toPath())
                    }
                } catch (e: Exception) {
                    AppLog.eSafe("Storage", "Failed to delete entry during rollback to demo", e) {
                        "Failed to delete entry during rollback to demo: ${entry.name}"
                    }
                }
            }
        }

        // 2. Remove stored VLH tables from DataStore (leaving UNIVERSAL_JSON_KEY, PRESET_TYPE_KEY, LAYOUT_JSON_KEY untouched)
        context.dataStore.edit { preferences ->
            preferences.remove(WEEKDAY_TABLE_KEY)
            preferences.remove(WEEKEND_TABLE_KEY)
        }

        // 3. Also purge any leftover temporary camera scan files, ephemeral VLH snippets, and break state
        purgeTempCameraCache()
        purgeVlhSnippetCache()
        clearBreakState()
    }

    /**
     * Wipes any leftover temporary files from `externalCacheDir`.
     * Because all persistent user data (schedules, snippets, settings) lives in `filesDir`
     * and DataStore, everything in `externalCacheDir` is disposable camera transit data.
     */
    private fun purgeTempCameraCache() {
        val cacheDir = context.externalCacheDir ?: return
        if (!cacheDir.exists() || !cacheDir.isDirectory) return
        var removed = 0
        cacheDir.listFiles().orEmpty().forEach { file ->
            try {
                if (file.isDirectory) {
                    file.deleteRecursively()
                    removed++
                } else if (file.isFile) {
                    if (file.delete()) removed++
                }
            } catch (e: Exception) {
                AppLog.wSafe("StorageCleanup", "Failed to delete cache file", e) { "Failed to delete cache file: ${file.name}" }
            }
        }
        if (removed > 0) {
            AppLog.iSafe("StorageCleanup", "Purged $removed leftover temporary camera scan files from cache.")
        }
    }

    /**
     * Parses all directory date keys and drops records falling outside retention bounds:
     * - Must not be older than yesterday.
     * - Must not look into the future further than 1 month.
     */
    private fun purgeExpiredSensitiveData() {
        val currentLocalDate = LocalDate.now()
        val availableDates = getAvailableDates() // Yields e.g., ["25-12", "05-01"]

        availableDates.forEach { dateStr ->
            val bestFitTrueDate = TimeUtils.getClosestFullDate(dateStr, currentLocalDate) ?: return@forEach

            // 2. Condition 1: Older than yesterday check rule validation
            // (Case Current: January; Date1: December
            val isOlderThanYesterday = bestFitTrueDate.isBefore(currentLocalDate.minusDays(1))

            // 3. Condition 2: Future boundary retention checking rules
            // (Case Current: December; Date1: January -> relative time must not exceed a 1-month span offset)
            val isMoreThanMonthInFuture = bestFitTrueDate.isAfter(currentLocalDate.plusMonths(1))

            // 4. Combined Evaluation Loop Core Execution
            if (isOlderThanYesterday || isMoreThanMonthInFuture) {
                AppLog.iSafe("StorageCleanup", "Purging expired data directory") { "Purging expired data directory footprint: $dateStr (Resolved as: $bestFitTrueDate)" }
                deleteDirectoryRecursively(getDataDir(), dateStr)
            }
        }
    }

    private fun getProjectionFile(subDir: String): File {
        return File(getDataDir(), "$subDir/$PROJECTION_FILE_NAME")
    }

    fun saveProjectionToDisk(isWeekend: Boolean, projectionData: Map<Int, Int?>, subDir: String?) {
        val projection = DayProjectionData(isWeekend, projectionData)
        saveProjectionToDisk(projection, subDir)
    }

    fun saveProjectionToDisk(projectionData: DayProjectionData, subDir: String?) {
        if (subDir.isNullOrBlank()) {
            AppLog.wSafe("Storage", "Save projection aborted: subDir is null or blank.")
            return
        }

        try {
            val folder = File(getDataDir(), subDir)
            if (!folder.exists()) folder.mkdirs()

            val file = getProjectionFile(subDir)
            val jsonString = json.encodeToString(projectionData)
            writeTextAtomically(file, jsonString)
            AppLog.iSafe("Storage", "Projection data written successfully") { "Projection data written successfully for date: $subDir" }
        } catch (e: Exception) {
            AppLog.eSafe("Storage", "Error saving projection", e) { "Error saving projection to $subDir" }
        }
    }

    fun loadProjectionFromDisk(subDir: String): DayProjectionData {
        val file = getProjectionFile(subDir)
        // Returns a base fallback instance without creating folders on disk
        if (!file.exists()) return DayProjectionData(isWeekend = false)

        return try {
            json.decodeFromString<DayProjectionData>(file.readText())
        } catch (e: Exception) {
            AppLog.eSafe("Storage", "Error parsing projection data, returning fallback", e) {
                "Error parsing projection data for $subDir, returning fallback"
            }
            DayProjectionData(isWeekend = false)
        }
    }

    fun prefetchAllAvailableProjections(max: Int = 60): Map<String, DayProjectionData> {
        val fetchedData = mutableMapOf<String, DayProjectionData>()
        try {
            val rootDir = getDataDir()
            if (!rootDir.exists() || !rootDir.isDirectory) return emptyMap()

            val subDirectories = rootDir.listFiles { file -> file.isDirectory } ?: return emptyMap()

            val validProjectionFiles = subDirectories.mapNotNull { dir ->
                val dateKey = dir.name
                val projectionFile = File(dir, PROJECTION_FILE_NAME)
                if (projectionFile.exists() && projectionFile.isFile) dateKey to projectionFile else null
            }

            validProjectionFiles
                .sortedWith(
                    compareByDescending<Pair<String, File>> { (dateKey, _) ->
                        dateKey.split("-").getOrNull(1)?.toIntOrNull() ?: 0 // Month
                    }.thenByDescending { (dateKey, _) ->
                        dateKey.split("-").getOrNull(0)?.toIntOrNull() ?: 0 // Day
                    }
                )
                .take(max)
                .forEach { (dateKey, file) ->
                    try {
                        val fileContent = file.readText()
                        val projectionData = json.decodeFromString<DayProjectionData>(fileContent)
                        fetchedData[dateKey] = projectionData
                    } catch (e: Exception) {
                        AppLog.eSafe("Storage", "Failed to prefetch projection properties", e) {
                            "Failed to prefetch projection properties for: ${file.path}"
                        }
                    }
                }
        } catch (e: Exception) {
            AppLog.eSafe("Storage", "Fatal error running structural prefetch routine", e)
        }
        return fetchedData
    }

    fun createSnippets(
        bitmap: Bitmap,
        table: Array<Array<TableDetector.TableCell>>,
        date: String,
        settings: TableLayout
    ): Map<Int, Map<String, String?>> {
        val rowPaths = mutableMapOf<Int, Map<String, String?>>()
        val timestamp = System.currentTimeMillis()

        // detection.cells holds the coordinates for every cell
        for (i in table.indices) {
            val cells = table[i]

            // 1. Name Snippet (Column 0)
            val namePath = saveSnippet(
                bitmap = bitmap,
                p1 = cells[settings.nameCol].topLeft,
                p2 = cells[settings.nameCol].topRight,
                p3 = cells[settings.nameCol].bottomRight,
                p4 = cells[settings.nameCol].bottomLeft,
                fileName = "name_${timestamp}_$i",
                subDir = date,
                paddingFactor = -0.05f
            )

            // 2. Start Time Snippet (Column 2)
            val startPath = saveSnippet(
                bitmap = bitmap,
                p1 = cells[settings.timeStartCol].topLeft,
                p2 = cells[settings.timeStartCol].topRight,
                p3 = cells[settings.timeStartCol].bottomRight,
                p4 = cells[settings.timeStartCol].bottomLeft,
                fileName = "start_${timestamp}_$i",
                subDir = date,
                paddingFactor = -0.05f
            )

            // 3. Finish Time Snippet (Column 3)
            val finishPath = saveSnippet(
                bitmap = bitmap,
                p1 = cells[settings.timeEndCol].topLeft,
                p2 = cells[settings.timeEndCol].topRight,
                p3 = cells[settings.timeEndCol].bottomRight,
                p4 = cells[settings.timeEndCol].bottomLeft,
                fileName = "finish_${timestamp}_$i",
                subDir = date,
                paddingFactor = -0.05f
            )

            // 4. Modifications Snippet (The full/wide row context)

            val modsPath = saveSnippet(
                bitmap = bitmap,
                p1 = cells[settings.modificationColumns[0]].topLeft.move(0.0, -10.0),
                p2 = cells[settings.expectedCols - 1].topRight.move(20.0, 0.0),
                p3 = cells[settings.expectedCols - 1].bottomRight.move(20.0, 0.0),
                p4 = cells[settings.modificationColumns[0]].bottomLeft.move(0.0, 10.0),
                fileName = "mods_${timestamp}_$i",
                subDir = date,
                paddingFactor = 0.1f
            )

            rowPaths[i] = mapOf(
                "name" to namePath,
                "start" to startPath,
                "finish" to finishPath,
                "mods" to modsPath
            )
        }

        return rowPaths
    }

    private fun getDataDir(): File {
        return File(context.filesDir, "data")
    }

    private fun saveSnippet(
        bitmap: Bitmap,
        p1: Point, p2: Point, p3: Point, p4: Point,
        fileName: String,
        subDir: String,
        paddingFactor: Float = 0f
    ): String? {
        return try {
            val points = listOf(p1, p2, p3, p4)

            // 1. Inflate to Rectangle and FORCE to Int immediately
            val minX = points.minOf { it.x }.toInt()
            val maxX = points.maxOf { it.x }.toInt()
            val minY = points.minOf { it.y }.toInt()
            val maxY = points.maxOf { it.y }.toInt()

            val originalW = maxX - minX
            val originalH = maxY - minY

            // 2. Apply Custom Padding (Math stays Float, then converts to Int)
            val dx = (originalW * paddingFactor).toInt()
            val dy = (originalH * paddingFactor).toInt()

            // 3. Distribution (Stay in Int land)
            val paddedX = minX - (dx / 2)
            val paddedY = minY - (dy / 2)
            val paddedW = originalW + dx
            val paddedH = originalH + dy

            // 4. Safety Bounds (Now everything is Int, so this works)
            val finalX = paddedX.coerceIn(0, bitmap.width - 1)
            val finalY = paddedY.coerceIn(0, bitmap.height - 1)

            // Final width/height cannot exceed remaining space and must be at least 1px
            val finalW = paddedW.coerceIn(1, bitmap.width - finalX)
            val finalH = paddedH.coerceIn(1, bitmap.height - finalY)

            // 5. Success! The types now match Int perfectly
            val crop = Bitmap.createBitmap(bitmap, finalX, finalY, finalW, finalH)

            val folder = File(getDataDir(), subDir)
            if (!folder.exists()) folder.mkdirs()
            val file = File(folder, "$fileName.jpg")

            FileOutputStream(file).use { out ->
                crop.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }

            crop.recycle()
            file.absolutePath
        } catch (e: Exception) {
            AppLog.eSafe("CROP_DEBUG", "Save failed", e) { "Save failed for $fileName: ${e.message}" }
            null
        }
    }

    companion object {
        private val dateFolderName = Regex("[0-9]{1,2}-[0-9]{1,2}")

        private data class CleanupResult(val filesRemoved: Int, val foldersRemoved: Int, val failures: Int)

        /** Cleans root entries only; files inside a retained date folder are never filtered. */
        private fun cleanStoredSchedules(dataDir: File, rowsFileName: String, projectionFileName: String): CleanupResult {
            if (!dataDir.isDirectory || Files.isSymbolicLink(dataDir.toPath())) return CleanupResult(0, 0, 0)
            val root = dataDir.canonicalFile
            var filesRemoved = 0
            var foldersRemoved = 0
            var failures = 0

            for (entry in root.listFiles().orEmpty()) {
                try {
                    // Only direct children of the private data directory are cleanup targets.
                    // Do not follow links, even when their names look like broken saves.
                    if (Files.isSymbolicLink(entry.toPath()) || entry.canonicalFile.parentFile != root) continue
                    if (entry.isFile) {
                        // This root contains date directories only, never loose files.
                        Files.delete(entry.toPath())
                        filesRemoved++
                        continue
                    }
                    if (!entry.isDirectory) continue

                    val hasRows = File(entry, rowsFileName).isFile
                    val hasProjection = File(entry, projectionFileName).isFile
                    // These markers identify saved schedules or legitimate projection caches.
                    // All other contents are unrestricted, including future additional files.
                    val isIncomplete = !hasRows && !hasProjection
                    if (!isValidDateFolder(entry.name) || isIncomplete) {
                        deleteDirectoryRecursively(root, entry.name)
                        foldersRemoved++
                    }
                } catch (_: Exception) {
                    // One inaccessible entry must not prevent startup or the remaining cleanup.
                    failures++
                }
            }
            return CleanupResult(filesRemoved, foldersRemoved, failures)
        }

        private fun isValidDateFolder(name: String): Boolean {
            if (!dateFolderName.matches(name)) return false
            val parts = name.split("-")
            val day = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val month = parts.getOrNull(1)?.toIntOrNull() ?: return false
            return try {
                // MonthDay accepts 29 February independently of the current year.
                MonthDay.of(month, day)
                true
            } catch (_: DateTimeException) {
                false
            }
        }

        /** Shared by explicit date deletion, retention expiry, and startup cleanup. */
        private fun deleteDirectoryRecursively(dataDir: File, date: String) {
            val root = dataDir.canonicalFile
            val folder = File(root, date)
            require(folder.canonicalFile.parentFile == root) { "Deletion must target a direct child of the data directory." }
            if (!folder.exists() || Files.isSymbolicLink(folder.toPath())) return

            // Delete the entire folder without following nested links outside app storage.
            Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        /**
         * Deletes the file at [oldPath] if it exists, and returns [newPath]
         * to be shifted into the old slot.
         * Returns [oldPath] if [newPath] was empty.
         */
        fun rotateFile(oldPath: String?, newPath: String?): String? {
            if (newPath.isNullOrEmpty()) return oldPath
            if (!oldPath.isNullOrEmpty() && oldPath != newPath) {
                val file = File(oldPath)
                if (file.exists()) {
                    file.delete()
                }
            }
            return newPath
        }

        fun storageDateFormatter(): DateTimeFormatter {
            return DateTimeFormatter.ofPattern("dd-MM")
        }
    }

    object ImageUtils {
        fun createTempImageUri(context: Context): Uri {
            val tempFile = File.createTempFile("scan_", ".jpg", context.externalCacheDir)
            return FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider", // Must match AndroidManifest
                tempFile
            )
        }

        fun uriToBitmap(context: Context, uri: Uri): Bitmap {
            // Read the file bytes inside .use {} so the underlying ContentResolver / FileProvider
            // file descriptor is guaranteed to be 100% closed before deleteTempImageUri runs.
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException(if (BuildConfig.DEBUG) "Unable to open input stream for URI: $uri" else "Unable to open input stream for URI")

            return if (Build.VERSION.SDK_INT < 28) {
                val options = BitmapFactory.Options().apply { inMutable = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?: throw IOException(if (BuildConfig.DEBUG) "Failed to decode bitmap from URI: $uri" else "Failed to decode bitmap from URI")
            } else {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = true // Important for OpenCV/Processing
                }
            }
        }

        fun deleteTempImageUri(context: Context, uri: Uri?) {
            if (uri == null) return
            try {
                val fileName = uri.lastPathSegment
                val cacheDir = context.externalCacheDir
                if (!fileName.isNullOrBlank() && cacheDir != null) {
                    val file = File(cacheDir, fileName)
                    if (file.exists() && file.delete()) {
                        return
                    }
                }
            } catch (e: Exception) {
                AppLog.wSafe("Storage", "Failed to delete temp image file from cache", e) {
                    "Failed to delete temp image file from cache: ${e.message}"
                }
            }
            try {
                context.contentResolver.delete(uri, null, null)
            } catch (e: Exception) {
                AppLog.wSafe("Storage", "Failed to delete temp image URI via ContentResolver", e) {
                    "Failed to delete temp image URI via ContentResolver: $uri"
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Ephemeral VLH GC-Cell Snippets (cached in internal cacheDir, wiped on restart)
    // -------------------------------------------------------------------------

    private fun getVlhSnippetsRootDir(): File = File(context.cacheDir, "vlh_snippets")

    /**
     * Deletes all ephemeral VLH GC-cell snippets from internal cache (called on app startup
     * and when clearing user data).
     */
    fun purgeVlhSnippetCache() {
        val root = getVlhSnippetsRootDir()
        if (root.exists()) {
            try {
                root.deleteRecursively()
            } catch (e: Exception) {
                AppLog.wSafe("StorageCleanup", "Failed to purge VLH snippet cache", e)
            }
        }
    }

    /**
     * Removes ephemeral snippets for a single VLH column (e.g. when rescanned with single-column camera).
     */
    fun clearVlhColumnSnippets(dayType: DayType, columnIndex: Int) {
        val colDir = File(File(getVlhSnippetsRootDir(), dayType.name), "col_$columnIndex")
        if (colDir.exists()) {
            try {
                colDir.deleteRecursively()
            } catch (e: Exception) {
                AppLog.wSafe("StorageCleanup", "Failed to clear VLH column snippets", e)
            }
        }
    }

    /**
     * Crops uniform-size, upright JPEG snippets for every GC cell of a successfully extracted
     * VLH table into internal cache (`cacheDir/vlh_snippets/<dayType>/col_<c>/row_<r>.jpg`).
     * Never stores the full VLH photo on disk.
     */
    fun saveVlhTableSnippets(
        dayType: DayType,
        sourceBitmap: Bitmap,
        extraction: VlhTableExtractor.ExtractedTable,
        targetColumnCount: Int
    ) {
        val dayDir = File(getVlhSnippetsRootDir(), dayType.name)
        if (dayDir.exists()) {
            dayDir.deleteRecursively()
        }
        val rects = extraction.gcCellCropRects
        if (rects.isEmpty()) return

        val sample = rects.first()
        val aspect = (sample.width / sample.height.coerceAtLeast(1.0)).coerceIn(1.8, 3.2)
        val outHeight = 88
        val outWidth = (outHeight * aspect).roundToInt().coerceIn(160, 280)

        val rectsByCol = rects.groupBy { it.col }
        val outBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBitmap)
        val matrix = Matrix()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        var savedCount = 0

        try {
            for (colIdx in 0 until targetColumnCount) {
                val gcTableCol = extraction.gcColumnIndices.getOrNull(colIdx) ?: continue
                val colRects = rectsByCol[gcTableCol].orEmpty()
                if (colRects.isEmpty()) continue
                val colDir = File(dayDir, "col_$colIdx").apply { mkdirs() }

                for (rect in colRects) {
                    val scale = minOf(
                        outWidth.toFloat() / rect.width.toFloat().coerceAtLeast(1f),
                        outHeight.toFloat() / rect.height.toFloat().coerceAtLeast(1f)
                    )
                    matrix.reset()
                    matrix.postTranslate(-rect.centerX.toFloat(), -rect.centerY.toFloat())
                    if (rect.deskewAngleDegrees != 0.0) {
                        matrix.postRotate(-rect.deskewAngleDegrees.toFloat())
                    }
                    matrix.postScale(scale, scale)
                    matrix.postTranslate(outWidth / 2f, outHeight / 2f)

                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(sourceBitmap, matrix, paint)

                    val outFile = File(colDir, "row_${rect.row}.jpg")
                    FileOutputStream(outFile).use { fos ->
                        outBitmap.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                    }
                    savedCount++
                }
            }
            AppLog.iSafe("VLH_SNIPPETS", "Saved $savedCount ephemeral VLH cell snippets for ${dayType.name} (${outWidth}x${outHeight})")
        } catch (e: Exception) {
            AppLog.wSafe("VLH_SNIPPETS", "Failed while saving VLH cell snippets", e)
        } finally {
            outBitmap.recycle()
        }
    }

    /**
     * Returns ephemeral snippet file paths aligned to `[0 until rowCount]` for the given VLH column.
     */
    fun getVlhColumnSnippetPaths(dayType: DayType, columnIndex: Int, rowCount: Int): List<String?> {
        val colDir = File(File(getVlhSnippetsRootDir(), dayType.name), "col_$columnIndex")
        if (!colDir.exists()) return List(rowCount) { null }
        return List(rowCount) { row ->
            File(colDir, "row_$row.jpg").takeIf { it.exists() }?.absolutePath
        }
    }

    /**
     * Re-indexes surviving ephemeral snippet files after rows are inserted or deleted in the
     * VLH column editor so reopening the column keeps snippets aligned to their rows.
     */
    fun syncVlhColumnSnippets(dayType: DayType, columnIndex: Int, survivingPaths: List<String?>) {
        val dayDir = File(getVlhSnippetsRootDir(), dayType.name)
        val colDir = File(dayDir, "col_$columnIndex")
        if (survivingPaths.all { it == null }) {
            if (colDir.exists()) colDir.deleteRecursively()
            return
        }
        val tmpDir = File(dayDir, "col_${columnIndex}_tmp_${System.nanoTime()}").apply { mkdirs() }
        try {
            survivingPaths.forEachIndexed { newRow, oldPath ->
                val src = oldPath?.let { File(it) } ?: return@forEachIndexed
                if (src.exists()) {
                    src.copyTo(File(tmpDir, "row_$newRow.jpg"), overwrite = true)
                }
            }
            if (colDir.exists()) colDir.deleteRecursively()
            if (!tmpDir.renameTo(colDir)) {
                colDir.mkdirs()
                tmpDir.listFiles().orEmpty().forEach { f ->
                    f.copyTo(File(colDir, f.name), overwrite = true)
                }
                tmpDir.deleteRecursively()
            }
        } catch (e: Exception) {
            AppLog.wSafe("VLH_SNIPPETS", "Failed to sync VLH column snippets", e)
            tmpDir.deleteRecursively()
        }
    }
}
