package studio.recap.android.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

data class PublishedMediaResult(
    val uri: Uri?,
    val displayLocation: String,
)

/**
 * Publishes exported `.mp4` videos into the public Android Gallery (`Movies/RecapStudio/<movie>/`)
 * using Scoped Storage `MediaStore` on Android 10+ (zero `WRITE_EXTERNAL_STORAGE` permission).
 */
object MediaStorePublisher {

    fun publishVideoToGallery(
        context: Context,
        sourceFile: File,
        movieFolderName: String,
        displayFileName: String,
    ): PublishedMediaResult {
        val appContext = context.applicationContext
        val safeFolder = sanitizeSegment(movieFolderName).ifBlank { "RecapExport" }
        val safeFile = sanitizeFileName(displayFileName)
        val relativePath = "${Environment.DIRECTORY_MOVIES}/RecapStudio/$safeFolder"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, safeFile)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }

            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val insertedUri = resolver.insert(collection, values)
                ?: return PublishedMediaResult(null, sourceFile.parent ?: relativePath)

            return try {
                resolver.openOutputStream(insertedUri)?.use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } ?: error("Unable to open MediaStore output stream")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(insertedUri, doneValues, null, null)
                PublishedMediaResult(insertedUri, relativePath)
            } catch (_: Exception) {
                runCatching { resolver.delete(insertedUri, null, null) }
                PublishedMediaResult(null, sourceFile.parent ?: relativePath)
            }
        }

        MediaScannerConnection.scanFile(
            appContext,
            arrayOf(sourceFile.absolutePath),
            arrayOf("video/mp4"),
            null,
        )
        return PublishedMediaResult(Uri.fromFile(sourceFile), sourceFile.parent ?: relativePath)
    }

    internal fun sanitizeSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(48)

    internal fun sanitizeFileName(raw: String): String {
        val base = raw.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_')
        return if (base.endsWith(".mp4", ignoreCase = true)) base else "$base.mp4"
    }
}
