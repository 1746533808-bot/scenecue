package com.scenecue.domain.engine

import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.Project

/** Read-only inputs the reducer needs; supplied by DirectorEngine. */
data class DirectorContext(
    val plan: Project? = null,
    val coverage: CoverageReport? = null
)
