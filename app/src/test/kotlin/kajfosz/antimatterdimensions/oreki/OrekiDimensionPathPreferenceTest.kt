package kajfosz.antimatterdimensions.oreki

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证分叉偏好初始化与 EC11/12 洗点后的切换条件。 */
class OrekiDimensionPathPreferenceTest {
    @Test
    fun `empty preference and no dimension study is seeded`() {
        assertTrue(
            OrekiEternity.shouldSeedDimensionPathPreference(
                preferredPaths = emptyList(),
                purchasedStudies = listOf(11, 21, 31, 41),
            ),
        )
    }

    @Test
    fun `existing choice purchased path and unknown state fail closed`() {
        assertFalse(seed(preferredPaths = listOf(1)))
        assertFalse(seed(preferredPaths = listOf(2)))
        assertFalse(seed(purchasedStudies = listOf(11, 21, 31, 41, 71)))
        assertFalse(seed(preferredPaths = null))
        assertFalse(seed(purchasedStudies = null))
    }

    @Test
    fun `deep challenges switch stale preferences only before purchasing a path`() {
        assertTrue(OrekiEternity.shouldSeedDimensionPathPreference(listOf(1), emptyList(), targetEc = 12))
        assertTrue(OrekiEternity.shouldSeedDimensionPathPreference(listOf(3), emptyList(), targetEc = 11))
        assertFalse(OrekiEternity.shouldSeedDimensionPathPreference(listOf(3), emptyList(), targetEc = 12))
        assertFalse(OrekiEternity.shouldSeedDimensionPathPreference(listOf(1), listOf(71), targetEc = 12))
    }

    private fun seed(
        preferredPaths: List<Int>? = emptyList(),
        purchasedStudies: List<Int>? = listOf(11, 21, 31, 41),
    ): Boolean = OrekiEternity.shouldSeedDimensionPathPreference(
        preferredPaths = preferredPaths,
        purchasedStudies = purchasedStudies,
    )
}
