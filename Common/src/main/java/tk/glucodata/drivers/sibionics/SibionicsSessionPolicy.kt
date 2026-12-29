package tk.glucodata.drivers.sibionics

/**
 * One bounded acquisition reservation for a driver taking an exact peer
 * checkpoint back onto BLE. Journal reconstruction behind an exact cursor is
 * optional at this boundary, unlike rehydration of missing algorithm state.
 * Reconnecting or adopting a newer checkpoint in the same attempt cannot
 * move its deadline.
 */
internal class SibionicsHandoffLivePriority(private val windowMs: Long) {
    private var started = false
    private var deadline = 0L
    private var minimumIndex = 0

    @Synchronized
    fun begin(nextIndex: Int, elapsedMs: Long) {
        if (nextIndex <= 1) return
        if (!started) {
            started = true
            deadline = elapsedMs + windowMs
        }
        if (remainingMs(elapsedMs) > 0L) minimumIndex = maxOf(minimumIndex, nextIndex)
    }

    @Synchronized
    fun remainingMs(elapsedMs: Long): Long = (deadline - elapsedMs).coerceAtLeast(0L)

    /** Called only after publishing an actual accepted live BLE sample. */
    @Synchronized
    fun acceptedLive(index: Int, sampleMs: Long, nowMs: Long) {
        if (started && index >= minimumIndex &&
            nowMs - sampleMs in -15_000L..2 * SibionicsConstants.READING_INTERVAL_MS
        ) deadline = 0L
    }

    /** A real ownership release, reset or essential replay ends this attempt. */
    @Synchronized
    fun reset() {
        started = false
        deadline = 0L
        minimumIndex = 0
    }
}

internal object SibionicsSessionPolicy {
    /** One incoming sample, as far as session identity is concerned. */
    data class SessionSample(val index: Int, val eventMs: Long, val live: Boolean)

    /**
     * A session that starts less than this after the known one is not a new
     * session. Sensor clock drift over a full wear is a minute or two.
     */
    const val MIN_SESSION_SHIFT_MS = 60L * 60L * 1000L

    /** Slack between the last sample we saw and a later session's start. */
    const val LAST_SEEN_SLACK_MS = 30L * 60L * 1000L

    private const val MAX_FUTURE_START_MS = 5L * 60L * 1000L
    private const val MIN_REASONABLE_START_MS = 946_684_800_000L // 2000-01-01, an unset clock

    /** Indices are elapsed sensor minutes, so live and recovered samples get the same verdict. */
    fun isWarmupIndex(index: Int, warmupMinutes: Int): Boolean = index in 0 until warmupMinutes

    /** Whole minutes of warm-up left, or null when the session is unknown or already past it. */
    fun warmupRemainingMinutes(startMs: Long, nowMs: Long, latestIndex: Int, warmupMinutes: Int): Int? {
        if (startMs <= 0L || nowMs < startMs || latestIndex >= warmupMinutes) return null
        val remainingMs = startMs + warmupMinutes * SibionicsConstants.READING_INTERVAL_MS - nowMs
        return if (remainingMs > 0L) ((remainingMs + 59_999L) / 60_000L).toInt() else null
    }

    /** When the latest warm-up sample before [nextIndex] was taken, or 0 when there is none. */
    fun lastWarmupSampleMs(startMs: Long, nextIndex: Int, warmupMinutes: Int, nowMs: Long): Long {
        if (startMs <= 0L || nextIndex <= 0 || warmupMinutes <= 0) return 0L
        val index = minOf(nextIndex, warmupMinutes) - 1
        return minOf(startMs + index * SibionicsConstants.READING_INTERVAL_MS, nowMs)
    }

    /**
     * Whether [samples] come from the session of the probe that was scanned at [scannedAtMs],
     * and not from one the transmitter was already running.
     */
    fun belongsToScannedProbe(samples: List<SessionSample>, scannedAtMs: Long): Boolean {
        val startMs = samples.maxOfOrNull { impliedStartMs(it.index, it.eventMs) } ?: return false
        return startMs >= scannedAtMs - MIN_SESSION_SHIFT_MS
    }

