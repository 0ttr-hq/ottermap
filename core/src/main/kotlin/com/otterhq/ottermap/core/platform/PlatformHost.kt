package com.otterhq.ottermap.core.platform

import com.otterhq.ottermap.core.model.DimensionId
import java.nio.file.Path

interface PlatformHost {
    val gameDir: Path
    val configDir: Path
    fun currentServerId(): String
    fun currentDimension(): DimensionId
    fun warn(message: String)
    fun info(message: String)
}
