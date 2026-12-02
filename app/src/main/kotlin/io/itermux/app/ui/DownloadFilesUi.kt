package io.itermux.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.itermux.app.R
import io.itermux.app.session.DownloadItem
import io.itermux.app.session.TerminalConnection
import io.itermux.app.tr
import io.itermux.app.trf
import io.itermux.ssh.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Short folder display suffix for upload buttons, e.g. `/home/dev/roamtty` → `roamtty/`, `/` → `/`, `""` → `""`. */
internal fun uploadFolderLabel(path: String): String {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed == "/") return "/"
    val segment = trimmed.trimEnd('/').substringAfterLast('/')
    return if (segment.isEmpty()) "/" else "$segment/"
}

/** Whether [fileName] collides with an existing entry in [entries] when uploaded as a bare name into that folder. */
internal fun hasUploadNameConflict(entries: List<RemoteEntry>, fileName: String): Boolean {
    val value = fileName.trim()
    if (value.isEmpty() || value.contains('/') || value.startsWith("~/")) return false
    return entries.any { it.name == value }
}

@Composable
internal fun DownloadFilesUi(
    session: TerminalConnection,
    actions: DownloadActions = rememberDownloadActions(session),
    onPickUpload: (() -> Unit)? = null,
    onInsertPath: ((String) -> Unit)? = null,
) {
    val transfer = session.transfers
    val connection by session.state.collectAsStateWithLifecycle()
    val status by transfer.status.collectAsStateWithLifecycle()
    val connected = connection.phase == Phase.CONNECTED
    var previewPath by rememberSaveable(session.id) { mutableStateOf<String?>(null) }

    if (transfer.downloadDialog) DownloadFilesSheet(
        session = session,
        enabled = connected && !status.running && !actions.busy,
        actions = DownloadSheetActions(
            directoryLabel = actions.directoryLabel,
            canChangeDirectory = !actions.busy,
            onChangeDirectory = actions.changeDirectory,
            onDismiss = {
                previewPath = null
                transfer.uploadUri = null
                transfer.dismissDownloads()
            },
            onDownload = { actions.start(transfer.selectedDownloads.toList(), false) },
            onSaveAs = { actions.start(transfer.selectedDownloads.toList(), true) },
            onPickUpload = onPickUpload,
            onPreview = if (onPickUpload != null) { path -> previewPath = path } else null,
        ),
    )

    previewPath?.let { path ->
        RemoteFilePreview(
            session = session,
            path = path,
            connected = connected,
            canDownload = connected && !status.running && !actions.busy,
            onDownload = {
                previewPath = null
                transfer.dismissDownloads()
                actions.start(listOf(DownloadItem(path)), false)
            },
            onDismiss = { previewPath = null },
            onInsertPath = onInsertPath?.let { insert ->
                {
                    previewPath = null
                    transfer.dismissDownloads()
                    insert(path)
                }
            },
        )
    }
}

/** A listed entry: its full path, the entry, and how well its name matches the search (lower is better). */
private typealias FoundEntry = Triple<String, RemoteEntry, Int>

/** What the sheet's user is doing: where they look, what they search for, and what came back. */
@Stable
private class DownloadSheetState(val session: TerminalConnection, query: MutableState<String>,
    searchExpanded: MutableState<Boolean>, selectedOnly: MutableState<Boolean>) {
    val transfer = session.transfers
    var listing by mutableStateOf<RemoteSearchDirectories?>(null)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true)
    /** Bumped to read the folders again. */
    var retry by mutableIntStateOf(0)
    var query by query
    var searchExpanded by searchExpanded
    /** Shows the selected files in place of the folder's. */
    var selectedOnly by selectedOnly
    val selected: List<DownloadItem> get() = transfer.selectedDownloads

    fun navigate(path: String) {
        transfer.downloadDirectory = path
        query = ""
    }

    fun toggle(file: DownloadItem) {
        transfer.selectedDownloads = if (selected.any { it.path == file.path }) selected.filterNot { it.path == file.path }
        else selected + file
    }

    fun selectAll(entries: List<FoundEntry>) {
        transfer.selectedDownloads = (selected + entries.filterNot { it.second.isDirectory }
            .map { DownloadItem(it.first, it.second.size) }).distinctBy { it.path }
    }
}

