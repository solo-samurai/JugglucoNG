package tk.glucodata

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WearCloneSourceControllerTests {
    private class FakeNames : WearClonePeerNames {
        val names = mutableMapOf<String, WearClonePeerName>()
        var next = 1
        override fun getOrCreate(id: String) = names.getOrPut(id) { WearClonePeerName(next++) }
        override fun rename(id: String, alias: String?) { names[id] = getOrCreate(id).copy(alias = alias) }
        override fun remove(id: String) { names.remove(id) }
    }

    private class FakeNative : WearCloneSourceGateway {
        val peers = linkedMapOf<String, Boolean>()
        val mutations = mutableListOf<String>()
        var next = 0
        var qrPayload = ""
        var failList = false
        override fun list(): String? = if (failList) null else JSONArray().apply {
            peers.forEach { (id, enabled) -> put(JSONObject().apply {
                put("id", id); put("hybrid", true); put("enabled", enabled); put("pending", true); put("updatedAtMs", 0L)
            }) }
        }.toString()
        override fun add(hybrid: Boolean): String = "WCS-%011x".format(++next).also {
            peers[it] = true
            mutations += "add:$hybrid"
        }
        override fun qr(id: String): String? = qrPayload.takeIf { id in peers }
        override fun remove(id: String): Boolean { mutations += "remove:$id"; return peers.remove(id) != null }
        override fun setEnabled(id: String, enabled: Boolean): Boolean {
            mutations += "enable:$id:$enabled"
            if (id !in peers) return false
            peers[id] = enabled
            return true
        }
    }

    @Test fun listAndActionsUseStableIdsEvenIfEarlierHostWasRemoved() {
        val native = FakeNative()
        val controller = WearCloneSourceController(native, FakeNames())
        val first = controller.add(false)
        val second = controller.add(true)
        val stale = controller.list().last().id
        assertNotEquals(first, second)
        assertEquals(second, stale)
        native.peers.remove(first)
        val replacement = controller.add(true)
        assertTrue(controller.remove(stale))
        assertEquals(listOf(replacement), controller.list().map { it.id })
        assertFalse(controller.setEnabled(stale, false))
        assertTrue(controller.list().single().enabled)
        assertTrue(controller.setEnabled(replacement, false))
        assertFalse(controller.list().single().enabled)
    }

    @Test fun displayAliasesKeepStableNativeIdentitiesAndSurviveControllerRecreation() {
        val native = FakeNative()
        val names = FakeNames()
        val controller = WearCloneSourceController(native, names)
        val first = controller.add(false)
        val second = controller.add(false)
        val peers = controller.list()
        assertNotEquals(peers[0].displayNumber, peers[1].displayNumber)
        assertTrue(controller.rename(second, "  Pixel 11  "))
        val recreated = WearCloneSourceController(native, names)
        assertEquals("Pixel 11", recreated.list().last().alias)
        assertTrue(recreated.remove(first))
        assertEquals(peers[1].displayNumber, recreated.list().single().displayNumber)
        assertEquals(second, recreated.list().single().id)
        assertFalse(recreated.rename(first, "Removed"))
        assertTrue(recreated.rename(second, "   "))
        assertNull(recreated.list().single().alias)
        assertTrue(recreated.remove(second))
        assertTrue(names.names.isEmpty())
    }

    @Test fun aNonCloneIdCannotReachNativeMutationOrRevealQr() {
        val native = FakeNative()
        val controller = WearCloneSourceController(native, FakeNames())
        listOf("0", "my-companion", "WCS-xyz").forEach { invalid ->
            assertTrue(runCatching { controller.remove(invalid) }.isFailure)
            assertTrue(runCatching { controller.setEnabled(invalid, false) }.isFailure)
            assertTrue(runCatching { controller.qr(invalid) }.isFailure)
        }
        assertTrue(native.mutations.isEmpty())
    }

    @Test fun qrRequiresAnAuthenticatedReceiverPayloadAndNoPersistence() {
        val native = FakeNative()
        val controller = WearCloneSourceController(native, FakeNames())
        val id = controller.add(true)
        native.qrPayload = JSONObject().put("receive", true).put("pass", "test-only").put("label", id).toString() + " MirrorJuggluco"
        assertEquals(native.qrPayload, controller.qr(id))
        listOf(
            "", "unrelated",
            "{\"receive\":true,\"label\":\"$id\"} MirrorJuggluco",
            "{\"receive\":true,\"pass\":null,\"label\":\"$id\"} MirrorJuggluco",
            "{\"receive\":false,\"pass\":\"test\",\"label\":\"$id\"} MirrorJuggluco",
            "{\"receive\":true,\"pass\":\"test\",\"label\":\"WCS-00000000002\"} MirrorJuggluco",
            "{\"receive\":true,\"pass\":\"test\",\"label\":\"$id\",\"stream\":true} MirrorJuggluco",
        ).forEach { invalid ->
            native.qrPayload = invalid
            assertTrue(runCatching { controller.qr(id) }.isFailure)
        }
        native.peers.remove(id)
        assertTrue(runCatching { controller.qr(id) }.isFailure)
    }

    @Test fun listFailureIsNotReportedAsAnEmptyHealthyRoster() {
        val native = FakeNative()
        val controller = WearCloneSourceController(native, FakeNames())
        assertTrue(controller.list().isEmpty())
        native.failList = true
        assertTrue(runCatching { controller.list() }.isFailure)
    }
}
