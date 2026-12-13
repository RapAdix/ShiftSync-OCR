package com.example.workflowocr

import java.util.Locale

import android.app.Application
import android.graphics.Bitmap
import com.example.workflowocr.util.AppLog
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.LocalCafe
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import com.example.workflowocr.ui.theme.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.opencv.core.Point
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

@Serializable
data class DayProjectionData(
    val isWeekend: Boolean = false,
    val hourlyGcs: Map<Int, Int?> = emptyMap()
)

// Data Model
@Serializable
data class ProcessorRow(
    val id: String,
    val name: String,
    var startTime: String,
    var finishTime: String,
    val confirmedAnalysis: CellAnalyzer.RowAnalysis? = null,
    val newAnalysis: CellAnalyzer.RowAnalysis? = null,
    val nameSnippetPath: String? = null,
    val startTimeSnippetPath: String? = null,
    val finishTimeSnippetPath: String? = null,
    val oldModificationsSnippetPath: String? = null, // the remaining part of the row
    val newModificationsSnippetPath: String? = null,
    val isAbsent: Boolean = false,
    val originalStartTime: String = startTime,
    val originalFinishTime: String = finishTime
) {
    fun isManualEntry(): Boolean = id.startsWith(MANUAL_ID_PREFIX)

    companion object {
        private const val MANUAL_ID_PREFIX = "MANUAL_"

        fun generateManualId(): String {
            return "${MANUAL_ID_PREFIX}${System.currentTimeMillis()}"
        }
    }
}

class TableViewModel(application: Application) : AndroidViewModel(application) {
    private data class DateStateSnapshot(
        val date: String?,
        val rows: Map<String, ProcessorRow>,
        val projection: Map<Int, Int?>,
        val isWeekend: Boolean
    )

    val storageManager = StorageManager(application)
    private val dateStorageMutex = Mutex()
    val extractedRows = mutableStateMapOf<String, ProcessorRow>()
    private val _projectedGcs = mutableStateMapOf<Int, Int?>()
    val projectedGcs: Map<Int, Int?> = _projectedGcs
    var isWeekend by mutableStateOf(false)
        private set

    // Track which date we are currently looking at
    var currentWorkingDate by mutableStateOf<String?>(null)
        private set

    private val _availableDates = MutableStateFlow<List<String>>(emptyList())
    val availableDates: StateFlow<List<String>> = _availableDates.asStateFlow()

    var activePresetType by mutableStateOf(PresetType.DEFAULT_12_COL)
        private set

    var activeLayout by mutableStateOf(PresetDefaults.layout12Col)
        private set
    var universalSettings by mutableStateOf(UniversalSettings())
        private set

    var loadedBreakBusinessDate by mutableStateOf<String?>(null)
    val breakRecords = mutableStateMapOf<String, EmployeeBreakRecord>()

    init {
        // Automatically listen to disk updates on initialization
        viewModelScope.launch {
            storageManager.settingsStateFlow.collect { (type, layout, universal) ->
                activePresetType = type
                activeLayout = layout
                universalSettings = universal
            }
        }
    }

    fun updateUniversalSettings(settings: UniversalSettings) {
        viewModelScope.launch { storageManager.saveUniversalSettings(settings) }
    }

    fun updateLayoutPreset(type: PresetType, layout: TableLayout? = null) {
        viewModelScope.launch { storageManager.saveLayoutPreset(type, layout) }
    }

    fun refreshAvailableDates() {
        viewModelScope.launch {
            _availableDates.value = storageManager.getAvailableDates()
        }
    }

    suspend fun loadDate(date: String) = withContext(NonCancellable) {
        dateStorageMutex.withLock { loadDateLocked(date) }
    }

    suspend fun deleteDate(date: String): Boolean = withContext(NonCancellable) {
        dateStorageMutex.withLock {
            val wasCurrentDate = withContext(Dispatchers.Main) { currentWorkingDate == date }
            deleteDateLocked(date)
            wasCurrentDate
        }
    }

    /** Only loads if dates differ. Stores old data. Call while holding [dateStorageMutex]. */
    private suspend fun loadDateLocked(newDate: String) {
        val oldState = withContext(Dispatchers.Main) {
            if (newDate == currentWorkingDate) return@withContext null
            DateStateSnapshot(currentWorkingDate, extractedRows.toMap(), _projectedGcs.toMap(), isWeekend)
        } ?: return

        val (loadedRows, loadedProjectionData) = withContext(Dispatchers.IO) {
            // 1. Save current work before switching
            if (oldState.rows.isNotEmpty()) {
                storageManager.saveRowsToDisk(oldState.rows, oldState.date)
            }
            if (oldState.projection.isNotEmpty() || oldState.date != null) {
                storageManager.saveProjectionToDisk(oldState.isWeekend, oldState.projection, oldState.date)
            }

            // 2. Load new data
            storageManager.loadRowsFromDisk(newDate) to storageManager.loadProjectionFromDisk(newDate)
        }

        // 3. Update current date state and load new data on Main
        withContext(Dispatchers.Main) {
            currentWorkingDate = newDate
            extractedRows.clear()
            _projectedGcs.clear()
            extractedRows.putAll(loadedRows)
            _projectedGcs.putAll(loadedProjectionData.hourlyGcs)
            isWeekend = loadedProjectionData.isWeekend
            editingRowId = null
        }
    }

    fun setDayTypeOverride(isWeekendSelected: Boolean) {
        val expectedDate = currentWorkingDate ?: return
        viewModelScope.launch(NonCancellable) {
            dateStorageMutex.withLock {
                val projectionSnapshot = withContext(Dispatchers.Main) {
                    if (currentWorkingDate != expectedDate) return@withContext null
                    isWeekend = isWeekendSelected
                    _projectedGcs.toMap()
                } ?: return@withLock
                withContext(Dispatchers.IO) {
                    storageManager.saveProjectionToDisk(isWeekendSelected, projectionSnapshot, expectedDate)
                }
            }
        }
    }

    fun saveCustomProjection(newProjection: Map<Int, Int?>) {
        val expectedDate = currentWorkingDate ?: return
        viewModelScope.launch(NonCancellable) {
            dateStorageMutex.withLock {
                val currentIsWeekend = withContext(Dispatchers.Main) {
                    if (currentWorkingDate != expectedDate) return@withContext null
                    _projectedGcs.clear()
                    _projectedGcs.putAll(newProjection)
                    isWeekend
                } ?: return@withLock
                withContext(Dispatchers.IO) {
                    storageManager.saveProjectionToDisk(currentIsWeekend, newProjection, expectedDate)
                }
            }
        }
    }

    suspend fun saveDownloadedProjection(
        date: String,
        newProjection: Map<Int, Int?>,
        fallbackIsWeekend: Boolean
    ) = withContext(NonCancellable) {
        if (date.isBlank()) return@withContext
        dateStorageMutex.withLock {
            val resolvedIsWeekend = withContext(Dispatchers.Main) {
                if (currentWorkingDate != date) return@withContext null
                if (_projectedGcs.isEmpty()) {
                    isWeekend = fallbackIsWeekend
                }
                _projectedGcs.clear()
                _projectedGcs.putAll(newProjection)
                isWeekend
            }
            withContext(Dispatchers.IO) {
                val finalIsWeekend = resolvedIsWeekend ?: run {
                    val existing = storageManager.loadProjectionFromDisk(date)
                    if (existing.hourlyGcs.isEmpty()) fallbackIsWeekend else existing.isWeekend
                }
                storageManager.saveProjectionToDisk(finalIsWeekend, newProjection, date)
            }
        }
    }