/** How the sheet acts: local destination, download/save-as, and optional unified terminal upload/preview callbacks. */
private class DownloadSheetActions(
    val directoryLabel: String,
    val canChangeDirectory: Boolean,
    val onChangeDirectory: () -> Unit,
    val onDismiss: () -> Unit,
    val onDownload: () -> Unit,
    val onSaveAs: () -> Unit,
    val onPickUpload: (() -> Unit)? = null,
    val onPreview: ((String) -> Unit)? = null,
) {
    val unified: Boolean get() = onPickUpload != null
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadFilesSheet(session: TerminalConnection, enabled: Boolean, actions: DownloadSheetActions) {
    val context = LocalContext.current
    val query = rememberSaveable { mutableStateOf("") }
    val searchExpanded = rememberSaveable { mutableStateOf(false) }
    val selectedOnly = rememberSaveable { mutableStateOf(false) }
    val sheet = remember(session) { DownloadSheetState(session, query, searchExpanded, selectedOnly) }
    val transfer = session.transfers
    val options = rememberRemoteFileOptions()
    val listState = rememberLazyListState()
    val uploadUri = if (actions.unified) transfer.uploadUri else null
    val uploadStaged = uploadUri != null
    val effectiveSelectedOnly = sheet.selectedOnly && !uploadStaged
    val search = remember(transfer.downloadDirectory, sheet.query, effectiveSelectedOnly) {
        remotePathSearch(transfer.downloadDirectory, if (effectiveSelectedOnly) "" else sheet.query)
    }
    val prefix = if (effectiveSelectedOnly) "" else sheet.query.substring(0, sheet.query.lastIndexOf('/') + 1)
    LoadDownloadListing(sheet, prefix, options.showHiddenFiles, enabled)
    val listing = sheet.listing
    val currentPath = listing?.directories?.singleOrNull()?.path ?: listing?.basePath ?: search.directory
    val entries = remember(listing, options.showHiddenFiles, search.name) {
        foundEntries(listing, options.showHiddenFiles, search.name)
    }
    val currentEntries = listing?.directories?.singleOrNull()?.entries.orEmpty()
    LaunchedEffect(currentPath, sheet.query, effectiveSelectedOnly, options.showHiddenFiles) { listState.scrollToItem(0) }
    LaunchedEffect(uploadStaged) { if (uploadStaged) sheet.selectedOnly = false }

    AppSheet(
        onDismiss = actions.onDismiss,
        onBack = if (uploadStaged) { _ -> transfer.uploadUri = null } else null,
    ) {
        // Resolve focus/IME inside the sheet's window, not the underlying Activity.
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val compact = isLandscape()
        val editingCompact = compact && WindowInsets.isImeVisible
        val finishInput = { focus.clearFocus(force = true); keyboard?.hide(); Unit }

        if (!editingCompact) DownloadSheetBar(sheet, options, currentPath, entries, enabled, uploadStaged, actions, finishInput)
        if (sheet.searchExpanded && !uploadStaged) DownloadSearchRow(sheet, editingCompact, finishInput)
        HorizontalDivider()
        if (!effectiveSelectedOnly && listing?.limited == true) DirectoryMessage(tr("匹配较多，请补充路径以缩小范围"))
        if (!effectiveSelectedOnly && listing?.unreadable == true) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("部分目录无法读取"), Modifier.weight(1f).padding(start = 24.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { sheet.retry++ }) { Text(tr("重试")) }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("download-files-list"), state = listState) {
            if (effectiveSelectedOnly) selectedRows(sheet, enabled, actions.unified)
            else folderRows(sheet, entries, enabled, actions, uploadStaged)
        }
        when {
            uploadUri != null -> UploadConfirmFooter(
                currentPath = currentPath,
                currentEntries = currentEntries,
                session = session,
                enabled = enabled && !transfer.resolvingDownloadDirectory,
                compact = editingCompact,
                onCancel = { finishInput(); transfer.uploadUri = null },
                onConfirm = { target ->
                    finishInput()
                    val name = transfer.uploadName
                    val size = transfer.uploadSize
                    transfer.uploadPath = target
                    transfer.uploadUri = null
                    transfer.dismissDownloads()
                    transfer.upload(context, session, uploadUri, target, name, size)
                },
            )
            !editingCompact && actions.unified && sheet.selected.isEmpty() -> UnifiedUploadIdleFooter(
                enabled = enabled && !transfer.resolvingDownloadDirectory,
                onPickUpload = {
                    finishInput()
                    actions.onPickUpload?.invoke()
                },
            )
            !editingCompact -> DownloadSheetFooter(sheet, compact, enabled, actions, finishInput)
        }
    }
}

