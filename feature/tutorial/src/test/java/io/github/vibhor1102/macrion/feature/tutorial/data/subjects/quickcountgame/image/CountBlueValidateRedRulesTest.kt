package io.github.vibhor1102.macrion.feature.tutorial.data.subjects.quickcountgame.image

import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.subject.quickclickgame.QuickClickGameTargetType
import org.junit.Assert.assertEquals
import org.junit.Test

class CountBlueValidateRedRulesTest {

    @Test
    fun `red press rewards exact count and penalizes over-counting with floor`() {
        val rules = CountBlueValidateRedRules()
        rules.onStart()

        // Exact count (10 blue -> +10)
        repeat(10) { rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_BLUE) }
        rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_RED)
        assertEquals(10, rules.getScore())

        // Under-count (8 blue -> +8, total 18)
        repeat(8) { rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_BLUE) }
        rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_RED)
        assertEquals(18, rules.getScore())

        // Slight over-count (12 blue -> 10 - abs(10 - 12) = +8, total 26)
        repeat(12) { rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_BLUE) }
        rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_RED)
        assertEquals(26, rules.getScore())

        // Heavy over-count (25 blue -> 10 - abs(10 - 25) = -5, total 21)
        repeat(25) { rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_BLUE) }
        rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_RED)
        assertEquals(21, rules.getScore())

        // Clamped penalty (35 blue -> coerced to -10, total 11)
        repeat(35) { rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_BLUE) }
        rules.onTargetHit(emptyMap(), QuickClickGameTargetType.IMAGE_RED)
        assertEquals(11, rules.getScore())
    }
}
