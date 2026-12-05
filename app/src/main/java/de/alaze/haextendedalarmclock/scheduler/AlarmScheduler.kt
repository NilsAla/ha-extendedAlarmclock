package de.alaze.haextendedalarmclock.scheduler

import de.alaze.haextendedalarmclock.model.AlarmSnapshot
import de.alaze.haextendedalarmclock.model.AlarmType
import de.alaze.haextendedalarmclock.model.ScheduledAlarm
import de.alaze.haextendedalarmclock.model.ValidationUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime

/**
 * Pure-Kotlin, deterministic alarm calculation engine.
 * Handles weekly schedules, exception dates, one-shot alarms, same-day coexistence,
 * skip-next, snooze, Nachwecker + disarm rules, and DST transitions cleanly via ZonedDateTime.
 */
object AlarmScheduler {

    private const val MAX_WEEKLY_LOOKAHEAD_DAYS = 400L

    /**
     * Computes the single earliest upcoming alarm strictly after [now].
     */
    fun computeNextAlarm(state: AlarmSnapshot, now: ZonedDateTime): ScheduledAlarm? {
        val nowMs = now.toInstant().toEpochMilli()
        val zone = now.zone
        val skipTargetMs = state.runtime.skipNextTargetEpochMs
        val candidates = mutableListOf<ScheduledAlarm>()

        // 1. Recurring weekly alarm (respects exceptionDates and skipNext)
        computeNextWeeklyCandidate(state, now, skipTargetMs)?.let { candidates.add(it) }

        // 2. One-shot alarm (independent of exceptionDates; respects skipNext; coexists on same day with weekly)
        computeOnceCandidate(state, now, skipTargetMs)?.let { candidates.add(it) }

        // 3. Pending Snooze
        val snoozeMs = state.runtime.pendingSnoozeEpochMs
        if (snoozeMs != null && snoozeMs > nowMs) {
            val zdt = Instant.ofEpochMilli(snoozeMs).atZone(zone)
            candidates.add(ScheduledAlarm(snoozeMs, zdt, AlarmType.SNOOZE))
        }

        // 4. Pending Nachwecker (unless disarmed for that calendar date)
        val nachweckerMs = state.runtime.pendingNachweckerEpochMs
        if (nachweckerMs != null && nachweckerMs > nowMs) {
            val zdt = Instant.ofEpochMilli(nachweckerMs).atZone(zone)
            val disarmedDate = state.runtime.disarmedDate()
            val isDisarmed = disarmedDate != null &&
                (disarmedDate == zdt.toLocalDate() || disarmedDate == now.toLocalDate())
            if (!isDisarmed) {
                candidates.add(ScheduledAlarm(nachweckerMs, zdt, AlarmType.NACHWECKER))
            }
        }

        if (candidates.isEmpty()) return null

        return candidates.minWith(
            compareBy<ScheduledAlarm> { it.triggerAtEpochMs }
                .thenBy { priorityRank(it.type) }
        )
    }

    /**
     * Computes the next regular (WEEKLY or ONCE) occurrence ignoring any existing skip,
     * used when executing SKIP_NEXT to lock onto the exact next alarm instant.
     */
    fun computeNextRegularUnskipped(state: AlarmSnapshot, now: ZonedDateTime): ScheduledAlarm? {
        val candidates = mutableListOf<ScheduledAlarm>()
        computeNextWeeklyCandidate(state, now, skipTargetMs = null)?.let { candidates.add(it) }
        computeOnceCandidate(state, now, skipTargetMs = null)?.let { candidates.add(it) }
        return candidates.minWithOrNull(
            compareBy<ScheduledAlarm> { it.triggerAtEpochMs }
                .thenBy { priorityRank(it.type) }
        )
    }

    /**
     * Returns true if skip-next currently suppresses an upcoming regular alarm.
     */
    fun isSkipActive(state: AlarmSnapshot, now: ZonedDateTime): Boolean {
        val skipMs = state.runtime.skipNextTargetEpochMs ?: return false
        return skipMs > now.toInstant().toEpochMilli()
    }

    /**
     * Computes Nachwecker trigger timestamp anchored to original alarm time + Z minutes.
     * Safety net: if autoEndMinutes >= nachweckerOffsetMinutes, ensures at least +1 minute
     * after auto-end so the Nachwecker never lands in the past.
     */
    fun computeNachweckerEpochMs(
        originEpochMs: Long,
        autoEndEpochMs: Long,
        nachweckerOffsetMinutes: Int
    ): Long {
        val desired = originEpochMs + nachweckerOffsetMinutes.coerceAtLeast(1) * 60_000L
        val minimumSafe = autoEndEpochMs + 60_000L
        return maxOf(desired, minimumSafe)
    }

    /**
     * Checks whether Nachwecker is disarmed on the given local date.
     */
    fun isNachweckerDisarmedForDate(state: AlarmSnapshot, date: LocalDate): Boolean {
        return state.runtime.disarmedDate() == date
    }

    private fun computeNextWeeklyCandidate(
        state: AlarmSnapshot,
        now: ZonedDateTime,
        skipTargetMs: Long?
    ): ScheduledAlarm? {
        val weekly = state.weekly
        if (!weekly.enabled || weekly.days.isEmpty()) return null
        if (!ValidationUtils.isValidTime(weekly.time)) return null

        val localTime = weekly.localTime()
        val zone = now.zone
        val nowMs = now.toInstant().toEpochMilli()
        val startDate = now.toLocalDate()

        for (offset in 0L..MAX_WEEKLY_LOOKAHEAD_DAYS) {
            val date = startDate.plusDays(offset)
            val isoDay = date.dayOfWeek.value // 1=Mon .. 7=Sun
            if (isoDay !in weekly.days) continue
            if (date in state.exceptionDates) continue

            // ZonedDateTime.of handles DST spring-forward (shifts gap forward) and
            // fall-back (picks earlier offset) deterministically in system timezone.
            val candidateZdt = ZonedDateTime.of(date, localTime, zone)
            val candidateMs = candidateZdt.toInstant().toEpochMilli()

            if (candidateMs <= nowMs) continue
            if (skipTargetMs != null && candidateMs == skipTargetMs) continue

            return ScheduledAlarm(candidateMs, candidateZdt, AlarmType.WEEKLY)
        }
        return null
    }

    private fun computeOnceCandidate(
        state: AlarmSnapshot,
        now: ZonedDateTime,
        skipTargetMs: Long?
    ): ScheduledAlarm? {
        val iso = state.onceDateTimeIso?.takeIf { it.isNotBlank() } ?: return null
        val zdt = ValidationUtils.parseOnceDateTime(iso, now.zone) ?: return null
        val candidateMs = zdt.toInstant().toEpochMilli()
        val nowMs = now.toInstant().toEpochMilli()
        if (candidateMs <= nowMs) return null
        if (skipTargetMs != null && candidateMs == skipTargetMs) return null
        return ScheduledAlarm(candidateMs, zdt, AlarmType.ONCE)
    }

    private fun priorityRank(type: AlarmType): Int = when (type) {
        AlarmType.SNOOZE -> 0
        AlarmType.NACHWECKER -> 1
        AlarmType.ONCE -> 2
        AlarmType.WEEKLY -> 3
        AlarmType.TEST -> 4
        AlarmType.NONE -> 5
    }
}
