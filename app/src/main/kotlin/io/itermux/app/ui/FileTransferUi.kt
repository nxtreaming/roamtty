package io.itermux.app.ui

import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import io.itermux.ssh.joinRemotePath
import io.itermux.ssh.parentRemotePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal enum class FileAction { FILES, UPLOAD, SELECT_IMAGE, ATTACH_FILES }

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
    // Photo Picker for fast screenshot/gallery selection (normalized to PNG).
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { uris ->
        if (uris.isNotEmpty() && !transfer.uploadSharedImages(context, session, uris, allImagesHint = true))
            Toast.makeText(context, tr("已有传输进行中，请稍后再试"), Toast.LENGTH_SHORT).show()
    }
    // Document Picker for arbitrary attachment formats (PDF, logs, code, archives, audio/video, etc.).
    val attachFilesPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && !transfer.uploadSharedImages(context, session, uris, allImagesHint = false))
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
            FileAction.ATTACH_FILES -> {
                onConsumed()
                attachFilesPicker.launch(arrayOf("*/*"))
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

    // Paths the prompt refused go into the editor as soon as the batch ends, so no attachment is lost.
    val attachmentsFinished = status.imageTotal > 0 && !status.running && status.result != null
    LaunchedEffect(attachmentsFinished, status.editorPaths) {
        if (attachmentsFinished) transfer.takeEditorPaths().takeIf { it.isNotEmpty() }?.let { onInsertPath?.invoke(it.joinToString(" ")) }
    }
    // Non-blocking terminal transfer & attachment lifecycle:
    // running -> compact top capsule; success/ordinary cancel -> morphs in place and fades quietly;
    // failure, cleanup-failure warning on cancel, or attachment refused into editor -> opens persistent details dialog.
    val needsDetailsDialog = transferNeedsDetailsDialog(status)
    LaunchedEffect(needsDetailsDialog) {
        if (needsDetailsDialog) transfer.statusDialogOpen = true
    }

    val bannerState = rememberTransferBannerState(status, dialogOpen = transfer.statusDialogOpen)
    if (transfer.statusDialogOpen && (status.running || status.result != null)) {
        if (status.imageTotal > 0) {
            ImageInsertDialog(
                status = status,
                onCancel = {
                    transfer.statusDialogOpen = false
                    transfer.cancel()
                },
                onDismiss = transfer::dismiss,
                onBackground = { transfer.statusDialogOpen = false },
            )
        } else {
            TransferStatusDialog(
                status = status,
                onCancel = {
                    transfer.statusDialogOpen = false
                    transfer.cancel()
                },
                onDismiss = transfer::dismiss,
                onBackground = { transfer.statusDialogOpen = false },
            )
        }
    } else if (bannerState != null) {
        TerminalTransferTopCapsule(
            state = bannerState,
            onExpandDetails = { transfer.statusDialogOpen = true },
            onAutoDismissed = {
                if (!transfer.status.value.running) transfer.dismiss()
            },
        )
    }
}

private enum class TransferBannerMode { RUNNING, DONE, CANCELLED }

private data class TransferBannerState(
    val mode: TransferBannerMode,
    val runningIconRes: Int,
    val title: String,
    val fraction: Float?,
    val percentLabel: String?,
)

