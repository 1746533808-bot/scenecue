package com.scenecue.platform.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.scenecue.domain.export.ProjectExportManifest
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ProjectExportResult(
    val success: Boolean,
    val packageDir: String? = null,
    val exportedMediaCount: Int = 0,
    val exportedToGalleryCount: Int = 0,
    val errors: List<String> = emptyList()
) {
    fun summary(): String {
        if (!success) return "导出失败：${errors.joinToString("；").ifBlank { "未知错误" }}"
        val errText = if (errors.isEmpty()) "" else "；部分警告：${errors.joinToString("；")}"
        return "已导出 $exportedMediaCount 个已接受素材（相册 $exportedToGalleryCount 个）；素材包：$packageDir$errText"
    }
}

/**
 * Part 1 product closure export:
 *  - copies accepted Take media into an external app-specific structured package
 *    (media/ + manifest.json + manifest.md);
 *  - inserts accepted media into the system gallery via MediaStore on Android 10+.
 */
class ProjectExporter(private val context: Context) {

    fun export(project: Project, takes: List<Take>): ProjectExportResult {
        val accepted = takes.filter { it.status == TakeStatus.ACCEPTED }
        if (accepted.isEmpty()) {
            return ProjectExportResult(
                success = false,
                errors = listOf("没有已接受（ACCEPTED）的 Take 可导出")
            )
        }
        val errors = mutableListOf<String>()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val base = File(context.getExternalFilesDir(null) ?: context.filesDir, "exports")
        val packageDir = File(base, "${project.id}-$stamp").apply { mkdirs() }
        val mediaDir = File(packageDir, "media").apply { mkdirs() }
        val exportedPaths = LinkedHashMap<String, String>()
        var packageMediaCount = 0
        var galleryCount = 0
        for (take in accepted) {
            val source = resolveMediaFile(take)
            if (source == null || !source.exists() || source.length() == 0L) {
                errors += "素材文件缺失：${take.id}"
                continue
            }
            val ext = when (take.mediaType) {
                ShotMediaType.PHOTO -> "jpg"
                ShotMediaType.VIDEO -> "mp4"
            }
            val safeName = "${take.id}.${ext}"
            val dest = File(mediaDir, safeName)
            try {
                source.copyTo(dest, overwrite = true)
                exportedPaths[take.id] = "media/$safeName"
                packageMediaCount++
            } catch (e: Exception) {
                errors += "复制素材失败 ${take.id}：${e.message ?: e.javaClass.simpleName}"
                continue
            }
            try {
                if (insertIntoGallery(source, take, project)) {
                    galleryCount++
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    errors += "相册写入失败：${take.id}"
                }
            } catch (e: Exception) {
                errors += "相册写入异常 ${take.id}：${e.message ?: e.javaClass.simpleName}"
            }
        }
        try {
            val entries = ProjectExportManifest.acceptedEntries(project, takes, exportedPaths)
            File(packageDir, "manifest.json").writeText(
                ProjectExportManifest.buildJson(project, entries),
                Charsets.UTF_8
            )
            File(packageDir, "manifest.md").writeText(
                ProjectExportManifest.buildMarkdown(project, entries),
                Charsets.UTF_8
            )
        } catch (e: Exception) {
            errors += "写入素材清单失败：${e.message ?: e.javaClass.simpleName}"
        }
        return ProjectExportResult(
            success = packageMediaCount > 0,
            packageDir = packageDir.absolutePath,
            exportedMediaCount = packageMediaCount,
            exportedToGalleryCount = galleryCount,
            errors = errors
        )
    }

    private fun resolveMediaFile(take: Take): File? {
        val rel = take.assetUri.removePrefix("/")
        val direct = File(context.filesDir, rel)
        if (direct.exists()) return direct
        return null
    }

    private fun insertIntoGallery(source: File, take: Take, project: Project): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Legacy public storage requires WRITE_EXTERNAL_STORAGE; export stays in package dir.
            return false
        }
        val isVideo = take.mediaType == ShotMediaType.VIDEO
        val collection: Uri = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val mime = if (isVideo) "video/mp4" else "image/jpeg"
        val ext = if (isVideo) "mp4" else "jpg"
        val dir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val displayName = sanitizeFileName("${project.title}_${take.id.take(12)}.$ext")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/SceneCue")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            } ?: return false
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            true
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").take(120).ifBlank { "scenecue_media" }
}
