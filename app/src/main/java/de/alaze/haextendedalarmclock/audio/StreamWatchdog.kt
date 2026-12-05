package de.alaze.haextendedalarmclock.audio

/**
 * Abstract player telemetry probe so StreamWatchdog can be unit-tested
 * deterministically on JVM without ExoPlayer or Android runtime dependencies.
 */
interface PlaybackProbe {
    val isPlaying: Boolean
    val isBuffering: Boolean
    val hasError: Boolean
    val currentPositionMs: Long
}

enum class WatchdogOutcome {
    WAITING_FOR_START,
    STREAM_OK_FIRST_TIME,
    OK,
    FALLBACK_ERROR,
    FALLBACK_START_TIMEOUT,
    FALLBACK_BUFFERING_STALL,
    FALLBACK_PLAYBACK_STALL
}

/**
 * Monitors real playback progress of an internet radio stream.
 * "Player reports playing" alone is NOT treated as proof: currentPositionMs must genuinely advance.
 *
 * Rules:
 * - Immediate fallback on player error.
 * - Must achieve genuine advancing playback within [startTimeoutMs] (default 15s).
 * - Once playing, buffering or non-advancing position for >= [stallTimeoutMs] (default 10s) triggers fallback.
 */
class StreamWatchdog(
    private val startTimeoutMs: Long = DEFAULT_START_TIMEOUT_MS,
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS
) {
    private var startedAtMs: Long = -1L
    private var initialPositionMs: Long = 0L
    private var hasVerifiedPlayback: Boolean = false
    private var lastPositionMs: Long = -1L
    private var lastProgressAtMs: Long = -1L
    private var bufferingSinceMs: Long? = null
    private var terminalFailure: WatchdogOutcome? = null

    fun start(nowMs: Long, initialPosMs: Long = 0L) {
        startedAtMs = nowMs
        initialPositionMs = initialPosMs.coerceAtLeast(0L)
        hasVerifiedPlayback = false
        lastPositionMs = initialPositionMs
        lastProgressAtMs = nowMs
        bufferingSinceMs = null
        terminalFailure = null
    }

    fun tick(nowMs: Long, probe: PlaybackProbe): WatchdogOutcome {
        terminalFailure?.let { return it }

        if (startedAtMs < 0L) {
            start(nowMs, probe.currentPositionMs)
        }

        if (probe.hasError) {
            return fail(WatchdogOutcome.FALLBACK_ERROR)
        }

        val pos = probe.currentPositionMs

        if (!hasVerifiedPlayback) {
            // Require true position progress beyond initial position while actually playing
            val hasRealProgress = probe.isPlaying && !probe.isBuffering && pos > initialPositionMs
            if (hasRealProgress) {
                hasVerifiedPlayback = true
                lastPositionMs = pos
                lastProgressAtMs = nowMs
                bufferingSinceMs = null
                return WatchdogOutcome.STREAM_OK_FIRST_TIME
            }

            if (nowMs - startedAtMs >= startTimeoutMs) {
                return fail(WatchdogOutcome.FALLBACK_START_TIMEOUT)
            }
            return WatchdogOutcome.WAITING_FOR_START
        }

        // Stream previously verified: check genuine forward progress
        if (probe.isPlaying && !probe.isBuffering && pos > lastPositionMs) {
            lastPositionMs = pos
            lastProgressAtMs = nowMs
            bufferingSinceMs = null
            return WatchdogOutcome.OK
        }

        if (probe.isBuffering) {
            val bufStart = bufferingSinceMs ?: nowMs.also { bufferingSinceMs = it }
            if (nowMs - bufStart >= stallTimeoutMs) {
                return fail(WatchdogOutcome.FALLBACK_BUFFERING_STALL)
            }
            return WatchdogOutcome.OK
        }

        // Not buffering, but either stopped playing OR position frozen despite isPlaying == true
        bufferingSinceMs = null
        if (nowMs - lastProgressAtMs >= stallTimeoutMs) {
            return fail(WatchdogOutcome.FALLBACK_PLAYBACK_STALL)
        }

        return WatchdogOutcome.OK
    }

    fun isFailed(): Boolean = terminalFailure != null

    fun hasConfirmedStreamOk(): Boolean = hasVerifiedPlayback

    private fun fail(outcome: WatchdogOutcome): WatchdogOutcome {
        terminalFailure = outcome
        return outcome
    }

    companion object {
        const val DEFAULT_START_TIMEOUT_MS = 15_000L
        const val DEFAULT_STALL_TIMEOUT_MS = 10_000L
    }
}