    /**
     * When the scanned probe took over: the start of its own session, or the scan when the
     * transmitter ([startMs]) kept counting the previous sensor's.
     */
    fun probeStartMs(startMs: Long, scannedAtMs: Long): Long =
        if (startMs >= scannedAtMs - MIN_SESSION_SHIFT_MS) startMs else scannedAtMs

    /** The session start a sample implies: indices are one-minute sensor records. */
    fun impliedStartMs(index: Int, eventMs: Long): Long =
        eventMs - index.toLong() * SibionicsConstants.READING_INTERVAL_MS

    fun isConfirmedIndexRestart(
        index: Int,
        previousNextIndex: Int,
        isCurrentReading: Boolean,
        isRehydrating: Boolean,
    ): Boolean =
        !isRehydrating && isCurrentReading && index <= 1 && previousNextIndex > 1

    /**
     * The start of a new sensor session that [samples] prove, or null when they
     * are consistent with the session the driver already tracks.
     *
     * A reset - ours or another app's - restarts the transmitter's index. Asked
     * for the old cursor, a restarted sensor answers with its current record
     * (idx=1024 against cursor 23437 in the 2026-09-24 20:04 capture), so a restart
     * is recognised by where a sample places its session's start:
     * - a live idx<=1 (the only rule 1.2.1 had);
     * - a sample behind the cursor whose session began no earlier than the last
     *   sample already held. A sample of the tracked session cannot do that: it
     *   was recorded before that last sample, so its index would have to be under
     *   half an hour.
     *
     * The last sample's time is the later of [lastSeenMs] and what the cursor
     * implies, so an index the sensor skipped cannot make an old sample look new.
     * [knownStartMs] <= 0 (never seen a sample) leaves only the live-index rule.
     */
    fun restartedSessionStartMs(
        samples: List<SessionSample>,
        knownStartMs: Long,
        knownCursor: Int,
        lastSeenMs: Long,
        isRehydrating: Boolean,
        nowMs: Long,
    ): Long? {
        for (sample in samples.sortedBy { it.index }) {
            if (sample.index < 0) continue
            if (isConfirmedIndexRestart(sample.index, knownCursor, sample.live, isRehydrating)) {
                return if (sample.eventMs > 0L) impliedStartMs(sample.index, sample.eventMs) else nowMs
            }
            if (sample.eventMs <= 0L || knownStartMs <= 0L || knownCursor <= 1) continue
            if (sample.index >= knownCursor) continue
            val implied = impliedStartMs(sample.index, sample.eventMs)
            if (implied > nowMs + MAX_FUTURE_START_MS || implied < MIN_REASONABLE_START_MS) continue
            if (implied - knownStartMs < MIN_SESSION_SHIFT_MS) continue
            val lastHeldMs = maxOf(
                lastSeenMs,
                knownStartMs + (knownCursor - 1).toLong() * SibionicsConstants.READING_INTERVAL_MS,
            )
            if (implied >= lastHeldMs - LAST_SEEN_SLACK_MS) return implied
        }
        return null
    }

    /**
     * Whether a page that proved a restart must be set aside so the new session can
     * be downloaded from its first minute, the way a newly added sensor is. True
     * when the page starts mid-session: a stale cursor is answered with the
     * sensor's current record, and processing that on a fresh algorithm would
     * leave every earlier minute of the session out of history.
     */
    fun shouldDownloadRestartedSessionFromStart(samples: List<SessionSample>): Boolean =
        samples.isNotEmpty() && samples.none { it.index <= 1 }

    enum class NewSensorAnswer { NEW_SESSION, RESET_AGAIN, GIVE_UP }

    /** Resets sent for one "yes, new sensor" before the transmitter's session is taken as it is. */
    const val NEW_SENSOR_MAX_RESETS = 3

    /**
     * What a page says about the reset setup asked for when the user said the sensor is
     * new. An accepted GATT write is not a restarted transmitter: only a session that
     * began around or after the user's answer is the new sensor's. Null for an empty page.
     */
    fun newSensorAnswer(
        samples: List<SessionSample>,
        requestedAtMs: Long,
        resetsSent: Int,
        nowMs: Long,
    ): NewSensorAnswer? {
        val startMs = samples.maxOfOrNull { impliedStartMs(it.index, it.eventMs) } ?: return null
        // A request stamped while the clock ran ahead must not make every session look old.
        val askedMs = minOf(requestedAtMs, nowMs)
        return when {
            startMs >= askedMs - MIN_SESSION_SHIFT_MS -> NewSensorAnswer.NEW_SESSION
            resetsSent < NEW_SENSOR_MAX_RESETS -> NewSensorAnswer.RESET_AGAIN
            else -> NewSensorAnswer.GIVE_UP
        }
    }

