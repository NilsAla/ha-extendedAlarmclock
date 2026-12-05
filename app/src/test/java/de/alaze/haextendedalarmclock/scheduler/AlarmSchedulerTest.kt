package de.alaze.haextendedalarmclock.scheduler

import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.RuntimeState
import de.alaze.haextendedalarmclock.model.WeeklyConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class AlarmSchedulerTest {

    private val berlin = ZoneId.of("Europe/Berlin")

    @Test
    fun weeklySkipsWeekendsAndPicksMonday() {
        // Friday 2026-06-12 at 08:00, alarm is Mon-Fri 07:00 -> next is Monday 2026-06-15 07:00
        val now = ZonedDateTime.of(2026, 6, 12, 8, 0, 0, 0, berlin)
        val state = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5))
        )

        val next = AlarmScheduler.computeNextAlarm(state, now)
        assertNotNull(next)
        assertEquals(AlarmType.WEEKLY, next!!.type)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, berlin), next.triggerAt)
    }

    @Test
    fun weeklyTodayAlreadyPassedSchedulesNextActiveDay() {
        // Monday 2026-06-15 at 07:00:01, alarm at 07:00 -> Tuesday 07:00
        val now = ZonedDateTime.of(2026, 6, 15, 7, 0, 1, 0, berlin)
        val state = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5))
        )

        val next = AlarmScheduler.computeNextAlarm(state, now)
        assertEquals(ZonedDateTime.of(2026, 6, 16, 7, 0, 0, 0, berlin), next?.triggerAt)
    }

    @Test
    fun exceptionDatesSkipWeeklyButNotOnceAlarm() {
        // Monday 2026-06-15 06:00; Monday and Tuesday are holidays
        val now = ZonedDateTime.of(2026, 6, 15, 6, 0, 0, 0, berlin)
        val exceptions = setOf(LocalDate.of(2026, 6, 15), LocalDate.of(2026, 6, 16))
        val weeklyOnly = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5)),
            exceptionDates = exceptions
        )

        val nextWeekly = AlarmScheduler.computeNextAlarm(weeklyOnly, now)
        assertEquals(AlarmType.WEEKLY, nextWeekly?.type)
        assertEquals(ZonedDateTime.of(2026, 6, 17, 7, 0, 0, 0, berlin), nextWeekly?.triggerAt)

        // Adding a once alarm on holiday Monday 08:30 MUST still trigger!
        val withOnce = weeklyOnly.copy(onceDateTimeIso = "2026-06-15T08:30")
        val nextOnce = AlarmScheduler.computeNextAlarm(withOnce, now)
        assertEquals(AlarmType.ONCE, nextOnce?.type)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 8, 30, 0, 0, berlin), nextOnce?.triggerAt)
    }

    @Test
    fun onceAndWeeklyOnSameDayBothFireInOrder() {
        // Monday 2026-06-15 05:00; Weekly at 07:00, Once at 06:15
        val now = ZonedDateTime.of(2026, 6, 15, 5, 0, 0, 0, berlin)
        val state = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5)),
            onceDateTimeIso = "2026-06-15T06:15"
        )

        // First alarm is ONCE at 06:15
        val first = AlarmScheduler.computeNextAlarm(state, now)
        assertEquals(AlarmType.ONCE, first?.type)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 6, 15, 0, 0, berlin), first?.triggerAt)

        // After ONCE fires and is consumed at 06:15, WEEKLY at 07:00 is scheduled next
        val afterOnce = state.copy(onceDateTimeIso = null)
        val second = AlarmScheduler.computeNextAlarm(afterOnce, ZonedDateTime.of(2026, 6, 15, 6, 15, 1, 0, berlin))
        assertEquals(AlarmType.WEEKLY, second?.type)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, berlin), second?.triggerAt)
    }

    @Test
    fun weeklyEarlierThanOnceOnSameDayFiresFirstThenOnce() {
        val now = ZonedDateTime.of(2026, 6, 15, 5, 0, 0, 0, berlin)
        val state = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5)),
            onceDateTimeIso = "2026-06-15T09:00"
        )

        val first = AlarmScheduler.computeNextAlarm(state, now)
        assertEquals(AlarmType.WEEKLY, first?.type)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, berlin), first?.triggerAt)

        val second = AlarmScheduler.computeNextAlarm(state, ZonedDateTime.of(2026, 6, 15, 7, 0, 1, 0, berlin))
        assertEquals(AlarmType.ONCE, second?.type)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 9, 0, 0, 0, berlin), second?.triggerAt)
    }

    @Test
    fun skipNextAndUnskipToggleCleanly() {
        val now = ZonedDateTime.of(2026, 6, 15, 6, 0, 0, 0, berlin)
        val base = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5))
        )
        val mondayAlarm = AlarmScheduler.computeNextRegularUnskipped(base, now)!!
        assertEquals(ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, berlin), mondayAlarm.triggerAt)

        // Apply SKIP_NEXT -> jumps to Tuesday
        val skipped = base.copy(
            runtime = RuntimeState(skipNextTargetEpochMs = mondayAlarm.triggerAtEpochMs)
        )
        assertTrue(AlarmScheduler.isSkipActive(skipped, now))
        val afterSkip = AlarmScheduler.computeNextAlarm(skipped, now)
        assertEquals(ZonedDateTime.of(2026, 6, 16, 7, 0, 0, 0, berlin), afterSkip?.triggerAt)

        // UNSKIP -> back to Monday
        val unskipped = skipped.copy(runtime = RuntimeState(skipNextTargetEpochMs = null))
        assertFalse(AlarmScheduler.isSkipActive(unskipped, now))
        val restored = AlarmScheduler.computeNextAlarm(unskipped, now)
        assertEquals(ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, berlin), restored?.triggerAt)
    }

    @Test
    fun snoozeTakesPrecedenceWithoutDisarmingNachwecker() {
        val now = ZonedDateTime.of(2026, 6, 15, 7, 2, 0, 0, berlin)
        val snoozeMs = ZonedDateTime.of(2026, 6, 15, 7, 11, 0, 0, berlin).toInstant().toEpochMilli()
        val nachweckerMs = ZonedDateTime.of(2026, 6, 15, 7, 30, 0, 0, berlin).toInstant().toEpochMilli()

        val state = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(1, 2, 3, 4, 5)),
            runtime = RuntimeState(
                pendingSnoozeEpochMs = snoozeMs,
                pendingNachweckerEpochMs = nachweckerMs
            )
        )

        val first = AlarmScheduler.computeNextAlarm(state, now)
        assertEquals(AlarmType.SNOOZE, first?.type)
        assertEquals(snoozeMs, first?.triggerAtEpochMs)

        // After snooze expires without STOP, Nachwecker is still armed!
        val afterSnooze = state.copy(runtime = state.runtime.copy(pendingSnoozeEpochMs = null))
        val second = AlarmScheduler.computeNextAlarm(afterSnooze, ZonedDateTime.of(2026, 6, 15, 7, 12, 0, 0, berlin))
        assertEquals(AlarmType.NACHWECKER, second?.type)
        assertEquals(nachweckerMs, second?.triggerAtEpochMs)
    }

    @Test
    fun nachweckerOffsetAndDisarmRules() {
        val origin = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, berlin).toInstant().toEpochMilli()
        val autoEnd15m = ZonedDateTime.of(2026, 6, 15, 7, 15, 0, 0, berlin).toInstant().toEpochMilli()

        // Default case: autoEnd 15m, offset 30m -> origin + 30m = 07:30
        val planned = AlarmScheduler.computeNachweckerEpochMs(origin, autoEnd15m, 30)
        assertEquals(
            ZonedDateTime.of(2026, 6, 15, 7, 30, 0, 0, berlin).toInstant().toEpochMilli(),
            planned
        )

        // Safety net: if user sets autoEnd=45m and offset=30m -> at least autoEnd + 1m (07:46)
        val autoEnd45m = ZonedDateTime.of(2026, 6, 15, 7, 45, 0, 0, berlin).toInstant().toEpochMilli()
        val safePlanned = AlarmScheduler.computeNachweckerEpochMs(origin, autoEnd45m, 30)
        assertEquals(
            ZonedDateTime.of(2026, 6, 15, 7, 46, 0, 0, berlin).toInstant().toEpochMilli(),
            safePlanned
        )

        // Disarmed by STOP/AWAKE for 2026-06-15 -> Nachwecker must NOT schedule
        val disarmedState = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = false),
            runtime = RuntimeState(
                pendingNachweckerEpochMs = planned,
                disarmedNachweckerDateIso = "2026-06-15"
            )
        )
        val next = AlarmScheduler.computeNextAlarm(
            disarmedState,
            ZonedDateTime.of(2026, 6, 15, 7, 16, 0, 0, berlin)
        )
        assertNull(next)
    }

    @Test
    fun dstSpringForwardMarchTransitionInBerlin() {
        // 2026-03-29: Clocks jump 02:00 CET (+01:00) -> 03:00 CEST (+02:00)
        val beforeDst = ZonedDateTime.of(2026, 3, 28, 22, 0, 0, 0, berlin)

        // Case 1: Normal 07:00 alarm on DST Sunday should be 07:00+02:00 (only 8 real hours after 22:00!)
        val state7 = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(7))
        )
        val next7 = AlarmScheduler.computeNextAlarm(state7, beforeDst)!!
        assertEquals(7, next7.triggerAt.hour)
        assertEquals("+02:00", next7.triggerAt.offset.id)
        assertEquals(8L * 3600_000L, next7.triggerAtEpochMs - beforeDst.toInstant().toEpochMilli())

        // Case 2: Alarm at nonexistent 02:30 -> shifted to 03:30+02:00, never lost
        val stateGap = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "02:30", days = setOf(7))
        )
        val nextGap = AlarmScheduler.computeNextAlarm(stateGap, beforeDst)!!
        assertEquals(LocalDate.of(2026, 3, 29), nextGap.triggerAt.toLocalDate())
        assertEquals(3, nextGap.triggerAt.hour)
        assertEquals(30, nextGap.triggerAt.minute)
        assertEquals("+02:00", nextGap.triggerAt.offset.id)
    }

    @Test
    fun dstFallBackOctoberTransitionInBerlin() {
        // 2026-10-25: Clocks fall back 03:00 CEST (+02:00) -> 02:00 CET (+01:00)
        val beforeDst = ZonedDateTime.of(2026, 10, 24, 22, 0, 0, 0, berlin)

        // Case 1: Normal 07:00 alarm on fall-back Sunday should be 07:00+01:00 (10 real hours after 22:00!)
        val state7 = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "07:00", days = setOf(7))
        )
        val next7 = AlarmScheduler.computeNextAlarm(state7, beforeDst)!!
        assertEquals(7, next7.triggerAt.hour)
        assertEquals("+01:00", next7.triggerAt.offset.id)
        assertEquals(10L * 3600_000L, next7.triggerAtEpochMs - beforeDst.toInstant().toEpochMilli())

        // Case 2: Ambiguous 02:30 resolves deterministically to first occurrence (+02:00)
        val stateOverlap = AlarmSnapshot(
            weekly = WeeklyConfig(enabled = true, time = "02:30", days = setOf(7))
        )
        val nextOverlap = AlarmScheduler.computeNextAlarm(stateOverlap, beforeDst)!!
        assertEquals(2, nextOverlap.triggerAt.hour)
        assertEquals(30, nextOverlap.triggerAt.minute)
        assertEquals("+02:00", nextOverlap.triggerAt.offset.id)
    }
}