/** Reads the folders the search reaches, again whenever the folder, the path typed so far or the options change. */
@Composable
private fun LoadDownloadListing(sheet: DownloadSheetState, prefix: String, showHidden: Boolean, enabled: Boolean) {
    val session = sheet.session
    val transfer = sheet.transfer
    val retry = sheet.retry
    val directories = remember(session.id, transfer.downloadDirectory, retry, enabled) {
        linkedMapOf<String, RemoteDirectory>()
    }
    LaunchedEffect(transfer.downloadDirectory, prefix, showHidden, retry, enabled, transfer.resolvingDownloadDirectory) {
        sheet.listing = null
        sheet.error = null
        sheet.loading = true
        try {
            if (enabled && !transfer.resolvingDownloadDirectory) {
                if (prefix.isNotEmpty()) delay(200)
                sheet.listing = resolveRemoteSearchDirectories(transfer.downloadDirectory, prefix, showHidden) { path ->
                    directories[path] ?: session.listRemoteDirectory(path).also {
                        directories[path] = it
                        if (directories.size > 64) directories.remove(directories.keys.first())
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { sheet.error = e.message ?: tr("无法读取目录") }
        finally { sheet.loading = false }
    }
}

/** The entries of [listing] whose names match [name], best match first. */
private fun foundEntries(listing: RemoteSearchDirectories?, showHidden: Boolean, name: String): List<FoundEntry> =
    listing?.directories.orEmpty().flatMap { directory -> directory.entries.mapNotNull { entry ->
        if (!showHidden && entry.name.startsWith('.')) null
        else remoteNameMatchRank(entry.name, name)?.let { rank -> Triple(joinRemotePath(directory.path, entry.name), entry, rank) }
    } }.distinctBy { it.first }.sortedWith(compareBy<FoundEntry> { it.third }
        // Newest first, files and folders alike: the file just produced in the terminal is on top.
        .thenByDescending { it.second.mtimeSeconds }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.second.name })

/** The sheet's bar: up, the path, the search toggle, the menu and close. */
@Composable
private fun DownloadSheetBar(sheet: DownloadSheetState, options: RemoteFileOptions, currentPath: String, entries: List<FoundEntry>,
    enabled: Boolean, uploadStaged: Boolean, actions: DownloadSheetActions, finishSearch: () -> Unit) {
    val transfer = sheet.transfer
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val canNavigate = enabled && !transfer.resolvingDownloadDirectory && !sheet.selectedOnly
        // Back only where there is somewhere to go; the breadcrumb jumps further up in one tap.
        if (currentPath.isNotEmpty() && currentPath != "/") IconButton(
            onClick = { sheet.navigate(parentRemotePath(currentPath)) }, enabled = canNavigate,
            modifier = Modifier.testTag("download-parent")) {
            Icon(painterResource(R.drawable.ic_chevron_left), contentDescription = tr("↑ 上级目录"))
        } else Spacer(Modifier.width(12.dp))
        FileBrowserPathBar(currentPath.ifBlank { "/" }, sheet.session.host.name, canNavigate, sheet::navigate,
            Modifier.weight(1f), tagPrefix = "download")
        if (!uploadStaged) {
            AppSearchToggle(sheet.searchExpanded, onToggle = {
                if (sheet.searchExpanded) { sheet.query = ""; finishSearch() }
                sheet.searchExpanded = !sheet.searchExpanded
            }, searchDescription = tr("搜索文件"), modifier = Modifier.testTag("download-search-toggle"))
        }
        RemoteFileOptionsMenu(options, tagPrefix = "download") { dismissMenu ->
            DropdownMenuItem(text = { Text(tr("刷新")) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_refresh), contentDescription = null) },
                onClick = { sheet.retry++; finishSearch(); dismissMenu() }, enabled = enabled && !sheet.loading,
                modifier = Modifier.testTag("download-refresh"))
            if (!uploadStaged) {
                DropdownMenuItem(text = { Text(tr(if (sheet.selectedOnly) "全部文件" else "全选")) },
                    onClick = {
                        if (sheet.selectedOnly) sheet.selectedOnly = false else sheet.selectAll(entries)
                        finishSearch()
                        dismissMenu()
                    }, enabled = sheet.selectedOnly || (enabled && !sheet.loading && entries.any { !it.second.isDirectory }),
                    modifier = Modifier.testTag(if (sheet.selectedOnly) "download-show-all" else "download-select-all"))
                DropdownMenuItem(text = { Text(tr("另存为…")) }, onClick = { dismissMenu(); actions.onSaveAs() },
                    enabled = enabled && sheet.selected.isNotEmpty(), modifier = Modifier.testTag("download-save-as"))
            }
            HorizontalDivider()
        }
        if (!sheet.searchExpanded || uploadStaged) IconButton(onClick = actions.onDismiss, modifier = Modifier.size(48.dp)) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = tr("关闭"))
        }
    }
}