    fun shouldRebaseNativeWindow(hadStartTime: Boolean, index: Int): Boolean =
        !hadStartTime && index >= 0

    fun shouldShowHistoryProgress(
        receivedCount: Int,
        totalCount: Int,
        hasReceivedLiveReading: Boolean,
    ): Boolean =
        !hasReceivedLiveReading && receivedCount > 0 && totalCount > receivedCount

    fun shouldRecoverSetupTimeout(
        isPending: Boolean,
        isStopped: Boolean,
        isPaused: Boolean,
    ): Boolean =
        isPending && !isStopped && !isPaused

    fun connectCallbackTimeoutDelayMs(
        requestedDelayMs: Long,
        callbackTimeoutMs: Long,
    ): Long =
        requestedDelayMs.coerceAtLeast(0L) + callbackTimeoutMs.coerceAtLeast(0L)

    /**
     * Whether a queued full-algorithm rebuild should wait for the history transfer
     * to finish. A rebuild replays the whole DSP and re-mirrors every reading, so
     * running one mid-backlog costs the full history and buys nothing — nothing
     * displays the result until the transfer ends.
     *
     * Note this deliberately does *not* key off "has a live reading been seen" or
     * "is the algorithm rehydrating" alone: a committed rebuild sets the live index
     * and clears the rehydration flag, so every rebuild after the first would run
     * anyway. In the 2026-08-24 capture that produced three commits of 128, 1504 and
     * 4867 samples inside one transfer, with no rehydration at all.
     *
     * [deferredForMs] is capped so a sensor that streams backlog without ever
     * delivering a current sample cannot postpone the rebuild forever. Within
     * the cap, a transfer that has stopped delivering pages for [stallMs] is
     * not in progress any more. A fixed two-minute cap alone fired in the middle
     * of an ordinary full-wear fetch (23 000 samples, ~150 s), and the rebuild
     * it started was invalidated by the very next page.
     */
    fun shouldDeferRebuildForHistoryTransfer(
        historyTransferActive: Boolean,
        isRehydrating: Boolean,
        deferredForMs: Long,
        maxDeferralMs: Long,
        sinceLastPageMs: Long = 0L,
        stallMs: Long = Long.MAX_VALUE,
    ): Boolean =
        (historyTransferActive || isRehydrating) &&
            deferredForMs <= maxDeferralMs &&
            sinceLastPageMs <= stallMs

    /**
     * The sensor answered with a page we did not ask for — a data-request write
     * that never left the phone leaves it streaming from its own cursor. The
     * exact algorithm state behind `lastIndex` is untouched by that, so the page
     * is dropped and the same index is asked for again. Only a sensor that keeps
     * refusing the index for [maxAttempts] consecutive connections justifies
     * throwing the state away and replaying from the beginning.
     */
    fun shouldAbandonExactStateForUnrequestedPages(
        consecutiveUnrequestedConnections: Int,
        maxAttempts: Int,
    ): Boolean = consecutiveUnrequestedConnections >= maxAttempts

    /**
     * Index to put in the next data-request. While the source journal is being
     * backfilled behind a live algorithm, connections alternate between the
     * journal gap and the live cursor so readings keep flowing during the
     * transfer; a gap at or past the live cursor is not a gap.
     */
    fun dataRequestIndex(
        lastIndex: Int,
        journalGapIndex: Int,
        backfillTurn: Boolean,
    ): Int =
        if (backfillTurn && journalGapIndex in 1 until lastIndex) journalGapIndex else lastIndex.coerceAtLeast(0)

    fun shouldUseAdvertisementRecovery(
        failedDuringConnect: Boolean,
        isStopped: Boolean,
        isPaused: Boolean,
        hasKnownAddress: Boolean,
        recoveryAlreadyActive: Boolean,
    ): Boolean =
        failedDuringConnect &&
            !isStopped &&
            !isPaused &&
            hasKnownAddress &&
            !recoveryAlreadyActive
}
