package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightSliderTest {
    @Test
    fun theSliderCoversAllLevelsWithFineStepsAtTheLowEnd() {
        assertEquals(1, lightLevelOf(0f))
        assertEquals(10000, lightLevelOf(1f))
        assertTrue(lightLevelOf(0.1f) <= 101)
        for (level in listOf(1, 25, 3000, 10000)) assertEquals(level, lightLevelOf(lightPositionOf(level)))
    }
}
