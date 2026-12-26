package com.otterhq.ottermap.core.platform

data class BackendStats(
    val capturedChunks: Long,
    val tileCacheVersion: Long,
    val activeServerId: String
)
