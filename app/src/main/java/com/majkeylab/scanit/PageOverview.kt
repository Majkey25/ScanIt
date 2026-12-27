package com.majkeylab.scanit

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.File

@Composable
internal fun PageOverview(
    result: ScreenState.Result,
    selected: Int,
    startOrganizing: Boolean,
    copyTarget: SaveNowTarget?,
    load: suspend (File) -> Bitmap?,
    onClose: () -> Unit,
    onSelect: (Int) -> Unit,
    onSavePageCopy: (PageCopyRequest) -> Unit,
    onResumePageCopy: () -> Unit,
    onPageSelectionChange: (String?) -> Unit = {},
) {
    val cached = result.scan.cached
    val pages = cached.pages
    val entryId = cached.entryId
    val canOrganize = result.scan.canOrganizePages
    val status = result.pageCopyStatus
    val enabled = !result.resultActionsBlocked
    // Null means browse. An empty selection means the user is composing a new document.
    var selection by rememberSaveable { mutableStateOf(if (startOrganizing) intArrayOf() else null) }
    var undoOrder by rememberSaveable { mutableStateOf<IntArray?>(null) }
    val order = selection?.toList()
    var submitted by rememberSaveable { mutableStateOf(false) }
    var discard by rememberSaveable { mutableStateOf(false) }
    fun changeOrder(indices: List<Int>) {
        submitted = false
        undoOrder = selection
        selection = indices.toIntArray()
        onPageSelectionChange(entryId.takeIf { indices.isNotEmpty() })
    }
    fun leaveSelection() {
        undoOrder = null
        onPageSelectionChange(null)
        if (startOrganizing) onClose() else selection = null
    }
    fun back() {
        when {
            status.busy -> return
            order == null -> onClose()
            order.isEmpty() -> leaveSelection()
            else -> discard = true
        }
    }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                CompactTopBar(
                    title = stringResource(if (order == null) R.string.all_pages else R.string.organize_pages),
                    onBack = ::back,
                    backEnabled = !status.busy,
                )
                val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = selected)
                val grid: @Composable (Modifier) -> Unit = { modifier ->
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(98.dp),
                        state = gridState,
                        modifier = modifier,
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(pages.size, key = { pages[it].path }) { index ->
                            val rank = order?.indexOf(index)?.takeIf { it >= 0 }?.plus(1)
                            PageTile(
                                page = pages[index],
                                index = index,
                                count = pages.size,
                                isSelected = if (order == null) index == selected else rank != null,
                                copyRank = rank,
                                enabled = enabled && (order == null || !status.awaitingCopy),
                                onSelectPage = { page ->
                                    if (order == null) onSelect(page) else changeOrder(toggleCopyPage(order, page))
                                },
                                onLoadThumbnail = load,
                                overview = true,
                            )
                        }
                    }
                }
                if (order == null) {
                    grid(Modifier.weight(1f))
                    if (canOrganize) {
                        Button(
                            onClick = { changeOrder(emptyList()) },
                            enabled = enabled,
                            modifier = Modifier.padding(16.dp).fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            ActionButtonContent(R.drawable.ic_edit, R.string.organize_pages)
                        }
                    }
                } else {
                    val controls: @Composable (Modifier) -> Unit = { modifier ->
                        PageCopyControls(
                            modifier = modifier,
                            order = order,
                            pages = pages,
                            load = load,
                            onUndo = undoOrder?.let { previous ->
                                {
                                    changeOrder(previous.toList())
                                    undoOrder = null
                                }
                            },
                            target = copyTarget,
                            enabled = enabled && canOrganize && !result.pagePreviewLoading,
                            status = if (!submitted && status == PageCopyStatus.Failed) PageCopyStatus.Idle else status,
                            onChange = ::changeOrder,
                            onResume = onResumePageCopy,
                            onSave = {
                                submitted = true
                                onSavePageCopy(PageCopyRequest(cached.baseName, checkNotNull(entryId), order))
                            },
                        )
                    }
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        if (maxWidth >= 480.dp && maxWidth > maxHeight) {
                            val gridWeight = if (maxWidth >= 720.dp) 1.5f else 1f
                            Row(Modifier.fillMaxSize()) {
                                grid(Modifier.weight(gridWeight))
                                controls(Modifier.weight(1f))
                            }
                        } else {
                            val controlsLimit = maxHeight * 0.55f
                            Column(Modifier.fillMaxSize()) {
                                grid(Modifier.weight(1f))
                                HorizontalDivider()
                                controls(Modifier.heightIn(max = controlsLimit))
                            }
                        }
                    }
                }
            }
        }
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text(stringResource(R.string.discard_page_selection)) },
            confirmButton = {
                TextButton(onClick = {
                    discard = false
                    leaveSelection()
                }) {
                    Text(stringResource(R.string.annotation_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { discard = false }) {
                    Text(stringResource(R.string.annotation_keep_editing))
                }
            },
        )
    }
}

