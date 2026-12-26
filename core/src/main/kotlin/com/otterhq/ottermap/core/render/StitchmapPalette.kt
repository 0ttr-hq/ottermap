// Generated from palette.json by gen_assets.py. Edit the JSON, not this file.
@file:Suppress("MagicNumber")

package com.otterhq.ottermap.core.render

/** Stitchmap UI colours as ARGB ints. */
object StitchmapPalette {
    // ui
    const val FRAME: Int = 0xFF1E1C24.toInt()
    const val PANEL: Int = 0xFF35323E.toInt()
    const val PANEL_HI: Int = 0xFF4A4656.toInt()
    const val OUTLINE: Int = 0xFF0E0D12.toInt()
    const val THREAD: Int = 0xFFF0975A.toInt()
    const val THREAD_HI: Int = 0xFFFFC08A.toInt()
    const val PATINA: Int = 0xFF63C7A8.toInt()
    const val TEXT: Int = 0xFFF4EDE0.toInt()
    const val TEXT_DIM: Int = 0xFFB5AC9E.toInt()
    const val UNEXPLORED: Int = 0xE017161C.toInt()
    const val GRID: Int = 0xE024222B.toInt()
    const val PARCHMENT: Int = 0xFFD6BE96.toInt()
    // radar
    const val RADAR_HOSTILE: Int = 0xFFFF5555.toInt()
    const val RADAR_PASSIVE: Int = 0xFF55FF55.toInt()
    const val RADAR_PLAYER: Int = 0xFF55FFFF.toInt()
    const val RADAR_ITEM: Int = 0xFFFFFF55.toInt()
    const val RADAR_MISC: Int = 0xFFFFFFFF.toInt()
    const val RADAR_ARMORED: Int = 0xFFFFAA00.toInt()
    // waypoint defaults, in cycling order (vanilla dye colours)
    val WAYPOINTS: IntArray = intArrayOf(
        0xFFB02E26.toInt(), // red
        0xFFF9801D.toInt(), // orange
        0xFFFED83D.toInt(), // yellow
        0xFF80C71F.toInt(), // lime
        0xFF3AB3DA.toInt(), // light_blue
        0xFFC74EBD.toInt(), // magenta
        0xFFF38BAA.toInt(), // pink
        0xFFF9FFFE.toInt(), // white
    )
}
