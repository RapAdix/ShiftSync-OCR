package com.example.workflowocr

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.workflowocr.processing.VlhColumnProcessor
import java.io.File
import java.util.Locale

internal data class EditableVlhRow(
    val value: Int,
    val snippetPath: String? = null
)

@Composable
private fun VlhCellSnippetImage(
    path: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val request = remember(path) {
        val file = File(path)
        ImageRequest.Builder(context)
            .data(file)
            .memoryCacheKey("${file.absolutePath}:${file.lastModified()}")
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = stringResource(R.string.results_handwritten_snippet_description),
        contentScale = ContentScale.Fit,
        modifier = modifier
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VlhColumnEditorScreen(
    coordinator: VlhWorkflowCoordinator,
    onDismiss: () -> Unit,
    onLaunchCamera: () -> Unit
) {
    val column = coordinator.getActiveEditingColumn() ?: return

    val localRowsList = remember<SnapshotStateList<EditableVlhRow>>(
        coordinator.editingDayType,
        column.id,
        column.scannedRows
    ) {
        val snippetPaths = coordinator.getActiveEditingSnippetPaths(column.scannedRows.size)
        mutableStateListOf<EditableVlhRow>().apply {
            column.scannedRows.forEachIndexed { index, value ->
                add(EditableVlhRow(value = value, snippetPath = snippetPaths.getOrNull(index)))
            }
        }
    }

    var showTimePickerDialog by remember { mutableStateOf(false) }

    VlhColumnEditorContent(
        columnId = column.id,
        columnName = column.name,
        rows = localRowsList,
        onInsertFirstRow = { localRowsList.add(0, EditableVlhRow(0, null)) },
        onValueChange = { index, newValue ->
            localRowsList[index] = localRowsList[index].copy(value = newValue)
        },
        onInsertRowBelow = { index -> localRowsList.add(index + 1, EditableVlhRow(0, null)) },
        onDeleteRow = { index -> localRowsList.removeAt(index) },
        onTitleClick = { showTimePickerDialog = true },
        onDismiss = onDismiss,
        onConfirmAndSave = {
            coordinator.updateFullColumnData(
                updatedList = localRowsList.map { it.value },
                survivingSnippetPaths = localRowsList.map { it.snippetPath }
            )
            onDismiss()
        },
        onLaunchCameraClick = {
            val day = coordinator.editingDayType
            val colId = coordinator.editingColumnId
            if (day != null && colId != null) {
                coordinator.initiateColumnUpdate(day, colId, onLaunchCamera)
            }
        }
    )

    if (showTimePickerDialog) {
        val timeOptions = remember {
            List(49) { index ->
                val hour = index / 2
                val minute = if (index % 2 == 0) "00" else "30"
                String.format(Locale.ROOT, "%02d:%s", hour, minute)
            }
        }

        var startTime by remember(column.name) {
            mutableStateOf(column.name.split("-").firstOrNull()?.trim() ?: "05:00")
        }
        var endTime by remember(column.name) {
            mutableStateOf(column.name.split("-").lastOrNull()?.trim() ?: "08:00")
        }

        val isValidRange = remember(startTime, endTime) {
            val startIdx = timeOptions.indexOf(startTime)
            val endIdx = timeOptions.indexOf(endTime)
            startIdx >= 0 && endIdx >= 0 && startIdx < endIdx
        }

        AlertDialog(
            onDismissRequest = { showTimePickerDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.vlh_adjust_time_bounds),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        VlhTimePickerDropdown(
                            value = startTime,
                            onValueChange = { startTime = it },
                            label = stringResource(R.string.common_start),
                            options = timeOptions,
                            modifier = Modifier.weight(1f)
                        )

                        VlhTimePickerDropdown(
                            value = endTime,
                            onValueChange = { endTime = it },
                            label = stringResource(R.string.common_end),
                            options = timeOptions,
                            isError = !isValidRange,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (!isValidRange) {
                        Text(
                            text = stringResource(R.string.vlh_invalid_time_range),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val newTimeSpan = "$startTime- $endTime"
                        coordinator.updateColumnName(newTimeSpan)
                        showTimePickerDialog = false
                    },
                    enabled = isValidRange
                ) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTimePickerDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VlhColumnEditorContent(
    columnId: Int,
    columnName: String,
    rows: List<EditableVlhRow>,
    onInsertFirstRow: () -> Unit,
    onValueChange: (index: Int, newValue: Int) -> Unit,
    onInsertRowBelow: (index: Int) -> Unit,
    onDeleteRow: (index: Int) -> Unit,
    onTitleClick: () -> Unit,
    onDismiss: () -> Unit,
    onConfirmAndSave: () -> Unit,
    onLaunchCameraClick: () -> Unit,
    snippetRenderer: @Composable (path: String, modifier: Modifier) -> Unit = { path, modifier ->
        VlhCellSnippetImage(path = path, modifier = modifier)
    }
) {
    val hasAnySnippets = rows.any { it.snippetPath != null }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clickable { onTitleClick() }
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.vlh_edit_column_title, columnId + 1, columnName),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = stringResource(R.string.vlh_adjust_time_bounds),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.vlh_discard_changes))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(if (hasAnySnippets) 1f else 0.6f)
                    .weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                OutlinedButton(
                    onClick = onInsertFirstRow,
                    modifier = Modifier
                        .fillMaxWidth(if (hasAnySnippets) 0.65f else 1f)
                        .padding(vertical = 8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.vlh_insert_first_row), fontSize = 13.sp)
                }

                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(rows) { index, row ->
                        val value = row.value
                        val isValueDropping = VlhColumnProcessor.isValueDropping(rows.getOrNull(index - 1)?.value, value)
                        val showSnippet = (isValueDropping || value == 0) && row.snippetPath != null

                        val boxBackgroundColor = if (isValueDropping) {
                            Color(0xFFFFF9C4) // Soft Pastel Yellow (Material Yellow 100)
                        } else {
                            Color.Transparent
                        }

                        val boxBorderColor = if (isValueDropping) {
                            Color(0xFFFBC02D).copy(alpha = 0.6f) // Darker Amber border accent
                        } else {
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(38.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (hasAnySnippets) {
                                Box(
                                    modifier = Modifier
                                        .width(96.dp)
                                        .fillMaxHeight()
                                        .padding(vertical = 2.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (showSnippet) {
                                        val snippetBorderColor = if (isValueDropping) {
                                            Color(0xFFFBC02D).copy(alpha = 0.85f)
                                        } else {
                                            MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                                        }
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(Color.White)
                                                .border(
                                                    width = 1.dp,
                                                    color = snippetBorderColor,
                                                    shape = RoundedCornerShape(4.dp)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            snippetRenderer(row.snippetPath!!, Modifier.fillMaxSize())
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                            }

                            // Left index tracking number label
                            Text(
                                text = "${index + 1}.",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.Gray,
                                modifier = Modifier.width(32.dp)
                            )

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .padding(vertical = 2.dp)
                                    .background(color = boxBackgroundColor, shape = RoundedCornerShape(4.dp))
                                    .border(
                                        width = 1.dp,
                                        color = boxBorderColor,
                                        shape = RoundedCornerShape(4.dp)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                BasicTextField(
                                    value = if (value == 0) "" else value.toString(),
                                    onValueChange = { inputString ->
                                        val cleanedNumber = inputString.filter { it.isDigit() }.toIntOrNull() ?: 0
                                        onValueChange(index, cleanedNumber)
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    textStyle = TextStyle(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    singleLine = true,
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxWidth(),
                                    decorationBox = { innerTextField ->
                                        if (value == 0) {
                                            Text(
                                                text = "0",
                                                style = TextStyle(
                                                    fontSize = 16.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    textAlign = TextAlign.Center,
                                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                                                ),
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                        innerTextField()
                                    }
                                )
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            // Action Elements Matrix
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) { onInsertRowBelow(index) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        // The Curved Arrow (Placed first so it can sit slightly under/behind the plus if overlapping)
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.Reply,
                                            contentDescription = null,
                                            tint = Color(0xFF2E7D32),
                                            modifier = Modifier
                                                .size(14.dp)
                                                .rotate(270f) // Points downward
                                                .offset(
                                                    x = (-6).dp,  // Pulls the arrow downward so its beginning sits near the plus's vertical midpoint
                                                    y = (-1).dp   // Pushes the arrow horizontally farther left from the plus sign
                                                )
                                        )
                                        // The plus icon
                                        Icon(
                                            imageVector = Icons.Default.Add,
                                            contentDescription = stringResource(R.string.vlh_insert_row_below),
                                            tint = Color(0xFF2E7D32),
                                            modifier = Modifier
                                                .size(26.dp) // Large prominent touch target
                                                .offset(x = 4.dp) // Balances out the layout within the parent 40.dp container
                                        )
                                    }
                                }

                                // Delete Trash Row Button
                                IconButton(
                                    onClick = { onDeleteRow(index) },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = stringResource(R.string.vlh_delete_row),
                                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Save confirmation panel centered at 60% width, with camera scan button right-aligned
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Button(
                    onClick = onConfirmAndSave,
                    modifier = Modifier
                        .fillMaxWidth(0.6f)
                        .height(48.dp)
                        .align(Alignment.Center)
                ) {
                    Text(
                        stringResource(R.string.vlh_confirm_and_save),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelLarge
                    )
                }

                Button(
                    onClick = onLaunchCameraClick,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 0.dp)
                        .height(48.dp)
                        .width(48.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = stringResource(R.string.vlh_launch_scanner),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
    }
}
