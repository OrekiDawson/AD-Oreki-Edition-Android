package kajfosz.antimatterdimensions.oreki

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** EC 切换与现实重置后的 Break 恢复目标判据。 */
class OrekiBreakRecoveryTest {
    private fun settle(
        hasReachedEternityOrReality: Boolean = true,
        broken: Boolean = false,
        inChallenge: Boolean = false,
        canBigCrunch: Boolean = true,
        canEternity: Boolean = false,
        canAdvanceBreak: () -> Boolean = { true },
    ): Boolean = OrekiCrunchPolicy.shouldSettleBreakRecovery(
        hasReachedEternityOrReality = hasReachedEternityOrReality,
        broken = broken,
        inChallenge = inChallenge,
        canBigCrunch = canBigCrunch,
        canEternity = canEternity,
        canAdvanceBreak = canAdvanceBreak,
    )

    @Test
    fun crunchThatAdvancesBreakSettlesEarly() {
        assertTrue(settle())
    }

    @Test
    fun crunchThatDoesNotAdvanceBreakDoesNotSettle() {
        assertFalse(settle(canAdvanceBreak = { false }))
    }

    @Test
    fun blockersAndEarlyGameDoNotSettle() {
        assertFalse(settle(hasReachedEternityOrReality = false))
        assertFalse(settle(broken = true))
        assertFalse(settle(inChallenge = true))
        assertFalse(settle(canBigCrunch = false))
        assertFalse(settle(canEternity = true))
    }
}
