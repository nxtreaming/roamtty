package io.itermux.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.itermux.app.R
import io.itermux.app.session.DownloadPhase
import io.itermux.app.session.ImageOutcome
import io.itermux.app.session.TransferStatus
import io.itermux.app.tr
import kotlinx.coroutines.delay

/** Overall fraction in `0f..1f` for a running transfer or attachment batch, or null when the total size is unknown. */
internal fun transferProgressFraction(status: TransferStatus): Float? {
    if (!status.running) return null
    if (status.imageTotal > 0) {
        val currentFraction = when {
            status.total > 0 -> (status.bytes.toDouble() / status.total).coerceIn(0.0, 1.0).toFloat()
            status.total == 0L -> 1f
            status.images.isNotEmpty() -> 0f
            else -> return null
        }
        return ((status.images.size + currentFraction) / status.imageTotal).coerceIn(0f, 1f)
    }
    val downloads = status.downloads
    if (downloads.size > 1) {
        val completed = downloads.count { it.phase == DownloadPhase.COMPLETE }
        val failed = downloads.count { it.phase == DownloadPhase.FAILED || it.phase == DownloadPhase.CANCELLED }
        val active = downloads.firstOrNull { it.phase == DownloadPhase.RUNNING }
        val activeFraction = if (active != null && status.total > 0) {
            (status.bytes.toDouble() / status.total).coerceIn(0.0, 1.0).toFloat()
        } else 0f
        return ((completed + failed + activeFraction) / downloads.size).coerceIn(0f, 1f)
    }
    if (status.total > 0) return (status.bytes.toDouble() / status.total).coerceIn(0.0, 1.0).toFloat()
    if (status.total == 0L) return 1f
    return null
}

/**
 * Terminal dock file pair:
 * - Files button (`terminal-files`): tap for unified directory/upload/download sheet, long-press for quick upload.
 * - Attach button (`select-image`): tap for instant Photo Picker, long-press for arbitrary attachment files.
 */
@Composable
internal fun TerminalFileActions(
    connected: Boolean,
    transferStatus: TransferStatus,
    filesSheetOpen: Boolean,
    onOpenStatus: () -> Unit,
    onAction: (FileAction) -> Unit,
) {
    DockFilesButton(
        connected = connected,
        status = transferStatus,
        sheetOpen = filesSheetOpen,
        onOpenFiles = { onAction(FileAction.FILES) },
        onQuickUpload = { onAction(FileAction.UPLOAD) },
        onOpenStatus = onOpenStatus,
    )
    DockAttachButton(
        connected = connected,
        status = transferStatus,
        onPickPhotos = { onAction(FileAction.SELECT_IMAGE) },
        onPickAnyFiles = { onAction(FileAction.ATTACH_FILES) },
        onOpenStatus = onOpenStatus,
    )
}

@Composable
private fun DockFilesButton(
    connected: Boolean,
    status: TransferStatus,
    sheetOpen: Boolean,
    onOpenFiles: () -> Unit,
    onQuickUpload: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    val isFileTransfer = status.imageTotal == 0
    val running = isFileTransfer && status.running
    val failed = isFileTransfer && !status.running && status.result != null &&
        status.succeeded == false && (!status.cancelled || status.cleanupFailed)
    val doneFlash = rememberDoneFlash(running, isFileTransfer && status.succeeded == true, status.result)

    DockTransferActionButton(
        idleIcon = R.drawable.ic_folder,
        runningIcon = if (status.isUpload) R.drawable.ic_upload else R.drawable.ic_download,
        description = when {
            running -> tr("正在传输文件")
            failed -> tr("文件传输失败")
            else -> tr("文件")
        },
        longClickLabel = tr("上传文件"),
        tag = "terminal-files",
        errorBadgeTag = "terminal-files-badge-error",
        running = running,
        doneFlash = doneFlash,
        failed = failed,
        active = sheetOpen,
        fraction = if (running) transferProgressFraction(status) else null,
        tapEnabled = running || failed || (connected && !status.running),
        longPressEnabled = connected && !status.running,
        onClick = { if (running || failed) onOpenStatus() else onOpenFiles() },
        onLongClick = onQuickUpload,
    )
}

