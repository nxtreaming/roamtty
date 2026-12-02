package io.itermux.app.session

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.itermux.app.tr
import io.itermux.app.trf
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.ConcurrentHashMap

internal data class TransferStatus(val name: String = "", val bytes: Long = 0,
    val total: Long = -1, val running: Boolean = false, val result: String? = null,
    val succeeded: Boolean? = null,
    val isUpload: Boolean = false,
    val fileName: String = "",
    val downloads: List<DownloadItem> = emptyList(), val bytesPerSecond: Double = 0.0,
    /** Attachments in an insert batch (0 for any other transfer) and the outcome of each one finished so far. */
    val imageTotal: Int = 0, val images: List<ImageInsert> = emptyList(), val cancelled: Boolean = false,
    /** True when a failed/cancelled download left behind a partial local file that could not be deleted. */
    val cleanupFailed: Boolean = false,
    /** True when every attachment in the batch was normalized as an image (drives image vs attachment wording). */
    val attachAllImages: Boolean = true,
    /** Uploaded paths the prompt refused, waiting for the terminal's editor to take them. */
    val editorPaths: List<String> = emptyList()) {
    /** Every attachment now on the host, whether pasted into the prompt or handed to the editor. */
    val imagePaths: List<String> get() = images.mapNotNull { it.path }
}

internal enum class ImageOutcome { INSERTED, IN_EDITOR, FAILED }

/** One picked image: its local [name], the remote [path] once uploaded, and an [error] when it failed. */
internal data class ImageInsert(val name: String, val outcome: ImageOutcome, val path: String? = null, val error: String? = null)

/** The session owns both the task and its UI draft, independent of Activity/composition lifetime. */
class FileTransferController(private val scope: CoroutineScope) {
    var uploadUri by mutableStateOf<Uri?>(null)
    var uploadName by mutableStateOf("")
    var uploadPath by mutableStateOf("")
    var uploadSize by mutableLongStateOf(-1L)
    /** Target directory of the pending upload; null while the terminal's directory is being resolved. */
    var uploadDirectory by mutableStateOf<String?>(null)
    var downloadDialog by mutableStateOf(false)
    var downloadDirectory by mutableStateOf("")
    var resolvingDownloadDirectory by mutableStateOf(false)
        private set
    private var downloadDirectoryJob: Job? = null
    private var downloadDirectoryRequest = 0

    fun openDownloads(resolveDirectory: suspend () -> String) {
        downloadDirectoryJob?.cancel()
        val request = ++downloadDirectoryRequest
        downloadDialog = true
        resolvingDownloadDirectory = true
        downloadDirectoryJob = scope.launch {
            try {
                val directory = resolveDirectory()
                if (request == downloadDirectoryRequest) downloadDirectory = directory
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (request == downloadDirectoryRequest) downloadDirectory = "" }
            finally { if (request == downloadDirectoryRequest) resolvingDownloadDirectory = false }
        }
    }

    fun dismissDownloads() {
        downloadDirectoryRequest++
        downloadDirectoryJob?.cancel()
        resolvingDownloadDirectory = false
        downloadDialog = false
    }
    internal var selectedDownloads by mutableStateOf(emptyList<DownloadItem>())
    internal var pendingDownloads by mutableStateOf(emptyList<DownloadItem>())
    /** Whether the modal transfer details dialog is explicitly expanded over the terminal. */
    var statusDialogOpen by mutableStateOf(false)
    private val mutableStatus = MutableStateFlow(TransferStatus())
    internal val status = mutableStatus.asStateFlow()
    private var job: Job? = null

    fun cancel() { downloadDirectoryJob?.cancel(); job?.cancel() }