@Composable
private fun DownloadSearchRow(sheet: DownloadSheetState, editingCompact: Boolean, finishSearch: () -> Unit) {
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { searchFocus.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        AppSearchField(sheet.query, { sheet.query = it }, tr("文件名或路径"),
            modifier = Modifier.weight(1f).focusRequester(searchFocus).testTag("download-search"),
            // Autocorrect and suggestions rewrite long, word-like file names before they reach the filter.
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { finishSearch() }))
        if (editingCompact) TextButton(onClick = finishSearch) { Text(tr("完成")) }
    }
}

/** The files picked so far that match the search. */
private fun LazyListScope.selectedRows(sheet: DownloadSheetState, enabled: Boolean, unified: Boolean) {
    val selected = sheet.selected
    val matches = selected.mapNotNull { file -> remoteNameMatchRank(file.path, sheet.query)?.let { file to it } }
        .sortedBy { it.second }.map { it.first }
    if (matches.isEmpty()) item { DirectoryMessage(tr(if (selected.isEmpty()) "尚未选择文件" else "无匹配文件")) }
    items(matches, key = { it.path }) { file ->
        val meta = "${formatRemoteSize(file.total)} · ${file.path.substringBeforeLast('/').ifBlank { "/" }}"
        if (unified) {
            UnifiedFileRow(
                name = file.name, metadata = meta, directory = false, selected = true,
                enabled = enabled, dimmed = false, showSelectControl = true,
                tag = "download-entry-${file.name}", selectTag = "download-select-${file.name}",
                onRowClick = { sheet.toggle(file) }, onToggleSelect = { sheet.toggle(file) },
            )
        } else {
            DownloadFileRow(file.name, meta, directory = false, selected = true, enabled = enabled,
                tag = "download-entry-${file.name}") { sheet.toggle(file) }
        }
    }
}

