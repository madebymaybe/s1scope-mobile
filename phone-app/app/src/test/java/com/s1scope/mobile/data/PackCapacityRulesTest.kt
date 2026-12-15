package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The capacity field's parse/normalise logic. The ViewModel only maps this
 * result to state, so the interesting cases (empty, comma, invalid) live here.
 */
class PackCapacityRulesTest {

    @Test
    fun `an empty or blank field clears the capacity`() {
        assertEquals(PackCapacityResult.Cleared, PackCapacityRules.parse(""))
        assertEquals(PackCapacityResult.Cleared, PackCapacityRules.parse("   "))
    }

    @Test
    fun `a positive number is saved with its normalised display`() {
        assertEquals(PackCapacityResult.Saved(1170.0, "1170"), PackCapacityRules.parse("1170"))
        assertEquals(PackCapacityResult.Saved(540.5, "540.5"), PackCapacityRules.parse(" 540.50 "))
    }

    @Test
    fun `a comma is accepted as the decimal separator`() {
        assertEquals(PackCapacityResult.Saved(540.5, "540.5"), PackCapacityRules.parse("540,5"))
    }

    @Test
    fun `zero negative and non-numeric entries are rejected inline`() {
        for (raw in listOf("0", "-5", ".", "1.2.3", "abc", "NaN", "Infinity")) {
            val result = PackCapacityRules.parse(raw)
            assertEquals(
                "input '$raw'",
                PackCapacityResult.Invalid(PackCapacityRules.INVALID_MESSAGE),
                result,
            )
        }
    }

    @Test
    fun `format is a plain decimal without exponent or trailing zeros`() {
        assertEquals("1170", PackCapacityRules.format(1170.0))
        assertEquals("540.5", PackCapacityRules.format(540.50))
        assertEquals("0.1", PackCapacityRules.format(0.1))
        assertEquals("1000", PackCapacityRules.format(1000.0))
    }

    @Test
    fun `parsing then formatting round-trips what the field shows after save`() {
        val saved = PackCapacityRules.parse("1,5") as PackCapacityResult.Saved
        assertEquals("1.5", saved.display)
        assertEquals(saved, PackCapacityRules.parse(saved.display))
    }
}
