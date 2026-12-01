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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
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
import io.itermux.app.session.TransferStatus
import io.itermux.app.tr
import kotlinx.coroutines.delay

/** Overall fraction in `0f..1f` for a running file transfer, or null when the total size is unknown. */
internal fun transferProgressFraction(status: TransferStatus): Float? {
    if (!status.running) return null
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

/** Unified file button (tap: browse/download/upload sheet; long-press: quick upload) plus one-tap image insert. */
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
    FileActionButton(
        icon = R.drawable.ic_image,
        label = tr("插入图片"),
        tag = "select-image",
        enabled = connected && !transferStatus.running,
    ) { onAction(FileAction.SELECT_IMAGE) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DockFilesButton(
    connected: Boolean,
    status: TransferStatus,
    sheetOpen: Boolean,
    onOpenFiles: () -> Unit,
    onQuickUpload: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val isFileTransfer = status.imageTotal == 0
    val running = isFileTransfer && status.running
    val failed = isFileTransfer && !status.running && status.result != null && status.succeeded == false && !status.cancelled
    var wasRunning by remember { mutableStateOf(false) }
    var doneFlash by remember { mutableStateOf(false) }
    LaunchedEffect(running, status.succeeded, status.result) {
        if (running) {
            wasRunning = true
            doneFlash = false
        } else if (wasRunning && isFileTransfer && status.succeeded == true) {
            wasRunning = false
            doneFlash = true
            delay(1_500)
            doneFlash = false
        } else if (!running) {
            wasRunning = false
        }
    }

    val fraction = if (running) transferProgressFraction(status) else null
    val spinAngle = if (running && fraction == null) {
        rememberInfiniteTransition(label = "dock-file-spin").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
            label = "angle",
        ).value
    } else 0f

    val successColor = StatusColors.success
    val tint = when {
        running || sheetOpen -> colors.primary
        doneFlash -> successColor
        failed -> colors.error
        else -> LocalContentColor.current
    }
    val wash = when {
        running || sheetOpen -> colors.primary.copy(alpha = 0.14f)
        doneFlash -> successColor.copy(alpha = 0.16f)
        failed -> colors.error.copy(alpha = 0.16f)
        else -> Color.Transparent
    }
    val iconRes = when {
        running -> if (status.isUpload) R.drawable.ic_upload else R.drawable.ic_download
        doneFlash -> R.drawable.ic_check
        else -> R.drawable.ic_folder
    }
    val description = when {
        running -> tr("正在传输文件")
        failed -> tr("文件传输失败")
        else -> tr("文件")
    }
    val tapEnabled = running || failed || (connected && !status.running)
    val canQuickUpload = connected && !status.running

    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(wash)
            .combinedClickable(
                enabled = tapEnabled,
                role = Role.Button,
                onClickLabel = description,
                onClick = { if (running || failed) onOpenStatus() else onOpenFiles() },
                onLongClickLabel = if (canQuickUpload) tr("上传文件") else null,
                onLongClick = if (canQuickUpload) { {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onQuickUpload()
                } } else null,
            )
            .alpha(if (tapEnabled) 1f else 0.38f)
            .semantics { contentDescription = description }
            .testTag("terminal-files"),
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
                    .testTag("terminal-files-badge-error"),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileActionButton(@DrawableRes icon: Int, label: String, tag: String, enabled: Boolean, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp).testTag(tag)) {
            Icon(painterResource(icon), contentDescription = label, modifier = Modifier.size(22.dp))
        }
    }
}
