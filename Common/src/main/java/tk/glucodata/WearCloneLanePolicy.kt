package tk.glucodata

/** Source admission, not a sensor handoff. The native commit source and its
 * matching receipt must agree: either local BLE or this watch's companion. */
internal object WearCloneLanePolicy {
    /** A committed Direct route pins its authenticated phone. When Direct
     * is off, a sole current Data Layer companion may replace an obsolete
     * route tombstone (e.g. actual watch transfer to a new phone). An empty
     * discovery does not invalidate a known standalone watch's profile. */
    fun companionNode(selected: String?, directActive: Boolean, discovered: Set<String>): String? {
        if (selected != null && (discovered.isEmpty() || selected in discovered)) return selected
        if (selected != null && directActive) return null
        return discovered.singleOrNull()
    }

    fun acceptsCompanionTail(
        selectedCompanion: Boolean,
        localOwner: Boolean,
        final: Boolean,
        repair: Boolean,
        acceptedLiveEnd: Boolean,
        freshDecodedEnd: Boolean,
        externalClone: Boolean,
    ): Boolean = selectedCompanion && !localOwner && final && !repair &&
        acceptedLiveEnd && freshDecodedEnd && !externalClone

    fun allows(
        clone: Boolean,
        proofMs: Long?,
        nativeSampleSec: Long,
        nowMs: Long,
        maxAgeMs: Long,
        profileReady: Boolean,
    ): Boolean =
        !clone && profileReady && proofMs != null && proofMs > 0L &&
            nativeSampleSec > 0L && proofMs / 1000L == nativeSampleSec &&
            nowMs - proofMs in -15_000L..maxAgeMs
}


/** Live receipt book for the existing authenticated WearSync2 companion path.
 * No acquisition proof or persisted history can manufacture a relay receipt. */
internal class WearCloneRelayReceipts {
    private data class Receipt(val node: String, val timestampMs: Long)
    private val receipts = java.util.concurrent.ConcurrentHashMap<String, Receipt>()

    fun note(lane: String, node: String, timestampMs: Long) {
        receipts.compute(lane) { _, prior ->
            if (prior?.node == node && prior.timestampMs >= timestampMs) prior
            else Receipt(node, timestampMs)
        }
    }

    fun sample(lane: String, companion: String?): Long? =
        receipts[lane]?.takeIf { it.node == companion }?.timestampMs

    fun clear(lane: String) { receipts.remove(lane) }
}
