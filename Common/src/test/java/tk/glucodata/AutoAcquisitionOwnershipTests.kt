package tk.glucodata

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import java.time.Duration
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/** Exercise the real ownership announcement/receive/reconcile paths, not a second policy simulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class, AutoAcquisitionOwnershipTests.CompanionOn::class])
class AutoAcquisitionOwnershipTests {
    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOn {
        companion object {
            var playServicesAvailable = true
            @JvmStatic @Implementation fun isPlayServicesAvailable(context: Context?) = playServicesAvailable
        }
    }

    private var oldHolder: SensorBluetooth? = null
    private val source = "coupled-peer"
    @get:Rule val testName = TestName()
    // Robolectric can reuse singleton state; keep each test's physical sensor identity distinct.
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16)
    private val lane get() = "SIBI:AUTO$suffix"
    private val sibling get() = "ICAN:AUTO$suffix"

    private class Driver(serial: String, private val cadence: Int = 1) : SuperGattCallback(serial, 0L, 0) {
        var starts = 0
        var disconnects = 0
        override fun getReadingIntervalMinutes() = cadence
        override fun connectDevice(delay: Long): Boolean { starts++; return true }
        override fun reconnect(now: Long): Boolean { starts++; return true }
        override fun disconnect() {
            disconnects++
            val gatt = mBluetoothGatt
            if (gatt != null) onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            mBluetoothGatt = null
        }
        fun connected() {
            val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
            mBluetoothGatt = gatt
            onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        }
        fun accepted(sample: Long) = markLocalReadingAccepted(sample)
    }

    private val executor: ScheduledExecutorService get() = SensorOwnershipRuntime::class.java
        .getDeclaredField("executor").apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun reconcile() = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun announce() = SensorOwnershipRuntime::class.java.getDeclaredMethod("announce")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun report(serial: String, owns: Boolean, sample: Long, node: String = source) {
        val bytes = serial.toByteArray()
        val payload = ByteBuffer.allocate(11 + bytes.size).put(1).put(if (owns) 1 else 0)
            .put(bytes.size.toByte()).put(bytes).putLong(sample).array()
        SensorOwnershipRuntime.onPeerReport(payload, node)
    }
    private fun lastAnnounced(serial: String): Pair<Boolean, Boolean>? {
        @Suppress("UNCHECKED_CAST")
        val announcements = SensorOwnershipRuntime::class.java.getDeclaredField("lastAnnounced")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Pair<Boolean, Boolean>>
        return announcements.entries.singleOrNull { SensorIdentity.matches(it.key, serial) }?.value
    }
    private fun add(serial: String, cadence: Int = 1) = Driver(serial, cadence).also {
        SensorBluetooth.gattcallbacks.add(it)
    }
    private fun park(action: () -> Unit) {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        executor.submit { entered.countDown(); unblock.await(10, TimeUnit.SECONDS) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try { action() } finally { unblock.countDown() }
    }
    private fun idle() { executor.submit {}.get(5, TimeUnit.SECONDS) }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request", "wear_auto_return", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        SensorBluetooth.gattcallbacks.clear()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        // Mirror delivered setting; avoid starting a real watch radio in a JVM test.
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
            .edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        WearProtocol.resetForTest()
        if (!Applic.isWearable) {
            Applic.app.packageManager.setComponentEnabledSetting(ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            MessageSender.onCompanionEnabledChanged(true)
        }
        idle()
    }

    @After fun finish() {
        idle()
        park {
            val forget = SensorOwnershipRuntime::class.java.getDeclaredMethod("forgetPeerReport", String::class.java)
                .apply { isAccessible = true }
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            for (id in listOf(lane, sibling)) {
                forget.invoke(SensorOwnershipRuntime, id)
                releases.resume(id)
            }
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            SensorIdentity.invalidateCaches()
        }
    }

    private fun capable(node: String = source) {
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), node)
    }

    private fun advance(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))

    @Test fun driverCadenceControlsTheLeaseWithoutCountingKeepalivesAsReadings() {
        val aiDex = tk.glucodata.drivers.aidex.native.ble.AiDexBleManager("X-AUTO-CADENCE", 0L, 4)
        val medtrum = tk.glucodata.drivers.medtrum.MedtrumBleManager("2329895446", 0L)
        try {
            val legacySi = SiGattCallback("SIBI:CADENCE", 0L)
            assertEquals(1, aiDex.readingIntervalMinutes)
            assertEquals(2, medtrum.readingIntervalMinutes)
            assertEquals(1, legacySi.readingIntervalMinutes)
            for (minutes in listOf(aiDex.readingIntervalMinutes, medtrum.readingIntervalMinutes, 3, 5)) {
                val lease = AutoPeerLeaseBook.durationMs(minutes)
                val book = AutoPeerLeaseBook()
                val first = 100_000L
                fun proof(age: Long) = book.proof(lane, first + age, first + age, lease,
                    11 * 60_000L, 15_000L, established = true) { true }
                val accepted = SensorOwnershipPolicy.PeerReport(true, first, first)
                book.noteReport(source, lane, accepted, first)
                val deadline = (2L * minutes + 1L) * 60_000L
                book.noteReport(source, lane, accepted, first + deadline - 1)
                assertNotNull(proof(deadline - 1))
                assertNull(proof(deadline)) // silence or a repeated heartbeat cannot renew
                book.noteLiveEnd(source, lane, first + deadline, first + deadline)
                assertNotNull(proof(deadline))
            }
        } finally {
            medtrum.close()
            aiDex.destroy()
        }
    }

    @Test fun stampedOwnershipClockRollbackAndRebootDoNotHideLossOrRenewOldReceipt() {
        park {
            capable()
            val cb = add(lane, 2)
            val sample = System.currentTimeMillis()
            fun stamped(owns: Boolean, measurement: Long, boot: Long, sent: Long, receipt: Long) {
                val order = OwnershipStamp(boot, sent * 1_000_000L, receipt)
                val payload = SensorOwnershipRuntime.encode(lane, owns, measurement, order)
                assertEquals(Triple(lane, owns, measurement), SensorOwnershipRuntime.decode(payload))
                assertEquals(order, SensorOwnershipRuntime.decodeOwnershipStamp(payload))
                SensorOwnershipRuntime.onPeerReport(payload, source)
            }
            stamped(true, sample, 9L, 1000L, 1000L)
            reconcile(); assertTrue(cb.pauseRequested())
            // Clock moved backward; actual next receipt advances independently.
            advance(120)
            val corrected = sample - 120_000L
            stamped(true, corrected, 9L, 121000L, 121000L)
            reconcile(); assertTrue(cb.pauseRequested())
            @Suppress("UNCHECKED_CAST")
            val deadlines = SensorOwnershipRuntime::class.java.getDeclaredField("scheduledReconcileDeadlines")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Long>
            val key = "auto:" + lane.lowercase()
            val expiry = deadlines[key]
            assertEquals(android.os.SystemClock.elapsedRealtime() + 300_000L, expiry)
            advance(30)
            stamped(true, corrected, 9L, 151000L, 121000L) // heartbeat, same receipt
            stamped(false, sample, 9L, 1001L, 1000L) // stale older clock packet
            reconcile(); assertEquals(expiry, deadlines[key]); assertTrue(cb.pauseRequested())
            stamped(false, corrected, 9L, 151001L, 121000L) // actual loss despite lower timestamp
            advance(14); reconcile(); assertTrue(cb.pauseRequested())
            stamped(true, sample, 9L, 1002L, 1000L) // delayed pre-rollback positive
            SensorOwnershipRuntime.noteAutoPeerLiveEnd(source, lane, sample) // unordered pre-loss tail
            advance(1); reconcile(); assertFalse(cb.pauseRequested())
            // Device reboot restarts elapsed receipt sequence; old-boot frames
            // never overwrite a new owner's report even if the sample was larger.
            stamped(true, corrected - 60_000L, 10L, 20L, 20L)
            stamped(false, sample, 9L, 999999L, 121000L)
            reconcile(); assertTrue(cb.pauseRequested())
            advance(300); reconcile(); assertFalse(cb.pauseRequested())
        }
    }

    @Test fun noAdvancingReportExpiresOnlyEachDeclaredCadenceWhilePeerRemainsReachable() {
        park {
            capable()
            val one = add(lane, 1)
            val three = add(sibling, 3)
            val sample = System.currentTimeMillis()
            report(lane, true, sample); report(sibling, true, sample)
            reconcile()
            assertTrue(one.pauseRequested()); assertTrue(three.pauseRequested())
            @Suppress("UNCHECKED_CAST")
            val deadlines = SensorOwnershipRuntime::class.java.getDeclaredField("scheduledReconcileDeadlines")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Long>
            val threeKey = "auto:" + sibling.lowercase()
            val threeDeadline = deadlines[threeKey]
            assertEquals(android.os.SystemClock.elapsedRealtime() + 420_000L, threeDeadline)
            // Advertised peer still reachable but no actual later reading. A
            // repeated old ownership heartbeat must not extend either lease.
            advance(181)
            report(lane, true, sample); report(sibling, true, sample)
            reconcile()
            assertFalse("one-minute peer proof cannot hide a missing reading for 11 minutes", one.pauseRequested())
            assertTrue("three-minute sensor's next reading is not even due yet", three.pauseRequested())
            assertEquals("duplicate status cannot reschedule the advancing deadline", threeDeadline, deadlines[threeKey])
            advance(240); reconcile()
            assertFalse("three-minute lane must eventually be released too", three.pauseRequested())
        }
    }

    @Test fun markedAdvancingTailRenewsLeaseButReplayAndOrdinaryHistoryDoNot() {
        park {
            capable()
            // Intentionally use the real decoder and its local-owner guard; a
            // transport ownership proof does not authorize rewriting local rows.
            val cb = add(lane, 1)
            // Advance monotonic lease time independently of wall clock.
            // Every wire sample below remains inside real receiver freshness.
            val sample = System.currentTimeMillis() / 1000L * 1000L - 120_000L
            report(lane, true, sample); reconcile()
            assertTrue(cb.pauseRequested())
            advance(60)
            fun tail(timeMs: Long, marked: Boolean, final: Boolean = true): ByteArray = WearSync2.encodeChunk(
                serial = lane, triples = longArrayOf(timeMs / 1000L, 1000L, 0L), offset = 0, count = 1,
                final = final, libre3Grid = 0L, includeSealedTrailer = false, freezeEnabled = false,
                sealedMgdl10 = null, sealedViewModes = null, watchLiveEnd = marked,
            )
            val newest = sample + 60_000L
            WearSync2.handleChunkNow(tail(newest, true), readsLocallyOverride = true, nodeId = source)
            advance(61); reconcile()
            assertTrue("actual fresh final marked source sample must renew peer lease", cb.pauseRequested())
            // Same sample retransmitted and an unannotated newer history row.
            WearSync2.handleChunkNow(tail(newest, true), readsLocallyOverride = true, nodeId = source)
            WearSync2.handleChunkNow(tail(sample + 120_000L, false), readsLocallyOverride = true, nodeId = source)
            WearSync2.handleChunkNow(tail(sample + 120_000L, true, final = false), readsLocallyOverride = true, nodeId = source)
            advance(121); reconcile()
            assertFalse("history or replay cannot renew the current source lease", cb.pauseRequested())
        }
    }

    @Test fun secondPeerNegativeCannotEraseFirstPeersSourceProofAndLegacyKeepsOldTimeout() {
        park {
            capable(); capable("another-peer")
            val cb = add(lane)
            val legacy = add(sibling)
            val sample = System.currentTimeMillis()
            report(lane, true, sample)
            report(lane, false, 0, "another-peer")
            report(sibling, true, sample, "legacy-peer")
            advance(16); reconcile()
            assertTrue("unrelated peer must not overwrite live source", cb.pauseRequested())
            assertTrue(legacy.pauseRequested())
            advance(165); reconcile()
            assertFalse(cb.pauseRequested())
            assertTrue("old peer's sparse ownership heartbeat cannot be treated as per-reading proof", legacy.pauseRequested())
        }
    }

    /** Update the actual discovery snapshot and invoke its ownership boundary,
     * without performing unrelated Data Layer handshakes in JVM tests. */
    private fun withDiscovery(action: ((Set<String>) -> Unit) -> Unit) {
        val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
        val sinceField = SensorOwnershipRuntime::class.java.getDeclaredField("peerUndiscoverableSince").apply { isAccessible = true }
        val oldSender = senderField.get(null)
        val oldSince = sinceField.getLong(SensorOwnershipRuntime)
        // The constructor otherwise launches real Data Layer discovery on IO,
        // which can overwrite the synthetic nodes and report a false departure.
        val oldAvailability = CompanionOn.playServicesAvailable
        CompanionOn.playServicesAvailable = false
        val sender = try { MessageSender(Applic.app) }
            finally { CompanionOn.playServicesAvailable = oldAvailability }
        senderField.set(null, sender)
        var previous = emptySet<String>()
        val seen = mutableSetOf<String>()
        try {
            action { ids ->
                seen.addAll(ids)
                sender.nodes = ids.map { id ->
                    object : com.google.android.gms.wearable.Node {
                        override fun getId() = id
                        override fun getDisplayName() = id
                        override fun isNearby() = true
                    }
                }.toSet()
                if (previous.isEmpty() != ids.isEmpty()) SensorOwnershipRuntime.onPeerReachabilityChanged(ids.isNotEmpty())
                SensorOwnershipRuntime.onOwnershipPeersChanged(previous - ids, ids - previous)
                previous = ids
            }
        } finally {
            senderField.set(null, oldSender)
            sinceField.setLong(SensorOwnershipRuntime, oldSince)
            SensorOwnershipRuntime.onOwnershipPeersChanged(emptySet(), seen)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun autoDeadline(serial: String): Long? =
        (SensorOwnershipRuntime::class.java.getDeclaredField("scheduledReconcileDeadlines")
            .apply { isAccessible = true }.get(SensorOwnershipRuntime) as Map<String, Long>)["auto:" + serial.lowercase()]

    @Test fun departingCollectorExpiresOnlyItsOwnLaneAfterDiscoveryGrace() = withDiscovery { discover ->
        val collector = "collector-$suffix"
        val other = "other-$suffix"
        val sample = System.currentTimeMillis() / 1000L * 1000L
        lateinit var one: Driver
        lateinit var two: Driver
        park {
            capable(collector); capable(other)
            discover(setOf(collector, other))
            one = add(lane, 5); two = add(sibling, 5)
            report(lane, true, sample, collector); report(sibling, true, sample, other)
            reconcile()
            assertTrue(one.pauseRequested()); assertTrue(two.pauseRequested())
        }
        idle()
        val otherDeadline = autoDeadline(sibling)
        val departedAt = android.os.SystemClock.elapsedRealtime()
        val started = SensorOwnershipRuntime::class.java.getDeclaredField("started").apply { isAccessible = true }
        val wasStarted = started.getBoolean(SensorOwnershipRuntime)
        started.setBoolean(SensorOwnershipRuntime, true)
        try {
            discover(setOf(other))
            idle() // the real event must recheck without waiting for a minute tick
        } finally { started.setBoolean(SensorOwnershipRuntime, wasStarted) }
        assertFalse(MessageSender.peerUnreachable())
        assertEquals(departedAt + 30_000L, autoDeadline(lane))
        assertEquals(otherDeadline, autoDeadline(sibling))
        assertTrue(one.pauseRequested()); assertTrue(two.pauseRequested())
        park {
            advance(29)
            report(lane, true, sample + 1_000L, collector) // late advancing report cannot extend discovery grace
            reconcile()
            assertTrue(one.pauseRequested())
            assertEquals(departedAt + 30_000L, autoDeadline(lane))
            advance(1); reconcile()
            assertFalse(one.pauseRequested()); assertTrue(two.pauseRequested())
            assertTrue(one.starts > 0); assertEquals(0, two.starts)
            assertEquals(otherDeadline, autoDeadline(sibling))
            // Both report and marked tail can arrive late from an absent node.
            report(lane, true, sample + 2_000L, collector)
            SensorOwnershipRuntime.noteAutoPeerLiveEnd(collector, lane, sample + 3_000L)
            reconcile(); assertFalse(one.pauseRequested())
            discover(setOf(collector, other))
            reconcile(); assertFalse(one.pauseRequested())
            report(lane, true, sample + 3_000L, collector)
            reconcile(); assertFalse("cached/replayed pre-rejoin receipt cannot reclaim the lane", one.pauseRequested())
            report(lane, true, sample + 4_000L, collector)
            reconcile(); assertTrue(one.pauseRequested()); assertTrue(two.pauseRequested())
            // A genuine independent owner for the same lane must also survive
            // retirement of the first source, not just an unrelated sensor.
            report(lane, true, sample + 5_000L, other)
            discover(setOf(other)); advance(30); reconcile()
            assertTrue(one.pauseRequested()); assertTrue(two.pauseRequested())
            assertTrue(WearDirectSet.phoneNodes().isEmpty())
        }
    }

    @Test fun singleLegacyPeerBlinkKeepsClaimButLateRejoinCannotRestoreCachedClaim() = withDiscovery { discover ->
        park {
            val peer = "legacy-$suffix"
            val cb = add(lane, 5)
            val sample = System.currentTimeMillis()
            discover(setOf(peer))
            report(lane, true, sample, peer)
            reconcile(); assertTrue(cb.pauseRequested())
            val original = autoDeadline(lane)
            discover(emptySet())
            reconcile(); assertTrue(cb.pauseRequested())
            advance(20)
            discover(setOf(peer))
            reconcile()
            assertEquals(original, autoDeadline(lane))
            advance(11); reconcile()
            assertTrue("brief discovery blink must not release a healthy collector", cb.pauseRequested())
            assertEquals(0, cb.starts)
            // Rejoin after a confirmed absence but before the timer has run.
            discover(emptySet())
            advance(31)
            discover(setOf(peer))
            reconcile()
            assertFalse("rejoin cannot resurrect the departed peer's cached claim", cb.pauseRequested())
            // Old peers have no receipt ordinal: a new actual legacy report
            // keeps its previous compatibility rather than requiring a modern marker.
            report(lane, true, sample, peer)
            reconcile(); assertTrue(cb.pauseRequested())
        }
    }

    @Test fun departedAutoPeerDoesNotRevokeAcquiredDirectRoute() = withDiscovery { discover ->
        if (Applic.isWearable) return@withDiscovery
        park {
            val selected = "direct-$suffix"
            val other = "other-$suffix"
            WearProtocol.onPeerVersionReport(WearProtocol.handshake(), selected)
            capable(other)
            discover(setOf(selected, other))
            add(lane)
            val pending = WearDirectSet.begin(selected, true)!!
            val setup = WearDirectSetup.begin(selected, lane, pending.epoch)!!
            assertTrue(WearDirectSetup.acceptReceipt(selected, WearDirectSetup.Receipt(setup.ticket, true)))
            WearDirectSetup.finish(setup)
            val route = WearDirectSet.commitPreparedAll(selected, pending.epoch, listOf(setup)) { setOf(setup.ticket.sensor) }!!
            assertTrue(WearDirectSet.acknowledge(selected, route))
            assertTrue(WearDirectSet.acceptActivationProof(selected, setup.ticket.sensor, route.generation, System.currentTimeMillis()))
            assertTrue(WearDirectSet.recordActivationProof(selected, WearDirectSet.phoneIntent(selected)!!))
            reconcile()
            discover(setOf(other)); advance(31); reconcile()
            assertEquals(route, WearDirectSet.phoneIntent(selected)!!.snapshot)
            assertTrue(WearDirectSet.acquisitionCompleted(selected, route))
        }
    }

    @Test fun olderDuplicatePositiveCannotUndoExplicitSourceStandDown() {
        park {
            capable()
            val cb = add(lane)
            val sample = System.currentTimeMillis()
            report(lane, true, sample); reconcile()
            assertTrue(cb.pauseRequested())
            report(lane, false, sample)
            advance(16); reconcile()
            assertFalse(cb.pauseRequested())
            report(lane, true, sample); reconcile()
            assertFalse("old same-sample positive must not reclaim released lane", cb.pauseRequested())
        }
    }

    @Test fun manualReturnCannotForgetHighWaterAndTrustDelayedSameWatchSample() {
        if (Applic.isWearable) return
        lateinit var cb: Driver
        val sample = System.currentTimeMillis() / 1000L * 1000L
        park {
            capable()
            cb = add(lane)
            report(lane, true, sample)
            reconcile()
            assertTrue(cb.pauseRequested())
        }
        // Real phone-side Return entrypoint: explicitly reclaim the lane, with
        // Auto still armed for when the bounded preference has elapsed.
        SensorOwnershipRuntime.requestPhoneOwnership(lane, preferTemporarily = true)
        idle()
        assertFalse(cb.pauseRequested())
        park {
            report(lane, false, 0)
            report(lane, true, sample)
            reconcile()
            assertFalse("manual phone preference is still active", cb.pauseRequested())
            @Suppress("UNCHECKED_CAST")
            val windows = SensorOwnershipRuntime::class.java.getDeclaredField("phoneReturnUntil")
                .apply { isAccessible = true }.get(SensorOwnershipRuntime) as MutableMap<String, Long>
            val id = lane.lowercase()
            assertTrue(requireNotNull(windows[id]) > System.currentTimeMillis())
            // The JVM wall clock is not controlled by ShadowSystemClock.
            // Expire the actual created window rather than skipping Return.
            windows[id] = System.currentTimeMillis() - 1L
            reconcile()
            assertFalse("pre-Return sample cannot establish a second lease", cb.pauseRequested())
            // The same peer can resume Auto with a genuinely advancing sample
            // after its restart/reacquisition; a different lane is independent.
            report(lane, true, sample + 1000L)
            reconcile()
            assertTrue(cb.pauseRequested())
            val other = add(sibling)
            report(sibling, true, sample - 1000L)
            reconcile()
            assertTrue(other.pauseRequested())
        }
    }

    @Test fun previouslyProvenLaneCanRecoverWhenPeerOnlyClaimsGattContact() {
        park {
            val cb = add(lane)
            val now = System.currentTimeMillis()
            report(lane, true, now - 60_000L)
            reconcile()
            assertTrue("actual peer sample should release standby", SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(cb.pauseRequested())
            // Same remote lane reconnected/restarted, but still has no new accepted sample.
            report(lane, true, 0L)
            reconcile()
            assertFalse("provisional GATT-only peer monopolized an established lane", SensorOwnershipRuntime.hasStoodDown(lane))
            assertFalse(cb.pauseRequested())
            assertTrue(cb.starts > 0)
            cb.connected()
            cb.accepted(now)
            announce()
            assertEquals(true to true, lastAnnounced(lane))
        }
    }

    @Test fun acceptedRemoteSampleStillWinsAgainstIdleLocalCollector() {
        park {
            val cb = add(lane)
            report(lane, true, System.currentTimeMillis() - 3_000L)
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(cb.pauseRequested())
        }
    }

    @Test fun establishedLocalGattContactDoesNotAdvertiseAcquiredWithoutReceipt() {
        park {
            val cb = add(lane)
            // Observe an already-streaming sensor on the peer, then acquire its BLE link.
            report(lane, true, System.currentTimeMillis() - 60_000L)
            cb.connected()
            // The local contact itself is a legitimate lower-layer fact; no receipt accepted yet.
            assertTrue(SensorOwnershipRuntime.readsLocally(lane))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(lane))
            announce()
            assertEquals("a bare transport contact must not be announced acquired for Auto", false to false, lastAnnounced(lane))
            cb.accepted(System.currentTimeMillis())
            announce()
            assertEquals(true to true, lastAnnounced(lane))
        }
    }

    @Test fun unstartedWarmupKeepsExistingProvisionalContactSemantics() {
        park {
            val cb = add(lane)
            cb.connected()
            assertTrue(SensorOwnershipRuntime.readsLocally(lane))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(lane))
            announce()
            assertEquals(true to false, lastAnnounced(lane))
        }
    }

    @Test fun disablingAutoImmediatelyReturnsItsOwnLanesButPreservesUserPause() {
        if (Applic.isWearable) return
        lateinit var normal: Driver
        lateinit var userPaused: Driver
        park {
            normal = add(lane)
            userPaused = add(sibling, 3)
            userPaused.setPause(true)
            report(lane, true, System.currentTimeMillis() - 1_000L)
            report(sibling, true, System.currentTimeMillis() - 1_000L)
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            assertTrue(normal.pauseRequested())
            assertTrue(userPaused.pauseRequested())
            // Real public settings entrypoint. Peer need not receive a toggle/stand-down.
            AutoSensorSwitch.setEnabled(false)
        }
        // No explicit reconcile: the switch must make the owning runtime act now.
        idle()
        assertFalse("stale automatic claim keeps normal phone lane paused after Auto off", SensorOwnershipRuntime.hasStoodDown(lane))
        assertFalse(normal.pauseRequested())
        assertTrue(normal.starts > 0)
        assertTrue("Auto must not undo the user's manual pause", userPaused.pauseRequested())
        assertEquals(0, userPaused.starts)
        park {
            AutoSensorSwitch.setEnabled(true)
            report(sibling, true, System.currentTimeMillis() - 1_000L)
            reconcile()
            assertFalse("an external pause is not owned by Auto", SensorOwnershipRuntime.hasStoodDown(sibling))
            report(sibling, true, 0L)
            reconcile()
            assertTrue(userPaused.pauseRequested())
            assertEquals(0, userPaused.starts)
        }
    }

    @Test fun autoOffDoesNotRevokeAcknowledgedDirectSet() {
        if (Applic.isWearable) return
        lateinit var route: WearDirectSet.Snapshot
        lateinit var cb: Driver
        park {
            cb = add(lane)
            val intent = WearDirectSet.begin(source, true)!!
            val prepared = WearDirectSetup.begin(source, lane, intent.epoch)!!
            assertTrue(WearDirectSetup.acceptReceipt(source, WearDirectSetup.Receipt(prepared.ticket, true)))
            WearDirectSetup.finish(prepared)
            val canonical = prepared.ticket.sensor
            route = WearDirectSet.commitPreparedAll(source, intent.epoch, listOf(prepared)) { setOf(canonical) }!!
            assertTrue(WearDirectSet.acknowledge(source, route))
            val sample = System.currentTimeMillis()
            assertTrue(WearDirectSet.acceptActivationProof(source, canonical, route.generation, sample))
            assertTrue(WearDirectSet.recordActivationProof(source, WearDirectSet.phoneIntent(source)!!))
            reconcile()
            assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
            AutoSensorSwitch.setEnabled(false)
        }
        idle()
        assertEquals(route, WearDirectSet.phoneIntent(source)!!.snapshot)
        assertTrue(SensorOwnershipRuntime.hasStoodDown(lane))
        assertTrue(cb.pauseRequested())
        assertEquals(0, cb.starts)
    }
}