/** The folder's entries, or why there are none to show. */
private fun LazyListScope.folderRows(sheet: DownloadSheetState, entries: List<FoundEntry>, enabled: Boolean,
    actions: DownloadSheetActions, uploadStaged: Boolean) {
    val transfer = sheet.transfer
    val listing = sheet.listing
    val failure = sheet.error
    val selectedPaths = sheet.selected.mapTo(HashSet()) { it.path }
    when {
        !enabled -> item { DirectoryMessage(tr("下载未开始，请重新连接后再试。")) }
        sheet.loading || transfer.resolvingDownloadDirectory -> item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(24.dp)) }
        failure != null -> item {
            DirectoryMessage(tr(failure))
            TextButton(onClick = { sheet.retry++ }, modifier = Modifier.padding(horizontal = 24.dp)) { Text(tr("重试")) }
            TextButton(onClick = { sheet.navigate("") }) { Text(tr("返回主目录")) }
        }
        entries.isEmpty() -> item { DirectoryMessage(tr(when {
            sheet.query.isNotBlank() -> "无匹配文件"
            listing?.directories.orEmpty().all { it.entries.isEmpty() } -> "此目录为空"
            else -> "没有可显示的项目"
        })) }
        else -> items(entries, key = { it.first }) { (path, entry) ->
            val type = if (entry.isDirectory) tr("目录") else entry.name.substringAfterLast('.', "").uppercase().ifBlank { tr("文件") }
            val location = if (listing?.directories.orEmpty().size > 1) {
                path.substringBeforeLast('/').removePrefix("${listing?.basePath?.trimEnd('/')}/")
            } else ""
            val meta = listOf(location, type, if (entry.isDirectory) "" else formatRemoteSize(entry.size),
                formatRemoteMtime(entry.mtimeSeconds)).filter { it.isNotBlank() }.joinToString(" · ")
            if (actions.unified) {
                val isSelected = !uploadStaged && path in selectedPaths
                val fileItem = DownloadItem(path, entry.size)
                UnifiedFileRow(
                    name = entry.name,
                    metadata = meta,
                    directory = entry.isDirectory,
                    selected = isSelected,
                    enabled = enabled && (entry.isDirectory || !uploadStaged),
                    dimmed = uploadStaged && !entry.isDirectory,
                    showSelectControl = !uploadStaged && !entry.isDirectory,
                    tag = "download-entry-${entry.name}",
                    selectTag = "download-select-${entry.name}",
                    onRowClick = {
                        when {
                            entry.isDirectory -> sheet.navigate(path)
                            uploadStaged -> Unit
                            sheet.selected.isNotEmpty() -> sheet.toggle(fileItem)
                            else -> actions.onPreview?.invoke(path)
                        }
                    },
                    onToggleSelect = { sheet.toggle(fileItem) },
                )
            } else {
                DownloadFileRow(entry.name, meta, entry.isDirectory, path in selectedPaths, enabled, "download-entry-${entry.name}") {
                    if (entry.isDirectory) sheet.navigate(path) else sheet.toggle(DownloadItem(path, entry.size))
                }
            }
        }
    }
}

