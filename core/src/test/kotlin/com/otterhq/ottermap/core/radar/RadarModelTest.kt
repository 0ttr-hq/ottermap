package com.otterhq.ottermap.core.radar

import com.otterhq.ottermap.core.config.OtterMapConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RadarModelTest {
    @Test
    fun filtersByConfigRangeSmoothsAndSnapsTeleports() {
        val model = RadarModel()
        val cfg = OtterMapConfig.RadarConfig(
            enabled = true,
            range = 32,
            showPlayers = true,
            showHostile = true,
            showPassive = false,
            showItems = false,
            showMisc = false
        )

        val first = model.update(
            samples = listOf(
                RawEntitySample(1, ContactKind.PLAYER, "Alice", 10.0, 64.0, 0.0, 20f, 20f, 12),
                RawEntitySample(2, ContactKind.HOSTILE, "Zombie", 5.0, 64.0, 5.0, 10f, 20f, 0),
                RawEntitySample(3, ContactKind.PASSIVE, "Cow", 2.0, 64.0, 2.0, 10f, 10f, 0),
                RawEntitySample(4, ContactKind.PLAYER, "Far", 100.0, 64.0, 0.0, 20f, 20f, 0)
            ),
            selfX = 0.0,
            selfZ = 0.0,
            config = cfg
        )
        assertEquals(2, first.size)
        assertTrue(first.first { it.entityId == 1 }.isArmoredPlayer)
        assertEquals("", first.first { it.entityId == 2 }.label)

        val smoothed = model.update(
            samples = listOf(
                RawEntitySample(1, ContactKind.PLAYER, "Alice", 14.0, 64.0, 0.0, 20f, 20f, 12)
            ),
            selfX = 0.0,
            selfZ = 0.0,
            config = cfg
        )
        assertEquals(11.8, smoothed.single().x, 0.001)

        val snapped = model.update(
            samples = listOf(
                RawEntitySample(1, ContactKind.PLAYER, "Alice", 28.0, 64.0, 0.0, 20f, 20f, 12)
            ),
            selfX = 0.0,
            selfZ = 0.0,
            config = cfg
        )
        assertEquals(28.0, snapped.single().x, 0.001)
    }
}
