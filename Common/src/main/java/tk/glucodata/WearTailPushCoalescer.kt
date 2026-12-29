package tk.glucodata

/** A bounded trailing-edge throttle for live tail requests. A tail covers all lanes. */
internal class WearTailPushCoalescer(private val intervalMs: Long) {
    data class Wake(val send: Boolean, val delayMs: Long? = null)

    data class SourceEnd(val wireSecond: Long, val auto: Float, val raw: Float)
    data class Retry(val delayMs: Long?, val sourceChanged: Boolean)
    private data class Offer(
        val wireSecond: Long, val untilElapsedMs: Long,
        val awaitingSource: Boolean = true, val lastSourceEnd: SourceEnd? = null,
    )
    private val offers = LinkedHashMap<String, Offer>()
    private var normalPending = false
    private var retryOnly = false
    private var nextAtMs = 0L
    private var pendingUntilMs = -1L
    private var wakeScheduled = false

    /** Returns the delay for a new executor task, or null when no new task is needed. */
    @Synchronized
    fun offer(sensor: String, sampleMs: Long, nowMs: Long, elapsedMs: Long, freshForMs: Long): Long? {
        if (sensor.isBlank() || !WearLiveTimeWindow.isFresh(sampleMs, nowMs, freshForMs)) return null
        val sampleSec = sampleMs / 1000L
        // The wire truncates milliseconds. A repeated callback for the same sample
        // must not schedule another tail, including an accepted clock-skewed end.
        // After a larger wall-clock rollback the prior end may be beyond the
        // live window; do not make that a permanent gate.
        val previous = offers[sensor]?.wireSecond
        if (previous != null && previous <= WearLiveTimeWindow.latestAllowedMs(nowMs) / 1000L &&
            sampleSec <= previous
        ) return null
        offers.remove(sensor)
        val until = elapsedMs + freshForMs - (nowMs - sampleMs)
        offers[sensor] = Offer(sampleSec, until)
        if (offers.size > 32) offers.remove(offers.keys.first())
        normalPending = true
        pendingUntilMs = maxOf(pendingUntilMs, until)
        return scheduleIfNeeded(elapsedMs)
    }

    private fun scheduleIfNeeded(elapsedMs: Long): Long? {
        if (wakeScheduled || pendingUntilMs < elapsedMs) return null
        wakeScheduled = true
        return (nextAtMs - elapsedMs).coerceAtLeast(0L)
    }

    /** A deep history send may satisfy the pending tail between chunks. */
    @Synchronized
    fun takeReady(elapsedMs: Long): Boolean {
        if (pendingUntilMs < elapsedMs) {
            pendingUntilMs = -1L
            normalPending = false
            return false
        }
        if (elapsedMs < nextAtMs) return false
        pendingUntilMs = -1L
        retryOnly = !normalPending
        normalPending = false
        nextAtMs = elapsedMs + intervalMs
        return true
    }

    /** A scheduled task may find its tail already sent by an interleaved history transfer. */
    @Synchronized
    fun wake(elapsedMs: Long): Wake {
        wakeScheduled = false
        if (takeReady(elapsedMs)) return Wake(send = true)
        return Wake(send = false, delayMs = scheduleIfNeeded(elapsedMs))
    }

    /** The accepted end can precede an async phone Room write; consuming a
     * scheduling wake must not also consume the outstanding source visibility. */
    @Synchronized
    fun awaitingEnd(sensor: String, elapsedMs: Long): Long? =
        offers[sensor]?.takeIf { it.awaitingSource && elapsedMs <= it.untilElapsedMs }?.wireSecond

    @Synchronized
    fun sourceSettled(sensor: String, wireSecond: Long) {
        val offer = offers[sensor] ?: return
        if (offer.wireSecond == wireSecond) offers[sensor] = offer.copy(awaitingSource = false)
    }

    /** Re-arm the same offer, without resetting its original deadline or
     * disturbing the duplicate gate; an in-flight older read cannot rearm a new sample. */
    @Synchronized
    fun retryUnseen(sensor: String, wireSecond: Long, elapsedMs: Long, source: SourceEnd?): Retry {
        val offer = offers[sensor]?.takeIf {
            it.wireSecond == wireSecond && it.awaitingSource && elapsedMs <= it.untilElapsedMs
        } ?: return Retry(null, false)
        val changed = source != null && source != offer.lastSourceEnd
        offers[sensor] = offer.copy(lastSourceEnd = source)
        pendingUntilMs = maxOf(pendingUntilMs, offer.untilElapsedMs)
        return Retry(scheduleIfNeeded(elapsedMs), changed)
    }

    @Synchronized
    fun isRetryOnly(): Boolean = retryOnly

    @Synchronized
    fun lastOfferForTests(sensor: String): Long = offers[sensor]?.wireSecond ?: 0L

    @Synchronized
    fun clearForTests() {
        offers.clear()
        normalPending = false
        retryOnly = false
        nextAtMs = 0L
        pendingUntilMs = -1L
        wakeScheduled = false
    }
}
