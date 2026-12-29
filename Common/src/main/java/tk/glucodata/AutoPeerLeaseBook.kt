package tk.glucodata

/**
 * Auto follows the peer actually accepting samples, not its connectivity or an
 * indefinitely refreshed ownership heartbeat. The optional protocol capability
 * makes this safe with older peers that do not mark accepted live tails.
 */
internal class AutoPeerLeaseBook {
    data class Proof(val report: SensorOwnershipPolicy.PeerReport, val capable: Boolean, val remainingMs: Long)

    private data class Entry(
        val node: String?,
        val serial: String,
        val raw: SensorOwnershipPolicy.PeerReport?,
        val rawElapsed: Long,
        val rawNegativeSince: Long?,
        val highestSample: Long = 0L,
        val advancedAt: Long = 0L,
        val active: Boolean = false,
        val provisional: Boolean = false,
        val negativeSince: Long? = null,
        val stamp: OwnershipStamp? = null,
        val receiptHigh: Long = -1L,
        val ordered: Boolean = false,
    )

    private val entries = mutableListOf<Entry>()
    // Discovery is per source: another reachable watch does not prove that
    // this collector is reachable. Keep a monotonic grace across brief blinks.
    private val missingUntil = mutableMapOf<String, Long>()

    private fun disappearanceRemaining(node: String?, elapsed: Long): Long =
        node?.let(missingUntil::get)?.let { (it - elapsed).coerceAtLeast(0L) } ?: Long.MAX_VALUE

    private fun retireDeparted(elapsed: Long) {
        if (missingUntil.isNotEmpty()) entries.replaceAll {
            if (disappearanceRemaining(it.node, elapsed) == 0L && (it.raw != null || it.active || it.provisional))
                it.retired() else it
        }
    }

    @Synchronized
    fun peersChanged(removed: Set<String>, added: Set<String>, elapsed: Long, graceMs: Long) {
        // If discovery rejoins after the grace but before its scheduled
        // arbitration, retire the old claim before clearing the departure.
        retireDeparted(elapsed)
        removed.forEach { node -> missingUntil.putIfAbsent(node, elapsed + graceMs) }
        added.forEach { missingUntil.remove(it) }
    }

    private fun find(node: String?, serial: String) = entries.indexOfFirst {
        it.node == node && SensorIdentity.matches(it.serial, serial)
    }

    private fun update(node: String?, serial: String, elapsed: Long, transform: (Entry) -> Entry): Boolean {
        val index = find(node, serial)
        val current = entries.getOrNull(index) ?: Entry(node, serial, null, 0L, null)
        // Retain order/receipt watermarks from late packets, but never let
        // them renew ownership after the source's confirmed departure.
        val next = transform(current)
        val updated = if (disappearanceRemaining(node, elapsed) == 0L) next.retired() else next
        if (index >= 0) entries[index] = updated else entries.add(updated)
        return current != updated
    }

    @Synchronized
    fun noteReport(node: String?, serial: String, report: SensorOwnershipPolicy.PeerReport, elapsed: Long,
        stamp: OwnershipStamp? = null, legacyOrderMs: Long = 11 * 60_000L) =
        update(node, serial, elapsed) { current ->
            if (stamp != null && current.stamp?.let { !stamp.newerThan(it) } == true) return@update current
            val newBoot = stamp != null && stamp.boot != current.stamp?.boot
            val previous = if (newBoot) current.retired().copy(highestSample = 0L, receiptHigh = -1L)
                else current
            val rawSince = resolvePeerStandDownStart(previous.raw?.owns, report.owns, previous.rawNegativeSince, elapsed)
            val next = previous.copy(raw = report, rawElapsed = elapsed, rawNegativeSince = rawSince,
                stamp = stamp ?: previous.stamp, ordered = stamp != null)
            val sample = report.lastReadingMs / 1000L * 1000L
            if (stamp != null) {
                val advanced = stamp.receiptMs > previous.receiptHigh
                val updated = next.copy(receiptHigh = maxOf(previous.receiptHigh, stamp.receiptMs))
                // The sender's age at report creation can shorten a lease, not
                // give a retained old reading a new full window on cold receipt.
                return@update when {
                    !report.owns -> updated.copy(negativeSince = if (updated.active || updated.provisional)
                        updated.negativeSince ?: elapsed else updated.negativeSince)
                    advanced && sample > 0L -> updated.copy(highestSample = sample, advancedAt = elapsed - stamp.receiptAgeMs,
                        active = true, provisional = false, negativeSince = null)
                    sample == 0L && updated.receiptHigh < 0L && updated.negativeSince == null ->
                        updated.copy(active = false, provisional = true, advancedAt = elapsed)
                    else -> updated
                }
            }
            // Legacy peers cannot order a backward-clock sample. Allow a new
            // lower timeline only after the previous advancing lease expires.
            if (sample > 0L && sample < next.highestSample && elapsed - next.advancedAt >= legacyOrderMs) {
                return@update next.copy(highestSample = sample, active = report.owns, provisional = false,
                    advancedAt = elapsed, negativeSince = if (report.owns) null else next.negativeSince ?: elapsed)
            }
            when {
                // An older timestamped negative can be a reordered delivery
                // from before a new accepted source sample. A zero-sample
                // stand-down is valid after actual release clears its receipt.
                !report.owns && sample > 0L && sample < next.highestSample -> next
                !report.owns -> next.copy(
                    highestSample = maxOf(next.highestSample, sample),
                    // A repeated negative never restarts its grace; a negative
                    // from an unrelated node cannot modify this lane's proof.
                    negativeSince = if (next.active || next.provisional) next.negativeSince ?: elapsed else next.negativeSince,
                )
                sample > next.highestSample -> next.copy(highestSample = sample, advancedAt = elapsed,
                    active = true, provisional = false, negativeSince = null)
                sample == 0L && next.highestSample == 0L && next.negativeSince == null ->
                    next.copy(active = false, provisional = true, advancedAt = elapsed)
                // The same or older reading is not another acceptance. This
                // also prevents an older positive from undoing stand-down.
                else -> next
            }
        }

