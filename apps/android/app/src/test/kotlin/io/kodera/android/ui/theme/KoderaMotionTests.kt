package io.kodera.android.ui.theme

import io.kodera.tokens.KoderaTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoderaMotionTests {
    @Test
    fun respectsAndroidAnimatorDurationScaleForReducedMotion() {
        assertFalse(KoderaMotion.shouldAnimate(0.0f))
        assertFalse(KoderaMotion.shouldAnimate(-1.0f))
        assertTrue(KoderaMotion.shouldAnimate(0.5f))
        assertTrue(KoderaMotion.shouldAnimate(1.0f))
    }

    @Test
    fun springSpecsMatchGeneratedDesignTokens() {
        val snappy = KoderaMotion.snappySpring<Float>()
        assertEquals(KoderaTokens.Motion.snappy.dampingRatio, snappy.dampingRatio, 0.0001f)
        assertEquals(KoderaTokens.Motion.snappy.stiffness, snappy.stiffness, 0.0001f)

        val gentle = KoderaMotion.gentleSpring<Float>()
        assertEquals(KoderaTokens.Motion.gentle.dampingRatio, gentle.dampingRatio, 0.0001f)
        assertEquals(KoderaTokens.Motion.gentle.stiffness, gentle.stiffness, 0.0001f)
    }

    @Test
    fun defaultActiveThemeUsesLinearDarkPrecisionInDarkMode() {
        assertEquals(KoderaTokens.Theme.Dark, resolveActiveTheme(darkTheme = true))
        assertEquals(KoderaTokens.Theme.Light, resolveActiveTheme(darkTheme = false))
    }
}
