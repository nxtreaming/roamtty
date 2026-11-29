package io.itermux.app.ui

import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import io.itermux.app.R
import androidx.compose.ui.unit.dp
import io.itermux.app.DownloadDirectory
import io.itermux.app.session.DownloadItem
import io.itermux.app.session.TerminalConnection
import io.itermux.app.tr
import io.itermux.ssh.Phase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberDownloadDirectory(): DownloadDirectory {
    val context = LocalContext.current.applicationContext
    val directory = remember(context) { DownloadDirectory(context) }
    DisposableEffect(directory) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> directory.refresh() }
        directory.preferences.registerOnSharedPreferenceChangeListener(listener)
        directory.refresh()
        onDispose { directory.preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return directory
}

private fun initialDirectory(directory: DownloadDirectory): Uri {
    val tree = directory.uri
    if (tree != null && DocumentsContract.isTreeUri(tree)) {
        // The tree grants access. System pickers navigate to its directory's document URI.
        tree.authority?.let { return DocumentsContract.buildDocumentUri(it, DocumentsContract.getTreeDocumentId(tree)) }
    }
    return DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents")
}

internal class DownloadActions(val busy: Boolean, val directoryLabel: String, val changeDirectory: () -> Unit,
    val start: (files: List<DownloadItem>, saveAs: Boolean) -> Unit)

/** Picks a new default download directory; the pending result survives rotation like the download request. */
@Composable
private fun rememberDownloadDirectoryChooser(directory: DownloadDirectory, onSaved: (Boolean) -> Unit): (() -> Unit)? {
    var pickedUri by rememberSaveable { mutableStateOf<String?>(null) }
    val saved by rememberUpdatedState(onSaved)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) pickedUri = uri.toString()
    }
    LaunchedEffect(pickedUri) {
        val uri = pickedUri?.let(Uri::parse) ?: return@LaunchedEffect
        saved(directory.save(uri))
        pickedUri = null
    }
    if (pickedUri != null) return null
    // A click captured by the previous composition can arrive just after the result.
    return { if (pickedUri == null) picker.launch(initialDirectory(directory)) }
}

/** Both download entry points use the same pending request and destination policy. */
@Composable
internal fun rememberDownloadActions(session: TerminalConnection): DownloadActions {
    val context = LocalContext.current
    val directory = rememberDownloadDirectory()
    val transfer = session.transfers
    var savedPaths by rememberSaveable(session.id) { mutableStateOf<List<String>>(arrayListOf()) }
    var mode by rememberSaveable(session.id) { mutableStateOf<String?>(null) }
    var pickerOpen by rememberSaveable(session.id) { mutableStateOf(false) }
    var pickedUri by rememberSaveable(session.id) { mutableStateOf<String?>(null) }
    fun pendingFiles() = transfer.pendingDownloads.ifEmpty { savedPaths.map { DownloadItem(it) } }
    fun clearPending() {
        transfer.pendingDownloads = emptyList()
        savedPaths = arrayListOf()
        mode = null
        pickedUri = null
        pickerOpen = false
    }
    fun canStart() = session.state.value.phase == Phase.CONNECTED && !transfer.status.value.running
    fun message(text: String) { Toast.makeText(context, tr(text), Toast.LENGTH_LONG).show() }
    fun onPicked(uri: Uri?) {
        if (uri == null) {
            clearPending()
            transfer.downloadDialog = true
        } else {
            pickedUri = uri.toString()
            pickerOpen = false
        }
    }
    val singlePicker = rememberLauncherForActivityResult(CreateDownloadDocument { initialDirectory(directory) }, ::onPicked)
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::onPicked)
    val changeDirectory = rememberDownloadDirectoryChooser(directory) { saved ->
        if (!saved) message("无法保存此目录的访问权限，请选择其他目录或使用另存为。")
    }

    // Saveable stages resume validation/result handling after rotation; an open picker is not relaunched.
    LaunchedEffect(mode, pickedUri, pickerOpen) {
        withContext(Dispatchers.Main.immediate) request@ {
            val requestMode = mode ?: return@request
            if (pickerOpen) return@request
            val files = pendingFiles()
            val selected = pickedUri?.let(Uri::parse)
            if (files.isEmpty() || !canStart()) {
                if (selected != null && requestMode == "save-as" && files.size == 1) withContext(Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, selected) }
                }
                clearPending()
                message("下载未开始，请重新连接后再试。")
                return@request
            }
            if (selected != null) {
                if (requestMode == "default" && !directory.save(selected)) {
                    clearPending()
                    transfer.downloadDialog = true
                    message("无法保存此目录的访问权限，请选择其他目录或使用另存为。")
                    return@request
                }
                // The connection may have changed while querying the document provider.
                if (canStart()) {
                    if (requestMode == "save-as" && files.size == 1) transfer.download(context, session, selected, files.single().path)
                    else transfer.downloadFiles(context, session, selected, files)
                } else message("下载未开始，请重新连接后再试。")
                clearPending()
            } else if (requestMode == "default") {
                val saved = directory.uri
                if (saved != null && directory.isAvailable(saved)) {
                    if (canStart()) transfer.downloadFiles(context, session, saved, files)
                    else message("下载未开始，请重新连接后再试。")
                    clearPending()
                } else {
                    if (saved != null) message("默认下载目录不可用，请重新选择。")
                    pickerOpen = true
                    folderPicker.launch(initialDirectory(directory))
                }
            } else {
                pickerOpen = true
                if (files.size == 1) singlePicker.launch(files.single().name)
                else folderPicker.launch(initialDirectory(directory))
            }
        }
    }
    return DownloadActions(mode != null || changeDirectory == null, directory.label, { if (mode == null) changeDirectory?.invoke() }) { files, saveAs ->
        if (mode == null && changeDirectory != null && files.isNotEmpty() && canStart()) {
            transfer.pendingDownloads = files.toList()
            transfer.selectedDownloads = files.toList()
            savedPaths = ArrayList(files.map { it.path })
            transfer.downloadDialog = false
            mode = if (saveAs) "save-as" else "default"
        }
    }
}

@Composable
internal fun DownloadDirectorySetting() {
    val directory = rememberDownloadDirectory()
    var error by rememberSaveable { mutableStateOf(false) }
    val chooseDirectory = rememberDownloadDirectoryChooser(directory) { saved -> error = !saved }
    GroupedSection(header = tr("下载"), footer = if (error) null else tr("首次选择目录后，后续下载自动保存到此处。")) {
        GroupedRow(directory.label.ifEmpty { tr("尚未设置下载目录") }, Modifier.testTag("settings-download-directory"),
            leading = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp)) })
        GroupedDivider()
        GroupedRow(tr(if (directory.hasSelection) "更换下载目录" else "选择下载目录"),
            Modifier.testTag("settings-download-change"), titleColor = MaterialTheme.colorScheme.primary,
            enabled = chooseDirectory != null, onClick = { chooseDirectory?.invoke() })
    }
    if (error) Text(tr("无法保存此目录的访问权限，请选择其他目录或使用另存为。"), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = Spacing.Page))
}