@Composable
private fun DockAttachButton(
    connected: Boolean,
    status: TransferStatus,
    onPickPhotos: () -> Unit,
    onPickAnyFiles: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    val isAttach = status.imageTotal > 0
    val running = isAttach && status.running
    val allInserted = isAttach && !status.running && status.result != null && !status.cancelled &&
        status.images.size == status.imageTotal && status.images.all { it.outcome == ImageOutcome.INSERTED }
    val failed = isAttach && !status.running && status.result != null && !status.cancelled &&
        status.images.any { it.outcome == ImageOutcome.FAILED }
    val doneFlash = rememberDoneFlash(running, allInserted, status.result)

    DockTransferActionButton(
        idleIcon = R.drawable.ic_attach,
        runningIcon = R.drawable.ic_attach,
        description = when {
            running -> tr("正在插入附件")
            failed -> tr("附件插入失败")
            else -> tr("插入附件")
        },
        longClickLabel = tr("插入任意文件"),
        tag = "select-image",
        errorBadgeTag = "select-image-badge-error",
        running = running,
        doneFlash = doneFlash,
        failed = failed,
        active = false,
        fraction = if (running) transferProgressFraction(status) else null,
        tapEnabled = running || failed || (connected && !status.running),
        longPressEnabled = connected && !status.running,
        onClick = { if (running || failed) onOpenStatus() else onPickPhotos() },
        onLongClick = onPickAnyFiles,
    )
}

@Composable
private fun rememberDoneFlash(running: Boolean, succeeded: Boolean, resultKey: String?): Boolean {
    var wasRunning by remember { mutableStateOf(false) }
    var doneFlash by remember { mutableStateOf(false) }
    LaunchedEffect(running, succeeded, resultKey) {
        if (running) {
            wasRunning = true
            doneFlash = false
        } else if (wasRunning && succeeded) {
            wasRunning = false
            doneFlash = true
            delay(1_100)
            doneFlash = false
        } else if (!running) {
            wasRunning = false
        }
    }
    return doneFlash
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DockTransferActionButton(
    @DrawableRes idleIcon: Int,
    @DrawableRes runningIcon: Int,
    description: String,
    longClickLabel: String,
    tag: String,
    errorBadgeTag: String,
    running: Boolean,
    doneFlash: Boolean,
    failed: Boolean,
    active: Boolean,
    fraction: Float?,
    tapEnabled: Boolean,
    longPressEnabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val successColor = StatusColors.success

    val spinAngle = if (running && fraction == null) {
        rememberInfiniteTransition(label = "$tag-spin").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
            label = "angle",
        ).value
    } else 0f

    val tint = when {
        running || active -> colors.primary
        doneFlash -> successColor
        failed -> colors.error
        else -> LocalContentColor.current
    }
    val wash = when {
        running || active -> colors.primary.copy(alpha = 0.14f)
        doneFlash -> successColor.copy(alpha = 0.16f)
        failed -> colors.error.copy(alpha = 0.16f)
        else -> Color.Transparent
    }
    val iconRes = when {
        running -> runningIcon
        doneFlash -> R.drawable.ic_check
        else -> idleIcon
    }

    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(wash)
            .combinedClickable(
                enabled = tapEnabled,
                role = Role.Button,
                onClickLabel = description,
                onClick = onClick,
                onLongClickLabel = if (longPressEnabled) longClickLabel else null,
                onLongClick = if (longPressEnabled) { {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                } } else null,
            )
            .alpha(if (tapEnabled) 1f else 0.38f)
            .semantics { contentDescription = description }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        val trackColor = colors.onSurface.copy(alpha = 0.14f)
        Box(
            Modifier
                .size(34.dp)
                .drawBehind {
                    if (!running && !doneFlash) return@drawBehind
                    val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawCircle(trackColor, style = stroke)
                    when {
                        doneFlash -> drawCircle(successColor, style = stroke)
                        fraction != null -> drawArc(colors.primary, -90f, 360f * fraction.coerceAtLeast(0.05f), false, style = stroke)
                        else -> drawArc(colors.primary, spinAngle - 90f, 110f, false, style = stroke)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(iconRes),
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(if (running || doneFlash) 17.dp else 22.dp),
            )
        }
        if (failed) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-10).dp, y = 10.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.error)
                    .testTag(errorBadgeTag),
            )
        }
    }
}