    /**
     * One transfer for the whole attachment batch: raster images are converted to PNG and uploaded to
     * `/tmp/roamtty-img-*.png`; all other formats preserve their extension under `/tmp/roamtty-file-*`
     * and stream straight over SFTP. Each uploaded path is pasted into the prompt (never submitted)
     * before the next starts. A failed item does not stop the rest; paths refused by the prompt go to
     * [TransferStatus.editorPaths]. False while another transfer is running.
     */
    fun uploadSharedImages(context: Context, session: TerminalConnection, uris: List<Uri>, allImagesHint: Boolean = false): Boolean {
        if (job != null || mutableStatus.value.running) return false
        val application = context.applicationContext
        val queue = uris.toList()
        if (queue.isEmpty()) return true
        start(
            name = tr(if (allImagesHint) "插入图片" else "插入附件"),
            images = queue.size,
            isUpload = true,
            attachAllImages = allImagesHint,
        ) { progress ->
            val metas = withContext(Dispatchers.IO) {
                queue.map { uri ->
                    val (rawName, rawSize) = queryMeta(application, uri)
                    val mimeType = runCatching { application.contentResolver.getType(uri) }.getOrNull()
                    val isImage = allImagesHint || CodexImageAttach.isImageAttachment(mimeType, rawName)
                    Triple(rawName, rawSize, isImage)
                }
            }
            var allImages = metas.all { it.third }
            mutableStatus.update { it.copy(attachAllImages = allImages) }
            for ((index, uri) in queue.withIndex()) {
                val (rawName, rawSize, isImage) = metas[index]
                mutableStatus.update { it.copy(bytes = 0, total = -1) }
                progress(0)
                val name = rawName ?: trf(if (isImage) "图片 %d" else "附件 %d", index + 1)
                mutableStatus.update { it.copy(fileName = name, attachAllImages = allImages) }
                var remotePath = if (isImage) CodexImageAttach.newRemotePngPath() else CodexImageAttach.newRemoteAttachmentPath(rawName)
                val failed = try {
                    if (isImage) {
                        val png = try {
                            withContext(Dispatchers.IO) { CodexImageAttach.convertToPngFile(application, uri) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (png != null) {
                            try {
                                mutableStatus.update { it.copy(total = png.length()) }
                                withContext(Dispatchers.IO) { png.inputStream().use { session.upload(remotePath, it, progress) } }
                            } finally {
                                png.delete()
                            }
                        } else {
                            // Exotic image/* (e.g. RAW/unsupported decoder): fall back to raw stream with original suffix.
                            allImages = false
                            remotePath = CodexImageAttach.newRemoteAttachmentPath(rawName)
                            mutableStatus.update { it.copy(total = rawSize, attachAllImages = false) }
                            withContext(Dispatchers.IO) {
                                val input = application.contentResolver.openInputStream(uri) ?: throw IOException(tr("无法打开本地文件"))
                                input.use { session.upload(remotePath, it, progress) }
                            }
                        }
                    } else {
                        mutableStatus.update { it.copy(total = rawSize) }
                        withContext(Dispatchers.IO) {
                            val input = application.contentResolver.openInputStream(uri) ?: throw IOException(tr("无法打开本地文件"))
                            input.use { session.upload(remotePath, it, progress) }
                        }
                    }
                    null
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { ImageInsert(name, ImageOutcome.FAILED, error = tr(e.message ?: "请检查路径和 SFTP 服务")) }
                val result = failed ?: try {
                    withContext(Dispatchers.Main.immediate) { session.insertImagePath(remotePath) }
                    ImageInsert(name, ImageOutcome.INSERTED, remotePath)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { ImageInsert(name, ImageOutcome.IN_EDITOR, remotePath) }
                mutableStatus.update {
                    it.copy(images = it.images + result,
                        editorPaths = if (result.outcome == ImageOutcome.IN_EDITOR) it.editorPaths + remotePath else it.editorPaths)
                }
            }
            null
        }
        return true
    }
    /** Hands the waiting [TransferStatus.editorPaths] to the caller exactly once. */
    fun takeEditorPaths(): List<String> {
        val paths = mutableStatus.value.editorPaths
        if (paths.isNotEmpty()) mutableStatus.update { it.copy(editorPaths = emptyList()) }
        return paths
    }

    private fun queryMeta(context: Context, uri: Uri): Pair<String?, Long> = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)?.takeIf { it.isNotBlank() }
                val size = if (cursor.isNull(1)) -1L else cursor.getLong(1)
                name to size
            } else null
        }
    }.getOrNull() ?: (null to -1L)

    fun dismiss() {
        if (!mutableStatus.value.running) {
            statusDialogOpen = false
            mutableStatus.update { it.copy(result = null) }
        }
    }

