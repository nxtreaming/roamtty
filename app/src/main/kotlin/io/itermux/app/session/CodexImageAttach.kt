package io.itermux.app.session

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Prepares local attachments for pasting into a terminal prompt: raster images are converted to PNG
 * for broad agent compatibility, while other files preserve their extension under a shell-safe `/tmp/` path.
 */
object CodexImageAttach {
    private val rasterImageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif")
    private val unsafeStemChars = Regex("[^A-Za-z0-9._-]+")
    private val repeatedDots = Regex("\\.{2,}")
    private val unsafeExtChars = Regex("[^A-Za-z0-9]+")

    fun newRemotePngPath(): String = "/tmp/roamtty-img-${UUID.randomUUID()}.png"

    /**
     * Generates a unique, shell-safe `/tmp/` path preserving the original file extension (e.g. `.pdf`, `.log`, `.zip`)
     * so CLI agents and shell commands recognize the file type without quoting issues.
     */
    fun newRemoteAttachmentPath(displayName: String?): String {
        val id = UUID.randomUUID().toString().substring(0, 8)
        val raw = displayName?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        val dot = raw.lastIndexOf('.')
        val rawStem = if (dot > 0) raw.substring(0, dot) else raw
        val rawExt = if (dot > 0 && dot < raw.lastIndex) raw.substring(dot + 1) else ""
        val cleanStem = rawStem.replace(unsafeStemChars, "_").replace(repeatedDots, ".").trim('_', '.', '-').take(40).ifEmpty { "file" }
        val cleanExt = rawExt.replace(unsafeExtChars, "").take(12)
        val suffix = if (cleanExt.isNotEmpty()) ".$cleanExt" else ""
        return "/tmp/roamtty-file-$id-$cleanStem$suffix"
    }

    /** True when the URI should go through raster PNG normalization (excludes SVG text XML). */
    fun isImageAttachment(mimeType: String?, displayName: String?): Boolean {
        val mime = mimeType?.trim()?.lowercase(Locale.US).orEmpty()
        if (mime.startsWith("image/")) return mime != "image/svg+xml"
        if (mime.isNotEmpty() && mime != "application/octet-stream" && mime != "*/*") return false
        val ext = displayName?.substringAfterLast('.', "")?.trim()?.lowercase(Locale.US).orEmpty()
        return ext in rasterImageExtensions
    }

    /** Spaces separate successive attachments and any surrounding prompt text; never submit. */
    fun pathForPaste(path: String): String = " $path "

    /** Decode JPEG/PNG/(decoder-supported) gallery images and rewrite as PNG for a stable remote suffix. */
    fun convertToPngFile(context: Context, uri: Uri): File {
        val bitmap = context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input)
        } ?: throw IOException("无法解码图片")
        val out = File(context.cacheDir, "roamtty-img-${UUID.randomUUID()}.png")
        try {
            FileOutputStream(out).use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw IOException("无法编码为 PNG")
                }
            }
        } catch (e: Exception) {
            out.delete()
            throw e
        } finally {
            bitmap.recycle()
        }
        return out
    }
}
