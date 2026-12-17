package com.scenecue.data.local

import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.Take
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer

/**
 * G0 JSON snapshot store.
 *
 * Layout:
 *   {root}/projects/{projectId}/plan.v{n}.json
 *   {root}/projects/{projectId}/takes/{takeId}.json
 *   {root}/projects/{projectId}/overrides.json
 *
 * Files are written through a temp file and rename to avoid partial JSON on crash.
 */
class JsonProjectStore(rootDir: File) : ProjectStore {

    private val projectsRoot = File(rootDir, "projects")
    private val mutex = Mutex()

    override suspend fun load(projectId: String): Project? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = projectDir(projectId)
            if (!dir.isDirectory) return@withLock null
            val latest = dir.listFiles { file ->
                file.isFile && PLAN_FILE_PATTERN.matches(file.name)
            }?.maxByOrNull { versionOf(it.name) } ?: return@withLock null
            decodeProject(latest)
        }
    }

    override suspend fun deleteProject(projectId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = projectDir(projectId)
            if (dir.exists() && !dir.deleteRecursively()) {
                throw IOException("Unable to delete project directory: ${dir.absolutePath}")
            }
        }
    }

    override suspend fun listProjects(): List<Project> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!projectsRoot.isDirectory) return@withLock emptyList()
            projectsRoot.listFiles { file -> file.isDirectory }?.mapNotNull { dir ->
                val latestSnapshot = dir.listFiles { file ->
                    file.isFile && PLAN_FILE_PATTERN.matches(file.name)
                }?.maxByOrNull { versionOf(it.name) } ?: return@mapNotNull null
                runCatching { decodeProject(latestSnapshot) }.getOrNull()
            }?.sortedByDescending { maxOf(it.updatedAt, 0L) } ?: emptyList()
        }
    }

    override suspend fun loadLatestProject(): Project? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!projectsRoot.isDirectory) return@withLock null
            val candidates = projectsRoot.listFiles { file -> file.isDirectory }?.mapNotNull { dir ->
                val latestSnapshot = dir.listFiles { file ->
                    file.isFile && PLAN_FILE_PATTERN.matches(file.name)
                }?.maxByOrNull { versionOf(it.name) } ?: return@mapNotNull null
                latestSnapshot to runCatching { decodeProject(latestSnapshot) }.getOrNull()
            } ?: return@withLock null
            candidates
                .filter { it.second != null }
                .maxByOrNull { (file, project) ->
                    maxOf(project?.updatedAt ?: 0L, file.lastModified())
                }
                ?.second
        }
    }

    override suspend fun save(plan: Project) {
        saveSnapshot(plan)
    }

    override suspend fun saveSnapshot(plan: Project) = withContext(Dispatchers.IO) {
        require(plan.planVersion > 0) { "planVersion must be positive" }
        mutex.withLock {
            val target = planFile(plan.id, plan.planVersion)
            writeTextAtomically(target, SceneCueJson.encodeToString(Project.serializer(), plan))
        }
    }

    override suspend fun loadSnapshot(projectId: String, planVersion: Int): Project? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val file = planFile(projectId, planVersion)
                if (!file.isFile) return@withLock null
                decodeProject(file)
            }
        }

    override suspend fun saveTake(take: Take) = withContext(Dispatchers.IO) {
        require(take.id.isNotBlank()) { "take id must not be blank" }
        mutex.withLock {
            val target = File(takeDir(take.projectId), "${take.id}.json")
            writeTextAtomically(target, SceneCueJson.encodeToString(Take.serializer(), take))
        }
    }

    override suspend fun loadTakes(projectId: String): List<Take> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = takeDir(projectId)
            if (!dir.isDirectory) return@withLock emptyList()
            dir.listFiles { file -> file.isFile && file.extension == "json" }
                ?.sortedBy { it.name }
                ?.map { file ->
                    SceneCueJson.decodeFromString(Take.serializer(), file.readText(Charsets.UTF_8))
                }
                ?.sortedBy { it.recordedAt }
                ?: emptyList()
        }
    }

    override suspend fun deleteTake(projectId: String, takeId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = File(takeDir(projectId), "$takeId.json")
            if (file.exists() && !file.delete()) {
                throw IOException("Unable to delete take metadata: ${file.absolutePath}")
            }
        }
    }

    override suspend fun saveShotOverride(override: ShotOverride) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing = readOverrides(override.projectId)
                .filterNot {
                    it.shotId == override.shotId && it.planVersion == override.planVersion
                } + override
            val target = overridesFile(override.projectId)
            writeTextAtomically(
                target,
                SceneCueJson.encodeToString(ListSerializer(ShotOverride.serializer()), existing)
            )
        }
    }

    override suspend fun loadShotOverrides(projectId: String): List<ShotOverride> =
        withContext(Dispatchers.IO) {
            mutex.withLock { readOverrides(projectId) }
        }

    private fun decodeProject(file: File): Project =
        SceneCueJson.decodeFromString(Project.serializer(), file.readText(Charsets.UTF_8))

    private fun readOverrides(projectId: String): List<ShotOverride> {
        val file = overridesFile(projectId)
        if (!file.isFile) return emptyList()
        return SceneCueJson.decodeFromString(
            ListSerializer(ShotOverride.serializer()),
            file.readText(Charsets.UTF_8)
        )
    }

    private fun projectDir(projectId: String): File {
        require(projectId.isNotBlank()) { "projectId must not be blank" }
        require(SAFE_ID.matches(projectId)) { "projectId contains unsupported characters" }
        return File(projectsRoot, projectId)
    }

    private fun planFile(projectId: String, planVersion: Int): File =
        File(projectDir(projectId), "plan.v$planVersion.json")

    private fun takeDir(projectId: String): File = File(projectDir(projectId), "takes")

    private fun overridesFile(projectId: String): File =
        File(projectDir(projectId), "overrides.json")

    private fun writeTextAtomically(target: File, text: String) {
        val parent = target.parentFile ?: throw IOException("Target has no parent: ${target.absolutePath}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create directory: ${parent.absolutePath}")
        }
        val temp = File(parent, "${target.name}.tmp")
        temp.outputStream().bufferedWriter(Charsets.UTF_8).use { it.write(text) }
        if (target.exists() && !target.delete()) {
            temp.delete()
            throw IOException("Unable to replace existing file: ${target.absolutePath}")
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    companion object {
        private val PLAN_FILE_PATTERN = Regex("""plan\.v(\d+)\.json""")
        private val SAFE_ID = Regex("""[A-Za-z0-9._-]+""")

        private fun versionOf(fileName: String): Int =
            PLAN_FILE_PATTERN.matchEntire(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }
}
