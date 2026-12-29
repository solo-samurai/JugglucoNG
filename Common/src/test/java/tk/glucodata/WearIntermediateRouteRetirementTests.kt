package tk.glucodata

import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Actual persisted release, intermediate-test, and modern route fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class WearIntermediateRouteRetirementTests {
    private val first = "SIBI:TESTPRIMARY"
    private val second = "SIBI:TESTSECONDARY"
    private val legacy = "SIBI:RELEASED"
    private val routing get() = Applic.app.getSharedPreferences("wear_routing_request", Context.MODE_PRIVATE)
    private val claims get() = Applic.app.getSharedPreferences("wear_sensor_claim", Context.MODE_PRIVATE)
    private val sets get() = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_routing_request", "wear_sensor_claim", "wear_direct_set", "wear_direct_setup"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearProtocol.resetForTest()
        WearDirectSetup.cancelAll()
        SensorBluetooth.gattcallbacks.clear()
    }

    @After fun finish() { WearProtocol.resetForTest(); WearDirectSetup.cancelAll(); SensorBluetooth.gattcallbacks.clear() }

    private fun oldTestPhone(node: String, sensor: String) {
        routing.edit().putBoolean("direct.$node", true).putBoolean("enter.$node", true).putString("sensor.$node", sensor)
            .putLong("route.generation.$node", 200).putBoolean("route.direct.$node", true)
            .putString("route.sensor.$node", sensor).putLong("route.ack.$node", 200).commit()
    }

    private fun oldTestWatch() {
        claims.edit().putBoolean("direct_requested", true).putString("target_sensor", first)
            .putString("route_node", "phone").putLong("route_generation", 200).putBoolean("route_direct", true)
            .putString("route_sensor", first).putLong("pending_return_generation", 200).putLong("route_seen.phone", 200).commit()
    }

    @Test fun activeIntermediatePhoneRouteReturnsOnlyItsOwnLaneAndNeverRestartsFromNativeRetry() {
        assumeFalse(Applic.isWearable)
        oldTestPhone("old", first)
        // Exact public release preference shape; its independent assignment is untouched.
        routing.edit().putBoolean("direct.released", true).putBoolean("enter.released", true).putString("sensor.released", legacy).commit()
        val sibling = Libre2GattCallback("TESTLIBRE2", 42L)
        sibling.setPause(true)
        SensorBluetooth.gattcallbacks.add(sibling)
        assertEquals(setOf(first), WearRoutingRequest.retireIntermediateRoutes())
        assertFalse(WearRoutingRequest.directRequested("old"))
        assertTrue(WearRoutingRequest.enterRequested("old"))
        assertTrue(WearRoutingRequest.directRequested("released"))
        assertEquals(legacy, WearRoutingRequest.assignedSensor("released"))
        assertTrue(sibling.pauseRequested())
        assertFalse(routing.all.keys.any { it.startsWith("route.") })
        // The JNI entry consumes a persisted obsolete ON, even with no sender.
        assertTrue(WearRoutingRequest.applyNativeLegacyRouting("old", byteArrayOf(0), true))
        assertFalse(WearRoutingRequest.directRequested("old"))
        assertFalse(WearRoutingRequest.ignoresRetiredNativeOn("released", true))
        assertFalse(WearRoutingRequest.preserveRetiredTestRadio("released"))
        assertTrue(WearRoutingRequest.preserveRetiredTestRadio("old"))
        assertFalse(WearRoutingRequest.ignoresRetiredNativeOn("old", false))
        assertTrue(WearRoutingRequest.retireIntermediateRoutes().isEmpty())
        // A fresh user request can still set ON; an old JNI retry cannot defeat OFF.
        val new = WearRoutingRequest.record("old", true, true, first)!!
        assertTrue(new.direct)
        assertFalse(WearRoutingRequest.preserveRetiredTestRadio("old"))
        assertTrue(WearRoutingRequest.applyNativeLegacyRouting("old", byteArrayOf(0), true))
        WearRoutingRequest.revokeAllDirectSensors()
        assertTrue(WearRoutingRequest.applyNativeLegacyRouting("old", byteArrayOf(0), true))
        assertFalse(WearRoutingRequest.directRequested("old"))
        assertTrue(sibling.pauseRequested())
    }

    @Test fun canceledIntermediateOffCannotBeRevivedByQueuedNativeOnAndDoesNotRearmRadio() {
        assumeFalse(Applic.isWearable)
        routing.edit().putBoolean("direct.off", false).putBoolean("enter.off", true)
            .putLong("route.generation.off", 200).putBoolean("route.direct.off", false)
            .putString("route.sensor.off", first).commit()
        assertTrue(WearRoutingRequest.retireIntermediateRoutes().isEmpty())
        assertTrue(WearRoutingRequest.applyNativeLegacyRouting("off", byteArrayOf(0), true))
        assertFalse(WearRoutingRequest.directRequested("off"))
        assertTrue(WearRoutingRequest.preserveRetiredTestRadio("off"))
        assertTrue(WearRoutingRequest.enterRequested("off"))
    }

    @Test fun obsoleteMarkersCannotRetireAnUnrelatedReleasedSelectionOrModernSnapshot() {
        assumeFalse(Applic.isWearable)
        oldTestPhone("changed", first)
        // A released phone downgraded and selected a different actual lane.
        routing.edit().putString("sensor.changed", legacy).commit()
        oldTestPhone("modern", second)
        val pending = WearDirectSet.begin("modern", true)!!
        val request = WearDirectSetup.begin("modern", second, pending.epoch)!!
        assertTrue(WearDirectSetup.acceptReceipt("modern", WearDirectSetup.Receipt(request.ticket, true)))
        WearDirectSetup.finish(request)
        val route = WearDirectSet.commitPreparedAll("modern", pending.epoch, listOf(request)) { setOf(second) }!!
        assertTrue(WearDirectSet.acknowledge("modern", route))
        val modern = WearDirectSet.phoneIntent("modern")
        assertTrue(WearRoutingRequest.retireIntermediateRoutes().isEmpty())
        assertEquals(modern, WearDirectSet.phoneIntent("modern"))
        assertTrue(WearRoutingRequest.directRequested("modern"))
        assertTrue(WearRoutingRequest.directRequested("changed"))
        assertEquals(legacy, WearRoutingRequest.assignedSensor("changed"))
        assertFalse(WearRoutingRequest.ignoresRetiredNativeOn("changed", true))
        assertTrue(WearRoutingRequest.enterRequested("modern"))
    }

    @Test fun staleIntermediateWatchReturnCannotRestoreDirectAfterRestart() {
        assumeTrue(Applic.isWearable)
        oldTestWatch()
        assertTrue(WearSensorClaim.retireIntermediateRoute())
        assertFalse(claims.getBoolean("direct_requested", true))
        assertFalse(claims.contains("pending_return_generation"))
        assertFalse(claims.contains("route_seen.phone"))
        assertFalse(WearSensorClaim.retireIntermediateRoute())
        // The retired command cannot revive that watch via its first byte.
        val obsolete = java.nio.ByteBuffer.allocate(13 + first.length).put(1).putInt(0x47524332).putLong(200).put(first.toByteArray()).array()
        assertNull(WearSensorClaim.onRouteMessage("phone", obsolete))
        assertFalse(claims.getBoolean("direct_requested", true))
    }

    @Test fun publicWatchBooleanAndHistoricalSeenMarkerDoNotCauseRadioRetirement() {
        assumeTrue(Applic.isWearable)
        claims.edit().putBoolean("direct_requested", true).putLong("route_seen.phone", 200).commit()
        assertFalse(WearSensorClaim.retireIntermediateRoute())
        assertTrue(claims.getBoolean("direct_requested", false))
        assertFalse(claims.contains("route_seen.phone"))
        // Old reachable peer's exact OFF/defaults completes the legacy route.
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "phone")
        assertFalse(WearSensorClaim.onDefaultsMessage("phone", byteArrayOf(0, 1)))
        assertTrue(claims.getBoolean("direct_requested", false))
        assertTrue(WearSensorClaim.onDefaultsMessage("phone", byteArrayOf(0)))
        assertFalse(claims.getBoolean("direct_requested", true))
    }

    @Test fun delayedLegacyOnCannotStartDirectAfterModernHandshakeBeforeSnapshot() {
        assumeTrue(Applic.isWearable)
        claims.edit().putBoolean("direct_requested", false).putString("target_sensor", legacy).commit()
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "phone")
        assertNull(WearDirectSet.watchSnapshot())
        // An in-flight old one-byte ON must not choose the watch's old target
        // merely because the complete replacement set has not arrived yet.
        assertNull(WearSensorClaim.onRouteMessage("phone", byteArrayOf(1)))
        assertFalse(WearSensorClaim.isDirectRequested())
        assertEquals(legacy, claims.getString("target_sensor", null))

        // Real release peers (including a silent, initialized 1.3.3 peer)
        // retain their one-byte control. An upgraded phone may still safely
        // release a legacy assignment before its first modern snapshot.
        for (report in listOf(null, "v:1".toByteArray())) {
            WearProtocol.resetForTest()
            report?.let { WearProtocol.onPeerVersionReport(it, "phone") }
            claims.edit().putString("target_sensor", legacy).commit()
            assertEquals(true, WearSensorClaim.onRouteMessage("phone", byteArrayOf(1)))
            assertEquals(legacy, WearSensorClaim.legacyTargetIfDirect())
            WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "phone")
            assertEquals(false, WearSensorClaim.onRouteMessage("phone", byteArrayOf(0)))
            assertFalse(WearSensorClaim.isDirectRequested())
        }
        assertNull(WearDirectSet.watchSnapshot())
    }

    @Test fun modernWatchSnapshotSurvivesTestRetirementAndMalformedLegacyTraffic() {
        assumeTrue(Applic.isWearable)
        oldTestWatch()
        val snapshot = WearDirectSet.Snapshot(301, true, mapOf(first to 301L))
        sets.edit().putString("watch.node", "phone")
            .putString("watch.snapshot", WearDirectSet.encode(snapshot).copyOfRange(1, WearDirectSet.encode(snapshot).size).toString(Charsets.UTF_8))
            .putLong("watch.active", snapshot.generation).commit()
        assertFalse(WearSensorClaim.retireIntermediateRoute())
        assertEquals(snapshot, WearDirectSet.watchSnapshot())
        assertTrue(WearDirectSet.watchActivated(snapshot))
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "other-old-phone")
        assertNull(WearSensorClaim.onRouteMessage("other-old-phone", byteArrayOf(0)))
        assertEquals(snapshot, WearDirectSet.watchSnapshot())
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "phone")
        assertNull(WearSensorClaim.onRouteMessage("phone", byteArrayOf(0, 1)))
        assertFalse(WearSensorClaim.onDefaultsMessage("phone", byteArrayOf(0, 1)))
        assertEquals(snapshot, WearDirectSet.watchSnapshot())
    }
}