    suspend fun saveProjectionForDate(
        date: String,
        projection: DayProjectionData
    ) = withContext(NonCancellable) {
        if (date.isBlank()) return@withContext
        dateStorageMutex.withLock {
            withContext(Dispatchers.Main) {
                if (currentWorkingDate == date) {
                    isWeekend = projection.isWeekend
                    _projectedGcs.clear()
                    _projectedGcs.putAll(projection.hourlyGcs)
                }
            }
            withContext(Dispatchers.IO) {
                storageManager.saveProjectionToDisk(projection, date)
            }
        }
    }

    /** Call while holding [dateStorageMutex]. */
    private suspend fun deleteDateLocked(date: String) {
        withContext(Dispatchers.IO) {
            storageManager.deleteDataForDate(date)
        }
        refreshAvailableDates()
        withContext(Dispatchers.Main) {
            if (currentWorkingDate == date) {
                currentWorkingDate = null
                extractedRows.clear()
                _projectedGcs.clear()
                isWeekend = false
                editingRowId = null
            }
            if (loadedBreakBusinessDate == date) {
                loadedBreakBusinessDate = null
                breakRecords.clear()
            }
        }
    }

    /**
     * Deletes all saved schedules, snippets, projections, and scanned VLH tables, while
     * preserving UniversalSettings and TableLayout presets. Used when rolling back to Demo Mode.
     */
    suspend fun resetUserDataPreservingSettings() = withContext(NonCancellable + Dispatchers.IO) {
        dateStorageMutex.withLock {
            storageManager.clearAllUserDataExceptSettings()
            withContext(Dispatchers.Main) {
                currentWorkingDate = null
                extractedRows.clear()
                _projectedGcs.clear()
                isWeekend = false
                editingRowId = null
                loadedBreakBusinessDate = null
                breakRecords.clear()
                _availableDates.value = emptyList()
            }
        }
    }

