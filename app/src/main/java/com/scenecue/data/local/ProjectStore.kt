package com.scenecue.data.local

import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.Take

/**
 * G0 persistence boundary. JSON file implementation lives in JsonProjectStore.
 * A Room implementation can replace it later without changing domain modules.
 */
interface ProjectStore {
    suspend fun load(projectId: String): Project?
    suspend fun listProjects(): List<Project>
    suspend fun loadLatestProject(): Project?
    suspend fun save(plan: Project)
    suspend fun saveSnapshot(plan: Project)
    suspend fun loadSnapshot(projectId: String, planVersion: Int): Project?
    suspend fun saveTake(take: Take)
    suspend fun loadTakes(projectId: String): List<Take>
    suspend fun deleteTake(projectId: String, takeId: String)
    suspend fun saveShotOverride(override: ShotOverride)
    suspend fun loadShotOverrides(projectId: String): List<ShotOverride>
    suspend fun deleteProject(projectId: String)
}
