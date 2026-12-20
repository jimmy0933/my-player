package com.jimmy0933.myplayer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class DateGroupsTest {
    private val zone = ZoneOffset.ofHours(8)
    private val today = LocalDate.of(2026, 12, 20)
    private fun at(y: Int, m: Int, d: Int, hour: Int = 12) =
        LocalDate.of(y, m, d).atTime(hour, 0).toEpochSecond(zone)

    @Test
    fun oneHeaderPerDayWithLabels() {
        val dates = listOf(at(2026, 12, 20, 9), at(2026, 12, 20, 8), at(2026, 12, 19),
            at(2026, 11, 22), at(2025, 11, 3))
        val headers = DateGroups.headers(dates, zone, today)
        assertEquals(listOf("今天", "昨天", "11月22日", "2025年11月3日"), headers.map { it.label })
        assertEquals(listOf(0, 2, 3, 4), headers.map { it.firstIndex })
    }

    @Test
    fun gridIndexCountsHeadersAbove() {
        val headers = DateGroups.headers(
            listOf(at(2026, 12, 20), at(2026, 12, 20), at(2026, 12, 18)), zone, today)
        assertEquals(1, DateGroups.gridIndex(0, headers))
        assertEquals(2, DateGroups.gridIndex(1, headers))
        assertEquals(4, DateGroups.gridIndex(2, headers))
    }
}