    /** Once snippet writing starts, finish the whole save even if the scan is cancelled. */
    suspend fun saveExtractedScan(
        date: String,
        pageName: String,
        settings: TableLayout,
        imageBitmap: Bitmap,
        cells: Array<Array<TableDetector.TableCell>>,
        rawTextGrid: Array<Array<String>>,
        table: Array<Array<String>>,
        analysis: Array<CellAnalyzer.RowAnalysis>
    ): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        require(date.isNotBlank()) { "A date is required before saving an extracted scan." }
        dateStorageMutex.withLock {
            AppLog.iSafe(
                "TableSave",
                "saveExtractedScan start: page=$pageName, tableRows=${table.size}, cells=${cells.size}x${cells.firstOrNull()?.size ?: 0}, teamCol=${settings.team}"
            )
            val rowPaths = storageManager.createSnippets(imageBitmap, cells, date, settings)
            loadDateLocked(date)
            val existingRowsSnapshot = withContext(Dispatchers.Main) { extractedRows.toMap() }
            AppLog.iSafe(
                "TableSave",
                "Snippets created (${rowPaths.size} rows) & date loaded (existingRows=${existingRowsSnapshot.size})"
            )
            val rowsToSave = mutableListOf<Pair<String, ProcessorRow>>()
            // TODO sanity check - check if the number of rows match between this page and previously captured page. If no - display warning

            for (row in 1 until table.size) {
                val id = pageName + "_$row"
                val paths = rowPaths[row] ?: emptyMap()

                val existingRow = existingRowsSnapshot[id]
                AppLog.d("DEBUG") { "ROW: $row, name: ${table[row][settings.nameCol]}, start: ${table[row][settings.timeStartCol]}, finish: ${table[row][settings.timeEndCol]}, existed:${existingRow != null}" }

                if (existingRow != null) {
                    val namePath = StorageManager.rotateFile(existingRow.nameSnippetPath, paths["name"])
                    val startPath = StorageManager.rotateFile(existingRow.startTimeSnippetPath, paths["start"])
                    val finishPath = StorageManager.rotateFile(existingRow.finishTimeSnippetPath, paths["finish"])
                    val modificationPath = StorageManager.rotateFile(existingRow.newModificationsSnippetPath, paths["mods"])
                    rowsToSave += id to existingRow.copy(
                        newAnalysis = analysis[row],
                        nameSnippetPath = namePath,
                        startTimeSnippetPath = startPath,
                        finishTimeSnippetPath = finishPath,
                        newModificationsSnippetPath = modificationPath
                    )
                } else {
                    rowsToSave += id to ProcessorRow(
                        id = id,
                        name = table[row][settings.nameCol],
                        startTime = table[row][settings.timeStartCol],
                        finishTime = table[row][settings.timeEndCol],
                        confirmedAnalysis = null,
                        newAnalysis = analysis[row],
                        // Linking the files we just created
                        nameSnippetPath = paths["name"],
                        startTimeSnippetPath = paths["start"],
                        finishTimeSnippetPath = paths["finish"],
                        oldModificationsSnippetPath = paths["mods"],
                        newModificationsSnippetPath = null,
                        isAbsent = settings.team?.let { teamCol ->
                            CellAnalyzer.isKZ(rawTextGrid[row][teamCol])
                        } ?: false
                    )
                }
            }
            val postSaveState = withContext(Dispatchers.Main) {
                rowsToSave.forEach { (id, row) -> extractedRows[id] = row }
                DateStateSnapshot(currentWorkingDate, extractedRows.toMap(), _projectedGcs.toMap(), isWeekend)
            }
            storageManager.saveRowsToDisk(postSaveState.rows, postSaveState.date)
            storageManager.saveProjectionToDisk(postSaveState.isWeekend, postSaveState.projection, postSaveState.date)
            AppLog.iSafe(
                "TableSave",
                "saveExtractedScan complete: page=$pageName, mergedRows=${rowsToSave.size}, totalRows=${postSaveState.rows.size}"
            )
            postSaveState.projection.isEmpty()
        }
    }

    // Track the "Edit" state
    var editingRowId by mutableStateOf<String?>(null)
        private set // Only the ViewModel can change the ID

    fun startEditing(id: String) { editingRowId = id }
    fun stopEditing() { editingRowId = null }
    fun saveRow(id: String, start: String, end: String, isAbsent: Boolean) {
        val expectedDate = currentWorkingDate ?: return
        viewModelScope.launch(NonCancellable) {
            dateStorageMutex.withLock {
                val row = withContext(Dispatchers.Main) {
                    if (currentWorkingDate != expectedDate) return@withContext null
                    extractedRows[id]
                } ?: return@withLock

                // Handle removal of no longer needed file
                val updatedOldModPath = withContext(Dispatchers.IO) {
                    StorageManager.rotateFile(
                        oldPath = row.oldModificationsSnippetPath,
                        newPath = row.newModificationsSnippetPath
                    )
                }

                // 2. Perform the update
                val rowsSnapshot = withContext(Dispatchers.Main) {
                    if (currentWorkingDate != expectedDate) return@withContext null
                    val latestRow = extractedRows[id] ?: return@withContext null
                    extractedRows[id] = latestRow.copy(
                        startTime = start,
                        finishTime = end,
                        confirmedAnalysis = latestRow.newAnalysis ?: latestRow.confirmedAnalysis,
                        newAnalysis = null,
                        oldModificationsSnippetPath = updatedOldModPath,
                        newModificationsSnippetPath = null,
                        isAbsent = isAbsent
                    )
                    extractedRows.toMap()
                } ?: return@withLock

                withContext(Dispatchers.IO) {
                    storageManager.saveRowsToDisk(rowsSnapshot, expectedDate)
                }
            }
        }
    }

    fun addManualRow(name: String, startTime: String, finishTime: String) {
        val expectedDate = currentWorkingDate ?: return
        val manualId = ProcessorRow.generateManualId()
        val newRow = ProcessorRow(
            id = manualId,
            name = name,
            startTime = startTime,
            finishTime = finishTime,
            confirmedAnalysis = null,
            newAnalysis = null,
            nameSnippetPath = null,
            startTimeSnippetPath = null,
            finishTimeSnippetPath = null,
            oldModificationsSnippetPath = null,
            newModificationsSnippetPath = null
        )

        viewModelScope.launch(NonCancellable) {
            dateStorageMutex.withLock {
                val rowsSnapshot = withContext(Dispatchers.Main) {
                    if (currentWorkingDate != expectedDate) return@withContext null
                    extractedRows[manualId] = newRow
                    extractedRows.toMap()
                } ?: return@withLock
                withContext(Dispatchers.IO) {
                    storageManager.saveRowsToDisk(rowsSnapshot, expectedDate)
                }
            }
        }
    }

    fun deleteRow(id: String) {
        val expectedDate = currentWorkingDate ?: return
        viewModelScope.launch(NonCancellable) {
            dateStorageMutex.withLock {
                val (rowToDelete, rowsSnapshot) = withContext(Dispatchers.Main) {
                    if (currentWorkingDate != expectedDate) return@withContext null to emptyMap()
                    val removed = extractedRows.remove(id)
                    if (removed != null) {
                        if (editingRowId == id) {
                            editingRowId = null
                        }
                        if (breakRecords.remove(id) != null) {
                            persistBreakState()
                        }
                    }
                    removed to extractedRows.toMap()
                }
                if (rowToDelete == null) return@withLock

                val pathsToDelete = listOfNotNull(
                    rowToDelete.nameSnippetPath,
                    rowToDelete.startTimeSnippetPath,
                    rowToDelete.finishTimeSnippetPath,
                    rowToDelete.oldModificationsSnippetPath,
                    rowToDelete.newModificationsSnippetPath
                )

                withContext(Dispatchers.IO) {
                    pathsToDelete.forEach { path ->
                        try {
                            val file = File(path)
                            if (file.exists()) {
                                file.delete()
                            }
                        } catch (e: Exception) {
                            AppLog.wSafe("StorageManager", "Failed to delete snippet file", e) { "Failed to delete snippet file: $path" }
                        }
                    }

                    storageManager.saveRowsToDisk(rowsSnapshot, expectedDate)
                }
            }
        }
    }

    fun isScheduleForToday(): Boolean {
        if (currentWorkingDate.isNullOrEmpty()) return false
        val now = LocalTime.now()
        val today = LocalDate.now()

        val presentBusinessDate =
            if (universalSettings.workplaceClosingTime < universalSettings.workplaceOpeningTime
                && now.hour < universalSettings.workplaceClosingTime) {
            // If we are past midnight but BEFORE closing time, it's still yesterday's business day.
            today.minusDays(1)
        } else {
            today
        }

        val formatter = StorageManager.storageDateFormatter()
        val presentBusinessDateStr = presentBusinessDate.format(formatter)

        return currentWorkingDate == presentBusinessDateStr
    }

    fun ensureBreaksLoadedForActiveDate(activeBusinessDate: String) {
        if (loadedBreakBusinessDate == activeBusinessDate) return
        loadedBreakBusinessDate = activeBusinessDate
        breakRecords.clear()
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = storageManager.loadBreakState(activeBusinessDate)
            withContext(Dispatchers.Main) {
                if (loadedBreakBusinessDate == activeBusinessDate) {
                    breakRecords.clear()
                    breakRecords.putAll(loaded.records)
                }
            }
        }
    }

    private fun persistBreakState() {
        val date = loadedBreakBusinessDate ?: return
        val snapshot = DailyBreakState(businessDate = date, records = breakRecords.toMap())
        viewModelScope.launch(Dispatchers.IO) {
            storageManager.saveBreakState(snapshot)
        }
    }

    fun sendEmployeeToBreak(rowId: String) {
        if (loadedBreakBusinessDate == null) return
        val row = extractedRows[rowId] ?: return
        if (row.isRelevantButUltimatelyAbsent()) return
        val cur = breakRecords[rowId] ?: EmployeeBreakRecord()
        if (cur.activeBreakStartEpochMs != null || cur.completedBreaks >= BreakTracker.MAX_BREAKS_PER_EMPLOYEE) return
        breakRecords[rowId] = cur.copy(activeBreakStartEpochMs = System.currentTimeMillis())
        persistBreakState()
    }

    fun endEmployeeBreak(rowId: String) {
        val cur = breakRecords[rowId] ?: return
        if (cur.activeBreakStartEpochMs == null) return
        breakRecords[rowId] = EmployeeBreakRecord(
            completedBreaks = (cur.completedBreaks + 1).coerceAtMost(BreakTracker.MAX_BREAKS_PER_EMPLOYEE),
            activeBreakStartEpochMs = null
        )
        persistBreakState()
    }

    fun setEmployeeBreakRecord(rowId: String, record: EmployeeBreakRecord) {
        if (loadedBreakBusinessDate == null) return
        val clamped = record.copy(
            completedBreaks = record.completedBreaks.coerceIn(0, BreakTracker.MAX_BREAKS_PER_EMPLOYEE)
        )
        if (clamped.completedBreaks == 0 && clamped.activeBreakStartEpochMs == null) {
            breakRecords.remove(rowId)
        } else {
            breakRecords[rowId] = clamped
        }
        persistBreakState()
    }
}

enum class RowStatus(
    val backgroundColor: Color,
    val contentColor: Color
) {
    DANGER(Color(0xFFFFEBEE), Color(0xFFB71C1C)),     // Red theme
    WARNING(Color(0xFFFFFDE7), Color(0xFFF57F17)),    // Yellow theme
    NEUTRAL(Color.Transparent, Color.Unspecified),     // Default
    MANUALLY_ADDED(Color.Transparent, Color(0xFFF57F17)), // Yellow text
    ABSENT(Color(0xFFC0BDBD), Color(0xFF969691))
}

