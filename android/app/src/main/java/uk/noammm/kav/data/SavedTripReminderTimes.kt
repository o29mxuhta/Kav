package uk.noammm.kav.data

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal object SavedTripReminderTimes {
    val zone: ZoneId = ZoneId.of("Asia/Jerusalem")
    fun date(epoch: Long): LocalDate = Instant.ofEpochSecond(epoch).atZone(zone).toLocalDate()
    fun time(epoch: Long): LocalTime = Instant.ofEpochSecond(epoch).atZone(zone).toLocalTime().withSecond(0).withNano(0)
    fun on(date: LocalDate, time: LocalTime): Long = date.atTime(time).atZone(zone).toEpochSecond()
    fun repeatsOn(date: LocalDate): Boolean = date.dayOfWeek != DayOfWeek.FRIDAY && date.dayOfWeek != DayOfWeek.SATURDAY
    fun nextWeekday(anchor: Long, after: Long, minutes: Int, now: Long): Long {
        val first = if (after == 0L) date(anchor) else date(after).plusDays(1)
        return generateSequence(maxOf(first, date(now))) { it.plusDays(1) }.filter(::repeatsOn).map {
            on(it, time(anchor))
        }.first { canSet(it, minutes, now) }
    }
    fun matches(planned: Long, anchor: Long): Boolean = planned > 0 && planned / 60 == anchor / 60
    fun at(departure: Long, minutes: Int): Long = departure - minutes * 60L
    fun canSet(departure: Long, minutes: Int, now: Long): Boolean = minutes in 1..1440 && at(departure, minutes) > now
    fun due(departure: Long, minutes: Int, now: Long): Boolean = now >= at(departure, minutes) && now < departure
}