@Composable
private fun rememberTransferBannerState(status: TransferStatus, dialogOpen: Boolean): TransferBannerState? {
    if (dialogOpen) return null
    if (status.imageTotal > 0) {
        val allInserted = status.images.size == status.imageTotal && status.images.all { it.outcome == ImageOutcome.INSERTED }
        return when {
            status.running -> {
                val fraction = transferProgressFraction(status)
                val title = when {
                    status.imageTotal > 1 -> {
                        val step = (status.images.size + 1).coerceAtMost(status.imageTotal)
                        trf(if (status.attachAllImages) "正在插入图片 %d/%d" else "正在插入附件 %d/%d", step, status.imageTotal)
                    }
                    status.fileName.isNotBlank() && !status.attachAllImages -> trf("插入 %s", status.fileName)
                    else -> tr(if (status.attachAllImages) "正在插入图片" else "正在插入附件")
                }
                TransferBannerState(
                    mode = TransferBannerMode.RUNNING,
                    runningIconRes = R.drawable.ic_attach,
                    title = title,
                    fraction = fraction,
                    percentLabel = fraction?.let { "${(it * 100).toInt()}%" },
                )
            }
            status.result != null && allInserted -> {
                val doneTitle = when {
                    status.imageTotal == 1 && !status.attachAllImages && status.fileName.isNotBlank() ->
                        trf("已插入 %s", status.fileName)
                    status.attachAllImages -> trf("已插入 %d 张图片", status.imageTotal)
                    else -> trf("已插入 %d 个附件", status.imageTotal)
                }
                TransferBannerState(
                    mode = TransferBannerMode.DONE,
                    runningIconRes = R.drawable.ic_attach,
                    title = doneTitle,
                    fraction = 1f,
                    percentLabel = null,
                )
            }
            status.result != null && status.cancelled -> TransferBannerState(
                mode = TransferBannerMode.CANCELLED,
                runningIconRes = R.drawable.ic_attach,
                title = tr("已取消"),
                fraction = null,
                percentLabel = null,
            )
            else -> null
        }
    }
    val transferIconRes = if (status.isUpload) R.drawable.ic_upload else R.drawable.ic_download
    return when {
        status.running -> {
            val fraction = transferProgressFraction(status)
            val title = when {
                status.downloads.size > 1 -> {
                    val done = status.downloads.count { it.phase == DownloadPhase.COMPLETE || it.phase == DownloadPhase.FAILED }
                    trf("正在下载 %d/%d", (done + 1).coerceAtMost(status.downloads.size), status.downloads.size)
                }
                status.downloads.size == 1 -> trf("下载 %s", status.downloads.single().name)
                else -> status.name
            }
            TransferBannerState(
                mode = TransferBannerMode.RUNNING,
                runningIconRes = transferIconRes,
                title = title,
                fraction = fraction,
                percentLabel = fraction?.let { "${(it * 100).toInt()}%" },
            )
        }
        status.result != null && status.succeeded == true -> TransferBannerState(
            mode = TransferBannerMode.DONE,
            runningIconRes = transferIconRes,
            title = transferCompletionMessage(status),
            fraction = 1f,
            percentLabel = null,
        )
        status.result != null && status.cancelled && !status.cleanupFailed -> TransferBannerState(
            mode = TransferBannerMode.CANCELLED,
            runningIconRes = transferIconRes,
            title = tr("已取消"),
            fraction = null,
            percentLabel = null,
        )
        else -> null
    }
}

