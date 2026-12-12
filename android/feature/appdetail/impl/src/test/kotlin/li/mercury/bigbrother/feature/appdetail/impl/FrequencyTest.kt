/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.feature.appdetail.impl

import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.Occasions
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.testing.data.testAccess
import li.mercury.bigbrother.core.ui.DataCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FrequencyTest {
    @Test
    fun givenOccasionsOnSomeDays_whenShownForAWeek_thenCountsTheDaysOfTheWeek() {
        // The last 24 hours, 2 and 6 days before, and 9 days before, which is
        // not in the week.
        val occasions = Occasions(days = 0b10_0100_0101, hours = 0b1)

        assertEquals(Frequency.DaysOfWeek(3), frequency(occasions, TimeRange.WEEK))
    }

    @Test
    fun givenOccasionsOnEachDay_whenShownForAWeek_thenEveryDay() {
        assertEquals(Frequency.EveryDay, frequency(Occasions(days = 0b111_1111, hours = 0), TimeRange.WEEK))
    }

    @Test
    fun givenOccasionsOnlyWhereTheWeekStarts_whenShownForAWeek_thenCountsThatDay() {
        // The 24 hours the week's first, partial hour ends.
        assertEquals(Frequency.DaysOfWeek(1), frequency(Occasions(days = 1L shl 7, hours = 0), TimeRange.WEEK))
    }

    @Test
    fun givenOccasionsOnTheDaysAfterTheWeekStarts_whenShownForAWeek_thenEveryDay() {
        assertEquals(Frequency.EveryDay, frequency(Occasions(days = 0b1111_1110, hours = 0), TimeRange.WEEK))
    }

    @Test
    fun givenOccasionsInSomeHours_whenShownForADay_thenCountsTheHoursOfTheDay() {
        // The hour before the current one, 23 hours before it, and 30 hours
        // before it, which is not in the day.
        val occasions = Occasions(days = 0b11, hours = (1L shl 1) or (1L shl 23) or (1L shl 30))

        assertEquals(Frequency.HoursOfDay(2), frequency(occasions, TimeRange.DAY))
    }

    @Test
    fun givenOccasionsInEachHour_whenShownForADay_thenEveryHour() {
        val occasions = Occasions(days = 0b1, hours = (1L shl 24) - 1)

        assertEquals(Frequency.EveryHour, frequency(occasions, TimeRange.DAY))
    }

    @Test
    fun givenAnOccasionInTheHourTheDayStarts_whenShownForADay_thenCountsThatHour() {
        assertEquals(Frequency.HoursOfDay(1), frequency(Occasions(days = 0b10, hours = 1L shl 24), TimeRange.DAY))
    }

    @Test
    fun givenOccasionsInTheFirstAndEachLaterHour_whenShownForADay_thenEveryHour() {
        assertEquals(Frequency.EveryHour, frequency(Occasions(days = 0b11, hours = (1L shl 25) - 1), TimeRange.DAY))
    }

    @Test
    fun givenOccasionsOverAMonth_whenShownWithoutLimit_thenCountsEveryDay() {
        val occasions = Occasions(days = 1L or (1L shl 6) or (1L shl 29), hours = 0b1)

        assertEquals(Frequency.Days(3), frequency(occasions, TimeRange.ALL))
    }

    @Test
    fun givenOccasions_whenShownForAnHour_thenSaysNothing() {
        assertNull(frequency(Occasions(days = 0b1, hours = 0b1), TimeRange.HOUR))
    }

    @Test
    fun givenRecordsOfAnOlderModule_whenShownInAnyRange_thenSaysNothing() {
        for (range in TimeRange.entries) assertNull(frequency(Occasions.NONE, range), range.name)
    }

    @Test
    fun givenTwoRecordsOnTheSameDay_whenGrouped_thenTheDayCountsOnce() {
        val group = TopicGroup(
            topic = "android_id",
            accesses = listOf(
                androidId("setting:secure/android_id", Occasions(days = 0b1, hours = 0b1)),
                androidId("binder:android.os.IDeviceIdentifiersPolicyService/getSerial", Occasions(days = 0b101, hours = 0b10)),
            ),
            category = DataCategory.DEVICE_IDS,
            source = RecordSource.APP,
        )

        assertEquals(Frequency.DaysOfWeek(2), frequency(group.allowedOn, TimeRange.WEEK))
        assertEquals(Frequency.HoursOfDay(2), frequency(group.allowedOn, TimeRange.DAY))
    }

    @Test
    fun givenRefusedRecords_whenGrouped_thenRefusalsCountedApart() {
        val refused = androidId("setting:secure/android_id", Occasions.NONE)
            .copy(allowed = 0, denied = 4, deniedOn = Occasions(days = 0b110, hours = 0))
        val group = TopicGroup("android_id", listOf(refused), DataCategory.DEVICE_IDS, RecordSource.APP)

        assertNull(frequency(group.allowedOn, TimeRange.WEEK))
        assertEquals(Frequency.DaysOfWeek(2), frequency(group.deniedOn, TimeRange.WEEK))
    }

    @Test
    fun givenASensorTurnedOnOnceAndConnectedDaily_whenGrouped_thenCountsTheDayItWasOn() {
        val connected = testAccess("binder:android.gui.SensorServer/createSensorEventConnection", action = Action.CALL)
            .copy(topic = "sensors", allowedOn = Occasions(days = 0b111_1111, hours = 0b1))
        val turnedOn = testAccess("binder:android.gui.SensorEventConnection/enableDisable@android.sensor.accelerometer", action = Action.CALL)
            .copy(topic = "sensors", allowedOn = Occasions(days = 0b100, hours = 0))
        val group = TopicGroup("sensors", listOf(connected, turnedOn), DataCategory.SENSORS, RecordSource.APP)

        assertEquals(Frequency.DaysOfWeek(1), frequency(group.allowedOn, TimeRange.WEEK))
    }

    private fun androidId(path: String, allowedOn: Occasions) = testAccess(path, action = Action.CALL, category = Category.SERVICE)
        .copy(topic = "android_id", allowedOn = allowedOn)
}