    /**
     * @param operation returns an optional success message; null keeps the default 「传输完成」.
     */
    private fun start(name: String, total: Long = -1, downloads: List<DownloadItem> = emptyList(), images: Int = 0,
        isUpload: Boolean = false, fileName: String = "", attachAllImages: Boolean = true,
        operation: suspend ((Long) -> Unit) -> String?) {
        check(job == null) { "A transfer is already running" }
        statusDialogOpen = false
        mutableStatus.value = TransferStatus(name = name, total = total, running = true, isUpload = isUpload,
            fileName = fileName, downloads = downloads, imageTotal = images, attachAllImages = attachAllImages)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            var reported = 0L
            var latestBytes: Long? = null
            var lastReport = System.nanoTime()
            val started = lastReport
            try {
                val customResult = operation { bytes ->
                    latestBytes = bytes
                    val now = System.nanoTime()
                    if (bytes == 0L || bytes < reported || bytes - reported >= 256 * 1024 || now - lastReport >= 100_000_000L) {
                        mutableStatus.update { it.copy(bytes = bytes,
                            bytesPerSecond = bytes / ((now - started) / 1e9).coerceAtLeast(0.001)) }
                        reported = bytes
                        lastReport = now
                    }
                }
                ensureActive()
                mutableStatus.update {
                    it.copy(bytes = latestBytes ?: it.bytes, result = customResult ?: tr("传输完成"),
                        succeeded = it.downloads.none { file -> file.phase != DownloadPhase.COMPLETE })
                }
            } catch (e: CancellationException) {
                val cleanupFailed = e.suppressed.any { it is IncompleteDownload }
                val message = if (cleanupFailed)
                    tr("下载未完成，无法删除本地半成品，请在保存位置手动删除。") else tr("传输已取消")
                mutableStatus.update { it.copy(result = message, succeeded = false, cancelled = true, cleanupFailed = cleanupFailed) }
            } catch (e: Exception) {
                val message = when (e) {
                    is IncompleteDownload -> tr("下载未完成，无法删除本地半成品，请在保存位置手动删除。")
                    is FileAlreadyExistsException -> trf("远端文件已存在：%s", e.file ?: uploadPath)
                    else -> trf("传输失败：%s", tr(e.message ?: "请检查路径和 SFTP 服务"))
                }
                mutableStatus.update { it.copy(result = message, succeeded = false, cleanupFailed = e is IncompleteDownload) }
            } finally {
                mutableStatus.update { it.copy(bytes = latestBytes ?: it.bytes, running = false, bytesPerSecond = 0.0) }
                job = null
            }
        }
        job = task
        task.start()
    }

    fun upload(context: Context, session: TerminalConnection, uri: Uri, path: String, name: String, size: Long) {
        val resolver = context.applicationContext.contentResolver
        start(trf("上传 %s", name), size, isUpload = true, fileName = name) { progress ->
            withContext(Dispatchers.IO) {
                val input = resolver.openInputStream(uri) ?: throw IOException(tr("无法打开本地文件"))
                input.use { session.upload(path, it, progress) }
            }
            null
        }
    }

    fun download(context: Context, session: TerminalConnection, uri: Uri, path: String) {
        startDownloads(context, session, listOf(DownloadItem(path))) { uri }
    }

    internal fun downloadFiles(context: Context, session: TerminalConnection, tree: Uri, files: List<DownloadItem>) {
        val resolver = context.applicationContext.contentResolver
        val names = downloadNames(files)
        startDownloads(context, session, files) { file ->
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            DocumentsContract.createDocument(resolver, parent, "*/*", names.getValue(file.path))
                ?: throw IOException(tr("无法创建本地文件"))
        }
    }

    private fun startDownloads(context: Context, session: TerminalConnection, files: List<DownloadItem>,
        destination: (DownloadItem) -> Uri) {
        if (files.isEmpty()) return
        val application = context.applicationContext
        val localPaths = ConcurrentHashMap<String, String>()
        start(tr("下载文件"), downloads = files) {
            val result = runDownloadQueue(files, onUpdate = { items, speed ->
                val current = items.firstOrNull { it.phase == DownloadPhase.RUNNING } ?: items.last()
                val located = items.map { it.copy(localPath = localPaths[it.path]) }
                mutableStatus.update { it.copy(downloads = located, bytes = current.bytes, total = current.total,
                    bytesPerSecond = speed) }
            }) { file, progress ->
                withContext(Dispatchers.IO) {
                    val uri = destination(file)
                    localPaths[file.path] = downloadLocation(application, uri)
                    try {
                        var total = file.total
                        val output = application.contentResolver.openOutputStream(uri, "w") ?: throw IOException(tr("无法打开本地文件"))
                        output.use { session.download(file.path, it, { bytes -> progress(bytes, total) },
                            { size -> total = size; progress(0, total) }) }
                        ensureActive()
                    } catch (e: Exception) {
                        val deleted = withContext(NonCancellable) {
                            runCatching {
                                if (DocumentsContract.isDocumentUri(application, uri))
                                    DocumentsContract.deleteDocument(application.contentResolver, uri)
                                else application.contentResolver.delete(uri, null, null) > 0
                            }.getOrDefault(false)
                        }
                        if (deleted) localPaths.remove(file.path)
                        // Cleanup failure must never turn cancellation into a recoverable file failure.
                        if (e is CancellationException) {
                            if (!deleted) e.addSuppressed(IncompleteDownload(e))
                            throw e
                        }
                        try {
                            currentCoroutineContext().ensureActive()
                        } catch (cancelled: CancellationException) {
                            if (!deleted) cancelled.addSuppressed(IncompleteDownload(e))
                            throw cancelled
                        }
                        if (!deleted) throw IncompleteDownload(e)
                        throw e
                    }
                }
            }
            val failed = result.count { it.phase == DownloadPhase.FAILED }
            if (failed > 0) trf("已完成 %d 个，失败 %d 个", result.size - failed, failed) else tr("传输完成")
        }
    }

    private class IncompleteDownload(cause: Exception) : IOException(tr("下载未完成，无法删除本地半成品，请在保存位置手动删除。"), cause)
}
