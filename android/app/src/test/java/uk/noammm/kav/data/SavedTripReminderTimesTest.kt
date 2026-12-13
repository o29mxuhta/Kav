package uk.noammm.kav.data

import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class SavedTripReminderTimesTest {
    private val t = SavedTripReminderTimes
    private fun at(day: String, time: String) = t.on(LocalDate.parse(day), LocalTime.parse(time))

    @Test fun usesPlannedDepartureAndRejectsPastReminder() {
        val departure = at("2026-12-14", "07:35")
        val reminder = at("2026-12-14", "07:20")
        assertEquals(reminder, t.at(departure, 15))
        assertTrue(t.canSet(departure, 15, reminder - 1))
        assertFalse(t.canSet(departure, 15, reminder))
        assertFalse(t.canSet(departure, 0, reminder - 1))
        assertFalse(t.due(departure, 15, departure))
        assertTrue(t.due(departure, 15, reminder))
    }

    @Test fun sundayToThursdayAndNoNextDepartureSubstitution() {
        val thursday = at("2026-12-17", "07:35")
        val sunday = at("2026-12-20", "07:35")
        assertEquals(sunday, t.nextWeekday(thursday, thursday, 15, thursday))
        val monday = at("2026-12-21", "07:35")
        assertEquals(monday, t.nextWeekday(thursday, sunday, 15, thursday))
        assertFalse(t.matches(at("2026-12-21", "07:36"), monday))
        assertTrue(t.matches(monday + 59, monday))
    }

    @Test fun preservesIsraelWallTimeAcrossDaylightSaving() {
        val thursday = at("2026-03-26", "07:35")
        val sunday = at("2026-03-29", "07:35")
        assertEquals(sunday, t.nextWeekday(thursday, thursday, 15, thursday))
        assertEquals(71 * 3600L, sunday - thursday)
    }

    @Test fun nextWeekdayRequiresFutureReminderEvenWhenOffsetCrossesMidnight() {
        val sunday = at("2026-12-20", "00:10")
        val saturday = at("2026-12-19", "23:30")
        assertEquals(at("2026-12-19", "23:25"), t.at(sunday, 45))
        assertEquals(at("2026-12-21", "00:10"), t.nextWeekday(sunday, 0, 45, saturday))
    }
}
