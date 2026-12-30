package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearCloneLanePolicyTests {
    private val now = 123456000L
    private fun allowed(
        clone: Boolean = false,
        proof: Long? = now,
        timestamp: Long = now / 1000L,
        profile: Boolean = true,
        clock: Long = now,
    ) = WearCloneLanePolicy.allows(clone, proof, timestamp, clock, 330000L, profile)

    @Test fun exactAcceptedLaneIsIndependentOfPrimarySelection() {
        assertTrue(allowed())
        assertFalse(allowed(proof = null))
        assertTrue(allowed(proof = now - 60_000L, timestamp = now / 1000L - 60))
    }

    @Test fun cloneAndPeerReplayNeverGrantSource() {
        assertFalse(allowed(clone = true))
        assertFalse(allowed(timestamp = now / 1000L - 60))
        assertFalse(allowed(timestamp = now / 1000L + 60))
    }

    @Test fun handbackOrMissingProfileCannotPublish() {
        assertFalse(allowed(proof = null))
        assertFalse(allowed(profile = false))
    }

    @Test fun companionSelectionKeepsActiveDirectPinnedButAllowsRealReplacementWhileOff() {
        assertEquals("a", WearCloneLanePolicy.companionNode("a", true, emptySet()))
        assertEquals("a", WearCloneLanePolicy.companionNode("a", true, setOf("a", "b")))
        assertNull(WearCloneLanePolicy.companionNode("a", true, setOf("b")))
        assertEquals("b", WearCloneLanePolicy.companionNode("a", false, setOf("b")))
        assertNull(WearCloneLanePolicy.companionNode("a", false, setOf("b", "c")))
        assertEquals("b", WearCloneLanePolicy.companionNode(null, false, setOf("b")))
    }

    @Test fun relayAcceptsOnlyAnAuthenticatedAdvancingLiveTailWhileFollowing() {
        fun candidate(selected: Boolean = true, local: Boolean = false, final: Boolean = true,
                      repair: Boolean = false, live: Boolean = true, fresh: Boolean = true,
                      clone: Boolean = false) =
            WearCloneLanePolicy.acceptsCompanionTail(selected, local, final, repair, live, fresh, clone)
        assertTrue(candidate())
        assertFalse(candidate(selected = false))
        assertFalse(candidate(local = true))
        assertFalse(candidate(final = false))
        assertFalse(candidate(repair = true))
        assertFalse(candidate(live = false))
        assertFalse(candidate(fresh = false))
        assertFalse(candidate(clone = true))
    }

    @Test fun companionReceiptsArePerNodePerLaneAndDoNotRenewFromReplay() {
        val receipts = WearCloneRelayReceipts()
        receipts.note("s1", "phoneA", now)
        assertEquals(now, receipts.sample("s1", "phoneA"))
        assertNull(receipts.sample("s2", "phoneA"))
        assertNull(receipts.sample("s1", "phoneB"))
        receipts.note("s1", "phoneA", now - 60_000L)
        assertEquals(now, receipts.sample("s1", "phoneA"))
        receipts.note("s1", "phoneB", now + 60_000L)
        assertNull(receipts.sample("s1", "phoneA"))
        assertEquals(now + 60_000L, receipts.sample("s1", "phoneB"))
        receipts.clear("s1")
        assertNull(receipts.sample("s1", "phoneB"))
    }

    @Test fun oldAndFutureSamplesAreNotLiveEvenOnReconnect() {
        assertFalse(allowed(clock = now + 330001L))
        assertTrue(allowed(clock = now + 330000L))
        assertFalse(allowed(clock = now - 15001L))
    }
}
