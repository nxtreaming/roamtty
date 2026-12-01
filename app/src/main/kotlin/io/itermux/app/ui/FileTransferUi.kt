package io.itermux.app.ui

import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.itermux.app.R
import io.itermux.app.session.DownloadPhase
import io.itermux.app.session.ImageOutcome
import io.itermux.app.session.TerminalConnection
import io.itermux.app.session.TransferStatus
import io.itermux.app.tr
import io.itermux.app.trf
import io.itermux.ssh.RemoteDirectory
import io.itermux.ssh.formatRemoteMtime
import io.itermux.ssh.formatRemoteSize
import io.itermux.ssh.joinRemotePath
import io.itermux.ssh.parentRemotePath
import kotlinx.coroutines.CancellationException

internal enum class FileAction { FILES, UPLOAD, SELECT_IMAGE }

@Composable
internal fun FileTransferUi(session: TerminalConnection, action: FileAction?, onInsertPath: ((String) -> Unit)? = null,
    downloads: DownloadActions = rememberDownloadActions(session), onConsumed: () -> Unit) {
    val context = LocalContext.current
    val transfer = session.transfers
    val status by transfer.status.collectAsStateWithLifecycle()

    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val (name, size) = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) to (if (cursor.isNull(1)) -1L else cursor.getLong(1)) else null
                }
            }.getOrNull() ?: (null to -1L)
            transfer.uploadName = name?.takeIf { it.isNotBlank() } ?: "upload"
            transfer.uploadSize = size
            transfer.uploadPath = safeUploadName(transfer.uploadName)
            transfer.uploadDirectory = null
            transfer.selectedDownloads = emptyList()
            transfer.uploadUri = uri
            // Keep the folder the user already browsed to; only resolve cwd when opened via long-press quick upload.
            if (!transfer.downloadDialog) session.openTerminalDownloads()
        }
    }
    // Independent of OpenDocument upload: Photo Picker / gallery images only, several at once.
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { uris ->
        if (uris.isNotEmpty() && !transfer.uploadSharedImages(context, session, uris))
            Toast.makeText(context, tr("已有传输进行中，请稍后再试"), Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(action) {
        when (action) {
            FileAction.FILES -> { onConsumed(); session.openTerminalDownloads() }
            FileAction.UPLOAD -> { onConsumed(); uploadPicker.launch(arrayOf("*/*")) }
            FileAction.SELECT_IMAGE -> {
                onConsumed()
                imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            null -> Unit
        }
    }
    // Direct upload staging (e.g., long-press or test harness setting uploadUri) opens inside the unified sheet.
    LaunchedEffect(transfer.uploadUri) {
        if (transfer.uploadUri != null && !transfer.downloadDialog) {
            val presetDir = transfer.uploadDirectory
            if (presetDir != null) {
                transfer.downloadDirectory = presetDir
                transfer.downloadDialog = true
            } else {
                session.openTerminalDownloads()
            }
        }
    }

    DownloadFilesUi(
        session = session,
        actions = downloads,
        onPickUpload = { uploadPicker.launch(arrayOf("*/*")) },
        onInsertPath = onInsertPath,
    )

    // Paths the prompt refused go into the editor as soon as the batch ends, so no image is lost.
    val imagesFinished = status.imageTotal > 0 && !status.running && status.result != null
    LaunchedEffect(imagesFinished, status.editorPaths) {
        if (imagesFinished) transfer.takeEditorPaths().takeIf { it.isNotEmpty() }?.let { onInsertPath?.invoke(it.joinToString(" ")) }
    }
    // Everything already in the prompt needs no dialog, only a short confirmation; a cancel closes quietly.
    val allInserted = status.images.size == status.imageTotal && status.images.all { it.outcome == ImageOutcome.INSERTED }
    val quiet = imagesFinished && (status.cancelled || allInserted)
    // The keyboard owns the bottom of the screen, so confirmations drop in from the top.
    var topNotice by remember { mutableStateOf<String?>(null) }
    var dismissTransferAfterNotice by remember { mutableStateOf(false) }
    LaunchedEffect(quiet) {
        if (!quiet) return@LaunchedEffect
        if (!status.cancelled) topNotice = trf("已插入 %d 张图片", status.imageTotal)
        dismissTransferAfterNotice = false
        transfer.dismiss()
    }

    // Non-blocking terminal file transfer lifecycle: progress floats quietly; success shows a top notice; failures open details.
    LaunchedEffect(status.running) { if (status.running) dismissTransferAfterNotice = false }
    val fileTransferFinished = status.imageTotal == 0 && !status.running && status.result != null
    LaunchedEffect(fileTransferFinished, status.succeeded, status.cancelled, status.result) {
        if (!fileTransferFinished) return@LaunchedEffect
        when {
            status.cancelled -> {
                topNotice = tr("传输已取消")
                dismissTransferAfterNotice = true
            }
            status.succeeded == true && !transfer.statusDialogOpen -> {
                topNotice = transferCompletionMessage(status)
                dismissTransferAfterNotice = true
            }
            status.succeeded == false -> {
                transfer.statusDialogOpen = true
            }
        }
    }

    topNotice?.let { message ->
        TopNotice(message) {
            topNotice = null
            if (dismissTransferAfterNotice) {
                dismissTransferAfterNotice = false
                transfer.dismiss()
            }
        }
    }

    if (status.imageTotal > 0) {
        if (status.running || (imagesFinished && !quiet))
            ImageInsertDialog(status, onCancel = transfer::cancel, onDismiss = transfer::dismiss)
    } else if (status.running && !transfer.statusDialogOpen) {
        TerminalTransferPill(status) { transfer.statusDialogOpen = true }
    } else if (transfer.statusDialogOpen && (status.running || status.result != null)) {
        TransferStatusDialog(
            status = status,
            onCancel = transfer::cancel,
            onDismiss = transfer::dismiss,
            onBackground = { transfer.statusDialogOpen = false },
        )
    }
}

private fun transferCompletionMessage(status: TransferStatus): String {
    val downloads = status.downloads
    return when {
        downloads.size > 1 -> trf("已下载 %d 个文件", downloads.count { it.phase == DownloadPhase.COMPLETE })
        downloads.size == 1 -> trf("已下载 %s", downloads.single().name)
        status.isUpload -> trf("已上传 %s", status.fileName.ifBlank { status.name })
        else -> status.result ?: tr("传输完成")
    }
}

/** Compact non-blocking progress pill floating near the bottom of the terminal; tap to expand details or cancel. */
@Composable
private fun TerminalTransferPill(status: TransferStatus, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val bottomInset = WindowInsets.ime.union(WindowInsets.navigationBars).getBottom(density) + with(density) { 16.dp.roundToPx() }
    val fraction = transferProgressFraction(status)
    val title = when {
        status.downloads.size > 1 -> {
            val done = status.downloads.count { it.phase == DownloadPhase.COMPLETE || it.phase == DownloadPhase.FAILED }
            trf("正在下载 %d/%d", (done + 1).coerceAtMost(status.downloads.size), status.downloads.size)
        }
        status.downloads.size == 1 -> trf("下载 %s", status.downloads.single().name)
        else -> status.name
    }
    val meta = buildList {
        if (fraction != null) add("${(fraction * 100).toInt()}%")
        if (status.bytesPerSecond > 0) add("${formatRemoteSize(status.bytesPerSecond.toLong())}/s")
    }.joinToString(" · ").ifEmpty { tr("正在传输…") }

    val position = remember(bottomInset) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                popupContentSize: IntSize) = IntOffset(
                x = ((windowSize.width - popupContentSize.width) / 2).coerceAtLeast(0),
                y = (windowSize.height - bottomInset - popupContentSize.height).coerceAtLeast(0),
            )
        }
    }
    Popup(popupPositionProvider = position, properties = PopupProperties(focusable = false)) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = colors.surface.copy(alpha = 0.95f),
            border = BorderStroke(1.dp, colors.onSurface.copy(alpha = 0.09f)),
            shadowElevation = 8.dp,
            modifier = Modifier
                .widthIn(min = 220.dp, max = 320.dp)
                .padding(horizontal = 16.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag("terminal-transfer-pill"),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(
                        painterResource(if (status.isUpload) R.drawable.ic_upload else R.drawable.ic_download),
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(meta, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
                        color = colors.primary, maxLines = 1)
                }
                Spacer(Modifier.height(7.dp))
                val bar = Modifier.fillMaxWidth().height(4.dp)
                if (fraction != null) {
                    LinearProgressIndicator(progress = { fraction }, modifier = bar, strokeCap = StrokeCap.Round,
                        gapSize = 0.dp, drawStopIndicator = {})
                } else {
                    LinearProgressIndicator(modifier = bar, strokeCap = StrokeCap.Round, gapSize = 0.dp)
                }
            }
        }
    }
}