    @Synchronized
    fun noteLiveEnd(node: String, serial: String, sampleMs: Long, elapsed: Long) =
        update(node, serial, elapsed) { current ->
            val sample = sampleMs / 1000L * 1000L
            // Once ordered OWN is available, a tail carries no independent
            // source ordinal. It must not resurrect a confirmed loss or renew
            // the same receipt. Ordered OWN is sent/retried for each acceptance.
            if (current.ordered || sample <= current.highestSample) current
            else current.copy(highestSample = sample, advancedAt = elapsed, active = true,
                provisional = false, negativeSince = null)
        }

    @Synchronized
    fun proof(
        serial: String, nowMs: Long, elapsed: Long, cadenceMs: Long, legacyTimeout: Long,
        standDownGrace: Long, established: Boolean, capable: (String) -> Boolean,
    ): Proof? {
        retireDeparted(elapsed)
        return entries.asSequence().filter { SensorIdentity.matches(it.serial, serial) }
            .mapNotNull { entry ->
                val advancing = entry.node?.let(capable) == true
                val negativeSince = if (advancing) entry.negativeSince else entry.rawNegativeSince
                val graceRemaining = minOf(negativeSince?.let { standDownGrace - (elapsed - it) } ?: Long.MAX_VALUE,
                    disappearanceRemaining(entry.node, elapsed))
                if (graceRemaining <= 0L) return@mapNotNull null
                val (sample, seen, timeout) = if (advancing) {
                    if (!entry.active && (!entry.provisional || established)) return@mapNotNull null
                    Triple(if (entry.active) entry.highestSample else 0L, entry.advancedAt,
                        if (entry.active) cadenceMs else legacyTimeout)
                } else {
                    val report = entry.raw ?: return@mapNotNull null
                    if (!report.owns && negativeSince == null) return@mapNotNull null
                    if (report.owns && !report.hasReadingProof && established) return@mapNotNull null
                    Triple(report.lastReadingMs, entry.rawElapsed, legacyTimeout)
                }
                val age = elapsed - seen
                if (age < 0L || age >= timeout) return@mapNotNull null
                // Expose local receipt time to the common policy. Never use another
                // device's wall clock to decide how long the lease has been alive.
                Proof(SensorOwnershipPolicy.PeerReport(true, sample, nowMs - age), advancing,
                    minOf(timeout - age, graceRemaining))
            }
            .maxWithOrNull(compareBy<Proof> { it.report.lastReadingMs }.thenBy { it.report.receivedAtMs })
    }

    /** A confirmed transport loss cannot later restore a paused lane from the
     * cached pre-gap claim. Keep the high-water mark to reject stale repeats. */
    private fun Entry.retired() = copy(raw = null, rawNegativeSince = null, active = false,
        provisional = false, negativeSince = null)

    @Synchronized
    fun retireClaims() {
        entries.replaceAll { it.retired() }
    }

    /** Manual Return forgets availability, not the sample watermark. A
     * genuinely newer reading or a different sensor is still eligible. */
    @Synchronized
    fun retireLane(serial: String) {
        entries.replaceAll { if (SensorIdentity.matches(it.serial, serial)) it.retired() else it }
    }

    @Synchronized
    fun clear() { entries.clear(); missingUntil.clear() }

    companion object {
        // Use the driver's declared cadence (same validated 1..5 minute range
        // as Direct acquisition), one missed reading plus 60 seconds of slack.
        // An unknown cadence is conservatively treated as a five-minute lane.
        fun durationMs(minutes: Int) =
            (2L * (minutes.takeIf { it in 1..5 } ?: DirectAcquisitionBudget.UNKNOWN_MINUTES) + 1L) * 60_000L
    }
}
