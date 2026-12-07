package com.example

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Receives chunked blob downloads created by ChatGPT's web interface. */
internal class BlobDownloadBridge(private val context: Context) {
  private var tempFile: File? = null
  private var output: FileOutputStream? = null
  private var pendingName: String = "chatgpt-download"
  private var pendingMime: String = "application/octet-stream"
  private var totalBytes: Long = 0L

  @Synchronized
  @JavascriptInterface
  fun beginDownload(fileName: String?, mimeType: String?) {
    cancelDownload()
    pendingName = safeFileName(fileName ?: "chatgpt-download")
    pendingMime = resolveMimeType(mimeType, pendingName)
    totalBytes = 0L
    val file = File(context.cacheDir, "blob-" + UUID.randomUUID() + ".tmp")
    tempFile = file
    output = FileOutputStream(file)
  }

  @Synchronized
  @JavascriptInterface
  fun appendDownloadChunk(base64Chunk: String?) {
    val stream = output ?: return
    val chunk = base64Chunk ?: return
    if (chunk.length > 400_000 || totalBytes > MAX_DOWNLOAD_BYTES) {
      cancelDownload()
      return
    }
    val bytes = android.util.Base64.decode(chunk, android.util.Base64.DEFAULT)
    if (totalBytes + bytes.size > MAX_DOWNLOAD_BYTES) {
      cancelDownload()
      return
    }
    stream.write(bytes)
    totalBytes += bytes.size
  }

  @Synchronized
  @JavascriptInterface
  fun finishDownload() {
    val file = tempFile ?: return
    try {
      if (totalBytes <= 0L) {
        showMessage("Download was empty")
        cancelDownload()
        return
      }
      output?.flush()
      output?.close()
      output = null
      val saved = publishFile(file, pendingName, pendingMime)
      if (saved != null) {
        val folder = if (pendingMime.startsWith("image/") || pendingMime.startsWith("video/")) "Gallery" else "Downloads"
        showMessage("Saved to " + folder)
      } else {
        showMessage("Couldn't save download")
      }
    } catch (_: Exception) {
      showMessage("Couldn't save download")
    } finally {
      file.delete()
      tempFile = null
      output = null
      totalBytes = 0L
    }
  }

  @Synchronized
  @JavascriptInterface
  fun cancelDownload() {
    runCatching { output?.close() }
    output = null
    tempFile?.delete()
    tempFile = null
    totalBytes = 0L
  }

  private fun publishFile(source: File, name: String, mime: String): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
      val target = File(directory, name)
      source.copyTo(target, overwrite = true)
      return Uri.fromFile(target)
    }

    val isImage = mime.startsWith("image/")
    val isVideo = mime.startsWith("video/")
    val collection = when {
      isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
      isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
      else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }
    val relativePath = when {
      isImage -> Environment.DIRECTORY_PICTURES + "/ChatGPT"
      isVideo -> Environment.DIRECTORY_MOVIES + "/ChatGPT"
      else -> Environment.DIRECTORY_DOWNLOADS + "/ChatGPT"
    }
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, name)
      put(MediaStore.MediaColumns.MIME_TYPE, mime)
      put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
      put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(collection, values) ?: return null
    try {
      resolver.openOutputStream(uri)?.use { destination ->
        source.inputStream().use { input -> input.copyTo(destination) }
      } ?: throw IllegalStateException("Unable to open destination")
      val completed = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
      resolver.update(uri, completed, null, null)
      return uri
    } catch (error: Exception) {
      resolver.delete(uri, null, null)
      throw error
    }
  }


  private fun resolveMimeType(rawMime: String?, fileName: String): String {
    val supplied = rawMime?.substringBefore(";")?.trim()?.lowercase()
    if (!supplied.isNullOrBlank() && supplied != "application/octet-stream" &&
        supplied.contains("/") && supplied != "binary/octet-stream") {
      return supplied
    }
    return when (fileName.substringAfterLast('.', "").lowercase()) {
      "png" -> "image/png"
      "jpg", "jpeg" -> "image/jpeg"
      "webp" -> "image/webp"
      "gif" -> "image/gif"
      "heic" -> "image/heic"
      "mp4" -> "video/mp4"
      "webm" -> "video/webm"
      "mov" -> "video/quicktime"
      "pdf" -> "application/pdf"
      "txt" -> "text/plain"
      "json" -> "application/json"
      "zip" -> "application/zip"
      else -> supplied ?: "application/octet-stream"
    }
  }

  private fun safeFileName(value: String): String {
    val cleaned = value.substringAfterLast('/').substringAfterLast('\\')
      .replace(Regex("[^A-Za-z0-9._-]"), "_")
      .take(120)
      .trim('.')
    return cleaned.ifBlank { "chatgpt-download" }
  }

  private fun showMessage(message: String) {
    android.os.Handler(context.mainLooper).post {
      Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
  }

  companion object {
    private const val MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L
  }
}
