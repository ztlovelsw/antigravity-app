package com.antigravity.remote.data

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

data class SavedLocalFile(
    val uri: Uri,
    val displayPath: String,
    val bytesWritten: Long,
    val mimeType: String,
)

object LocalFileStorage {
    private const val PREVIEW_CACHE_DIR = "file_previews"
    private const val MAX_PREVIEW_CACHE_BYTES = 160L * 1024L * 1024L
    private const val DOWNLOAD_SUBFOLDER = "Antigravity"

    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1F]"), "_").take(140)
        return cleaned.ifBlank { "download.bin" }
    }

    fun normalizeMimeType(fileName: String, rawMime: String?): String {
        val baseMime = rawMime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (baseMime.isNotBlank() && baseMime != "application/octet-stream") {
            return baseMime
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isNotBlank()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return baseMime.ifBlank { "application/octet-stream" }
    }

    fun getPreviewCacheFile(
        context: Context,
        workspace: String,
        relativePath: String,
        modifiedAt: String,
        size: Long,
    ): File {
        val dir = File(context.cacheDir, PREVIEW_CACHE_DIR).apply { mkdirs() }
        prunePreviewCacheIfNeeded(dir)
        val safeName = sanitizeFileName(relativePath)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$workspace|$relativePath|$modifiedAt|$size".toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return File(dir, "${digest}_$safeName")
    }

    private fun prunePreviewCacheIfNeeded(dir: File) {
        runCatching {
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            var total = files.sumOf { it.length() }
            if (total <= MAX_PREVIEW_CACHE_BYTES) return
            val sorted = files.sortedBy { it.lastModified() }
            for (file in sorted) {
                if (total <= MAX_PREVIEW_CACHE_BYTES * 0.7) break
                val len = file.length()
                if (file.delete()) total -= len
            }
        }
    }

    fun getShareableUriForFile(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    /**
     * Streams a remote workspace file directly into the phone's public Downloads/Antigravity folder.
     * Uses MediaStore.Downloads on Android 10+ (zero runtime storage permissions required)
     * and gracefully falls back on Android 8-9.
     */
    suspend fun saveStreamToDeviceDownloads(
        context: Context,
        fileName: String,
        mimeType: String,
        streamWriter: suspend (OutputStream) -> Result<BridgeClient.StreamDownloadResult>,
    ): Result<SavedLocalFile> = withContext(Dispatchers.IO) {
        val safeName = sanitizeFileName(fileName)
        val resolvedMime = normalizeMimeType(safeName, mimeType)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUBFOLDER")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@withContext Result.failure(IOException("无法在手机下载目录创建文件"))

            try {
                val writeResult = resolver.openOutputStream(uri)?.use { out ->
                    streamWriter(out)
                } ?: Result.failure(IOException("无法打开目标文件输出流"))

                val streamInfo = writeResult.getOrElse { err ->
                    runCatching { resolver.delete(uri, null, null) }
                    return@withContext Result.failure(err)
                }

                val finalizeValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, finalizeValues, null, null)

                Result.success(
                    SavedLocalFile(
                        uri = uri,
                        displayPath = "Download/$DOWNLOAD_SUBFOLDER/$safeName",
                        bytesWritten = streamInfo.bytesWritten,
                        mimeType = normalizeMimeType(safeName, streamInfo.mimeType),
                    ),
                )
            } catch (ce: CancellationException) {
                runCatching { resolver.delete(uri, null, null) }
                throw ce
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                Result.failure(t)
            }
        } else {
            val hasPublicStoragePerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            val targetDir = (if (hasPublicStoragePerm) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val pubDir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        DOWNLOAD_SUBFOLDER,
                    )
                    if (pubDir.exists() || pubDir.mkdirs()) pubDir else null
                }.getOrNull()
            } else null) ?: File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                DOWNLOAD_SUBFOLDER,
            ).apply { mkdirs() }

            val targetFile = uniqueTargetFile(targetDir, safeName)
            try {
                val writeResult = FileOutputStream(targetFile).use { out ->
                    streamWriter(out)
                }
                val streamInfo = writeResult.getOrElse { err ->
                    runCatching { targetFile.delete() }
                    return@withContext Result.failure(err)
                }
                val uri = getShareableUriForFile(context, targetFile)
                Result.success(
                    SavedLocalFile(
                        uri = uri,
                        displayPath = targetFile.absolutePath,
                        bytesWritten = streamInfo.bytesWritten,
                        mimeType = normalizeMimeType(safeName, streamInfo.mimeType),
                    ),
                )
            } catch (ce: CancellationException) {
                runCatching { targetFile.delete() }
                throw ce
            } catch (t: Throwable) {
                runCatching { targetFile.delete() }
                Result.failure(t)
            }
        }
    }

    private fun uniqueTargetFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var counter = 1
        while (candidate.exists() && counter < 999) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    fun openUriWithSystemApp(context: Context, uri: Uri, mimeType: String, fileName: String): Boolean {
        val resolvedMime = normalizeMimeType(fileName, mimeType)
        val primaryIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, resolvedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(Intent.createChooser(primaryIntent, "打开 $fileName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            try {
                val fallback = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "*/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(fallback, "选择应用打开 $fileName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Throwable) {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun shareUri(context: Context, uri: Uri, mimeType: String, fileName: String): Boolean {
        val resolvedMime = normalizeMimeType(fileName, mimeType)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = resolvedMime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            context.startActivity(Intent.createChooser(intent, "分享 $fileName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Throwable) {
            false
        }
    }
}
