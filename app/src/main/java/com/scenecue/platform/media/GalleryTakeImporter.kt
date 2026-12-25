package com.scenecue.platform.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.scenecue.domain.model.CameraMode
import com.scenecue.domain.model.CaptureMeta
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import java.io.File
import java.util.UUID

data class ImportedVideoMeta(
    val displayName: String,
    val relativeAssetUri: String,
    val durationMs: Long?,
    val hasAudio: Boolean
)

/**
 * Copies user-selected gallery videos into the app-private project media directory and probes
 * duration/audio metadata so they participate identically in Coverage, Story Gap analysis,
 * and Rough Cut MP4 assembly.
 */
class GalleryTakeImporter(private val context: Context) {

    fun importVideo(projectId: String, contentUriString: String): ImportedVideoMeta? {
        val uri = runCatching { Uri.parse(contentUriString) }.getOrNull() ?: return null
        val mediaDir = File(context.filesDir, "projects/$projectId/media").apply { mkdirs() }
        val takeId = "take-${UUID.randomUUID()}"
        val destFile = File(mediaDir, "$takeId.mp4")
        val copied = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            destFile.exists() && destFile.length() > 0L
        } catch (_: Exception) {
            runCatching { destFile.delete() }
            false
        }
        if (!copied) return null

        val displayName = queryDisplayName(uri) ?: destFile.nameWithoutExtension
        val (durationMs, hasAudio) = probeVideo(destFile)
        val relPath = "projects/$projectId/media/${destFile.name}"
        return ImportedVideoMeta(
            displayName = displayName,
            relativeAssetUri = relPath,
            durationMs = durationMs,
            hasAudio = hasAudio
        )
    }

    fun toAcceptedTake(
        projectId: String,
        planVersion: Int,
        sceneId: String,
        shotId: String,
        imported: ImportedVideoMeta,
        nowMs: Long = System.currentTimeMillis()
    ): Take = Take(
        id = "take-${UUID.randomUUID()}",
        projectId = projectId,
        sceneId = sceneId,
        shotId = shotId,
        planVersion = planVersion,
        assetUri = imported.relativeAssetUri,
        mediaType = ShotMediaType.VIDEO,
        durationMs = imported.durationMs,
        recordedAt = nowMs,
        capture = CaptureMeta(
            cameraMode = CameraMode.IMPORTED,
            hasAudio = imported.hasAudio
        ),
        status = TakeStatus.ACCEPTED,
        userNote = "相册导入：${imported.displayName}"
    )

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.substringBeforeLast('.') else null
            }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun probeVideo(file: File): Pair<Long?, Boolean> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            dur to hasAudio
        } catch (_: Exception) {
            null to false
        } finally {
            runCatching { retriever.release() }
        }
    }
}
