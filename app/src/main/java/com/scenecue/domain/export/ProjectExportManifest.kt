package com.scenecue.domain.export

import com.scenecue.domain.model.Project
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ExportTakeEntry(
    val takeId: String,
    val shotId: String,
    val shotTitle: String,
    val sceneTitle: String,
    val mediaType: String,
    val durationMs: Long?,
    val recordedAt: Long,
    val assetUri: String,
    val exportedMediaPath: String?
)

object ProjectExportManifest {

    fun acceptedEntries(project: Project, takes: List<Take>, exportedPaths: Map<String, String>): List<ExportTakeEntry> {
        val sceneTitles = project.scenes.associate { it.id to it.title }
        val shotInfo = project.scenes.flatMap { scene ->
            scene.shots.map { shot -> shot.id to (scene.title to shot.title) }
        }.toMap()
        return takes.filter { it.status == TakeStatus.ACCEPTED }.map { take ->
            val (sceneTitle, shotTitle) = shotInfo[take.shotId] ?: (sceneTitles[take.sceneId] ?: "") to ""
            ExportTakeEntry(
                takeId = take.id,
                shotId = take.shotId,
                shotTitle = shotTitle,
                sceneTitle = sceneTitle,
                mediaType = take.mediaType.name,
                durationMs = take.durationMs,
                recordedAt = take.recordedAt,
                assetUri = take.assetUri,
                exportedMediaPath = exportedPaths[take.id]
            )
        }
    }

    fun buildJson(project: Project, entries: List<ExportTakeEntry>): String = buildJsonObject {
        put("formatVersion", "1.0")
        put("projectId", project.id)
        put("title", project.title)
        put("brief", project.brief)
        put("goal", project.goal)
        put("planVersion", project.planVersion)
        put("targetDurationSec", project.targetDurationSec)
        put("exportedAtMs", System.currentTimeMillis())
        put("scenes", buildJsonArray {
            project.scenes.sortedBy { it.order }.forEach { scene ->
                add(buildJsonObject {
                    put("sceneId", scene.id)
                    put("order", scene.order)
                    put("title", scene.title)
                    put("description", scene.description)
                    put("shots", buildJsonArray {
                        scene.shots.sortedBy { it.order }.forEach { shot ->
                            val shotTakes = entries.filter { it.shotId == shot.id }
                            add(buildJsonObject {
                                put("shotId", shot.id)
                                put("order", shot.order)
                                put("title", shot.title)
                                put("required", shot.required)
                                put("shotType", shot.shotType.name)
                                put("angle", shot.angle.name)
                                put("purpose", shot.purpose?.let { JsonPrimitive(it) } ?: JsonNull)
                                put("requirements", buildJsonArray { shot.requirements.forEach { add(JsonPrimitive(it)) } })
                                put("acceptanceNotes", buildJsonArray { shot.acceptanceNotes.forEach { add(JsonPrimitive(it)) } })
                                put("takeIds", buildJsonArray { shotTakes.forEach { add(JsonPrimitive(it.takeId)) } })
                            })
                        }
                    })
                })
            }
        })
        put("takes", buildJsonArray {
            entries.forEach { entry ->
                add(buildJsonObject {
                    put("takeId", entry.takeId)
                    put("sceneTitle", entry.sceneTitle)
                    put("shotTitle", entry.shotTitle)
                    put("mediaType", entry.mediaType)
                    put("durationMs", entry.durationMs?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("recordedAt", entry.recordedAt)
                    put("assetUri", entry.assetUri)
                    put("exportedMediaPath", entry.exportedMediaPath?.let { JsonPrimitive(it) } ?: JsonNull)
                })
            }
        })
    }.toString()

    fun buildMarkdown(project: Project, entries: List<ExportTakeEntry>): String = buildString {
        appendLine("# ${project.title}")
        appendLine()
        appendLine("- Project ID: `${project.id}`")
        appendLine("- Plan version: ${project.planVersion}")
        appendLine("- Brief: ${project.brief}")
        appendLine("- Goal: ${project.goal}")
        appendLine("- Target duration: ${project.targetDurationSec}s")
        appendLine("- Exported takes: ${entries.size}")
        appendLine()
        project.scenes.sortedBy { it.order }.forEach { scene ->
            appendLine("## ${scene.order}. ${scene.title}")
            val sceneDescription = scene.description.orEmpty()
            if (sceneDescription.isNotBlank()) appendLine()
            if (sceneDescription.isNotBlank()) appendLine(sceneDescription)
            appendLine()
            scene.shots.sortedBy { it.order }.forEach { shot ->
                val shotEntries = entries.filter { it.shotId == shot.id }
                appendLine("### ${shot.order}. ${shot.title}（${if (shot.required) "必需" else "可选"} · ${shot.shotType} / ${shot.angle}）")
                if (shot.requirements.isNotEmpty()) {
                    appendLine("- 要求：${shot.requirements.joinToString("；")}")
                }
                if (shot.acceptanceNotes.isNotEmpty()) {
                    appendLine("- 验收：${shot.acceptanceNotes.joinToString("；")}")
                }
                if (shotEntries.isEmpty()) {
                    appendLine("- 已接受素材：无")
                } else {
                    shotEntries.forEach { entry ->
                        val dur = entry.durationMs?.let { " ${it}ms" } ?: ""
                        appendLine("- 素材：`${entry.exportedMediaPath ?: entry.assetUri}` (${entry.mediaType}$dur)")
                    }
                }
                appendLine()
            }
        }
        if (entries.isNotEmpty()) {
            appendLine("## 导出素材列表")
            entries.forEach { entry ->
                appendLine("- [${entry.mediaType}] ${entry.sceneTitle} / ${entry.shotTitle}: `${entry.exportedMediaPath ?: entry.assetUri}`")
            }
        }
    }
}
