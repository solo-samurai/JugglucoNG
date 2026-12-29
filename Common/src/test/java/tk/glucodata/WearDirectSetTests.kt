package tk.glucodata

import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.rules.TestName
import org.robolectric.RuntimeEnvironment
import android.content.Context
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class WearDirectSetTests {
    @get:Rule val testName = TestName()
    // Real ownership receipts and temporary phone preference are process-local.
    // Distinct simulated physical identities prevent one test's handback from
    // influencing a later test in the same Robolectric sandbox.
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16).uppercase()
    private val first get() = "SIBI:TESTPRIMARY$suffix"
    private val second get() = "ICAN:TESTSECONDARY$suffix"
    private val third get() = "LIBRE:TESTTHIRD$suffix"
    private val pair get() = setOf(first, second)
    private val all get() = pair + third
    private val cadenceNode get() = "cadence-watch-$suffix"

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        resetRouteFixture()
        SensorBluetooth.gattcallbacks.clear()
    }
    @After fun finish() { resetRouteFixture() }

    /** Robolectric may reuse this sandbox. Retire this test's routes before
     * cancelling their IO children, so a previous test's monitor cannot keep
     * the same node in the worker set or mutate the next test's preferences. */
    private fun resetRouteFixture() {
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearDirectSetup.cancelAll()
        WearProtocol.resetForTest()
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        executor.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        val scope = MessageSender.scope.coroutineContext[Job]!!
        runBlocking {
            withTimeout(5_000) {
                // Cancellation finally blocks may enqueue a last reconciliation.
                // Routes and capabilities are already retired; drain that work
                // and all children before the new fixture can reuse a node ID.
                while (true) {
                    val children = scope.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.cancel() }
                    children.joinAll()
                }
            }
        }
        executor.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        // A coroutine cancelled before its body starts cannot execute finally.
        // With the scope drained, discard only test-process route bookkeeping.
        for (field in listOf("worker", "retries", "returnRetries", "watchAckRetries", "restoreWorkers")) {
            val entries = WearDirectSet::class.java.getDeclaredField(field).apply { isAccessible = true }
                .get(WearDirectSet) as MutableSet<*>
            entries.clear()
        }
        for (field in listOf("deferredFirstAcks", "preparedWhileUnarmed", "restoreProbes")) {
            val entries = WearDirectSet::class.java.getDeclaredField(field).apply { isAccessible = true }
                .get(WearDirectSet) as MutableMap<*, *>
            entries.clear()
        }
        peerBook().clear()
    }

    /** Discovery can join an existing acquisition monitor rather than abort
     * inline. Wait for that real worker, without advancing the simulated clock
     * or injecting additional discovery events. The original deadline and
     * final OFF assertions remain exact. */
    private fun awaitRouteOff(node: String) {
        for (attempt in 0 until 300) {
            if (WearDirectSet.enabled(node) != true) break
            Thread.sleep(10)
        }
        assertFalse("route remained enabled after discovery/monitor completed", WearDirectSet.enabled(node)!!)
    }

    /** Use the real persisted setup request and exact matching receipt path. */
    private fun prepare(node: String, sensor: String, epoch: Long, applied: Boolean = true): WearDirectSetup.Pending {
        val request = WearDirectSetup.begin(node, sensor, epoch)!!
        assertFalse(WearDirectSetup.acceptReceipt("wrong-$node", WearDirectSetup.Receipt(request.ticket, true)))
        assertTrue(WearDirectSetup.acceptReceipt(node, WearDirectSetup.Receipt(request.ticket, applied)))
        WearDirectSetup.finish(request)
        return request
    }

    @Test fun waitingForFirstTransferableSampleKeepsEveryLaneOnPhoneAndDoesNotRenewTheWait() {
        val node = "watch"
        val roster = setOf(first, second)
        val state = WearDirectSet.begin(node, true)!!
        assertTrue(WearDirectSet.deferSetup(node, state.epoch, roster, 15 * 60_000))
        val pending = WearDirectSet.phoneIntent(node)!!
        assertEquals(WearDirectSet.STATUS_WARMUP, WearDirectSet.status(node))
        val deadline = pending.setupWait!!.untilElapsed
        assertTrue(pending.snapshot.lanes.isEmpty())
        assertTrue(WearDirectSet.effectiveAssigned(node).orEmpty().isEmpty())
        assertTrue(WearDirectSet.validSetupWait(pending, roster, deadline - 1))
        assertFalse(WearDirectSet.validSetupWait(pending, roster, deadline))
        assertFalse(WearDirectSet.validSetupWait(pending, setOf(first), deadline - 1))
        assertTrue(WearDirectSet.deferSetup(node, state.epoch, roster, 40 * 60_000))
        assertEquals(deadline, WearDirectSet.phoneIntent(node)!!.setupWait!!.untilElapsed)
        val prepared = roster.map { prepare(node, it, state.epoch) }
        assertNull(WearDirectSet.commitPreparedAll(node, state.epoch, prepared, eligible = { roster }))
        assertFalse(WearDirectSet.finishSetupWait(node, state.epoch, roster, deadline))
        assertFalse(WearDirectSet.finishSetupWait(node, state.epoch, setOf(first), deadline - 1))
        assertTrue(WearDirectSet.finishSetupWait(node, state.epoch, roster, deadline - 1))
        assertEquals(WearDirectSet.STATUS_PENDING, WearDirectSet.status(node))
        // Receiver setup can complete after the original warmup deadline: the
        // exact complete roster ACK is independently bounded from here.
        val elapsed = android.os.SystemClock.elapsedRealtime()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(deadline - elapsed + 1))
        assertFalse(WearDirectSet.validSetupWait(pending, roster))
        assertNull(WearDirectSet.commitPreparedAll(node, state.epoch, prepared.take(1), eligible = { setOf(first, third) }))
        val complete = WearDirectSet.commitPreparedAll(node, state.epoch, prepared, eligible = { roster })!!
        assertEquals(roster, complete.lanes.keys)
        assertNull(WearDirectSet.phoneIntent(node)!!.setupWait)
        assertTrue(WearDirectSet.effectiveAssigned(node).orEmpty().isEmpty()) // still no route ACK
        WearDirectSet.begin(node, false)
        assertFalse(WearDirectSet.deferSetup(node, state.epoch, roster, 60_000))
        assertNull(WearDirectSet.commitPreparedAll(node, state.epoch, prepared, eligible = { roster }))
    }

    @Test fun allThreeExactSetupsCommitInOneSnapshotAndRequireExactRouteAck() {
        val intent = WearDirectSet.begin("watch", true)!!
        val prepared = mutableListOf(prepare("watch", first, intent.epoch))
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all })
        assertTrue(WearDirectSet.assigned("watch")!!.isEmpty())
        prepared += prepare("watch", second, intent.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all })
        prepared += prepare("watch", third, intent.epoch)
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all }!!
        assertEquals(all, route.lanes.keys)
        assertEquals(setOf(route.generation), route.lanes.values.toSet())
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        val partial = route.copy(lanes = route.lanes - first)
        assertFalse(WearDirectSet.acknowledge("watch", partial))
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        assertFalse(WearDirectSet.globalAcquired(route, partial.lanes.keys) { true })
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertEquals(all, WearDirectSet.effectiveAssigned("watch"))
        assertFalse(WearDirectSet.globalAcquired(route, all) { it != first })
        assertTrue(WearDirectSet.globalAcquired(route, all) { true })
    }

    @Test fun oneFailedOrUnavailableSetupAbortsGlobalInsteadOfEnrollingSibling() {
        val intent = WearDirectSet.begin("watch", true)!!
        val accepted = prepare("watch", first, intent.epoch)
        val unavailable = prepare("watch", second, intent.epoch, false)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(accepted, unavailable)) { pair })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(accepted)) { all })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, emptyList()) { emptySet() })
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        assertTrue(WearDirectSet.abortGlobal("watch", intent.epoch))
        assertFalse(WearDirectSet.enabled("watch")!!)
        assertTrue(WearDirectSet.assigned("watch")!!.isEmpty())
        assertFalse(WearDirectSet.abortGlobal("watch", intent.epoch))
    }

    @Test fun preparedRosterMustStillMatchEligibilityAndSourceNode() {
        val intent = WearDirectSet.begin("watch", true)!!
        val one = prepare("watch", first, intent.epoch)
        val wrongNode = prepare("watch-b", second, intent.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, wrongNode)) { pair })
        val two = prepare("watch", second, intent.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two)) { all })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two)) { setOf(first) })
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two, one)) { pair })
        assertNotNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, listOf(one, two)) { pair })
    }

    @Test fun currentGlobalFailureReturnsAllEvenWhenSiblingHasAReading() {
        val intent = WearDirectSet.begin("watch", true)!!
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertFalse(WearDirectSet.globalAcquired(route, pair) { it == second })
        assertFalse(WearDirectSet.abortOnPhoneFallback("watch", first, route.generation, false))
        assertFalse(WearDirectSet.abortOnPhoneFallback("other-watch", first, route.generation, true))
        assertFalse(WearDirectSet.abortOnPhoneFallback("watch", first, route.generation - 1, true))
        assertTrue(WearDirectSet.abortOnPhoneFallback("watch", first, route.generation, true))
        val off = WearDirectSet.phoneIntent("watch")!!.snapshot
        assertFalse(off.enabled)
        assertTrue(off.lanes.isEmpty())
        assertTrue(off.generation > route.generation)
        assertFalse(WearDirectSet.acknowledge("watch", route))
        assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned("watch"))
    }

    @Test fun staleSetupAndAckCannotReanimateAnOffOrReplacementRoute() {
        val intent = WearDirectSet.begin("watch", true)!!
        val prepared = all.map { prepare("watch", it, intent.epoch) }
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all }!!
        val off = WearDirectSet.begin("watch", false)!!
        assertFalse(off.snapshot.enabled)
        assertFalse(WearDirectSet.acknowledge("watch", route))
        assertNull(WearDirectSet.commitPreparedAll("watch", intent.epoch, prepared) { all })
        val replacement = WearDirectSet.begin("watch", true)!!
        assertNotEquals(intent.epoch, replacement.epoch)
        assertNull(WearDirectSet.commitPreparedAll("watch", replacement.epoch, prepared) { all })
        assertFalse(WearDirectSet.abortGlobal("watch", intent.epoch))
        val next = WearDirectSet.commitPreparedAll("watch", replacement.epoch, all.map { prepare("watch", it, replacement.epoch) }) { all }!!
        assertFalse(WearDirectSet.acknowledge("watch", route))
        assertTrue(WearDirectSet.acknowledge("watch", next))
        assertEquals(all, WearDirectSet.effectiveAssigned("watch"))
    }

    @Test fun noTwoWatchesOrLegacyRouteCanClaimSameSensorInGlobalBatch() {
        val a = WearDirectSet.begin("watch-a", true)!!
        val b = WearDirectSet.begin("watch-b", true)!!
        assertNotNull(WearDirectSet.commitPreparedAll("watch-a", a.epoch, pair.map { prepare("watch-a", it, a.epoch) }) { pair })
        assertNull(WearDirectSet.commitPreparedAll("watch-b", b.epoch, all.map { prepare("watch-b", it, b.epoch) }) { all })
        assertTrue(WearDirectSet.assigned("watch-b")!!.isEmpty())
        assertNull(WearRoutingRequest.record("watch-legacy", true, false, first))
        assertTrue(WearDirectSet.abortGlobal("watch-b", b.epoch))
        assertEquals(pair, WearDirectSet.assigned("watch-a"))
    }

    @Test fun individualReturnOnGlobalDirectStopsAllAndStaleReturnCannotStopReplacement() {
        val intent = WearDirectSet.begin("watch", true)!!
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertFalse(WearDirectSet.returnGlobalForSensor("watch", first, route.generation - 1))
        val returned = WearRoutingRequest.revokeSensor(first)
        assertEquals(1, returned.size)
        assertFalse(returned.single().legacyStop)
        assertFalse(WearDirectSet.enabled("watch")!!)
        assertTrue(WearDirectSet.effectiveAssigned("watch")!!.isEmpty())
        val replacement = WearDirectSet.begin("watch", true)!!
        val next = WearDirectSet.commitPreparedAll("watch", replacement.epoch, pair.map { prepare("watch", it, replacement.epoch) }) { pair }!!
        assertFalse(WearDirectSet.returnGlobalForSensor("watch", first, route.generation))
        assertEquals(next, WearDirectSet.phoneIntent("watch")!!.snapshot)
    }

    @Test fun explicitGlobalDirectPrefersEveryAssignedLaneAndAutoIsComplementary() {
        val prefer = SensorOwnershipPolicy.Intent.PREFER
        val take = SensorOwnershipPolicy.Intent.TAKE
        val never = SensorOwnershipPolicy.Intent.NEVER
        assertEquals(prefer, globalSetWatchIntent(prefer, false))
        assertEquals(prefer, globalSetWatchIntent(prefer, true))
        assertEquals(never, globalSetWatchIntent(take, false))
        assertEquals(take, globalSetWatchIntent(take, true))
        val temporary = phoneReturnIntent(take, 3_000, 1_000)
        assertEquals(prefer, temporary)
        assertTrue(SensorOwnershipPolicy.shouldReadLocally(true, temporary, false, 0,
            SensorOwnershipPolicy.PeerReport(true, 100, 999), 1_000, 3_000))
    }

    @Test fun peerProofRemainsSourceBound() {
        val book = DirectPeerProofBook()
        book.note("other-watch", first, SensorOwnershipPolicy.PeerReport(true, 100, 100))
        assertNull(book.get("target-watch", first, 101))
        book.note("target-watch", first, SensorOwnershipPolicy.PeerReport(false, 0, 101))
        assertFalse(book.get("target-watch", first, 102)!!.hasReadingProof)
        assertTrue(book.get("other-watch", first, 102)!!.hasReadingProof)
        book.note("target-watch", first, SensorOwnershipPolicy.PeerReport(true, 110, 110))
        assertEquals(110L, book.get("target-watch", first, 111)!!.lastReadingMs)
    }

    @Test fun fullSnapshotIsExactAndDurablyOrdered() {
        val both = WearDirectSet.Snapshot(3, true, pair.associateWith { 3L })
        val off = WearDirectSet.Snapshot(4, false, emptyMap())
        assertEquals(both, WearDirectSet.decode(WearDirectSet.encode(both)))
        assertEquals(off, WearDirectSet.decode(WearDirectSet.encode(off)))
        assertTrue(WearDirectSet.newer(both, off, 3))
        assertFalse(WearDirectSet.newer(off, both, 4))
        assertTrue(WearDirectSet.newer(off, off, 4))
        assertFalse(WearDirectSet.newer(off, both.copy(generation = 4), 4))
        assertNull(WearDirectSet.decode(WearRouteProtocol.legacyCommand(true)))
        assertNull(WearRouteProtocol.decodeLegacyCommand(WearDirectSet.encode(both)))
        assertNull(WearRouteProtocol.decodeLegacyCommand(WearDirectSet.encode(off)))
        assertNull(WearDirectSet.decode(WearDirectSet.encode(off.copy(lanes = mapOf(first to 2L)))))
        assertNull(WearDirectSet.decode(WearDirectSet.encode(both.copy(lanes = emptyMap()))))
        assertNull(WearDirectSet.decode(WearDirectSet.encode(both.copy(lanes = mapOf(first to 3L, second to 2L)))))
    }

    @Test fun initialAcquisitionProofIsDurableOnlyForTheExactCompleteGeneration() {
        val intent = WearDirectSet.begin("watch", true)!!
        val baselines = mapOf(first to 100L, second to 200L)
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) }, baselines) { pair }!!
        assertEquals(baselines, WearDirectSet.phoneIntent("watch")!!.firstProofBaselines)
        assertFalse(WearDirectSet.recordAcquired("watch", route) { true })
        assertFalse(WearDirectSet.acquisitionCompleted("watch", route))
        assertTrue(WearDirectSet.acknowledge("watch", route))
        assertFalse(WearDirectSet.recordAcquired("watch", route) { it == first })
        assertTrue(WearDirectSet.recordAcquired("watch", route) { true })
        assertTrue(WearDirectSet.acquisitionCompleted("watch", route))
        // A later absent proof does not reopen the initial acquisition deadline.
        assertFalse(WearDirectSet.recordAcquired("watch", route) { false })
        assertTrue(WearDirectSet.acquisitionCompleted("watch", route))
        WearDirectSet.begin("watch", false)
        assertTrue(WearDirectSet.phoneIntent("watch")!!.firstProofBaselines.isEmpty())
        assertFalse(WearDirectSet.acquisitionCompleted("watch", route))
        val replacement = WearDirectSet.begin("watch", true)!!
        val next = WearDirectSet.commitPreparedAll("watch", replacement.epoch, pair.map { prepare("watch", it, replacement.epoch) }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", next))
        assertFalse(WearDirectSet.acquisitionCompleted("watch", next))
        assertFalse(WearDirectSet.recordAcquired("watch", route) { true })
    }

    @Test fun receivedWatchRouteDoesNotPreferUntilExactAckTransportSucceeds() {
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        fun persist(node: String, snapshot: WearDirectSet.Snapshot) {
            shared.edit().putString("watch.node", node).putString("watch.snapshot",
                WearDirectSet.encode(snapshot).copyOfRange(1, WearDirectSet.encode(snapshot).size).toString(Charsets.UTF_8)).commit()
        }
        val route = WearDirectSet.Snapshot(3, true, pair.associateWith { 3L })
        persist("phone", route)
        assertEquals(false, WearDirectSet.watchPrefers(first))
        assertEquals(false, WearDirectSet.watchPrefers(second))
        assertFalse(WearDirectSet.activateWatch("other-phone", route))
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertEquals(true, WearDirectSet.watchPrefers(first))
        assertEquals(true, WearDirectSet.watchPrefers(second))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        val off = WearDirectSet.Snapshot(4, false, emptyMap())
        persist("phone", off)
        assertEquals(false, WearDirectSet.watchPrefers(first))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        val replacement = WearDirectSet.Snapshot(5, true, pair.associateWith { 5L })
        persist("phone", replacement)
        assertEquals(false, WearDirectSet.watchPrefers(first))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        assertTrue(WearDirectSet.activateWatch("phone", replacement))
    }

    @Test fun knownOldPeerCannotSilentlyReceiveOneOfSeveralEligibleLanes() {
        assertNull(WearRoutingRequest.legacySingleTarget(emptyList(), null))
        assertNull(WearRoutingRequest.legacySingleTarget(pair.toList(), first))
        assertNull(WearRoutingRequest.legacySingleTarget(pair.toList(), null))
        assertNull(WearRoutingRequest.legacySingleTarget(listOf(first), second))
        assertEquals(first, WearRoutingRequest.legacySingleTarget(listOf(first), null))
        assertEquals(first, WearRoutingRequest.legacySingleTarget(listOf(first), first))
    }

    @Test fun capablePeerUpgradePreservesLegacyUntilAllScopedReceiptsAreReady() {
        // Exact preference shape of public 1.3.3/1.3.4, no revision or ACK.
        Applic.app.getSharedPreferences("wear_routing_request", Context.MODE_PRIVATE).edit()
            .putBoolean("direct.watch", true).putBoolean("enter.watch", true).putString("sensor.watch", first).commit()
        val legacy = WearRoutingRequest.currentLegacyIntent("watch")!!
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "watch")
        WearDirectSet.resumePhoneRoute("watch") { current ->
            assertEquals(legacy, current)
            val one = prepare("watch", first, current.generation)
            // On startup the callback for the working legacy sensor may not exist yet.
            assertNull(WearDirectSet.commitPreparedAll("watch", current.generation,
                listOf(prepare("watch", second, current.generation)), migrating = current) { setOf(second) })
            val failed = prepare("watch", second, current.generation, false)
            assertNull(WearDirectSet.commitPreparedAll("watch", current.generation, listOf(one, failed),
                migrating = current) { pair })
            assertNull(WearDirectSet.phoneIntent("watch"))
            assertTrue(WearRoutingRequest.directRequested("watch"))
            assertEquals(setOf(first), WearRoutingRequest.effectiveAssignedSensors("watch"))
        }
        // Retry on a subsequent discovery, then a single full route replaces the legacy one.
        WearDirectSet.resumePhoneRoute("watch") { current ->
            val route = WearDirectSet.commitPreparedAll("watch", current.generation,
                pair.map { prepare("watch", it, current.generation) }, migrating = current) { pair }!!
            assertTrue(route.generation > current.generation)
            assertTrue(WearDirectSet.acknowledge("watch", route))
            assertEquals(pair, WearRoutingRequest.effectiveAssignedSensors("watch"))
            assertTrue(WearRoutingRequest.enterRequested("watch"))
        }
    }

    @Test fun delayedUpgradeReceiptsCannotOverrideUserTurningDirectOff() {
        val legacy = WearRoutingRequest.record("watch", true, false, first)!!
        WearDirectSet.resumePhoneRoute("watch") { current ->
            val receipts = pair.map { prepare("watch", it, current.generation) }
            val off = WearDirectSet.begin("watch", false)!!
            assertNull(WearDirectSet.commitPreparedAll("watch", legacy.generation, receipts, migrating = current) { pair })
            assertEquals(off, WearDirectSet.phoneIntent("watch"))
        }
    }

    @Test fun orphanedReturnGetsDurableNewerOffEvenIfWatchCounterIsAheadOfResetPhoneClock() {
        val token = System.currentTimeMillis() + 86_400_000L
        if (Applic.isWearable) {
            assertTrue(WearDirectSet.acceptReturn("watch", first, token))
        } else {
            // Actual phone receiver, as if app data were reset while the watch retained Direct.
            MessageSender.onCompanionEnabledChanged(true)
            val payload = org.json.JSONObject().put("protocol", "directSet1").put("kind", "return")
                .put("sensor", first).put("token", token).toString().toByteArray()
            WearSensorClaimStatus.onRemoteStatus("watch", byteArrayOf(0) + payload)
        }
        val stop = WearDirectSet.phoneIntent("watch")!!.snapshot
        assertFalse(stop.enabled)
        assertTrue(stop.generation > token)
        assertEquals(stop, WearDirectSet.decode(WearDirectSet.encode(stop)))
        assertTrue(WearDirectSet.newer(WearDirectSet.Snapshot(token, true, pair.associateWith { token }), stop, token))
        assertFalse(WearDirectSet.acceptReturn("watch", second, token))
        assertEquals(stop, WearDirectSet.phoneIntent("watch")!!.snapshot)
        val next = WearDirectSet.begin("watch", true)!!
        assertFalse(WearDirectSet.acceptReturn("watch", first, token))
        assertEquals(next, WearDirectSet.phoneIntent("watch"))
        assertFalse(WearDirectSet.acceptReturn("other", first, Long.MAX_VALUE))
        WearRoutingRequest.record("legacy", true, false, first)
        assertFalse(WearDirectSet.acceptReturn("legacy", first, token))
        assertNull(WearDirectSet.phoneIntent("legacy"))
    }

    @Test fun futureRevisionAndBackwardWallClockDoNotRejectNewProofOrAdmitOldProof() {
        val future = System.currentTimeMillis() + 86_400_000L
        assertTrue(WearDirectSet.acceptReturn("watch", first, future))
        val intent = WearDirectSet.begin("watch", true)!!
        val baseline = 11L
        val route = WearDirectSet.commitPreparedAll("watch", intent.epoch, pair.map { prepare("watch", it, intent.epoch) },
            pair.associateWith { baseline }) { pair }!!
        val boundary = WearDirectSet.phoneIntent("watch")!!.startedElapsed
        assertTrue(route.generation > future)
        assertTrue(boundary in 0 until future)
        assertTrue(WearDirectSet.acknowledge("watch", route))
        val book = DirectPeerProofBook()
        fun proof() = WearDirectSet.recordAcquired("watch", route) {
            book.fresh("watch", it, boundary, baseline, 1000L, boundary + 20)
        }
        book.note("watch", first, SensorOwnershipPolicy.PeerReport(true, 12, future), boundary - 1)
        book.note("other", second, SensorOwnershipPolicy.PeerReport(true, 13, future), boundary + 1)
        assertFalse(proof())
        book.note("watch", second, SensorOwnershipPolicy.PeerReport(true, 11, 1000), boundary + 2)
        assertFalse(proof()) // repeated baseline, even after the route ACK
        book.note("watch", second, SensorOwnershipPolicy.PeerReport(true, 12, 900), boundary + 3)
        assertFalse(proof()) // first receipt is still from before activation
        book.note("watch", first, SensorOwnershipPolicy.PeerReport(true, 13, 800), boundary + 4)
        assertTrue(proof())
        assertTrue(WearDirectSet.acquisitionCompleted("watch", route))

        // Exercise the same source-bound check via an actual ownership wire report.
        MessageSender.onCompanionEnabledChanged(true)
        val serial = second.toByteArray()
        val wire = java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(1).put(serial.size.toByte())
            .put(serial).putLong(14L).array()
        SensorOwnershipRuntime.onPeerReport(wire, "clock-other")
        assertFalse(SensorOwnershipRuntime.hasFreshPeerReadingProof(second, "clock-watch", boundary, baseline))
        SensorOwnershipRuntime.onPeerReport(wire, "clock-watch")
        assertTrue(SensorOwnershipRuntime.hasFreshPeerReadingProof(second, "clock-watch", boundary, baseline))
    }

    @Test fun delayedUntaggedOwnershipCannotCompleteANewerGlobalGeneration() {
        MessageSender.onCompanionEnabledChanged(true)
        val pending = WearDirectSet.begin("watch", true)!!
        val route = WearDirectSet.commitPreparedAll("watch", pending.epoch, pair.map { prepare("watch", it, pending.epoch) },
            pair.associateWith { 100L }) { pair }!!
        assertTrue(WearDirectSet.acknowledge("watch", route))
        val intent = WearDirectSet.phoneIntent("watch")!!
        for (id in pair) {
            val serial = id.toByteArray()
            val delayed = java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(1).put(serial.size.toByte())
                .put(serial).putLong(101L).array()
            SensorOwnershipRuntime.onPeerReport(delayed, "watch")
        }
        assertFalse(WearDirectSet.recordActivationProof("watch", intent))
        if (!Applic.isWearable) {
            assertEquals(WearSensorClaimState.REQUESTING, WearSensorClaimStatus.remoteState("watch"))
            fun proof(id: String, gen: Long, sample: Long = 101L, from: String = "watch") {
                val frame = WearDirectSet.proofFrame(WearDirectSet.ReadingProof("phone", gen, id, sample))
                WearSensorClaimStatus.onRemoteStatus(from, frame)
            }
            proof(first, route.generation - 1)
            proof(first, route.generation, from = "other-watch")
            proof(first, route.generation, sample = 100L)
            proof(second, route.generation)
            assertFalse(WearDirectSet.recordActivationProof("watch", intent))
            proof(first, route.generation)
            assertTrue("state=${WearDirectSet.phoneIntent("watch")}, assigned=${WearDirectSet.effectiveAssigned("watch")}, outgoing=${MessageSender.outgoingAllowed()}",
                WearDirectSet.recordActivationProof("watch", intent))
        }
    }

    @Test fun autoOwnerCompletesInitialDirectAfterClockRollbackUsingNewSourceReceipt() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "auto-before-direct"
            MessageSender.onCompanionEnabledChanged(true)
            val preferences = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            val autoBefore = preferences.getBoolean(AutoSensorSwitch.PREF_KEY, false)
            preferences.edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(first, 0L, 0) {
                    override fun getReadingIntervalMinutes() = 1
                })
                SensorBluetooth.gattcallbacks.add(DexGattCallback(second, 0L))
                val previous = System.currentTimeMillis()
                val corrected = previous - 60 * 60_000L // much more than either acquisition budget
                val autoOrder = OwnershipStamp(37L, 1000_000_000L, 1000L)
                pair.forEach { id -> SensorOwnershipRuntime.onPeerReport(
                    SensorOwnershipRuntime.encode(id, true, previous, autoOrder), node) }
                reconcileOwnership()
                pair.forEach { assertTrue("actual Auto peer proof must yield the phone", SensorOwnershipRuntime.hasStoodDown(it)) }
                val pending = WearDirectSet.begin(node, true)!!
                val baselines = pair.associateWith { SensorOwnershipRuntime.peerReadingProofSample(it, node) }
                val route = WearDirectSet.commitPreparedAll(node, pending.epoch,
                    pair.map { prepare(node, it, pending.epoch) }, baselines) { pair }!!
                assertEquals(pair.associateWith { previous }, WearDirectSet.phoneIntent(node)!!.firstProofBaselines)
                assertEquals(pair.associateWith { autoOrder }, WearDirectSet.phoneIntent(node)!!.proofOrders)
                WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route))
                val ack = WearDirectSet.phoneIntent(node)!!.ackElapsed
                assertTrue(ack >= 0L)
                fun tagged(id: String, order: OwnershipStamp?, sample: Long = corrected,
                    generation: Long = route.generation, from: String = node) {
                    WearSensorClaimStatus.onRemoteStatus(from, WearDirectSet.proofFrame(
                        WearDirectSet.ReadingProof("phone", generation, id, sample, order = order)))
                }
                // Neither a legacy backward sample nor the pre-activation receipt
                // in a newly constructed report can count as a fresh acquisition.
                tagged(first, null)
                tagged(first, autoOrder.copy(sentNanos = 1001_000_000L))
                tagged(first, OwnershipStamp(37, 2000_000_000L, 2000), generation = route.generation - 1)
                tagged(first, OwnershipStamp(37, 2000_000_000L, 2000), from = "other-watch")
                assertTrue(WearDirectSet.phoneIntent(node)!!.provedSamples.isEmpty())
                advanceSeconds(1)
                val accepted = OwnershipStamp(37, 2000_000_000L, 2000)
                tagged(first, accepted)
                // phoneIntent re-decodes persisted metadata; do not discard the
                // proof merely because its actual measurement is below baseline.
                assertEquals(corrected, WearDirectSet.phoneIntent(node)!!.provedSamples[first])
                assertEquals(accepted, WearDirectSet.phoneIntent(node)!!.proofOrders[first])
                assertEquals(corrected, peerBook().get(node, first)!!.lastReadingMs)
                tagged(first, accepted.copy(sentNanos = 9000_000_000L), sample = previous + 1)
                assertEquals(corrected, WearDirectSet.phoneIntent(node)!!.provedSamples[first])
                assertEquals(corrected, peerBook().get(node, first)!!.lastReadingMs)
                // A new boot is source-wide, not just for the lane that reported
                // it. An in-flight old-boot first proof cannot authorize another lane.
                SensorOwnershipRuntime.onPeerReport(SensorOwnershipRuntime.encode(first, false, 0,
                    OwnershipStamp(38, 1_000_000L, -1)), node)
                tagged(second, OwnershipStamp(37, 3000_000_000L, 3000))
                assertFalse(second in WearDirectSet.phoneIntent(node)!!.provedSamples)
                val newBoot = OwnershipStamp(38, 5_000_000L, 5)
                tagged(first, newBoot, corrected - 60_000L)
                assertEquals(newBoot, WearDirectSet.phoneIntent(node)!!.proofOrders[first])
                assertEquals(corrected - 60_000L, peerBook().get(node, first)!!.lastReadingMs)
                // The already witnessed source boot is also durable across a
                // phone-process restart, including as-yet unproved lanes.
                peerBook().clear()
                tagged(second, OwnershipStamp(37, 4000_000_000L, 4000))
                assertFalse(second in WearDirectSet.phoneIntent(node)!!.provedSamples)
                tagged(second, newBoot)
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                assertEquals(ack, WearDirectSet.phoneIntent(node)!!.ackElapsed)
                assertTrue(WearDirectSet.acquisitionCompleted(node, route))
                // Previously proved lanes still require current-process refresh
                // before accepting any delayed activation after phone restart.
                peerBook().clear()
                tagged(first, OwnershipStamp(38, 6_000_000L, 6), corrected - 120_000L)
                assertEquals(newBoot, WearDirectSet.phoneIntent(node)!!.proofOrders[first])
            } finally { preferences.edit().putBoolean(AutoSensorSwitch.PREF_KEY, autoBefore).commit() }
        }
    }

    @Test fun watchInitialProofUsesActualAcceptedEventAfterAckDespiteBackwardMeasurement() {
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        val route = WearDirectSet.Snapshot(17, true, pair.associateWith { 17L })
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        val bytes = WearDirectSet.encode(route)
        shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        val preAckReceipt = android.os.SystemClock.elapsedRealtime()
        advanceSeconds(1)
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertNull(WearDirectSet.readingProof(first, 100, 99, preAckReceipt))
        advanceSeconds(1)
        val actualReceipt = android.os.SystemClock.elapsedRealtime()
        val proof = WearDirectSet.readingProof(first, 100, 99, actualReceipt)!!
        assertEquals(99L, proof.sample)
        assertEquals(17L, proof.generation)
        assertEquals(7L, proof.order!!.boot)
        assertEquals(actualReceipt, proof.order!!.receiptMs)
        assertNull(WearDirectSet.readingProof(first, 99, 99)) // retained sample is not another receipt
    }

    @Test fun alreadyReadingWatchReportsAdvancesOnlyForActiveSetAndOnlyDuringAcquisition() {
        val route = WearDirectSet.Snapshot(17, true, pair.associateWith { 17L })
        val bytes = WearDirectSet.encode(route)
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        assertNull(WearDirectSet.readingProof(first, 5, 6)) // no delivered ACK
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertNull(WearDirectSet.readingProof(first, 5, 5)) // refresh/replay
        assertEquals(WearDirectSet.ReadingProof("phone", 17, first, 6, shared.getString("watch.boot", "")!!),
            WearDirectSet.readingProof(first, 5, 6)?.copy(order = null))
        assertNull(WearDirectSet.readingProof(third, 5, 6))
        assertNotNull(WearDirectSet.readingProof(second, 5, 6))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(300))
        assertNotNull(WearDirectSet.readingProof(second, 6, 7)) // a five-minute lane can now prove itself
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(DirectAcquisitionBudget.WATCH_PROOF_MS - 300_000L))
        assertNull(WearDirectSet.readingProof(second, 7, 8)) // ordinary heartbeat resumes
    }

    @Test fun acknowledgedWatchRebootRestoresProofWithoutNeedingPhoneOrReactivatingRoute() = kotlinx.coroutines.runBlocking {
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 37)
        val route = WearDirectSet.Snapshot(17, true, pair.associateWith { 17L })
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        val bytes = WearDirectSet.encode(route)
        if (Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", bytes))
        else shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        assertNull(WearDirectSet.readingProof(first, 0, 100)) // new route still requires delivered ACK
        assertTrue(WearDirectSet.activateWatch("phone", route))
        val old = WearDirectSet.readingProof(first, 100, 101)!!
        val initialStart = shared.getLong("watch.startElapsed", -1)
        advanceSeconds(100)
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 38)
        assertTrue(WearDirectSet.watchPrefers(first)!!) // persisted assignment remains authorized offline
        if (Applic.isWearable) WearSensorClaim.restoreOnStart() // actual application boot entrypoint
        // Same route's reply/resend is not a new assignment, regardless of boot.
        assertFalse(WearDirectSet.activateWatch("phone", route))
        assertEquals("boot:38", shared.getString("watch.boot", null))
        assertTrue(shared.getLong("watch.startElapsed", -1) > initialStart)
        assertNull(WearDirectSet.readingProof(first, 101, 101)) // no retained/duplicate sample proof
        val new = WearDirectSet.readingProof(first, 101, 102)!!
        assertEquals(route.generation, new.generation)
        var sends = 0
        WearDirectSet.deliverProof(old, { true }, { sends++; true }, { error("unexpected retry") })
        assertEquals(0, sends) // an old locally captured proof cannot be retried under a new boot
        WearDirectSet.deliverProof(new, { true }, { sends++; true }, { error("unexpected retry") })
        assertEquals(1, sends)
        val restoredStart = shared.getLong("watch.startElapsed", -1)
        advanceSeconds(30)
        if (Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", bytes))
        assertFalse(WearDirectSet.activateWatch("phone", route))
        assertEquals(restoredStart, shared.getLong("watch.startElapsed", -1)) // no renewal on repeated ACK
    }

    private fun phoneProofAfterWatchReboot(atSeconds: Long, timely: Boolean) {
        if (Applic.isWearable) return
        val node = cadenceNode
        val settings = Applic.app.contentResolver
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 7)
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route))
            val before = WearDirectSet.phoneIntent(node)!!
            assertTrue(before.ackElapsed >= 0L)
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
            // The same harness represents each endpoint. Keep the phone's
            // original boot marker and elapsed boundary when the watch reboots.
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 37)
            val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
            val bytes = WearDirectSet.encode(route)
            shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
                bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
            assertTrue(WearDirectSet.activateWatch("phone", route))
            advanceSeconds(atSeconds)
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 38)
            assertFalse(WearDirectSet.activateWatch("phone", route))
            val proof = WearDirectSet.readingProof(second, 100, 101)!!
            val duplicateAck = WearDirectSet.watchAckFrame("phone", route, null)!!
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 7)
            MessageSender.onCompanionEnabledChanged(true)
            WearSensorClaimStatus.onRemoteStatus(node, duplicateAck)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.proofFrame(proof))
            val after = WearDirectSet.phoneIntent(node)!!
            assertEquals(before.ackElapsed, after.ackElapsed)
            assertEquals(before.startedElapsed, after.startedElapsed)
            assertEquals(before.budgets, after.budgets)
            assertEquals(timely, second in after.provedSamples)
            assertEquals(timely, WearDirectSet.recordActivationProof(node, after))
            if (!timely) {
                assertTrue(WearDirectSet.acquisitionExpired(after))
                assertTrue(WearDirectSet.abortOnPhoneFallback(node, second, route.generation, true))
                assertFalse(WearDirectSet.enabled(node)!!)
            }
        } finally { unpark.countDown() }
    }

    @Test fun newBootProofCanCompleteWithinOriginalFiveMinuteLaneBudget() = phoneProofAfterWatchReboot(345, true)

    @Test fun rebootDoesNotRenewOriginalPhoneDeadline() = phoneProofAfterWatchReboot(360, false)

    private fun advanceSeconds(seconds: Long) = org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(seconds))

    /** Real native five-minute callback + one-minute roster, without a radio or native sensor. */
    private fun cadenceRoute(node: String = cadenceNode): WearDirectSet.Snapshot {
        val fast = object : SuperGattCallback(first, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
        }
        val slow = DexGattCallback(second, 0L)
        assertEquals(5, slow.readingIntervalMinutes)
        SensorBluetooth.gattcallbacks.add(fast)
        SensorBluetooth.gattcallbacks.add(slow)
        val pending = WearDirectSet.begin(node, true)!!
        val route = WearDirectSet.commitPreparedAll(node, pending.epoch,
            pair.map { prepare(node, it, pending.epoch) }, pair.associateWith { 100L }) { pair }!!
        assertEquals(mapOf(first to 180_000L, second to 360_000L), WearDirectSet.phoneIntent(node)!!.budgets)
        return route
    }

    @Test fun fastAndFiveMinuteLanesUseTheSameElapsedPolicyButIndependentBudgets() {
        val node = cadenceNode
        val route = cadenceRoute()
        // The phone retains collection until complete ACK. Setup/transport
        // latency cannot consume the slow sample's acquisition allowance.
        advanceSeconds(150)
        assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
        assertTrue(WearDirectSet.acknowledge(node, route))
        val ack = WearDirectSet.phoneIntent(node)!!.ackElapsed
        advanceSeconds(60)
        MessageSender.onCompanionEnabledChanged(true)
        assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
        advanceSeconds(60)
        assertTrue(WearDirectSet.acknowledge(node, route))
        assertEquals(ack, WearDirectSet.phoneIntent(node)!!.ackElapsed) // duplicate ACK does not renew either lane
        MessageSender.onCompanionEnabledChanged(true)
        assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 102))
        advanceSeconds(90) // old phone and global deadlines have both elapsed
        val pending = WearDirectSet.phoneIntent(node)!!
        assertFalse(WearDirectSet.acquisitionExpired(pending))
        assertEquals(mapOf(first to 102L), pending.provedSamples) // durable advancing proof, not a current report
        assertNull(WearDirectSet.pendingLaneRemaining(node, first, route.generation))
        val remaining = WearDirectSet.pendingLaneRemaining(node, second, route.generation)
        assertEquals(150_000L, remaining)
        val wall = System.currentTimeMillis()
        for (correctedWall in listOf(wall - 3_600_000L, wall, wall + 3_600_000L)) {
            assertFalse(SensorOwnershipPolicy.shouldReadLocally(true, SensorOwnershipPolicy.Intent.YIELD,
                false, 0L, null, correctedWall, 11 * 60_000L, DirectAcquisitionBudget.yieldUntil(correctedWall, remaining, false)))
        }
        advanceSeconds(90)
        MessageSender.onCompanionEnabledChanged(true)
        assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
        assertTrue(WearDirectSet.recordActivationProof(node, pending))
        assertTrue(WearDirectSet.acquisitionCompleted(node, route))
        assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        assertFalse(WearDirectSet.abortOnPhoneFallback(node, first, route.generation, true)) // silence is not a Return
        assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        assertTrue(WearDirectSet.returnGlobalForSensor(node, first, route.generation)) // deliberate Return stops all
        assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned(node))
    }

    @Test fun reconcileCannotReturnARouteWhenProofArrivesDuringItsOwnershipDecision() {
        if (Applic.isWearable) return
        val node = cadenceNode
        val route = cadenceRoute()
        assertTrue(WearDirectSet.acknowledge(node, route))
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute {
            parked.countDown()
            unpark.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            // Keep the normal ownership worker parked so only this one actual
            // reconciliation can run across the route/proof commit boundary.
            MessageSender.onCompanionEnabledChanged(true)
            val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
            val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val deciding = Thread {
                try { reconcile.invoke(SensorOwnershipRuntime) }
                catch (t: Throwable) { error.set(t) }
            }.apply { isDaemon = true }
            synchronized(WearDirectSet) {
                deciding.start()
                // The old implementation has already read its peer report by
                // this monitor boundary, but not the durable first-proof state.
                val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < until && !(deciding.state == Thread.State.BLOCKED &&
                        deciding.stackTrace.any { it.methodName.startsWith("pendingLaneRemaining") })) {
                    if (!deciding.isAlive) break
                    Thread.yield()
                }
                assertTrue("reconcile did not reach route proof boundary: ${deciding.stackTrace.toList()}",
                    deciding.state == Thread.State.BLOCKED && deciding.stackTrace.any { it.methodName.startsWith("pendingLaneRemaining") })
                // A proof arrives before the pending-state read completes.
                assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
                assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                assertEquals(pair, WearDirectSet.effectiveAssigned(node))
            }
            deciding.join(5_000L)
            assertFalse(deciding.isAlive)
            assertNull(error.get())
            val observed = WearDirectSet.phoneIntent(node)!!.snapshot
            assertEquals("freshly proven generation was replaced during reconcile", route, observed)
            assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        } finally {
            unpark.countDown()
        }
    }

    /** Park only the ownership executor so tests explicitly drive real reconciliation. */
    private fun withOwnershipParked(action: () -> Unit) {
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try { action() } finally { unpark.countDown() }
    }

    private fun peerBook(): DirectPeerProofBook =
        SensorOwnershipRuntime::class.java.getDeclaredField("directPeerProofs").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as DirectPeerProofBook

    private fun reconcileOwnership() =
        SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }.invoke(SensorOwnershipRuntime)

    private fun peerWire(id: String, owns: Boolean, sample: Long): ByteArray {
        val serial = id.toByteArray()
        return java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(if (owns) 1 else 0)
            .put(serial.size.toByte()).put(serial).putLong(sample).array()
    }

    @Test fun coldAcknowledgedRosterBeforeFirstProofUsesOriginalBudget() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            val original = WearDirectSet.phoneIntent(node)!!
            advanceSeconds(150)
            MessageSender.onCompanionEnabledChanged(true)
            val callbacks = SensorBluetooth.mygatts()
            val bluetooth = SensorBluetooth.blueone
            SensorBluetooth.blueone = null
            SensorBluetooth.gattcallbacks.clear()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(original.ackElapsed, WearDirectSet.phoneIntent(node)!!.ackElapsed)
                assertEquals(30_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
                advanceSeconds(15)
                MessageSender.onCompanionEnabledChanged(true)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(15_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
                advanceSeconds(15)
                MessageSender.onCompanionEnabledChanged(true)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertTrue((WearDirectSet.pendingLaneRemaining(node, first, route.generation) ?: 0L) == 0L) // no renewed acquisition budget
                awaitRouteOff(node)
            } finally {
                SensorBluetooth.blueone = bluetooth
                SensorBluetooth.gattcallbacks.addAll(callbacks)
            }
        }
    }

    @Test fun coldFirstAckIsRetainedWithoutAuthorizationUntilCompleteRosterReturns() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cold-first-ack"
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute(node)
            val original = WearDirectSet.phoneIntent(node)!!
            val callbacks = SensorBluetooth.mygatts()
            val oldBluetooth = SensorBluetooth.blueone
            SensorBluetooth.blueone = null
            SensorBluetooth.gattcallbacks.clear()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                // First ACK really arrives while the process has no BLE roster.
                advanceSeconds(205)
                MessageSender.onCompanionEnabledChanged(true)
                assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(route)))
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(-1L, WearDirectSet.phoneIntent(node)!!.ackElapsed)
                assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                // A partial callback restore is still not authorization.
                SensorBluetooth.gattcallbacks.add(callbacks.first())
                WearDirectSet.ensurePrepared(node)
                assertEquals(-1L, WearDirectSet.phoneIntent(node)!!.ackElapsed)
                advanceSeconds(4)
                // No subsequent wire ACK; recheck the original exact receipt.
                SensorBluetooth.gattcallbacks.addAll(callbacks.drop(1))
                SensorBluetooth.blueone = SensorBluetooth()
                WearDirectSet.ensurePrepared(node)
                assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
                SensorBluetooth.blueone.bluetoothStarted = true
                WearDirectSet.ensurePrepared(node)
                assertEquals(pair, WearDirectSet.effectiveAssigned(node))
                assertEquals(original.startedElapsed, WearDirectSet.phoneIntent(node)!!.startedElapsed)
                val ack = WearDirectSet.phoneIntent(node)!!.ackElapsed
                assertTrue(ack >= original.startedElapsed)
                advanceSeconds(1)
                assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(route)))
                assertEquals(ack, WearDirectSet.phoneIntent(node)!!.ackElapsed)
            } finally { SensorBluetooth.blueone = oldBluetooth }
        }
    }

    @Test fun coldFirstAckCannotExtendTheOriginalDeadline() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cold-first-ack-expiry"
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute(node)
            val original = WearDirectSet.phoneIntent(node)!!
            val callbacks = SensorBluetooth.mygatts()
            val oldBluetooth = SensorBluetooth.blueone
            SensorBluetooth.blueone = null
            SensorBluetooth.gattcallbacks.clear()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                // Discovery can also start the cold monitor before any ACK.
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
                advanceSeconds(209)
                MessageSender.onCompanionEnabledChanged(true)
                assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(route)))
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(original.startedElapsed, WearDirectSet.phoneIntent(node)!!.startedElapsed)
                advanceSeconds(1)
                assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(route)))
                assertFalse(WearDirectSet.enabled(node)!!)
                SensorBluetooth.gattcallbacks.addAll(callbacks)
                WearDirectSet.ensurePrepared(node)
                assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
            } finally { SensorBluetooth.blueone = oldBluetooth }
        }
    }

    @Test fun coldRosterCompletesBetweenMismatchObservationAndAbort() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = "cold-roster-race"
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute(node)
            val callbacks = SensorBluetooth.mygatts()
            val oldBluetooth = SensorBluetooth.blueone
            val bluetooth = SensorBluetooth()
            SensorBluetooth.blueone = bluetooth
            SensorBluetooth.gattcallbacks.clear()
            // The first eligibleLanes snapshot contains only this callback.
            // While iterating it, the real COW roster finishes initialization.
            val complete = java.util.concurrent.atomic.AtomicBoolean(false)
            SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(first, 0L, 0) {
                override fun usesBluetoothDiscovery(): Boolean {
                    if (complete.compareAndSet(false, true)) {
                        SensorBluetooth.gattcallbacks.add(callbacks.single { it.SerialNumber == second })
                        bluetooth.bluetoothStarted = true
                    }
                    return true
                }
            })
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearDirectSet.ensurePrepared(node)
                assertTrue(complete.get())
                assertEquals(pair, WearDirectSet.eligibleLanes().toSet())
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(route)))
                assertEquals(pair, WearDirectSet.effectiveAssigned(node))
            } finally { SensorBluetooth.blueone = oldBluetooth }
        }
    }

    @Test fun deliberateRecordsOnlyDirectStillAcceptsExactPreparedRoster() {
        if (Applic.isWearable) return
        val node = "unarmed-deliberate-direct"
        val oldBluetooth = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth() // records-only, BLE intentionally unarmed
        try {
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute(node)
            assertFalse(SensorBluetooth.blueone.bluetoothStarted)
            assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(route)))
            assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        } finally { SensorBluetooth.blueone = oldBluetooth }
    }

    @Test fun restoredExactPrefixIsNotACompleteRosterBeforeInitialization() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val preparedNode = "prefix-local-preparation"
            val restoredNode = "prefix-restored-process"
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute(preparedNode)
            // A persisted committed snapshot without this process's preparation
            // evidence, exactly as if an old process authored it before death.
            val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
            shared.edit().putString("phone.$restoredNode", shared.getString("phone.$preparedNode", null))
                .remove("phone.$preparedNode").commit()
            val oldBluetooth = SensorBluetooth.blueone
            val bluetooth = SensorBluetooth()
            SensorBluetooth.blueone = bluetooth
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), restoredNode)
                assertEquals(pair, WearDirectSet.eligibleLanes().toSet()) // apparent exact prefix
                assertTrue(WearDirectSet.onPhoneReply(restoredNode, WearDirectSet.ack(route)))
                assertTrue(WearDirectSet.effectiveAssigned(restoredNode)!!.isEmpty())
                WearDirectSet.ensurePrepared(restoredNode)
                assertTrue(WearDirectSet.effectiveAssigned(restoredNode)!!.isEmpty())
                // Another restored callback makes the authoritative roster
                // different. The pending ACK must never authorize the prefix.
                SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(third, 0L, 0) {})
                bluetooth.bluetoothStarted = true
                assertTrue(WearDirectSet.onPhoneReply(restoredNode, WearDirectSet.ack(route)))
                assertFalse(WearDirectSet.enabled(restoredNode)!!)
                assertTrue(WearDirectSet.effectiveAssigned(restoredNode)!!.isEmpty())
            } finally { SensorBluetooth.blueone = oldBluetooth }
        }
    }

    // Wear exercises the real incoming route. Mobile additionally drives the
    // real phone ACK receiver on the same wire to model uncertain delivery.
    private fun ackWatchRoute(phoneNode: String, generation: Long): WearDirectSet.Snapshot {
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 99)
        val route = if (Applic.isWearable) WearDirectSet.Snapshot(generation, true, pair.associateWith { generation })
            else cadenceRoute(phoneNode)
        if (Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route)))
        else {
            val bytes = WearDirectSet.encode(route)
            Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).edit()
                .putString("watch.node", "phone").putString("watch.snapshot", bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8))
                .putString("watch.boot", "boot:99").putLong("watch.startElapsed", android.os.SystemClock.elapsedRealtime())
                .remove("watch.active").commit()
        }
        return route
    }

    @Test fun uncertainWatchAckDeliveryRetriesAndActivatesWithoutAnotherPeerEvent() = kotlinx.coroutines.runBlocking {
        val node = "ack-retry-watch"
        val route = ackWatchRoute(node, 31L)
        MessageSender.onCompanionEnabledChanged(true)
        var sends = 0
        var firstAckAt = -1L
        val frames = mutableListOf<ByteArray>()
        assertTrue(WearDirectSet.deliverWatchAck("phone", route, null, send = { data ->
            frames += data
            sends++
            if (!Applic.isWearable) {
                // First transport result is uncertain, but the application got
                // the ACK and has already released the full roster.
                assertTrue(WearDirectSet.onPhoneReply(node, data))
                assertEquals(pair, WearDirectSet.effectiveAssigned(node))
                val accepted = WearDirectSet.phoneIntent(node)!!.ackElapsed
                if (sends == 1) firstAckAt = accepted else assertEquals(firstAckAt, accepted)
            }
            assertFalse(WearDirectSet.watchActivated(route))
            sends == 2
        }, wait = { millis ->
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(millis))
        }))
        assertEquals(2, sends)
        assertArrayEquals(frames.first(), frames.last())
        assertTrue(WearDirectSet.activateDeliveredWatchAck("phone", route))
        assertTrue(WearDirectSet.watchPrefers(first)!!)
        assertTrue(WearDirectSet.watchPrefers(second)!!)
    }

    @Test fun watchAckRetryDeadlineSurvivesDuplicateRouteAndDelayedSuccess() = kotlinx.coroutines.runBlocking {
        val route = ackWatchRoute("ack-deadline-watch", 32L)
        var sends = 0
        val started = android.os.SystemClock.elapsedRealtime()
        assertFalse(WearDirectSet.deliverWatchAck("phone", route, null, send = { sends++; false }, wait = { millis ->
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(millis))
            if (sends == 2 && Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route)))
        }))
        assertTrue(sends > 1)
        assertEquals(minOf(DirectAcquisitionBudget.ACK_MS, DirectAcquisitionBudget.MIN_MS),
            android.os.SystemClock.elapsedRealtime() - started)
        assertFalse(WearDirectSet.deliverWatchAck("phone", route, null, send = {
            fail("expired ACK retried"); true
        }, wait = { fail("expired ACK wait") }))
        assertFalse(WearDirectSet.activateDeliveredWatchAck("phone", route))
        assertFalse(WearDirectSet.watchActivated(route))
    }

    @Test fun successAfterWatchAckDeadlineCannotActivateStaleRoute() = kotlinx.coroutines.runBlocking {
        val route = ackWatchRoute("ack-late-success-watch", 33L)
        assertFalse(WearDirectSet.deliverWatchAck("phone", route, null, send = {
            advanceSeconds(minOf(DirectAcquisitionBudget.ACK_MS, DirectAcquisitionBudget.MIN_MS) / 1000)
            true
        }, wait = { fail("successful transport must not retry") }))
        assertFalse(WearDirectSet.activateDeliveredWatchAck("phone", route))
    }

    @Test fun watchAckRetryStopsImmediatelyOnOffOrReboot() = kotlinx.coroutines.runBlocking {
        val route = ackWatchRoute("ack-reboot-watch", 34L)
        var sends = 0
        assertFalse(WearDirectSet.deliverWatchAck("phone", route, null, send = { sends++; false }, wait = {
            android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 100)
        }))
        assertEquals(1, sends)
        assertFalse(WearDirectSet.activateDeliveredWatchAck("phone", route))
        // A genuinely newer generation receives its own budget, and its OFF
        // tombstone supersedes a successful-but-delayed previous send.
        val next = route.copy(generation = route.generation + 1, lanes = pair.associateWith { route.generation + 1 })
        val off = WearDirectSet.Snapshot(next.generation + 1, false, emptyMap())
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        fun persist(s: WearDirectSet.Snapshot) {
            if (Applic.isWearable) assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(s)))
            else {
                val bytes = WearDirectSet.encode(s)
                shared.edit().putString("watch.snapshot", bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8))
                    .putString("watch.boot", "boot:100").putLong("watch.startElapsed", android.os.SystemClock.elapsedRealtime()).commit()
            }
        }
        persist(next)
        sends = 0
        assertFalse(WearDirectSet.deliverWatchAck("phone", next, null, send = {
            sends++
            persist(off)
            true
        }, wait = { fail("superseded ACK retried") }))
        assertEquals(1, sends)
        assertFalse(WearDirectSet.activateDeliveredWatchAck("phone", next))
        assertEquals(off, WearDirectSet.watchSnapshot())
    }

    @Test fun delayedDirectRouteDeliveryAfterTransportTimeoutStillUsesOriginalAckDeadline() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            // This pending route has not received peer data yet. A previous
            // test can leave real fresh proof for these same synthetic IDs in
            // both ownership views; isolate that fixture, not the policy.
            val forgetPeer = SensorOwnershipRuntime::class.java.getDeclaredMethod("forgetPeerReport", String::class.java)
                .apply { isAccessible = true }
            pair.forEach { forgetPeer.invoke(SensorOwnershipRuntime, it) }
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            val started = WearDirectSet.phoneIntent(node)!!.startedElapsed
            val sent = mutableListOf<WearDirectSet.Snapshot?>()
            // Tasks.await can time out even though the Data Layer delivers ON later.
            assertNotNull(WearDirectSet.sendPreparedRoute(node, route) {
                sent += WearDirectSet.decode(it)
                false
            })
            assertEquals(listOf(route), sent)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            assertTrue(WearDirectSet.effectiveAssigned(node).orEmpty().isEmpty())
            reconcileOwnership()
            pair.forEach { assertFalse(SensorOwnershipRuntime.hasStoodDown(it)) }
            advanceSeconds(8)
            assertTrue(WearDirectSet.acknowledge(node, route))
            assertEquals(started, WearDirectSet.phoneIntent(node)!!.startedElapsed)
            reconcileOwnership()
            pair.forEach { assertTrue(SensorOwnershipRuntime.hasStoodDown(it)) }
            assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        }
        withOwnershipParked {
            val node = cadenceNode
            WearDirectSet.begin(node, false)
            val route = cadenceRoute()
            assertNotNull(WearDirectSet.sendPreparedRoute(node, route) { false })
            advanceSeconds(DirectAcquisitionBudget.ACK_MS / 1000L)
            assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(node)!!))
            assertFalse(WearDirectSet.acknowledge(node, route))
            assertTrue(WearDirectSet.effectiveAssigned(node).orEmpty().isEmpty())
        }
    }

    @Test fun delayedFirstProofSchedulesOnlyTheUnspentStandDownGrace() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 100), node)
            advanceSeconds(2)
            val firstLoss = android.os.SystemClock.elapsedRealtime() // watch collected again in between
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 106), node)
            advanceSeconds(1)
            SensorOwnershipRuntime.onPeerReport(peerWire(first.lowercase(), false, 100), node)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 104), node)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 0), node)
            assertEquals(106L, peerBook().get(node, first)!!.lastReadingMs)
            assertFalse(peerBook().get(node, first)!!.owns)
            // An actual release can clear the receipt; even then the repeated
            // 106 negative is not evidence of another intervening reading.
            advanceSeconds(1)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 0), node)
            assertEquals(0L, peerBook().get(node, first)!!.lastReadingMs)
            advanceSeconds(1)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 106), node)
            advanceSeconds(6)
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 105))
            assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            reconcileOwnership()
            @Suppress("UNCHECKED_CAST")
            val deadlines = SensorOwnershipRuntime::class.java.getDeclaredField("scheduledReconcileDeadlines")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Long>
            val key = "stand-down:" + first.lowercase()
            assertEquals(firstLoss + 15_000L, deadlines[key])
            advanceSeconds(3)
            // Duplicate tagged proof is discarded at ingress; another, newer proof
            // covered by the same negative must also leave its deadline untouched.
            assertFalse(WearDirectSet.acceptActivationProof(node, first, route.generation, 105))
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 106))
            reconcileOwnership()
            assertEquals(firstLoss + 15_000L, deadlines[key])
            assertTrue(WearDirectSet.enabled(node)!!)
            // No new packet or heartbeat is needed after the scheduled wake.
            advanceSeconds(3)
            reconcileOwnership()
            assertFalse(WearDirectSet.enabled(node)!!)
        }
    }

    @Test fun ownershipTrailerUsesZeroBootAndStrictReportOrdinalAndRejectsPartialFrame() {
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0)
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val one = OwnershipStamp.capture(elapsed)!!
        val two = OwnershipStamp.capture(elapsed)!!
        assertEquals(0L, one.boot)
        assertTrue(two.newerThan(one)) // no clock advance in between
        assertEquals(one.receiptMs, two.receiptMs)
        val plain = SensorOwnershipRuntime.encode(first, true, 100)
        val ordered = SensorOwnershipRuntime.encode(first, true, 100, two)
        assertTrue(plain.contentEquals(ordered.copyOf(plain.size))) // both released parsers read only this prefix
        assertEquals(Triple(first, true, 100L), SensorOwnershipRuntime.decode(ordered))
        assertNull(SensorOwnershipRuntime.decodeOwnershipStamp(plain))
        assertEquals(two, SensorOwnershipRuntime.decodeOwnershipStamp(ordered))
        MessageSender.onCompanionEnabledChanged(true)
        val node = "partial-order-watch"
        SensorOwnershipRuntime.onPeerReport(ordered.copyOf(ordered.size - 1), node)
        assertNull(peerBook().get(node, first))
        SensorOwnershipRuntime.onPeerReport(ordered, node)
        assertEquals(100L, peerBook().get(node, first)!!.lastReadingMs)
    }

    @Test fun stampedDirectLossSurvivesEarlierTaggedReceiptWithHigherMeasurementClock() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            fun stamped(owns: Boolean, sample: Long, sent: Long, receipt: Long) {
                val stamp = OwnershipStamp(7, sent * 1_000_000L, receipt)
                val payload = SensorOwnershipRuntime.encode(first, owns, sample, stamp)
                assertTrue(payload.copyOfRange(0, peerWire(first, owns, sample).size).contentEquals(peerWire(first, owns, sample)))
                SensorOwnershipRuntime.onPeerReport(payload, node)
            }
            stamped(false, 101, 2000, 1000)
            advanceSeconds(2)
            val firstLoss = android.os.SystemClock.elapsedRealtime()
            stamped(false, 100, 4000, 3000) // new receipt but corrected clock
            advanceSeconds(3)
            stamped(false, 101, 2001, 1000) // reordered old-epoch sample
            stamped(false, 100, 4001, 3000) // duplicate loss, same receipt
            // Capture raced the ordinary loss frame; real accepted receipt
            // is still older even though the tagged packet was constructed later.
            val delayed = WearDirectSet.ReadingProof(node, route.generation, first, 106,
                order = OwnershipStamp(7, 5000_000_000L, 1000))
            assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.proofFrame(delayed)))
            assertEquals(106L, WearDirectSet.phoneIntent(node)!!.provedSamples[first])
            assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            reconcileOwnership()
            assertFalse(peerBook().get(node, first)!!.owns)
            assertEquals(12_000L, peerBook().remainingGrace(node, first, android.os.SystemClock.elapsedRealtime(), 15_000))
            advanceSeconds(12); reconcileOwnership()
            assertEquals(firstLoss + 15_000L, android.os.SystemClock.elapsedRealtime())
            assertFalse(WearDirectSet.enabled(node)!!)
        }
    }

    @Test fun reorderedOrdinaryReportsCannotCancelOrRestartDirectStandDown() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            reconcileOwnership()
            pair.forEach { assertTrue(SensorOwnershipRuntime.hasStoodDown(it)) }
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 106), node)
            SensorOwnershipRuntime.onPeerReport(peerWire(first.lowercase(), false, 100), node)
            assertTrue(peerBook().get(node, first)!!.owns)
            advanceSeconds(1)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 106), node)
            advanceSeconds(5)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 105), node)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 100), node)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 106), node)
            assertEquals(10_000L, peerBook().remainingGrace(node, first, android.os.SystemClock.elapsedRealtime(), 15_000))
            // A genuinely newer reading cancels the grace. A stale negative
            // arriving after the new reading cannot stand the watch down.
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 107), node)
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 106), node)
            assertTrue(peerBook().get(node, first)!!.owns)
            assertNull(peerBook().remainingGrace(node, first, android.os.SystemClock.elapsedRealtime(), 15_000))
            advanceSeconds(1)
            // A fresh negative with the current sample is a distinct loss.
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 107), node)
            reconcileOwnership()
            advanceSeconds(14)
            reconcileOwnership()
            assertTrue(WearDirectSet.enabled(node)!!)
            pair.forEach { assertTrue(SensorOwnershipRuntime.hasStoodDown(it)) }
            advanceSeconds(1)
            reconcileOwnership()
            assertFalse(WearDirectSet.enabled(node)!!)
        }
    }

    @Test fun retriedAcquisitionProofDoesNotEraseSelectedWatchStandDown() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            // A GATT-only report, lost proof, then disconnect with the accepted sample.
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 0), node)
            advanceSeconds(1)
            SensorOwnershipRuntime.onPeerReport(peerWire(first.lowercase(), false, 101), node)
            val book = peerBook()
            val negativeElapsed = android.os.SystemClock.elapsedRealtime()
            val negative = book.get(node, first)!!
            advanceSeconds(5)
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
            assertEquals(101L, WearDirectSet.phoneIntent(node)!!.provedSamples[first])
            assertTrue(book.confirmed(node, first, route.generation))
            assertEquals(negative, book.get(node, first, System.currentTimeMillis()))
            val legacy = SensorOwnershipRuntime::class.java.getDeclaredMethod("peerReportFor", String::class.java)
                .apply { isAccessible = true }
            assertEquals(negative, legacy.invoke(SensorOwnershipRuntime, first))
            assertFalse(book.fresh(node, first, 0, 0, 60_000, android.os.SystemClock.elapsedRealtime(), route.generation))
            // The original stand-down grace still expires; only a genuinely newer sample can supersede it.
            assertTrue(book.confirmedStandDown(node, first, route.generation, negativeElapsed + 16_000, 15_000, 60_000))
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 102))
            assertTrue(book.get(node, first, System.currentTimeMillis())!!.owns)
            // A negative may be the first report received; a still older receipt
            // is then historical evidence, not a reason to restart ownership.
            val secondNegative = SensorOwnershipPolicy.PeerReport(false, 103, System.currentTimeMillis() - 16_000L)
            val secondNegativeElapsed = android.os.SystemClock.elapsedRealtime() - 16_000L
            book.note(node, second, secondNegative, secondNegativeElapsed)
            assertTrue(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
            assertEquals(secondNegative, book.get(node, second, System.currentTimeMillis()))
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            assertFalse(book.confirmedStandDown(node, second, route.generation, secondNegativeElapsed + 14_000, 15_000, 60_000))
            // A repeated negative cannot restart the grace. Reconciliation must return both lanes.
            SensorOwnershipRuntime.onPeerReport(peerWire(second, false, 103), node)
            reconcileOwnership()
            assertFalse(WearDirectSet.enabled(node)!!)
            assertTrue(WearDirectSet.effectiveAssigned(node).orEmpty().isEmpty())
        }
    }

    @Test fun completedDirectSilenceResumesPhoneWithoutRevokingAssignment() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            reconcileOwnership()
            for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
            val book = peerBook()
            // Simulate the last authentic selected-watch report having aged past
            // the existing silence policy, without advancing the JVM wall clock.
            for (id in pair) book.note(node, id,
                SensorOwnershipPolicy.PeerReport(true, 101, System.currentTimeMillis() - 32 * 60_000L),
                generation = route.generation)
            reconcileOwnership()
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
            // A real selected-watch report on reunion yields the phone again.
            for (id in pair) SensorOwnershipRuntime.onPeerReport(peerWire(id, true, 102), node)
            reconcileOwnership()
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
            SensorOwnershipRuntime.onPeerReport(peerWire(first, false, 102), node)
            reconcileOwnership()
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot) // brief disconnect, grace not spent
            SensorOwnershipRuntime.onPeerReport(peerWire(first, true, 103), node)
            // Confirmed selected-watch stand-down after the existing grace.
            book.note(node, first, SensorOwnershipPolicy.PeerReport(false, 103, System.currentTimeMillis()))
            advanceSeconds(16)
            reconcileOwnership()
            assertFalse(WearDirectSet.enabled(node)!!)
        }
    }

    @Test fun acquiredDirectAutoDisconnectWaitsForFreshSelectedPeerOnReunion() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            val prefs = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            val autoBefore = prefs.getBoolean(AutoSensorSwitch.PREF_KEY, false)
            val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
            val saved = senderField.get(null)
            val since = SensorOwnershipRuntime::class.java.getDeclaredField("peerUndiscoverableSince").apply { isAccessible = true }
            val savedSince = since.getLong(SensorOwnershipRuntime)
            try {
                MessageSender.onCompanionEnabledChanged(true)
                prefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
                val route = cadenceRoute()
                assertTrue(WearDirectSet.acknowledge(node, route))
                pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                reconcileOwnership()
                for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
                val sender = MessageSender(Applic.app)
                sender.nodes = emptySet()
                senderField.set(null, sender)
                since.setLong(SensorOwnershipRuntime, System.currentTimeMillis() - 31_000L)
                reconcileOwnership()
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertFalse(WearDirectSet.status(node) == WearDirectSet.STATUS_WATCH)
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                // Discovery finds another coupled receiver, not the selected one.
                val other = object : com.google.android.gms.wearable.Node {
                    override fun getId() = "other-watch"
                    override fun getDisplayName() = "other"
                    override fun isNearby() = true
                }
                sender.nodes = setOf(other)
                for (id in pair) SensorOwnershipRuntime.onPeerReport(peerWire(id, true, 999), "other-watch")
                reconcileOwnership()
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                // A delivered selected-node report, not any discoverable peer, resumes Direct.
                for (id in pair) SensorOwnershipRuntime.onPeerReport(peerWire(id, true, 102), node)
                reconcileOwnership()
                for (id in pair) assertTrue(SensorOwnershipRuntime.hasStoodDown(id))
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            } finally {
                senderField.set(null, saved)
                since.setLong(SensorOwnershipRuntime, savedSince)
                prefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, autoBefore).commit()
            }
        }
    }

    @Test fun coldPhoneCacheDoesNotCancelPreviouslyAcquiredRoute() {
        if (Applic.isWearable) return
        val node = cadenceNode
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            // Simulate process death: disk route/ACK/proof remain, peer cache evaporates.
            val book = SensorOwnershipRuntime::class.java.getDeclaredField("directPeerProofs").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as DirectPeerProofBook
            book.clear()
            // Capability discovery also precedes Bluetooth startup. Resume the
            // real saved route while the process's callback roster is still empty.
            val callbacks = SensorBluetooth.mygatts()
            val bluetooth = SensorBluetooth.blueone
            SensorBluetooth.blueone = null
            SensorBluetooth.gattcallbacks.clear()
            try {
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            } finally {
                SensorBluetooth.blueone = bluetooth
                SensorBluetooth.gattcallbacks.addAll(callbacks)
            }
            val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            val deadline = WearDirectSet.phoneIntent(node)!!.restoreUntil
            val ack = WearDirectSet.phoneIntent(node)!!.ackElapsed
            val request = WearDirectSet.restoreFrame(node, route)!!
            val nonce = org.json.JSONObject(request.copyOfRange(1, request.size).toString(Charsets.UTF_8)).getString("refresh")
            val current = pair.associateWith { 99L } // watch corrected its clock after acquisition
            advanceSeconds(20)
            MessageSender.onCompanionEnabledChanged(true)
            // Delayed ordinary ownership and previous-process/previous-route/other-peer
            // replies cannot finish recovery, even when their sample is newer.
            fun ordinary(id: String, owns: Boolean, sample: Long): ByteArray {
                val serial = id.toByteArray()
                return java.nio.ByteBuffer.allocate(11 + serial.size).put(1).put(if (owns) 1 else 0)
                    .put(serial.size.toByte()).put(serial).putLong(sample).array()
            }
            SensorOwnershipRuntime.onPeerReport(ordinary(first, true, 102), node)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, "previous-process", current))
            WearSensorClaimStatus.onRemoteStatus("other-watch", WearDirectSet.ack(route, nonce, current))
            val old = route.copy(generation = route.generation - 1, lanes = pair.associateWith { route.generation - 1 })
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(old, nonce, current))
            assertEquals(40_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            assertEquals(WearDirectSet.STATUS_PENDING, WearDirectSet.status(node))
            assertFalse(WearDirectSet.acceptActivationProof(node, first, route.generation, 102))
            // Another cold start cannot buy another 60 seconds.
            book.clear()
            assertEquals(40_000L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            assertEquals(deadline, WearDirectSet.phoneIntent(node)!!.restoreUntil)
            // The matching nonce cannot revive ownership after a negative
            // received during its probe: their source order is not on the ACK.
            SensorOwnershipRuntime.onPeerReport(ordinary(first, false, 99), node)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, current))
            assertFalse(book.confirmed(node, first, route.generation))
            assertFalse(book.get(node, first)!!.owns)
            assertEquals(40_000L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            assertTrue(book.confirmed(node, second, route.generation))
            assertEquals(99L, book.get(node, second)!!.lastReadingMs)
            // The latest selected-peer report is now positive. The same still-
            // valid challenge can confirm the lower corrected measurement.
            SensorOwnershipRuntime.onPeerReport(ordinary(first, true, 99), node)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, current))
            assertEquals(99L, book.get(node, first)!!.lastReadingMs)
            assertEquals(pair.associateWith { 101L }, WearDirectSet.phoneIntent(node)!!.provedSamples)
            assertEquals(-1L, WearDirectSet.phoneIntent(node)!!.restoreUntil)
            assertEquals(ack, WearDirectSet.phoneIntent(node)!!.ackElapsed)
            assertNull(WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            assertNull(WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            // Actual stand-down after a successful refresh is ordinary loss, not
            // another cold-cache grace window.
            SensorOwnershipRuntime.onPeerReport(ordinary(first, false, 99), node)
            assertFalse(book.get(node, first, System.currentTimeMillis())!!.owns)
            assertNull(WearDirectSet.pendingLaneRemaining(node, first, route.generation))
            val confirmedAt = System.currentTimeMillis() + 16_000L
            val stopped = book.get(node, first, android.os.SystemClock.elapsedRealtime() + 16_000L, 15_000L)
            val read = SensorOwnershipPolicy.shouldReadLocally(true, SensorOwnershipPolicy.Intent.YIELD,
                false, 0L, stopped, confirmedAt, 11 * 60_000L)
            assertTrue(read)
            // A simulated future wall time alone is not a real elapsed
            // stand-down at the runtime boundary. Keep Direct until confirmed.
            assertFalse(WearDirectSet.abortOnPhoneFallback(node, first, route.generation, read))
            assertTrue(WearDirectSet.returnGlobalForSensor(node, first, route.generation))
            assertFalse(WearDirectSet.phoneIntent(node)!!.snapshot.enabled)
        } finally { unpark.countDown() }
    }

    @Test fun unresponsiveAcquiredRestoreFallsBackThenFreshProbeRecovers() {
        if (Applic.isWearable) return
        val node = cadenceNode
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ScheduledExecutorService
        val parked = java.util.concurrent.CountDownLatch(1)
        val unpark = java.util.concurrent.CountDownLatch(1)
        executor.execute { parked.countDown(); unpark.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(parked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        try {
            MessageSender.onCompanionEnabledChanged(true)
            val route = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, route))
            pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
            assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
            val book = SensorOwnershipRuntime::class.java.getDeclaredField("directPeerProofs").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as DirectPeerProofBook
            book.clear()
            val reconcile = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }
            reconcile.invoke(SensorOwnershipRuntime)
            val nonce = org.json.JSONObject(WearDirectSet.restoreFrame(node, route)!!.let { it.copyOfRange(1, it.size) }.toString(Charsets.UTF_8)).getString("refresh")
            advanceSeconds(40)
            MessageSender.onCompanionEnabledChanged(true)
            // One responding lane is not permission to extend the non-responder.
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, mapOf(first to 101L)))
            assertEquals(20_000L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            advanceSeconds(20)
            MessageSender.onCompanionEnabledChanged(true)
            WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, mapOf(second to 101L)))
            assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            reconcile.invoke(SensorOwnershipRuntime)
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            assertTrue(SensorOwnershipRuntime.hasStoodDown(first))
            assertFalse(SensorOwnershipRuntime.hasStoodDown(second))
            val deadline = WearDirectSet.phoneIntent(node)!!.restoreUntil
            // An untagged delayed heartbeat from the selected watch cannot clear
            // a cold proof cache even though the phone is now collecting.
            SensorOwnershipRuntime.onPeerReport(peerWire(second, true, 102), node)
            reconcile.invoke(SensorOwnershipRuntime)
            assertFalse(SensorOwnershipRuntime.hasStoodDown(second))
            // The refresh IO worker is independent of the parked ownership executor.
            // Hold the real route monitor while exercising both exact orderings:
            // a new challenge issued before a negative, and one issued after it.
            synchronized(WearDirectSet) {
                fun probeNonce(): String = org.json.JSONObject(WearDirectSet.restoreFrame(node, route)!!
                    .let { it.copyOfRange(1, it.size) }.toString(Charsets.UTF_8)).getString("refresh")
                val overlapping = probeNonce()
                assertNotEquals(nonce, overlapping)
                SensorOwnershipRuntime.onPeerReport(peerWire(second, false, 102), node)
                advanceSeconds(1)
                assertEquals(overlapping, probeNonce())
                WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, nonce, mapOf(second to 102L)))
                assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
                // A nonce-only positive overlapping a newer negative is ambiguous.
                WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, overlapping, mapOf(second to 99L)))
                assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
                assertFalse(book.get(node, second)!!.owns)
                reconcile.invoke(SensorOwnershipRuntime)
                assertFalse(SensorOwnershipRuntime.hasStoodDown(second))

                // Expire the overlapping probe, then issue one strictly after the
                // negative. It may report a different measurement clock without
                // extending the original fallback deadline or erasing history proof.
                advanceSeconds(DirectAcquisitionBudget.RESTORE_MS / 1000L)
                MessageSender.onCompanionEnabledChanged(true)
                val fresh = probeNonce()
                assertNotEquals(overlapping, fresh)
                assertEquals(deadline, WearDirectSet.phoneIntent(node)!!.restoreUntil)
                WearSensorClaimStatus.onRemoteStatus(node, WearDirectSet.ack(route, fresh, mapOf(second to 99L)))
                assertNull(WearDirectSet.pendingLaneRemaining(node, second, route.generation))
            }
            assertEquals(99L, book.get(node, second)!!.lastReadingMs)
            assertEquals(101L, WearDirectSet.phoneIntent(node)!!.provedSamples[second])
            reconcile.invoke(SensorOwnershipRuntime)
            assertTrue(SensorOwnershipRuntime.hasStoodDown(second))
            assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
            // A same-sample actual loss must use the restored current timeline,
            // not the old high timestamp from the pre-challenge status.
            SensorOwnershipRuntime.onPeerReport(peerWire(second, false, 99), node)
            assertFalse(book.get(node, second)!!.owns)
        } finally { unpark.countDown() }
    }

    @Test fun acquiredFallbackSurvivesColdRosterUntilActualInitializedMismatch() {
        if (Applic.isWearable) return
        withOwnershipParked {
            val node = cadenceNode
            val bluetooth = SensorBluetooth.blueone
            try {
                MessageSender.onCompanionEnabledChanged(true)
                val route = cadenceRoute()
                assertTrue(WearDirectSet.acknowledge(node, route))
                pair.forEach { assertTrue(WearDirectSet.acceptActivationProof(node, it, route.generation, 101)) }
                assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
                reconcileOwnership()
                val book = peerBook()
                // Complete Direct, then actually fall back on the phone.
                pair.forEach { book.note(node, it,
                    SensorOwnershipPolicy.PeerReport(true, 101, System.currentTimeMillis() - 32 * 60_000L),
                    generation = route.generation) }
                reconcileOwnership()
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                val expired = WearDirectSet.phoneIntent(node)!!.restoreUntil
                assertTrue(expired in 0L..android.os.SystemClock.elapsedRealtime())
                val callbacks = SensorBluetooth.mygatts()
                // Simulate process death after fallback: the persisted wait is
                // already spent; discovery precedes the authoritative roster.
                book.clear()
                SensorBluetooth.blueone = null
                SensorBluetooth.gattcallbacks.clear()
                WearProtocol.onPeerVersionReport(WearProtocol.handshake(), node)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(expired, WearDirectSet.phoneIntent(node)!!.restoreUntil)
                advanceSeconds(120)
                MessageSender.onCompanionEnabledChanged(true)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(expired, WearDirectSet.phoneIntent(node)!!.restoreUntil)
                // Once the roster is actually initialized, keeping the complete
                // set is valid; the spent refresh wait never reopens.
                SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
                SensorBluetooth.gattcallbacks.addAll(callbacks)
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                assertEquals(route, WearDirectSet.phoneIntent(node)!!.snapshot)
                assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
                reconcileOwnership()
                for (id in pair) assertFalse(SensorOwnershipRuntime.hasStoodDown(id))
                // Actual initialized sensor removal remains a global abort.
                SensorBluetooth.gattcallbacks.remove(callbacks.single { SensorIdentity.matches(it.SerialNumber, second) })
                WearRoutingRequest.onPeerAvailable(node, reconnected = true)
                awaitRouteOff(node)
                assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned(node))
            } finally { SensorBluetooth.blueone = bluetooth }
        }
    }

    @Test fun restoredWatchRepliesOnlyWithActuallyAcceptedLocalReading() {
        if (!Applic.isWearable) return
        val watchFirst = "SIBI:RESTORECALLBACK"
        val watchSecond = "ICAN:RESTORECALLBACK2"
        val route = WearDirectSet.Snapshot(17, true, setOf(watchFirst, watchSecond).associateWith { 17L })
        val nonce = "restart-test-process"
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route, nonce)))
        fun samples(): org.json.JSONObject {
            val frame = WearDirectSet.watchAckFrame("phone", route, nonce)!!
            val body = org.json.JSONObject(frame.copyOfRange(1, frame.size).toString(Charsets.UTF_8))
            assertEquals(nonce, body.getString("refresh"))
            return body.getJSONObject("samples")
        }
        assertEquals(0, samples().length()) // no radio release before ACK
        assertTrue(WearDirectSet.activateWatch("phone", route))
        SensorBluetooth.gattcallbacks.add(DexGattCallback(watchFirst, 0L))
        SensorBluetooth.gattcallbacks.add(DexGattCallback(watchSecond, 0L))
        assertEquals(0, samples().length()) // setup/callback existence is not acquisition
        val now = System.currentTimeMillis()
        SensorOwnershipRuntime.noteLocalReading(watchFirst, now)
        assertTrue(SensorOwnershipRuntime.readsLocally(watchFirst))
        assertEquals(now, SensorOwnershipRuntime.freshLocalReadingSample(watchFirst))
        assertEquals(now, samples().getLong(watchFirst))
        assertFalse(samples().has(watchSecond))
        assertNull(WearDirectSet.watchAckFrame("other-phone", route, nonce))
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(WearDirectSet.Snapshot(18, false, emptyMap()))))
        assertNull(WearDirectSet.watchAckFrame("phone", route, nonce)) // late reply cannot assert old route
    }

    @Test fun refreshUsesPerReadingOwnershipFreshnessRatherThanDisplayTimeout() {
        if (!Applic.isWearable) return
        val id = "DEX:LONGRESTOREFRESH"
        val route = WearDirectSet.Snapshot(73, true, mapOf(id to 73L))
        val nonce = "cadence-recovery"
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route, nonce)))
        assertTrue(WearDirectSet.activateWatch("phone", route))
        SensorBluetooth.gattcallbacks.add(DexGattCallback(id, 0L))
        val sample = System.currentTimeMillis() - 6 * 60_000L
        SensorOwnershipRuntime.noteLocalReading(id, sample)
        // Simulate the real accepted receipt having aged in place, independently
        // of the JVM wall clock and without supplying a retained history row.
        val receipts = SensorOwnershipRuntime::class.java.getDeclaredField("localReadingSeenAt").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.ConcurrentHashMap<String, SensorOwnershipRuntime.LocalReadingReceipt>
        val entry = receipts.entries.single { it.value.sampleTimeMs == sample }
        receipts[entry.key] = SensorOwnershipRuntime.LocalReadingReceipt(sample, sample)
        assertTrue(SensorOwnershipRuntime.readsLocally(id))
        val frame = WearDirectSet.watchAckFrame("phone", route, nonce)!!
        val reported = org.json.JSONObject(frame.copyOfRange(1, frame.size).toString(Charsets.UTF_8)).getJSONObject("samples")
        assertEquals(sample, reported.optLong(id)) // 6m is still within existing 11m ownership freshness
        receipts[entry.key] = SensorOwnershipRuntime.LocalReadingReceipt(sample - 6 * 60_000L, sample - 6 * 60_000L)
        val staleFrame = WearDirectSet.watchAckFrame("phone", route, nonce)!!
        assertFalse(org.json.JSONObject(staleFrame.copyOfRange(1, staleFrame.size).toString(Charsets.UTF_8))
            .getJSONObject("samples").has(id)) // 12m is past the per-reading ownership freshness
    }

    @Test fun continuousProofRetriesAcrossARealGattDisconnect() = kotlinx.coroutines.runBlocking {
        if (!Applic.isWearable) return@runBlocking
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        val id = "SIBI:RETRYCONNECTED"
        val route = WearDirectSet.Snapshot(74, true, mapOf(id to 74L))
        assertTrue(WearDirectSet.watchApply("phone", WearDirectSet.encode(route)))
        assertTrue(WearDirectSet.activateWatch("phone", route))
        val callback = object : SuperGattCallback(id, 0L, 0) {
            fun accepted(sample: Long) = markLocalReadingAccepted(sample)
            override fun getReadingIntervalMinutes() = 1
        }
        val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
        callback.mBluetoothGatt = gatt
        SensorBluetooth.gattcallbacks.add(callback)
        callback.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        val sample = System.currentTimeMillis()
        callback.accepted(sample)
        assertTrue(SensorOwnershipRuntime.readsLocally(id))
        val proof = WearDirectSet.readingProof(id, sample - 1, sample)!!
        val sent = mutableListOf<ByteArray>()
        WearDirectSet.deliverProof(proof, send = { payload ->
            sent.add(payload)
            if (sent.size == 1) callback.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
            sent.size == 2
        }, wait = { advanceSeconds(5) })
        assertFalse(SensorOwnershipRuntime.readsLocally(id))
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
        callback.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        callback.accepted(sample + 1)
        WearDirectSet.deliverProof(proof, send = { sent.add(it); true }, wait = { error("obsolete proof") })
        assertEquals(2, sent.size)
        // The corrected clock can revisit the original timestamp. Only the
        // new acceptance receipt may be retried, not the superseded tag.
        advanceSeconds(1)
        callback.accepted(sample)
        WearDirectSet.deliverProof(proof, send = { sent.add(it); true }, wait = { error("obsolete receipt") })
        assertEquals(2, sent.size)
        val next = WearDirectSet.readingProof(id, sample + 1, sample)!!
        SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java)
            .apply { isAccessible = true }.invoke(SensorOwnershipRuntime, id)
        WearDirectSet.deliverProof(next, send = { sent.add(it); true }, wait = { error("released proof") })
        assertEquals(2, sent.size)
    }

    @Test fun failedSendRetriesExactLateFiveMinuteProof() = kotlinx.coroutines.runBlocking {
        val node = cadenceNode
        val route = if (Applic.isWearable) WearDirectSet.Snapshot(17, true, pair.associateWith { 17L }) else cadenceRoute()
        if (!Applic.isWearable) {
            MessageSender.onCompanionEnabledChanged(true)
            assertTrue(WearDirectSet.acknowledge(node, route))
            assertTrue(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
        }
        val bytes = WearDirectSet.encode(route)
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        shared.edit().putString("watch.node", "phone").putString("watch.snapshot",
            bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        assertTrue(WearDirectSet.activateWatch("phone", route))
        advanceSeconds(345)
        val proof = WearDirectSet.readingProof(second, 100, 101)!!
        val sent = mutableListOf<ByteArray>()
        WearDirectSet.deliverProof(proof, { true }, { payload ->
            sent.add(payload)
            if (sent.size == 2 && !Applic.isWearable) {
                MessageSender.onCompanionEnabledChanged(true)
                WearSensorClaimStatus.onRemoteStatus(node, payload)
            }
            sent.size == 2
        }, { advanceSeconds(5) })
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
        if (!Applic.isWearable) assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))

        // Failed transmissions stop as soon as the sample is superseded.
        var fresh = true
        var attempts = 0
        WearDirectSet.deliverProof(proof, { fresh }, { attempts++; false }, { fresh = false })
        assertEquals(1, attempts)
        // And an unchanged sample must never be resent into a replacement route.
        val next = WearDirectSet.Snapshot(route.generation + 1, false, emptyMap())
        attempts = 0
        WearDirectSet.deliverProof(proof, { true }, { attempts++; false }, {
            val off = WearDirectSet.encode(next)
            shared.edit().putString("watch.snapshot", off.copyOfRange(1, off.size).toString(Charsets.UTF_8)).commit()
        })
        assertEquals(1, attempts)
    }

    @Test fun missingFastLaneCannotWaitForSlowLaneAndLateProofCannotLatch() {
        val node = cadenceNode
        val route = cadenceRoute()
        assertTrue(WearDirectSet.acknowledge(node, route))
        advanceSeconds(180)
        val state = WearDirectSet.phoneIntent(node)!!
        assertTrue(WearDirectSet.acquisitionExpired(state))
        assertEquals(0L, WearDirectSet.pendingLaneRemaining(node, first, route.generation))
        assertEquals(180_000L, WearDirectSet.pendingLaneRemaining(node, second, route.generation))
        assertFalse(WearDirectSet.acceptActivationProof(node, first, route.generation, 101))
        assertFalse(WearDirectSet.recordActivationProof(node, state))
        assertTrue(WearDirectSet.abortOnPhoneFallback(node, first, route.generation, true))
        assertFalse(WearDirectSet.acceptActivationProof(node, second, route.generation, 101))
        assertFalse(WearDirectSet.enabled(node)!!)
    }

    @Test fun receivedFirstAckCannotAuthorizeAChangedRoster() {
        if (Applic.isWearable) return
        MessageSender.onCompanionEnabledChanged(true)
        val node = cadenceNode
        val prepared = cadenceRoute()
        val oldBluetooth = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        try {
            // A real removal from an initialized roster is never deferred.
            SensorBluetooth.gattcallbacks.removeIf { it.SerialNumber == second }
            assertEquals(setOf(first), WearDirectSet.eligibleLanes().toSet())
            assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(prepared)))
            assertFalse(WearDirectSet.enabled(node)!!)
            assertEquals(emptySet<String>(), WearDirectSet.effectiveAssigned(node))
            val off = WearDirectSet.phoneIntent(node)!!.snapshot
            assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(prepared)))
            assertEquals(off, WearDirectSet.phoneIntent(node)!!.snapshot)
            SensorBluetooth.gattcallbacks.clear()
            val replacement = cadenceRoute()
            assertTrue(WearDirectSet.onPhoneReply(node, WearDirectSet.ack(replacement)))
            assertEquals(pair, WearDirectSet.effectiveAssigned(node))
        } finally { SensorBluetooth.blueone = oldBluetooth }
    }

    @Test fun lateAckAndRebootCannotRestartTheAcquisitionClock() {
        val node = cadenceNode
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        val route = cadenceRoute()
        advanceSeconds(DirectAcquisitionBudget.ACK_MS / 1000L)
        assertFalse(WearDirectSet.acknowledge(node, route))
        assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(node)!!))
        assertTrue(WearDirectSet.effectiveAssigned(node)!!.isEmpty())
        assertTrue(WearDirectSet.abortGlobal(node, WearDirectSet.phoneIntent(node)!!.epoch))
        SensorBluetooth.gattcallbacks.clear()
        val next = cadenceRoute()
        assertTrue(WearDirectSet.acknowledge(node, next))
        advanceSeconds(120)
        val saved = WearDirectSet.phoneIntent(node)!!
        assertFalse(WearDirectSet.acquisitionExpired(saved))
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 8)
        assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(node)!!))
        assertFalse(WearDirectSet.acceptActivationProof(node, second, next.generation, 101))
    }

    @Test fun queuedReturnCannotClearAnAlreadyProvedReplacementGeneration() {
        if (Applic.isWearable) return
        val node = cadenceNode
        MessageSender.onCompanionEnabledChanged(true)
        // Force actual queued release/return/reconcile ordering, not a fake
        // ownership book. Only this test controls the executor temporarily.
        val executor = SensorOwnershipRuntime::class.java.getDeclaredField("executor").let {
            it.isAccessible = true
            it.get(null) as java.util.concurrent.ScheduledExecutorService
        }
        val entered = java.util.concurrent.CountDownLatch(1)
        val unblock = java.util.concurrent.CountDownLatch(1)
        executor.submit { entered.countDown(); unblock.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val next: WearDirectSet.Snapshot
        try {
            val old = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, old))
            assertTrue(WearDirectSet.abortGlobal(node, WearDirectSet.phoneIntent(node)!!.epoch))
            SensorBluetooth.gattcallbacks.clear()
            next = cadenceRoute()
            assertTrue(WearDirectSet.acknowledge(node, next))
            for (id in pair) assertTrue(WearDirectSet.acceptActivationProof(node, id, next.generation, 101))
        } finally { unblock.countDown() }
        executor.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(next, WearDirectSet.phoneIntent(node)!!.snapshot)
        assertTrue(WearDirectSet.recordActivationProof(node, WearDirectSet.phoneIntent(node)!!))
        for (id in pair) assertTrue(SensorOwnershipRuntime.hasFreshPeerReadingProof(id, node))
    }

    @Test fun unknownAndUnsupportedCadencesUseBoundedConservativeDefault() {
        assertEquals(180_000L, DirectAcquisitionBudget.laneMs(1))
        assertEquals(240_000L, DirectAcquisitionBudget.laneMs(3))
        assertEquals(360_000L, DirectAcquisitionBudget.laneMs(5))
        for (invalid in listOf(0, -1, 15, Int.MAX_VALUE)) assertEquals(360_000L, DirectAcquisitionBudget.laneMs(invalid))
    }

    @Test fun newCapabilityIsNotAssumedForOldOrUnknownPeers() {
        WearProtocol.resetForTest()
        assertNull(WearProtocol.directSetCapability("watch"))
        WearProtocol.onPeerVersionReport("v:${WearProtocol.VERSION}\ndirect-route-2".toByteArray(), "watch")
        assertEquals(false, WearProtocol.directSetCapability("watch"))
        WearProtocol.onPeerVersionReport("v:${WearProtocol.VERSION}\ndirect-route-set-1".toByteArray(), "watch")
        assertEquals(false, WearProtocol.directSetCapability("watch")) // unbound global-proof draft
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "watch")
        assertEquals(true, WearProtocol.directSetCapability("watch"))
        WearProtocol.resetForTest()
    }
}
