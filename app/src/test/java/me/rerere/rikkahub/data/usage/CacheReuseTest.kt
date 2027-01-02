package me.rerere.rikkahub.data.usage

import org.junit.Assert.*
import org.junit.Test

class CacheReuseTest {
    @Test
    fun `growing requests reuse all previous input and aggregate by token weight`() {
        val ideal = (2..10).map { n -> CacheReuseTotals(n * 1000L, n * 1000L, 1) }
            .fold(CacheReuseTotals(), CacheReuseTotals::plus)
        assertEquals(54000L, ideal.reusableInputTokens)
        assertEquals(9L, ideal.samples)
        assertEquals(1.0, ideal.efficiency!!, 0.0)
        val actual = CacheReuseTotals(9000, 10000, 1) + CacheReuseTotals(500, 1000, 1)
        assertEquals(9500.0 / 11000, actual.efficiency!!, 0.000001)
        assertNotEquals(0.7, actual.efficiency!!, 0.000001)
    }

    @Test
    fun `missing history is unknown while measured zero and extra cached output remain measurable`() {
        assertNull(CacheReuseTotals().efficiency)
        assertEquals(0.0, CacheReuseTotals(0, 5000, 1).efficiency!!, 0.0)
        assertEquals(1.1, CacheReuseTotals(5500, 5000, 1).efficiency!!, 0.0)
    }

    @Test
    fun `filters and detail keys match usage groups even when api model names change`() {
        val groups = listOf(
            CacheReuseGroup("p1", "m1", "api-old", CacheReuseTotals(4800, 5000, 1)),
            CacheReuseGroup("p1", "m1", "api-new", CacheReuseTotals(1000, 2000, 1)),
            CacheReuseGroup("p1", "m2", "api-2", CacheReuseTotals(0, 1000, 1)),
            CacheReuseGroup("p2", "m1", "api-other", CacheReuseTotals(1000, 1000, 1)),
        )
        val selected = filterCacheReuseGroups(groups, UsageFilter(providerId = "p1", modelKey = "p1:m1"))
        assertEquals(2, selected.size)
        val provider = cacheReuseRows(selected, UsageGrouping.PROVIDER)
        assertEquals(setOf("p1"), provider.keys)
        assertEquals(5800.0 / 7000, provider.getValue("p1").efficiency!!, 0.000001)
        val models = cacheReuseRows(selected, UsageGrouping.MODEL)
        assertEquals(setOf("p1\u001fm1\u001fapi-old", "p1\u001fm1\u001fapi-new"), models.keys)
        assertEquals(0.96, models.getValue("p1\u001fm1\u001fapi-old").efficiency!!, 0.0)
        assertTrue(filterCacheReuseGroups(groups, UsageFilter(providerId = "missing")).isEmpty())
    }
}