@Composable
fun TableResultsScreen(viewModel: TableViewModel) {
    var showAddDialog by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }

    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val nowDateTime = Instant.ofEpochMilli(nowEpochMs).atZone(ZoneId.systemDefault()).toLocalDateTime()
    val openingHour = viewModel.universalSettings.workplaceOpeningTime
    val closingHour = viewModel.universalSettings.workplaceClosingTime
    val activeBusinessDate = BreakTracker.resolveActiveBusinessDate(openingHour, closingHour, nowDateTime)
    val activeBusinessDateStr = activeBusinessDate?.format(StorageManager.storageDateFormatter())
    val isLiveShiftActive = activeBusinessDateStr != null && viewModel.currentWorkingDate == activeBusinessDateStr
    val anyOnBreak = isLiveShiftActive && viewModel.breakRecords.values.any { it.activeBreakStartEpochMs != null }

    LaunchedEffect(viewModel.currentWorkingDate) {
        nowEpochMs = System.currentTimeMillis()
    }

    LaunchedEffect(isLiveShiftActive, anyOnBreak) {
        while (true) {
            delay(if (anyOnBreak) 1_000L else 15_000L)
            nowEpochMs = System.currentTimeMillis()
        }
    }

    LaunchedEffect(activeBusinessDateStr, isLiveShiftActive) {
        if (isLiveShiftActive) {
            viewModel.ensureBreaksLoadedForActiveDate(activeBusinessDateStr)
        }
    }

    // The UI stays clean and just reacts to the ViewModel
    viewModel.editingRowId?.let { id ->
        val row = viewModel.extractedRows[id] ?: return@let
        val breakRecord = viewModel.breakRecords[id]
        val entitledBreaks = if (isLiveShiftActive && !row.isRelevantButUltimatelyAbsent()) {
            BreakTracker.entitledBreakCount(row.startTime, row.finishTime)
        } else {
            0
        }
        EditTimeDialog(
            row = row,
            isLiveShiftActive = isLiveShiftActive,
            breakRecord = breakRecord,
            entitledBreaks = entitledBreaks,
            nowEpochMs = nowEpochMs,
            onDismiss = { viewModel.stopEditing() },
            onSave = { start, end, isAbsent, updatedBreak ->
                viewModel.saveRow(id, start, end, isAbsent)
                if (isLiveShiftActive) {
                    val initialBreak = breakRecord ?: EmployeeBreakRecord()
                    val effectiveBreak = if (isAbsent) {
                        updatedBreak.copy(activeBreakStartEpochMs = null)
                    } else {
                        updatedBreak
                    }
                    if (effectiveBreak != initialBreak) {
                        viewModel.setEmployeeBreakRecord(id, effectiveBreak)
                    }
                }
                viewModel.stopEditing()
            },
            onDelete = { viewModel.deleteRow(id) }
        )
    }
    if (showAddDialog) {
        AddEmployeeDialog(
            onDismiss = { showAddDialog = false },
            onSave = { name, start, end ->
                viewModel.addManualRow(name, start, end)
                showAddDialog = false
            }
        )
    }
    if (viewModel.extractedRows.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.results_no_data_recorded), color = MutedGrey)
        }
    } else {
        val rowsList by remember(viewModel.extractedRows) {
            derivedStateOf {
                viewModel.extractedRows.values
                    .filter {
                        showAll || it.shouldShowInWorkingResults(viewModel.activeLayout)
                    }
                    .sortedWith(
                        // Primary Sort: Group Scanned (0) before Manual (1)
                        compareBy<ProcessorRow> { if (it.isManualEntry()) 1 else 0 }
                            // Secondary Sort for Scanned: Original ID logic
                            .thenBy { if (!it.isManualEntry()) it.id.substringBeforeLast('_') else "" }
                            .thenBy {
                                if (!it.isManualEntry()) it.id.substringAfterLast('_').toIntOrNull()
                                    ?: 0 else 0
                            }
                            // Secondary Sort for Manual: Start Time
                            .thenBy { if (it.isManualEntry()) it.startTime else "" }
                    )
            }
        }
        val displayedRows = if (isLiveShiftActive) {
            val (onBreakRows, otherRows) = rowsList.partition { row ->
                viewModel.breakRecords[row.id]?.activeBreakStartEpochMs != null
            }
            onBreakRows.sortedBy {
                viewModel.breakRecords[it.id]?.activeBreakStartEpochMs ?: Long.MAX_VALUE
            } + otherRows
        } else {
            rowsList
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(PaperWhite)
        ) {
            if (isLiveShiftActive) {
                val activeShiftRows = viewModel.extractedRows.values.filter { row ->
                    !row.isRelevantButUltimatelyAbsent() &&
                        BreakTracker.isShiftActiveNow(
                            startTime = row.startTime,
                            finishTime = row.finishTime,
                            openingHour = openingHour,
                            closingHour = closingHour,
                            now = nowDateTime
                        )
                }
                val workingTotal = activeShiftRows.size
                val workingOnBreak = activeShiftRows.count { row ->
                    viewModel.breakRecords[row.id]?.activeBreakStartEpochMs != null
                }
                val workingExcludingBreak = (workingTotal - workingOnBreak).coerceAtLeast(0)
                val totalOnBreak = viewModel.breakRecords.entries.count { (id, rec) ->
                    rec.activeBreakStartEpochMs != null && viewModel.extractedRows.containsKey(id)
                }

                LiveShiftPresenceBanner(
                    workingExcludingBreak = workingExcludingBreak,
                    workingTotal = workingTotal,
                    totalOnBreak = totalOnBreak
                )
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                // The Toggle Filter Row
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (showAll) stringResource(R.string.results_showing_all_employees) else stringResource(R.string.results_showing_working_employees),
                            style = MaterialTheme.typography.bodySmall,
                            color = MutedGrey,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.results_show_all),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(end = 8.dp)
                            )
                            Switch(
                                checked = showAll,
                                onCheckedChange = { showAll = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = AccentOlive,
                                    checkedTrackColor = AccentOlive.copy(alpha = 0.3f)
                                )
                            )
                        }
                    }
                    HorizontalDivider(thickness = 1.dp, color = InkBlack.copy(alpha = 0.05f))
                }

                item {
                    Row(
                        modifier = Modifier
                            .padding(
                                start = 16.dp,
                                end = if (isLiveShiftActive) 2.dp else 16.dp,
                                top = 16.dp,
                                bottom = 16.dp
                            )
                            .fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.results_entity_column_heading), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedGrey)
                        Text(stringResource(R.string.results_start_column_heading), modifier = Modifier.width(if (isLiveShiftActive) 64.dp else 80.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedGrey, textAlign = TextAlign.Center)
                        Text(stringResource(R.string.results_finish_column_heading), modifier = Modifier.width(if (isLiveShiftActive) 64.dp else 80.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedGrey, textAlign = TextAlign.Center)
                        if (isLiveShiftActive) {
                            Spacer(Modifier.width(36.dp))
                        }
                    }
                    // The "Dark Line" separator
                    HorizontalDivider(thickness = 1.dp, color = InkBlack.copy(alpha = 0.1f))
                }

                val isScheduleForToday = viewModel.isScheduleForToday()
                items(displayedRows, key = { it.id }) { row ->
                    val status = row.getRowStatus(isScheduleForToday, viewModel.activeLayout)
                    val isModified = row.isModified()
                    val breakRecord = if (isLiveShiftActive) viewModel.breakRecords[row.id] else null
                    val activeBreakStartMs = breakRecord?.activeBreakStartEpochMs
                    val isOnBreak = activeBreakStartMs != null
                    val completedBreaks = breakRecord?.completedBreaks ?: 0
                    val isAbsentRow = row.isRelevantButUltimatelyAbsent()
                    val entitledBreaks = if (isLiveShiftActive && !isAbsentRow) {
                        BreakTracker.entitledBreakCount(row.startTime, row.finishTime)
                    } else {
                        0
                    }
                    val remainingBreaks = BreakTracker.remainingBreakCount(entitledBreaks, completedBreaks)
                    val canSwipe = isLiveShiftActive && !isAbsentRow &&
                        (isOnBreak || completedBreaks < BreakTracker.MAX_BREAKS_PER_EMPLOYEE)

                    EmployeeScheduleRowItem(
                        row = row,
                        status = status,
                        isModified = isModified,
                        isLiveShiftActive = isLiveShiftActive,
                        isAbsentRow = isAbsentRow,
                        activeBreakStartMs = activeBreakStartMs,
                        remainingBreaks = remainingBreaks,
                        completedBreaks = completedBreaks,
                        canSwipe = canSwipe,
                        nowEpochMs = nowEpochMs,
                        onClick = { viewModel.startEditing(row.id) },
                        onSwipeAction = {
                            if (viewModel.breakRecords[row.id]?.activeBreakStartEpochMs != null) {
                                viewModel.endEmployeeBreak(row.id)
                            } else {
                                viewModel.sendEmployeeToBreak(row.id)
                            }
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = InkBlack.copy(alpha = 0.05f)
                    )
                }

                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp), // Space it out from the last row
                        contentAlignment = Alignment.Center
                    ) {
                        Button(
                            onClick = { showAddDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentOlive,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                            elevation = ButtonDefaults.buttonElevation(
                                defaultElevation = 4.dp,
                                pressedElevation = 2.dp,
                                hoveredElevation = 4.dp,
                                focusedElevation = 4.dp
                            )
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = stringResource(R.string.results_add_employee),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Pinned top banner showing active workers excluding breaks, total scheduled now, and active break count. */
@Composable
internal fun LiveShiftPresenceBanner(
    workingExcludingBreak: Int,
    workingTotal: Int,
    totalOnBreak: Int
) {
    Surface(
        color = Color(0xFFEBEBE6),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        R.string.results_currently_working,
                        workingExcludingBreak,
                        workingTotal
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = InkBlack
                )
                if (totalOnBreak > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.LocalCafe,
                            contentDescription = stringResource(R.string.results_break_icon_description),
                            tint = Color(0xFF6D4C41),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "$totalOnBreak",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF6D4C41)
                        )
                    }
                }
            }
            HorizontalDivider(thickness = 1.dp, color = InkBlack.copy(alpha = 0.08f))
        }
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun EmployeeScheduleRowItem(
    row: ProcessorRow,
    status: RowStatus,
    isModified: Boolean,
    isLiveShiftActive: Boolean,
    isAbsentRow: Boolean,
    activeBreakStartMs: Long?,
    remainingBreaks: Int,
    completedBreaks: Int,
    canSwipe: Boolean,
    nowEpochMs: Long,
    onClick: () -> Unit,
    onSwipeAction: () -> Unit
) {
    val isOnBreak = activeBreakStartMs != null
    val baseBgColor = if (status.backgroundColor == Color.Transparent) PaperWhite else status.backgroundColor
    val rowContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .drawBehind {
                    drawRect(color = baseBgColor)
                    if (isOnBreak && status != RowStatus.DANGER && status != RowStatus.WARNING) {
                        drawRect(color = Color(0xFF6D4C41).copy(alpha = 0.16f))
                    }
                }
                .clickable(onClick = onClick)
                .padding(
                    start = 16.dp,
                    end = if (isLiveShiftActive) 1.dp else 16.dp,
                    top = 8.dp,
                    bottom = 8.dp
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart
            ) {
                if (row.name.length < 2 && row.nameSnippetPath != null) {
                    SnippetImage(row.nameSnippetPath, height = 40.dp)
                } else {
                    Text(
                        text = row.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = status.contentColor
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Edit icon right next to the start time column
                if (isModified) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = stringResource(R.string.results_modified_row_description),
                        modifier = Modifier
                            .padding(horizontal = 0.dp)
                            .size(if (isLiveShiftActive) 20.dp else 24.dp),
                        tint = SoftEmeraldGreen
                    )
                }
                DisplayTextTimeOrSnippet(row, row.startTimeSnippetPath, row.startTime)
                Spacer(Modifier.width(if (isLiveShiftActive) 3.dp else 8.dp))
                DisplayTextTimeOrSnippet(row, row.finishTimeSnippetPath, row.finishTime)
                if (isLiveShiftActive) {
                    Spacer(Modifier.width(1.dp))
                    Box(
                        modifier = Modifier.width(35.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (activeBreakStartMs != null) {
                            val isOverdue = BreakTracker.isBreakOverdue(activeBreakStartMs, nowEpochMs)
                            Text(
                                text = BreakTracker.formatElapsedBreak(activeBreakStartMs, nowEpochMs),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (isOverdue) Color(0xFFD32F2F) else Color(0xFF6D4C41),
                                maxLines = 1,
                                softWrap = false
                            )
                        } else if (!isAbsentRow && remainingBreaks > 0) {
                            BreakCoffeeIndicator(
                                remainingBreaks = remainingBreaks,
                                completedBreaks = completedBreaks
                            )
                        }
                    }
                }
            }
        }
    }

    if (canSwipe) {
        val currentSwipeAction by rememberUpdatedState(onSwipeAction)
        val coroutineScope = rememberCoroutineScope()
        val density = LocalDensity.current
        val minFlingDistancePx = with(density) { 20.dp.toPx() }
        val flingVelocityThresholdPx = with(density) { 500.dp.toPx() }
        val offsetX = remember(row.id) { Animatable(0f) }
        var rowWidthPx by remember { mutableIntStateOf(0) }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { rowWidthPx = it.width }
        ) {
            if (offsetX.value > 0f) {
                val fraction = if (rowWidthPx > 0) offsetX.value / rowWidthPx.toFloat() else 0f
                val swipeBg = (if (isOnBreak) SoftEmeraldGreen else Color(0xFF6D4C41))
                    .copy(alpha = if (fraction >= 0.25f) 1f else 0.72f)
                val swipeLabel = stringResource(
                    if (isOnBreak) R.string.results_swipe_end_break else R.string.results_swipe_send_to_break
                )
                Row(
                    modifier = Modifier
                        .matchParentSize()
                        .background(swipeBg)
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LocalCafe,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = swipeLabel,
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                    .pointerInput(row.id) {
                        val velocityTracker = VelocityTracker()
                        detectHorizontalDragGestures(
                            onDragStart = {
                                velocityTracker.resetTracking()
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                val currentOffset = offsetX.value
                                val maxOffset = rowWidthPx.toFloat().coerceAtLeast(1f)
                                if (currentOffset > 0f || dragAmount > 0f) {
                                    change.consume()
                                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                                    val nextOffset = (currentOffset + dragAmount).coerceIn(0f, maxOffset)
                                    coroutineScope.launch {
                                        offsetX.snapTo(nextOffset)
                                    }
                                }
                            },
                            onDragEnd = {
                                val velocityX = velocityTracker.calculateVelocity().x
                                val fraction = if (rowWidthPx > 0) offsetX.value / rowWidthPx.toFloat() else 0f
                                val triggeredByDistance = fraction >= 0.25f
                                val triggeredByFling = velocityX >= flingVelocityThresholdPx && offsetX.value >= minFlingDistancePx
                                if (triggeredByDistance || triggeredByFling) {
                                    currentSwipeAction()
                                }
                                coroutineScope.launch {
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                    )
                                }
                            },
                            onDragCancel = {
                                coroutineScope.launch {
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                    )
                                }
                            }
                        )
                    }
            ) {
                rowContent()
            }
        }
    } else {
        rowContent()
    }
}