/** Ultra-clean single-CTA idle footer for the unified terminal files sheet: one button, zero download-folder clutter. */
@Composable
private fun UnifiedUploadIdleFooter(enabled: Boolean, onPickUpload: () -> Unit) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
        Button(
            onClick = onPickUpload,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("files-upload-button"),
        ) {
            Icon(painterResource(R.drawable.ic_upload), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(tr("上传文件"), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * In-place upload confirmation bar matching iOS's inline upload confirm tray:
 * a compact editable filename field plus side-by-side Cancel and Upload File actions.
 * The folder list above stays live so the user can still enter another directory before confirming.
 */
@Composable
private fun UploadConfirmFooter(
    currentPath: String,
    currentEntries: List<RemoteEntry>,
    session: TerminalConnection,
    enabled: Boolean,
    compact: Boolean,
    onCancel: () -> Unit,
    onConfirm: (target: String) -> Unit,
) {
    val transfer = session.transfers
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val target = uploadTargetPath(currentPath, transfer.uploadPath)
    val conflict = hasUploadNameConflict(currentEntries, transfer.uploadPath)
    val canConfirm = enabled && target.isNotBlank() && !conflict
    val errorText = when {
        conflict -> tr("当前目录已有同名文件，请修改文件名")
        transfer.uploadPath.isBlank() -> tr("请输入文件名")
        else -> null
    }
    val actionShape = RoundedCornerShape(12.dp)
    val actionLabelStyle = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium)
    val cancelColors = ButtonDefaults.buttonColors(
        containerColor = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
    )
    val uploadColors = ButtonDefaults.buttonColors(
        containerColor = colors.primaryContainer,
        contentColor = colors.primary,
        disabledContainerColor = colors.primaryContainer.copy(alpha = 0.45f),
        disabledContentColor = colors.primary.copy(alpha = 0.45f),
    )

    val nameField: @Composable (Modifier) -> Unit = { modifier ->
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.surfaceContainerHigh,
            modifier = modifier,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = if (compact) 8.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RemoteFileIcon(transfer.uploadName, size = 22.dp)
                BasicTextField(
                    value = transfer.uploadPath,
                    onValueChange = { transfer.uploadPath = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = colors.onSurface,
                        fontFamily = FontFamily.Monospace,
                    ),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus(force = true); keyboard?.hide() }),
                    modifier = Modifier.weight(1f).testTag("upload-remote-path"),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (transfer.uploadPath.isEmpty()) {
                                Text(
                                    tr("输入保存文件名"),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                    color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
            }
        }
    }

    Surface(color = colors.groupedContainer) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
            if (compact) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (errorText != null) {
                        Text(
                            errorText,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("upload-target"),
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        nameField(Modifier.weight(1f))
                        Button(
                            onClick = onCancel,
                            shape = actionShape,
                            elevation = null,
                            colors = cancelColors,
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.heightIn(min = 44.dp).testTag("upload-cancel-staged"),
                        ) {
                            Text(tr("取消"), style = actionLabelStyle, maxLines = 1)
                        }
                        Button(
                            onClick = { if (canConfirm) onConfirm(target) },
                            enabled = canConfirm,
                            shape = actionShape,
                            elevation = null,
                            colors = uploadColors,
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            modifier = Modifier.heightIn(min = 44.dp).testTag("upload-confirm"),
                        ) {
                            Icon(painterResource(R.drawable.ic_upload), contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr("上传文件"), style = actionLabelStyle, maxLines = 1)
                        }
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    nameField(Modifier.fillMaxWidth())
                    if (errorText != null) {
                        Text(
                            errorText,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("upload-target"),
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = onCancel,
                            shape = actionShape,
                            elevation = null,
                            colors = cancelColors,
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("upload-cancel-staged"),
                        ) {
                            Text(tr("取消"), style = actionLabelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Button(
                            onClick = { if (canConfirm) onConfirm(target) },
                            enabled = canConfirm,
                            shape = actionShape,
                            elevation = null,
                            colors = uploadColors,
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp).testTag("upload-confirm"),
                        ) {
                            Icon(painterResource(R.drawable.ic_upload), contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr("上传文件"), style = actionLabelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** What is selected, where it goes on the phone, and the button that starts the download. */
@Composable
private fun DownloadSheetFooter(sheet: DownloadSheetState, compact: Boolean, enabled: Boolean, actions: DownloadSheetActions,
    finishSearch: () -> Unit) {
    val directoryLabel = actions.directoryLabel
    val count = sheet.selected.size
    val buttonLabel = when {
        directoryLabel.isEmpty() -> tr("选择下载目录")
        count > 0 && actions.unified -> trf("下载 (%d)", count)
        else -> tr("下载")
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    val confirm: @Composable (Modifier) -> Unit = { modifier ->
        Button(onClick = actions.onDownload, enabled = enabled && count > 0,
            contentPadding = PaddingValues(horizontal = 20.dp), modifier = modifier.testTag("download-confirm")) {
            Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(buttonLabel, maxLines = 1)
        }
    }
    if (compact) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        DownloadSelectionSummary(sheet, finishSearch, Modifier.weight(1f))
        IconButton(onClick = actions.onChangeDirectory, enabled = actions.canChangeDirectory,
            modifier = Modifier.testTag("download-destination")) {
            Icon(painterResource(R.drawable.ic_folder), contentDescription = tr(if (directoryLabel.isEmpty()) "选择下载目录" else "更换下载目录"))
        }
        confirm(Modifier)
    } else Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp)) {
        DownloadSelectionSummary(sheet, finishSearch, Modifier.fillMaxWidth().padding(start = 4.dp))
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // The local destination is tappable so a download can go elsewhere without visiting Settings.
            OutlinedButton(onClick = actions.onChangeDirectory, enabled = actions.canChangeDirectory,
                contentPadding = PaddingValues(start = 14.dp, end = 10.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("download-destination")) {
                Icon(painterResource(R.drawable.ic_folder), contentDescription = null, modifier = Modifier.size(18.dp))
                Text(directoryLabel.ifEmpty { tr("尚未设置下载目录") }, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
            }
            confirm(Modifier.heightIn(min = 48.dp))
        }
    }
}

/** How many files are selected and how much they weigh; a tap shows them in place of the folder, and back. */
@Composable
private fun DownloadSelectionSummary(sheet: DownloadSheetState, finishSearch: () -> Unit, modifier: Modifier) {
    val selected = sheet.selected
    val selectedOnly = sheet.selectedOnly
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { sheet.selectedOnly = !selectedOnly; finishSearch() },
            enabled = selected.isNotEmpty() || selectedOnly, contentPadding = PaddingValues(0.dp),
            modifier = Modifier.weight(1f).testTag("download-selected")) {
            Text(trf("已选 %d 个 · %s", selected.size,
                if (selected.any { it.total < 0 }) tr("大小未知") else formatRemoteSize(selected.sumOf { it.total })),
                color = if (selectedOnly || selected.isNotEmpty()) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false))
            if (selected.isNotEmpty() || selectedOnly) Icon(painterResource(R.drawable.ic_chevron_right),
                contentDescription = tr(if (selectedOnly) "返回文件列表" else "查看已选文件"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp).size(16.dp).rotate(if (selectedOnly) 90f else -90f))
            Spacer(Modifier.weight(0.001f))
        }
        if (selected.isNotEmpty()) TextButton(onClick = { sheet.transfer.selectedDownloads = emptyList() }) { Text(tr("清空")) }
    }
}

/** Unified terminal file row: tap body to browse/preview (or select once selecting), tap trailing circle to select immediately. */
@Composable
private fun UnifiedFileRow(
    name: String,
    metadata: String,
    directory: Boolean,
    selected: Boolean,
    enabled: Boolean,
    dimmed: Boolean,
    showSelectControl: Boolean,
    tag: String,
    selectTag: String,
    onRowClick: () -> Unit,
    onToggleSelect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
            .alpha(if (dimmed) 0.52f else 1f)
            .heightIn(min = 58.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .clickable(enabled = enabled, role = Role.Button, onClick = onRowClick)
                .testTag(tag)
                .padding(start = 12.dp, end = if (showSelectControl) 4.dp else 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RemoteFileIcon(name, directory)
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                Text(breakableFileName(name), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(metadata, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            }
            if (directory) Icon(painterResource(R.drawable.ic_chevron_right), tr("打开"),
                tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        if (showSelectControl) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggleSelect() })
                    .semantics { contentDescription = trf("选择 %s", name) }
                    .testTag(selectTag),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .then(
                            if (selected) Modifier.background(colors.primary)
                            else Modifier.border(1.8.dp, colors.outline, CircleShape),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(painterResource(R.drawable.ic_check), contentDescription = null,
                            tint = colors.onPrimary, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun DownloadFileRow(name: String, metadata: String, directory: Boolean, selected: Boolean,
    enabled: Boolean, tag: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).clip(MaterialTheme.shapes.medium)
        .background(if (selected) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
        .then(if (directory) Modifier.clickable(enabled = enabled, onClick = onClick)
            else Modifier.toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onClick() }))
        .testTag(tag).heightIn(min = 60.dp).padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RemoteFileIcon(name, directory)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(breakableFileName(name), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(metadata, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        }
        if (directory) Icon(painterResource(R.drawable.ic_chevron_right), tr("打开"),
            tint = colors.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp).size(20.dp))
        else Checkbox(checked = selected, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(end = 10.dp))
    }
}

/**
 * Lets long names wrap at separators. Line breaking forbids a break between "-" and a digit, so
 * "probe-20261005" would otherwise split mid-number.
 */
private fun breakableFileName(name: String) = name.replace(fileNameBreak, "\u200B")
private val fileNameBreak = Regex("(?<=[-_.])(?=.)")