/** The Photo Picker's selection cap for one insert. */
private const val MAX_IMAGES = 9

/** A local display name can contain separators; never let it select another remote directory. */
internal fun safeUploadName(name: String) = name.replace('/', '_').replace('\\', '_')

/** A bare name lands in [directory]; an absolute or `~/` path is used as typed. */
internal fun uploadTargetPath(directory: String, name: String): String {
    val value = name.trim()
    return when {
        value.isEmpty() -> ""
        value.startsWith('/') -> value
        value.startsWith("~/") -> value.removePrefix("~/")
        directory.isEmpty() -> value
        else -> joinRemotePath(directory, value)
    }
}

/**
 * Browse remote directories inline. A null [directory] is still being resolved; "" is the SFTP home,
 * reported back as its absolute path once listed.
 */
@Composable
internal fun RemoteDirectoryPicker(session: TerminalConnection, directory: String?, onDirectoryChange: (String) -> Unit,
    modifier: Modifier = Modifier, compact: Boolean = false) {
    val options = rememberRemoteFileOptions()
    var retry by remember { mutableIntStateOf(0) }
    val cache = remember(session.id, retry) { HashMap<String, RemoteDirectory>() }
    var listing by remember(session.id) { mutableStateOf<RemoteDirectory?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var visibleCount by remember(directory, options.showHiddenFiles) { mutableIntStateOf(200) }
    val listState = rememberLazyListState()
    LaunchedEffect(directory, retry, session.id) {
        if (directory == null) { loading = true; return@LaunchedEffect }
        error = null
        cache[directory]?.let { cached -> listing = cached; loading = false; return@LaunchedEffect }
        loading = true
        try {
            val result = session.listRemoteDirectory(directory)
            cache[directory] = result
            cache[result.path] = result
            listing = result
            if (result.path != directory) onDirectoryChange(result.path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            listing = null
            error = e.message ?: tr("无法读取目录")
        } finally {
            loading = false
        }
    }
    LaunchedEffect(listing?.path, options.showHiddenFiles) { listState.scrollToItem(0) }
    val currentPath = listing?.path ?: directory.orEmpty()
    val folders = remember(listing, options.showHiddenFiles) {
        listing?.entries.orEmpty().filter { it.isDirectory && (options.showHiddenFiles || !it.name.startsWith('.')) }
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = if (compact) 0.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onDirectoryChange(parentRemotePath(currentPath)) },
                enabled = !loading && currentPath.startsWith('/') && currentPath != "/",
                modifier = Modifier.testTag("remote-parent-directory")) {
                Icon(painterResource(R.drawable.ic_arrow_up), contentDescription = tr("↑ 上级目录"))
            }
            Text(currentPath.ifBlank { tr("主目录") }, fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.StartEllipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp).testTag("upload-directory"))
            RemoteFileOptionsMenu(options, tagPrefix = "remote") { dismissMenu ->
                DropdownMenuItem(text = { Text(tr("刷新")) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_refresh), contentDescription = null) },
                    onClick = { retry++; dismissMenu() }, enabled = !loading, modifier = Modifier.testTag("remote-refresh"))
                if (currentPath.isNotEmpty()) DropdownMenuItem(text = { Text(tr("返回主目录")) },
                    onClick = { onDirectoryChange(""); dismissMenu() })
                HorizontalDivider()
            }
        }
        HorizontalDivider()
        val failure = error
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("remote-path-menu"), state = listState) {
            when {
                loading -> item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(24.dp)) }
                failure != null -> item {
                    DirectoryMessage(trf("读取失败：%s", tr(failure.take(120))))
                    Row(Modifier.padding(horizontal = 12.dp)) {
                        TextButton(onClick = { retry++ }, modifier = Modifier.testTag("remote-path-retry")) { Text(tr("重试")) }
                        if (currentPath.isNotEmpty()) TextButton(onClick = { onDirectoryChange("") }) { Text(tr("返回主目录")) }
                    }
                }
                folders.isEmpty() -> item {
                    DirectoryMessage(tr(if (listing?.entries.isNullOrEmpty()) "此目录为空" else "没有子目录，将上传到当前目录"))
                }
                else -> {
                    items(folders.take(visibleCount), key = { it.name }) { entry ->
                        Row(Modifier.fillMaxWidth().clickable { onDirectoryChange(joinRemotePath(currentPath, entry.name)) }
                            .heightIn(min = 52.dp).padding(horizontal = 24.dp, vertical = 8.dp)
                            .testTag("remote-entry-${entry.name}"), verticalAlignment = Alignment.CenterVertically) {
                            RemoteFileIcon(entry.name, directory = true, permissions = entry.permissions)
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(entry.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                formatRemoteMtime(entry.mtimeSeconds).takeIf { it.isNotEmpty() }?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Chevron()
                        }
                    }
                    if (folders.size > visibleCount) item {
                        TextButton(onClick = { visibleCount += 200 }, modifier = Modifier.padding(horizontal = 12.dp)
                            .testTag("remote-show-more")) { Text(tr("显示更多")) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DirectoryMessage(message: String) {
    Text(message, Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
