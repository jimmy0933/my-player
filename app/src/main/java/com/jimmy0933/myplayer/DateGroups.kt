package com.jimmy0933.myplayer

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Day headers for the "日期分組" sort, like the phone's own gallery. */
object DateGroups {
    data class Header(val key: String, val label: String, val firstIndex: Int)

    /** One header where each new day starts; [dates] are epoch seconds in display order. */
    fun headers(dates: List<Long>, zone: ZoneId = ZoneId.systemDefault(),
                today: LocalDate = LocalDate.now(zone)): List<Header> {
        val result = mutableListOf<Header>()
        var previous: LocalDate? = null
        dates.forEachIndexed { index, seconds ->
            val day = Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate()
            if (day != previous) {
                result += Header(day.toString(), label(day, today), index)
                previous = day
            }
        }
        return result
    }

    fun label(day: LocalDate, today: LocalDate): String = when {
        day == today -> "今天"
        day == today.minusDays(1) -> "昨天"
        day.year == today.year -> "${day.monthValue}月${day.dayOfMonth}日"
        else -> "${day.year}年${day.monthValue}月${day.dayOfMonth}日"
    }

    /** Grid position of media [mediaIndex] once the day headers are inserted. */
    fun gridIndex(mediaIndex: Int, headers: List<Header>): Int =
        mediaIndex + headers.count { it.firstIndex <= mediaIndex }
}