@Composable
private fun BreakCoffeeIndicator(remainingBreaks: Int, completedBreaks: Int) {
    val coffeeTint = Color(0xFF6D4C41)
    val description = stringResource(R.string.results_break_icon_description)
    when {
        remainingBreaks >= 2 -> {
            Box(modifier = Modifier.size(20.dp)) {
                Icon(
                    imageVector = Icons.Rounded.LocalCafe,
                    contentDescription = description,
                    tint = coffeeTint,
                    modifier = Modifier
                        .size(13.dp)
                        .align(Alignment.TopStart)
                )
                Icon(
                    imageVector = Icons.Rounded.LocalCafe,
                    contentDescription = null,
                    tint = coffeeTint,
                    modifier = Modifier
                        .size(13.dp)
                        .align(Alignment.BottomEnd)
                )
            }
        }
        remainingBreaks == 1 && completedBreaks >= 1 -> {
            Box(modifier = Modifier.size(20.dp)) {
                Icon(
                    imageVector = Icons.Rounded.LocalCafe,
                    contentDescription = description,
                    tint = coffeeTint,
                    modifier = Modifier
                        .size(13.dp)
                        .align(Alignment.TopStart)
                )
            }
        }
        else -> {
            Box(
                modifier = Modifier.size(22.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.LocalCafe,
                    contentDescription = description,
                    tint = coffeeTint,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
fun DisplayTextTimeOrSnippet(row: ProcessorRow, path: String?, time: String) {
    if (row.hasTimeRecentlyCrossed()) path?.let {SnippetImage(path, height = 32.dp, width = 60.dp)} ?: TimeBadge("X")
    else if (TimeUtils.parseTimeOrNull(time) == null) path?.let {SnippetImage(path, height = 32.dp, width = 60.dp)} ?: TimeBadge("X")
    else TimeBadge(time, row.isRelevantButUltimatelyAbsent())
}

@Composable
fun SnippetImage(path: String, height: androidx.compose.ui.unit.Dp, width: androidx.compose.ui.unit.Dp? = null) {
    AsyncImage(
        model = path, // Coil finds the file automatically from this path string
        contentDescription = stringResource(R.string.results_handwritten_snippet_description),
        modifier = Modifier
            .height(height)
            .then(if (width != null) Modifier.width(width) else Modifier.wrapContentWidth())
    )
}

@Composable
fun TimeBadge(time: String, isAbsent: Boolean = false) {
    val isError = TimeUtils.parseTimeOrNull(time) == null

    Surface(
        color = when {
            isError -> Color(0xFFFFEBEE)
            isAbsent -> Color.Transparent
            else -> Color(0xFFEBEBE6)
        },
        shape = MaterialTheme.shapes.small,
        border = if (isError) {
            BorderStroke(1.dp, Color.Red)
        } else {
            BorderStroke(0.5.dp, InkBlack.copy(alpha = if (isAbsent) 0.05f else 0.1f))
        }
    ) {
        Text(
            text = time.ifEmpty { "??:??" },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = if (isAbsent) FontWeight.Normal else FontWeight.Black
            ),
            color = if (isError) Color.Red else InkBlack
        )
    }
}

@Composable
fun EditTimeDialog(
    row: ProcessorRow,
    isLiveShiftActive: Boolean = false,
    breakRecord: EmployeeBreakRecord? = null,
    entitledBreaks: Int = 0,
    nowEpochMs: Long = System.currentTimeMillis(),
    onDismiss: () -> Unit,
    onSave: (startTime: String, finishTime: String, isAbsent: Boolean, breakRecord: EmployeeBreakRecord) -> Unit,
    onDelete: () -> Unit,
    activeLayout: TableLayout = LocalTableViewModel.current.activeLayout,
    closingTime: Int = LocalTableViewModel.current.universalSettings.workplaceClosingTime
) {
    var isAbsent by remember { mutableStateOf(row.isAbsent || (row.finishTime == row.startTime && row.hasValidTimes())) }
    var draftBreak by remember(row.id) { mutableStateOf(breakRecord ?: EmployeeBreakRecord()) }
    var start by remember {
        mutableStateOf(TimeUtils.round15(TimeUtils.parseTimeOrNull(row.startTime) ?: TimeUtils.currentTimeMinutes()))
    }
    var end by remember {
        mutableStateOf(
            TimeUtils.round15(
                TimeUtils.parseTimeOrNull(row.finishTime) ?:
                (TimeUtils.parseTimeOrNull(row.startTime)?.let { it + 8 * 60 } ?: (TimeUtils.currentTimeMinutes() + 8 * 60))
            )
        )
    }
    val hasModifications = row.currentlyHasWrittenModifications(activeLayout)

    Dialog(
        onDismissRequest = { }, // Managed manually via scrim
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false // Stops closing while hovering a finger outside dialog
        )
    ) {
        // Manual Scrim: Detects ONLY actual taps on the background
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.4f)) // Manual dimming
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
            contentAlignment = Alignment.Center
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth(0.95f) // Use fraction instead of IntrinsicSize.Max so it doesn't push off-screen
                    .padding(24.dp)
                    // This block "catches" all touches so they don't fall through to the background scrim.
                    .pointerInput(Unit) {
                        detectTapGestures { /* Do nothing, just consume the tap */ }
                    },
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp)
                ) {

                    // --- HEADER: Name Text vs. Name Snippet ---
                    if (row.name.length < 2 && row.nameSnippetPath != null) { //TODO add better logic
                        Column {
                            SnippetImage(row.nameSnippetPath, height = 48.dp)
                        }
                    } else {
                        Text(text = "${row.name}:", style = MaterialTheme.typography.headlineSmall)
                    }

                    Spacer(modifier = Modifier.height(24.dp))

                    // --- BODY: Time Pickers ---
                    Box(modifier = Modifier.alpha(if (isAbsent) 0.3f else 1.0f)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Start Column
                            Column(
                                modifier = Modifier.weight(1f),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                row.startTimeSnippetPath?.let { SnippetImage(it, height = 32.dp) }
                                Spacer(modifier = Modifier.height(8.dp))
                                TimePicker15(stringResource(R.string.results_start_column_heading), start, closingTime = closingTime) { start = it }
                            }

                            VerticalDivider(
                                modifier = Modifier
                                    .height(110.dp)
                                    .padding(horizontal = 12.dp)
                            )

                            // Finish Column
                            Column(
                                modifier = Modifier.weight(1f),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                row.finishTimeSnippetPath?.let { SnippetImage(it, height = 32.dp) }
                                Spacer(modifier = Modifier.height(8.dp))
                                TimePicker15(stringResource(R.string.results_finish_column_heading), end, closingTime = closingTime) { end = it }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        FilterChip(
                            selected = isAbsent,
                            onClick = { isAbsent = !isAbsent },
                            label = {
                                Text(
                                    text = if (isAbsent) stringResource(R.string.results_absent) else stringResource(R.string.results_working),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            },
                            leadingIcon = null,
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = isAbsent,
                                borderColor = MaterialTheme.colorScheme.outline, // Standard grey
                                selectedBorderColor = Color(0xFFFFB300),         // Vivid Amber/Yellow
                                borderWidth = 1.dp,
                                selectedBorderWidth = 2.dp
                            ),
                            colors = FilterChipDefaults.filterChipColors(
                                // Neutral state
                                containerColor = Color.Transparent,
                                labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                // Absent state
                                selectedContainerColor = Color.Transparent
                            )
                        )
                    }

                    if (isLiveShiftActive && !isAbsent) {
                        val activeBreakStartMs = draftBreak.activeBreakStartEpochMs
                        val isOnBreak = activeBreakStartMs != null
                        val completedBreaks = draftBreak.completedBreaks

                        Spacer(modifier = Modifier.height(12.dp))
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFFEBEBE6),
                            border = BorderStroke(0.5.dp, InkBlack.copy(alpha = 0.1f))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.LocalCafe,
                                            contentDescription = stringResource(R.string.results_break_icon_description),
                                            tint = Color(0xFF6D4C41),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.results_break_section_title),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = InkBlack
                                        )
                                    }
                                    if (activeBreakStartMs != null) {
                                        val isOverdue = BreakTracker.isBreakOverdue(activeBreakStartMs, nowEpochMs)
                                        Text(
                                            text = BreakTracker.formatElapsedBreak(activeBreakStartMs, nowEpochMs),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isOverdue) Color(0xFFD32F2F) else Color(0xFF6D4C41)
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(8.dp))

                                if (isOnBreak) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                draftBreak = draftBreak.copy(activeBreakStartEpochMs = null)
                                            },
                                            modifier = Modifier.weight(1f),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                        ) {
                                            Text(
                                                text = stringResource(R.string.results_break_cancel_action),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                draftBreak = EmployeeBreakRecord(
                                                    completedBreaks = (draftBreak.completedBreaks + 1).coerceAtMost(BreakTracker.MAX_BREAKS_PER_EMPLOYEE),
                                                    activeBreakStartEpochMs = null
                                                )
                                            },
                                            modifier = Modifier.weight(1f),
                                            colors = ButtonDefaults.buttonColors(containerColor = SoftEmeraldGreen),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                        ) {
                                            Text(
                                                text = stringResource(R.string.results_break_end_action),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                } else {
                                    val canSendToBreak = completedBreaks < BreakTracker.MAX_BREAKS_PER_EMPLOYEE
                                    OutlinedButton(
                                        onClick = {
                                            draftBreak = draftBreak.copy(activeBreakStartEpochMs = System.currentTimeMillis())
                                        },
                                        enabled = canSendToBreak,
                                        modifier = Modifier.fillMaxWidth(),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.LocalCafe,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = if (canSendToBreak) Color(0xFF6D4C41) else MutedGrey
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(text = stringResource(R.string.results_break_send_action))
                                    }
                                }

                                Spacer(modifier = Modifier.height(6.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (entitledBreaks > 0) {
                                            stringResource(R.string.results_break_completed_label, completedBreaks, entitledBreaks)
                                        } else {
                                            stringResource(R.string.results_break_completed_no_entitlement, completedBreaks)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = InkBlack
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = {
                                                draftBreak = draftBreak.copy(
                                                    completedBreaks = (draftBreak.completedBreaks - 1).coerceAtLeast(0)
                                                )
                                            },
                                            enabled = completedBreaks > 0,
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Remove,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                draftBreak = draftBreak.copy(
                                                    completedBreaks = (draftBreak.completedBreaks + 1).coerceAtMost(BreakTracker.MAX_BREAKS_PER_EMPLOYEE)
                                                )
                                            },
                                            enabled = completedBreaks < BreakTracker.MAX_BREAKS_PER_EMPLOYEE,
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Add,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // --- BOTTOM: Modifications Snippet ---
                    if (hasModifications) {
                        HorizontalDivider(modifier = Modifier.alpha(0.1f))
                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            stringResource(if (row.newModificationsSnippetPath != null && row.oldModificationsSnippetPath != null) R.string.results_modifications_before else R.string.results_detected_modifications),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        if (row.oldModificationsSnippetPath != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                SnippetImage(path = row.oldModificationsSnippetPath, height = 50.dp)
                            }
                        }

                        if (row.oldModificationsSnippetPath != null && row.newModificationsSnippetPath != null) {
                            Text(
                                stringResource(R.string.results_modifications_after),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        if (row.newModificationsSnippetPath != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                SnippetImage(path = row.newModificationsSnippetPath, height = 50.dp)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(24.dp))

                    // --- ACTIONS ---
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically // Align trashcan with buttons
                    ) {
                        // Delete Button on the far left
                        if (row.isManualEntry()) {
                            IconButton(
                                onClick = {
                                    onDelete()
                                    onDismiss()
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = stringResource(R.string.results_delete_entry),
                                    tint = Color(0xFFD32F2F) // Material Red
                                )
                            }
                        }

                        // This spacer pushes the following buttons to the right
                        Spacer(modifier = Modifier.weight(1f))

                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(onClick = {
                            if (isAbsent)
                                onSave(row.startTime, row.finishTime, true, draftBreak) // Don't update the times if saved as absent
                            else
                                onSave(TimeUtils.minutesToTimeString(start), TimeUtils.minutesToTimeString(end), isAbsent, draftBreak)
                        }) {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AddEmployeeDialog(
    onDismiss: () -> Unit,
    onSave: (name: String, startTime: String, finishTime: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    // Initial values: 10:00 (600 min) and 18:00 (1080 min)
    var startMinutes by remember { mutableStateOf(600) }
    var endMinutes by remember { mutableStateOf(1080) }

    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.4f))
                .pointerInput(Unit) { detectTapGestures { onDismiss() } },
            contentAlignment = Alignment.Center
        ) {
            // Dialog Card
            Card(
                modifier = Modifier
                    .fillMaxWidth(0.85f)
                    .pointerInput(Unit) { /* Stop tap propagation to scrim */ },
                colors = CardDefaults.cardColors(containerColor = PaperWhite),
                shape = RoundedCornerShape(16.dp),
                elevation = CardDefaults.cardElevation(8.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    Text(
                        text = stringResource(R.string.results_add_employee),
                        style = MaterialTheme.typography.headlineSmall,
                        color = InkBlack
                    )

                    // Upper Row: Name
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.common_name)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentOlive,
                            focusedLabelColor = AccentOlive
                        )
                    )

                    // Lower Row: Time Pickers
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            TimePicker15(
                                label = stringResource(R.string.common_start),
                                value = startMinutes,
                                onChange = { startMinutes = it }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            TimePicker15(
                                label = stringResource(R.string.common_finish),
                                value = endMinutes,
                                onChange = { endMinutes = it }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onDismiss) {
                            Text(stringResource(R.string.common_cancel), color = MutedGrey)
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                if (name.isNotBlank()) {
                                    onSave(
                                        name,
                                        TimeUtils.minutesToTimeString(startMinutes),
                                        TimeUtils.minutesToTimeString(endMinutes)
                                    )
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AccentOlive),
                            enabled = name.isNotBlank()
                        ) {
                            Text(stringResource(R.string.common_add))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TimePicker15(
    label: String,
    value: Int,                // minutes (e.g. 480 = 08:00)
    closingTime: Int = LocalTableViewModel.current.universalSettings.workplaceClosingTime,
    onChange: (Int) -> Unit
) {

    val times = remember(closingTime) {
        val baseDay = (0 until 24 * 60 step 15).toList()
        // Calculate how many extra minutes past midnight we need to display
        // If closingTime is 0 or before midnight, we use 0 to force at least the 00:00 slot
        val extraMinutesMax = if (closingTime > 0) closingTime * 60 else 0
        val extraTail = (0..extraMinutesMax step 15).toList()

        baseDay + extraTail
    }

    var selectedIndex by remember {
        mutableStateOf(times.indexOf(value).coerceAtLeast(0))
    }

    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = selectedIndex
    )

    LaunchedEffect(value) {
        if (times.getOrNull(selectedIndex) != value) {
            val targetIndex = times.indexOf(value)
            if (targetIndex >= 0) {
                selectedIndex = targetIndex
                if (targetIndex == 0) listState.animateScrollToItem(targetIndex)
                else listState.animateScrollToItem(targetIndex - 1)
            }
        }
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.primary)

        Box(
            modifier = Modifier
                .height(120.dp)
                .width(80.dp)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                itemsIndexed(times) { index, minutes ->
                    // Match selected state based on modulo so 00:00 at the top
                    // and 00:00 at the bottom both visually highlight correctly if selected!
                    val isSelected = minutes == value

                    val styledText = buildAnnotatedString {
                        // HOUR (Modulo 24 handles numbers that go over 1440 smoothly)
                        withStyle(
                            SpanStyle(
                                fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.SemiBold,
                                fontSize = if (isSelected)
                                    MaterialTheme.typography.titleLarge.fontSize
                                else
                                    MaterialTheme.typography.bodyLarge.fontSize
                            )
                        ) {
                            append(String.format(Locale.ROOT, "%02d", (minutes / 60) % 24))
                        }

                        append(":")

                        // MINUTES
                        withStyle(
                            SpanStyle(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                fontSize = if (isSelected)
                                    MaterialTheme.typography.titleMedium.fontSize
                                else
                                    MaterialTheme.typography.bodyMedium.fontSize
                            )
                        ) {
                            append(String.format(Locale.ROOT, "%02d", minutes % 60))
                        }
                    }

                    Text(
                        text = styledText,
                        modifier = Modifier
                            .clickable {
                                selectedIndex = index
                                onChange(minutes)
                            }
                            .padding(vertical = 8.dp),
                        color = if (isSelected)
                            MaterialTheme.colorScheme.primary
                        else
                            Color.Gray
                    )
                }
            }
        }
    }
}

// if newAnalysis has the time crossed but the confirmed one does not, then mark that time in red and full row in red, dont display any text times - only images
// if there is XUW in time but no crossing(which can happen) then mark that time red and display it as image and whole row red.
// if hasHoliday && hasRecentModifications then
//      if !hasValidTimes display red row
//      else display yellow row
// if hasRecentModifications then only mark as warning if the times are crossed. otherwise it is probably employee signature
fun ProcessorRow.getRowStatus(isScheduleForToday: Boolean, settings: TableLayout): RowStatus {
    val isExtraEmployee = hasHoliday() && hasRecentlyWrittenModifications(settings)

    return when {
        !hasValidTimes() && !isAbsent -> RowStatus.DANGER // if marked isAbsent then show as ABSENT
        isManualEntry() && isRelevantButUltimatelyAbsent() -> RowStatus.ABSENT
        isManualEntry() -> RowStatus.MANUALLY_ADDED
        hasTimeRecentlyCrossed() && startTime != finishTime -> RowStatus.DANGER
        isExtraEmployee && hasValidTimes() -> RowStatus.NEUTRAL // !hasValidTimes() is already covered
        hasRecentlyWrittenModifications(settings) && (!isScheduleForToday || hasTimeCrossed()) -> RowStatus.WARNING
        isScheduleForToday && hasRecentlyWrittenImportantModifications(settings) -> RowStatus.WARNING
        isRelevantButUltimatelyAbsent() -> RowStatus.ABSENT
        else -> RowStatus.NEUTRAL
    }
}

fun ProcessorRow.hasTimeCrossed(): Boolean {
    val analysis = newAnalysis?: confirmedAnalysis
    if (analysis == null) return true // if analyzing failed we assume there were some modifications
    return analysis.startTimeCrossed || analysis.endTimeCrossed
}

fun ProcessorRow.hasTimeRecentlyCrossed(): Boolean {
    if (newAnalysis == null) return false
    if (confirmedAnalysis == null) return hasTimeCrossed()
    return !confirmedAnalysis.startTimeCrossed && newAnalysis.startTimeCrossed ||
           !confirmedAnalysis.endTimeCrossed && newAnalysis.endTimeCrossed
}

fun ProcessorRow.hasValidTimes(): Boolean {
    return TimeUtils.parseTimeOrNull(startTime) != null && TimeUtils.parseTimeOrNull(finishTime) != null
}

fun ProcessorRow.hasHoliday(): Boolean {
    return startTime.any { it in "UW" } || finishTime.any { it in "UW" }
}

internal fun ProcessorRow.shouldShowInWorkingResults(settings: TableLayout): Boolean {
    return !hasHoliday() || // people without holiday
            hasTimeCrossed() || // crossed time means a modification, even if OCR reads a holiday marker
            currentlyHasWrittenModifications(settings) || // people with modifications
            hasValidTimes() // people who have proper time inserted(maybe someone erased modifications with eraser)
}

fun ProcessorRow.currentlyHasWrittenModifications(settings: TableLayout): Boolean {
    val analysis = newAnalysis?: confirmedAnalysis
    if (analysis == null) return true // if analyzing failed we assume there were some modifications
    val emptinessThreshold = 0.05
    return settings.modificationColumns.any { analysis.penCoverage[it] > emptinessThreshold }
}

fun ProcessorRow.hasRecentlyWrittenModifications(settings: TableLayout): Boolean {
    if (confirmedAnalysis == null) return currentlyHasWrittenModifications(settings)
    if (newAnalysis == null) return false // There are no recent changes. They were already confirmed so are NOT recent.
    val coverageDifferenceThreshold = 0.08
    val columnsChanged =
        settings.modificationColumns.filter { newAnalysis.penCoverage[it] - confirmedAnalysis.penCoverage[it] > coverageDifferenceThreshold }
    return columnsChanged.any()
}

fun ProcessorRow.hasRecentlyWrittenImportantModifications(settings: TableLayout): Boolean {
    if (newAnalysis == null) return false // There are no recent changes.
    val coverageDifferenceThreshold = 0.08
    if (confirmedAnalysis == null) return newAnalysis.penCoverage[settings.changeCol] > coverageDifferenceThreshold
    return newAnalysis.penCoverage[settings.changeCol] - confirmedAnalysis.penCoverage[settings.changeCol] > coverageDifferenceThreshold
}

// At some point appeared in the schedule but is not present.
fun ProcessorRow.isRelevantButUltimatelyAbsent(): Boolean {
    return isAbsent || (hasValidTimes() && startTime == finishTime)
}

fun ProcessorRow.isModified(): Boolean = !isManualEntry() && (startTime != originalStartTime || finishTime != originalFinishTime)

fun Point.move(dx: Double = 0.0, dy: Double = 0.0) = Point(this.x + dx, this.y + dy)