internal fun transferNeedsDetailsDialog(status: TransferStatus): Boolean {
    if (status.running || status.result == null) return false
    if (status.imageTotal > 0) {
        val allInserted = status.images.size == status.imageTotal &&
            status.images.all { it.outcome == ImageOutcome.INSERTED }
        return !status.cancelled && !allInserted
    }
    return status.succeeded == false && (!status.cancelled || status.cleanupFailed)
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

/**
 * Single compact capsule pinned cleanly below the status bar: shows live upload/download progress,
 * then morphs in place to a crisp green check (or muted cancel) and fades out quietly without jumping.
 */
@Composable
private fun TerminalTransferTopCapsule(
    state: TransferBannerState,
    onExpandDetails: () -> Unit,
    onAutoDismissed: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val successColor = StatusColors.success
    val density = LocalDensity.current
    val topOffset = WindowInsets.statusBars.union(WindowInsets.displayCutout).getTop(density) +
        with(density) { 10.dp.roundToPx() }
    val visible = remember { MutableTransitionState(false) }
    var dismissArmed by remember { mutableStateOf(false) }

    LaunchedEffect(state.mode, state.title) {
        dismissArmed = false
        visible.targetState = true
        when (state.mode) {
            TransferBannerMode.RUNNING -> Unit
            TransferBannerMode.DONE -> {
                delay(1_100)
                dismissArmed = true
                visible.targetState = false
            }
            TransferBannerMode.CANCELLED -> {
                delay(750)
                dismissArmed = true
                visible.targetState = false
            }
        }
    }
    LaunchedEffect(dismissArmed, visible.isIdle, visible.currentState, visible.targetState) {
        if (dismissArmed && visible.isIdle && !visible.currentState && !visible.targetState) {
            onAutoDismissed()
        }
    }

    val running = state.mode == TransferBannerMode.RUNNING
    val done = state.mode == TransferBannerMode.DONE
    val accent by animateColorAsState(
        targetValue = when (state.mode) {
            TransferBannerMode.RUNNING -> colors.primary
            TransferBannerMode.DONE -> successColor
            TransferBannerMode.CANCELLED -> colors.onSurfaceVariant
        },
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "transfer-capsule-accent",
    )
    val borderColor by animateColorAsState(
        targetValue = if (done) successColor.copy(alpha = 0.36f) else colors.onSurface.copy(alpha = 0.10f),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "transfer-capsule-border",
    )
    val smoothFraction by animateFloatAsState(
        targetValue = (state.fraction ?: 0f).coerceIn(0f, 1f),
        animationSpec = tween(140, easing = FastOutSlowInEasing),
        label = "transfer-capsule-progress",
    )

    val position = remember(topOffset) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                popupContentSize: IntSize) = IntOffset(
                x = ((windowSize.width - popupContentSize.width) / 2).coerceAtLeast(0),
                y = topOffset,
            )
        }
    }

    val shape = RoundedCornerShape(20.dp)
    Popup(popupPositionProvider = position, properties = PopupProperties(focusable = false)) {
        AnimatedVisibility(
            visibleState = visible,
            enter = fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                scaleIn(tween(180, easing = FastOutSlowInEasing), initialScale = 0.95f),
            exit = fadeOut(tween(160, easing = FastOutSlowInEasing)) +
                scaleOut(tween(160, easing = FastOutSlowInEasing), targetScale = 0.96f),
        ) {
            Surface(
                shape = shape,
                color = colors.surfaceContainerHigh.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, borderColor),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .padding(horizontal = 44.dp)
                    .widthIn(min = 148.dp, max = 280.dp)
                    .clip(shape)
                    .clickable(role = Role.Button) {
                        if (running) {
                            onExpandDetails()
                        } else {
                            dismissArmed = true
                            visible.targetState = false
                        }
                    }
                    .testTag("terminal-transfer-pill"),
            ) {
                Box {
                    Row(
                        Modifier.padding(start = 13.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val iconRes = when (state.mode) {
                            TransferBannerMode.RUNNING -> state.runningIconRes
                            TransferBannerMode.DONE -> R.drawable.ic_check
                            TransferBannerMode.CANCELLED -> R.drawable.ic_close
                        }
                        Icon(
                            painterResource(iconRes),
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = state.title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        AnimatedVisibility(
                            visible = running && state.percentLabel != null,
                            enter = fadeIn(tween(120)),
                            exit = fadeOut(tween(120)),
                        ) {
                            Text(
                                text = state.percentLabel.orEmpty(),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                fontFamily = FontFamily.Monospace,
                                color = colors.primary,
                                maxLines = 1,
                            )
                        }
                    }
                    AnimatedVisibility(
                        visible = running,
                        enter = fadeIn(tween(120)),
                        exit = fadeOut(tween(140)),
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.5.dp),
                    ) {
                        if (state.fraction != null) {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.fillMaxSize().background(colors.onSurface.copy(alpha = 0.08f)))
                                Box(Modifier.fillMaxHeight().fillMaxWidth(smoothFraction).background(colors.primary))
                            }
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxSize(),
                                color = colors.primary,
                                trackColor = Color.Transparent,
                                strokeCap = StrokeCap.Butt,
                                gapSize = 0.dp,
                            )
                        }
                    }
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