@Composable
private fun PageCopyControls(
    modifier: Modifier,
    order: List<Int>,
    pages: List<File>,
    load: suspend (File) -> Bitmap?,
    onUndo: (() -> Unit)?,
    target: SaveNowTarget?,
    enabled: Boolean,
    status: PageCopyStatus,
    onChange: (List<Int>) -> Unit,
    onResume: () -> Unit,
    onSave: () -> Unit,
) {
    val pageCount = pages.size
    Column(
        modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val canEdit = enabled && !status.awaitingCopy
            val originalOrder = order == (0 until pageCount).toList()
            Text(
                stringResource(if (originalOrder) R.string.page_copy_same else R.string.page_copy_hint),
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(
                    onClick = { onChange(if (order.isEmpty()) (0 until pageCount).toList() else emptyList()) },
                    enabled = canEdit,
                ) {
                    Text(stringResource(if (order.isEmpty()) R.string.select_all_pages else R.string.clear_page_selection))
                }
                TextButton(onClick = { onChange(order.reversed()) }, enabled = canEdit && order.size > 1) {
                    Text(stringResource(R.string.reverse_pages))
                }
                if (onUndo != null) {
                    TextButton(onClick = onUndo, enabled = canEdit) {
                        Text(stringResource(R.string.undo_drawing))
                    }
                }
            }
            if (order.size > 1) {
                PageOrderPicker(order, pages, load, canEdit, onChange)
            }
            val error = when (status) {
                PageCopyStatus.Failed -> R.string.page_copy_failed
                PageCopyStatus.Stale -> R.string.page_copy_stale
                PageCopyStatus.Unconfirmed -> R.string.page_copy_unconfirmed
                PageCopyStatus.ReopenCopy -> R.string.page_copy_reopen_copy
                PageCopyStatus.ReopenOriginal -> R.string.page_copy_reopen
                else -> null
            }
            if (error != null) {
                Text(
                    stringResource(error),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        val action = when {
            status.awaitingCopy -> R.string.page_copy_open
            status.needsRecovery || status == PageCopyStatus.Reconnecting -> R.string.page_copy_resume
            status == PageCopyStatus.Saving -> R.string.saving_document
            target == SaveNowTarget.Both -> R.string.page_copy_both
            target == SaveNowTarget.Pdf -> R.string.page_copy_pdf
            target == SaveNowTarget.Images -> R.string.page_copy_images
            else -> R.string.page_copy_temporary
        }
        Button(
            onClick = if (status.needsRecovery) onResume else onSave,
            enabled = enabled && (status.needsRecovery || canCopyPageOrder(order, pageCount)),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text(stringResource(action), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun PageOrderPicker(
    order: List<Int>,
    pages: List<File>,
    load: suspend (File) -> Bitmap?,
    enabled: Boolean,
    onChange: (List<Int>) -> Unit,
) {
    var focused by rememberSaveable { mutableIntStateOf(order.first()) }
    val page = focused.takeIf { it in order } ?: order.first()
    val position = order.indexOf(page)
    val strip = rememberLazyListState()
    LaunchedEffect(page, position) {
        val layout = strip.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.key == page }
        if (item == null || item.offset < 0 || item.offset + item.size > layout.viewportEndOffset) {
            strip.scrollToItem(position)
        }
    }
    var choosingPosition by rememberSaveable { mutableStateOf(false) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            stringResource(R.string.page_copy_order, page + 1, position + 1, order.size),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.align(Alignment.CenterVertically).semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = { choosingPosition = true }, enabled = enabled) {
            Text(stringResource(R.string.page_move_to))
        }
    }
    if (choosingPosition) {
        AlertDialog(
            onDismissRequest = { choosingPosition = false },
            title = { Text(stringResource(R.string.page_move_title, page + 1)) },
            text = {
                FlowRow(Modifier.verticalScroll(rememberScrollState())) {
                    for (destination in order.indices) {
                        val rank = stringResource(R.string.page_copy_rank, destination + 1)
                        TextButton(
                            onClick = {
                                choosingPosition = false
                                onChange(moveCopyPageTo(order, page, destination))
                            },
                            enabled = enabled && destination != position,
                            modifier = Modifier.widthIn(min = 48.dp).semantics { contentDescription = rank },
                        ) {
                            Text((destination + 1).toString())
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { choosingPosition = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onChange(moveCopyPage(order, page, -1)) }, enabled = enabled && position > 0) {
            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.page_move_earlier, page + 1))
        }
        LazyRow(Modifier.weight(1f), state = strip, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(order, key = { _, index -> index }) { offset, index ->
                val description = stringResource(R.string.page_move_select, index + 1)
                val rank = stringResource(R.string.page_copy_rank, offset + 1)
                FilterChip(
                    selected = index == page,
                    onClick = { focused = index },
                    enabled = enabled,
                    label = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            ResultPageThumbnail(pages[index], load, Modifier.size(30.dp, 40.dp))
                            Text((index + 1).toString())
                        }
                    },
                    modifier = Modifier.widthIn(min = 48.dp).semantics {
                        contentDescription = description
                        stateDescription = rank
                    },
                )
            }
        }
        IconButton(
            onClick = { onChange(moveCopyPage(order, page, 1)) },
            enabled = enabled && position < order.lastIndex,
        ) {
            Icon(
                painterResource(R.drawable.ic_arrow_back),
                stringResource(R.string.page_move_later, page + 1),
                modifier = Modifier.rotate(180f),
            )
        }
    }
}
