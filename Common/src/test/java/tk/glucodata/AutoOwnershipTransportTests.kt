package tk.glucodata

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Keep actual ownership announcement entrypoint under test, replacing only the Wear send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, AutoOwnershipTransportTests.Transport::class,
        AutoAcquisitionOwnershipTests.CompanionOn::class])
class AutoOwnershipTransportTests {
    private val lane = "SIBI:AXPORTONE"
    private val sibling = "ICAN:AXPORTTWO"
    private var oldHolder: SensorBluetooth? = null
    private val executor get() = SensorOwnershipRuntime::class.java.getDeclaredField("executor")
        .apply { isAccessible = true }.get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun announce() = SensorOwnershipRuntime::class.java.getDeclaredMethod("announce")
        .apply { isAccessible = true }.invoke(SensorOwnershipRuntime)

    @Implements(value = MessageSender.Companion::class, callThroughByDefault = true)
    class Transport {
        companion object {
            val attempts = ConcurrentHashMap<Pair<String, String>, Int>()
            val reports = ConcurrentHashMap<Pair<String, String>, Triple<String, Boolean, Long>>()
            internal val stamps = ConcurrentHashMap<Pair<String, String>, OwnershipStamp>()
            val chunks = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
            @Volatile var ready = CountDownLatch(4)
            @Volatile var peers = setOf("test-watch")
            @Volatile var failures = true
            fun capture(node: String, data: ByteArray): Boolean {
                val report = SensorOwnershipRuntime.decode(data) ?: return false
                reports[node to report.first] = report
                SensorOwnershipRuntime.decodeOwnershipStamp(data)?.let { stamps[node to report.first] = it }
                val count = attempts.merge(node to report.first, 1, Int::plus)!!
                ready.countDown()
                return !failures || count > 1
            }
        }
        // Both actual legacy entrypoints: the unfixed implementation sends only once.
        @Implementation fun sendSyncMessageAwait(path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean =
            if (path == WearMessagePath.SYNC2_OWN) capture("test-watch", data) else {
                if (path == WearMessagePath.SYNC2_CHUNK) chunks.add(data)
                true
            }
        @Implementation fun sendSyncMessage(path: WearMessagePath, data: ByteArray): Boolean =
            if (path == WearMessagePath.SYNC2_OWN) capture("test-watch", data) else true
        // The isolated per-node transport endpoints introduced by the fix.
        @Implementation fun ownershipTargets(): Set<String> = peers
        @Implementation fun sendOwnershipReportTo(node: String, data: ByteArray, timeoutSeconds: Long): Boolean = capture(node, data)
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        for (name in listOf("wear_direct_set", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        Transport.attempts.clear()
        Transport.reports.clear()
        Transport.stamps.clear()
        WearProtocol.resetForTest()
        Transport.ready = CountDownLatch(4)
        Transport.peers = setOf("test-watch")
        Transport.failures = true
        if (!Applic.isWearable) {
            // The real phone gate rechecks Play Services and the enabled receiver
            // after its short cache TTL. Keep both enabled, not just its cache.
            Applic.app.packageManager.setComponentEnabledSetting(
                android.content.ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
            MessageSender.onCompanionEnabledChanged(true)
        }
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }
    @After fun finish() {
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = oldHolder
        SensorIdentity.invalidateCaches()
        Transport.failures = false
        WearProtocol.resetForTest()
        SensorOwnershipRuntime.onOwnershipPeersChanged(Transport.peers, emptySet())
    }
    @Test fun failedAutomaticStandDownRetriesEachLaneWithoutHeartbeatWait() {
        // Drivers are registered and do not hold a link/receipt. Ownership announces
        // this actual state to an already discovered peer, whose first send fails.
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(lane, 0L, 0) {})
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(sibling, 0L, 0) {})
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue("each lane must be retried after failed delivery", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(2, Transport.attempts["test-watch" to lane])
        assertEquals(2, Transport.attempts["test-watch" to sibling])
        // A successful delivery does not cause retries on routine arbitration.
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        Thread.sleep(150)
        assertEquals(4, Transport.attempts.values.sum())
    }

    @Test fun failedFirstPeerDoesNotHideAnotherPeerAndRejoinResendsState() {
        Transport.peers = setOf("test-watch", "second-watch")
        Transport.ready = CountDownLatch(8)
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(lane, 0L, 0) {})
        SensorBluetooth.gattcallbacks.add(object : SuperGattCallback(sibling, 0L, 0) {})
        executor.submit { announce() }.get(5, TimeUnit.SECONDS)
        assertTrue("both peers and both lanes should retry independently", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(4, Transport.attempts.size)
        assertTrue(Transport.attempts.values.all { it == 2 })
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        val started = SensorOwnershipRuntime::class.java.getDeclaredField("started").apply { isAccessible = true }
        val old = started.getBoolean(SensorOwnershipRuntime)
        started.setBoolean(SensorOwnershipRuntime, true)
        try {
            SensorOwnershipRuntime.onOwnershipPeersChanged(emptySet(), setOf("test-watch"))
            assertTrue("rediscovered peer needs the current snapshot before heartbeat", Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(3, Transport.attempts["test-watch" to lane])
            assertEquals(3, Transport.attempts["test-watch" to sibling])
            assertEquals(2, Transport.attempts["second-watch" to lane])
            assertEquals(2, Transport.attempts["second-watch" to sibling])
        } finally { started.setBoolean(SensorOwnershipRuntime, old) }
    }
    @Test fun explicitAdapterOffRevokesPerReadingClaimUnlikeOrdinaryDisconnect() {
        val periodic = "DEXCOMADAPTERTEST"
        val warmup = "SIBI:ADAPTERWARMUP"
        val normalPeer = "ordinary-rejoin"
        val coldPeer = "adapter-off-rejoin"
        val restoredPeer = "adapter-on-rejoin"
        val holder = SensorBluetooth.blueone!!
        val adapter = (Applic.app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        org.robolectric.Shadows.shadowOf(adapter).setEnabled(true)
        val addReceiver = SensorBluetooth::class.java.getDeclaredMethod("addBluetoothStateReceiver").apply { isAccessible = true }
        val removeReceiver = SensorBluetooth::class.java.getDeclaredMethod("removeBluetoothStateReceiver").apply { isAccessible = true }
        val started = SensorOwnershipRuntime::class.java.getDeclaredField("started").apply { isAccessible = true }
        val wasStarted = started.getBoolean(SensorOwnershipRuntime)
        val boundary = SensorOwnershipRuntime::class.java.getDeclaredField("adapterProofAfterElapsed").apply { isAccessible = true }
            .get(SensorOwnershipRuntime) as java.util.concurrent.atomic.AtomicLong
        val previousBoundary = boundary.get()
        fun radio(available: Boolean) {
            org.robolectric.Shadows.shadowOf(adapter).setEnabled(available)
            Applic.app.sendBroadcast(android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE,
                    if (available) android.bluetooth.BluetoothAdapter.STATE_ON else android.bluetooth.BluetoothAdapter.STATE_OFF))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        class Driver(serial: String, private val perReadingDriver: Boolean) : SuperGattCallback(serial, 0L, 0) {
            override fun connectsPerReading() = perReadingDriver
            override fun connectDevice(delay: Long) = true
            override fun getReadingIntervalMinutes() = if (perReadingDriver) 5 else 1
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun ordinaryDisconnect() {
                val gatt = mBluetoothGatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
                mBluetoothGatt = null
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val intermittent = Driver(periodic, true)
        val connected = Driver(warmup, false)
        SensorBluetooth.gattcallbacks.add(intermittent)
        SensorBluetooth.gattcallbacks.add(connected)
        Transport.failures = false
        Transport.peers = setOf(normalPeer)
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), normalPeer)
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        addReceiver.invoke(holder)
        try {
            val sample = System.currentTimeMillis()
            var acceptedElapsed = -1L
            Transport.ready = CountDownLatch(2)
            executor.submit {
                intermittent.connectForTest(); connected.connectForTest()
                acceptedElapsed = android.os.SystemClock.elapsedRealtime()
                intermittent.accept(sample)
                // A five-minute driver hanging up between readings is NOT radio loss.
                intermittent.ordinaryDisconnect()
                announce()
            }.get(5, TimeUnit.SECONDS)
            assertTrue("actual transport must advertise both lanes", Transport.ready.await(4, TimeUnit.SECONDS))
            assertFalse(intermittent.hasLocallyConnectedGatt())
            assertEquals(true, Transport.reports[normalPeer to periodic]?.second)
            assertEquals(true, Transport.reports[normalPeer to warmup]?.second)
            assertEquals(0L, Transport.reports[normalPeer to warmup]?.third)
            val acceptedAt = SensorOwnershipRuntime.localReadingArrivalMs(periodic, sample)
            assertNotNull(acceptedAt)
            assertTrue(SensorOwnershipRuntime.canRetryLocalReadingProof(periodic, sample))
            assertTrue(SensorOwnershipRuntime.canRetryLocalReadingProof(periodic, sample, acceptedElapsed))
            assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(periodic, sample, acceptedElapsed + 1L))
            assertTrue(SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(periodic, sample / 1000L, 120_000L))
            // Exercise the actual registered OS radio receiver, not an ordinary GATT callback.
            started.setBoolean(SensorOwnershipRuntime, true)
            Transport.ready = CountDownLatch(2)
            radio(false)
            assertFalse("registered STATE_OFF receiver must close the warmup GATT", connected.hasLocallyConnectedGatt())
            assertFalse(adapter.isEnabled)
            assertTrue("state-off reports must be prompted by the receiver, not a routine tick", Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(false, Transport.reports[normalPeer to warmup]?.second)
            assertEquals(false, Transport.reports[normalPeer to periodic]?.second)
            assertEquals(acceptedAt, SensorOwnershipRuntime.localReadingArrivalMs(periodic, sample))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(periodic))
            assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(periodic, sample))
            assertFalse(SensorOwnershipRuntime.canRetryLocalReadingProof(periodic, sample, acceptedElapsed))
            assertFalse("queued tail cannot mark old receipt as live after adapter OFF",
                SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(periodic, sample / 1000L, 120_000L))
            // Wear transport remains reachable (e.g. Wi-Fi). A newly discovered
            // peer must hear OFF, not a retained positive sample from a radio
            // which is known to be unavailable for reading the sensor.
            Transport.peers = setOf(coldPeer)
            WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), coldPeer)
            Transport.ready = CountDownLatch(2)
            executor.submit { announce() }.get(5, TimeUnit.SECONDS)
            assertTrue("cold receiver must get an actual snapshot", Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(false, Transport.reports[coldPeer to warmup]?.second)
            assertEquals("adapter OFF must revoke a per-reading claim", false, Transport.reports[coldPeer to periodic]?.second)
            assertEquals("already reachable peer must also hear stand-down", false, Transport.reports[normalPeer to periodic]?.second)

            // A queued acceptance received while OFF remains data, not proof.
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
            val queued = System.currentTimeMillis()
            executor.submit { intermittent.accept(queued) }.get(5, TimeUnit.SECONDS)
            assertNotNull(SensorOwnershipRuntime.localReadingArrivalMs(periodic, queued))
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(periodic))
            assertFalse(SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(periodic, queued / 1000L, 120_000L))
            radio(true)
            assertTrue(adapter.isEnabled)
            assertNull(SensorOwnershipRuntime.freshLocalReadingSample(periodic))
            Transport.peers = setOf(restoredPeer)
            WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), restoredPeer)
            Transport.ready = CountDownLatch(2)
            executor.submit {
                intermittent.accept(queued) // a duplicate cannot re-establish radio ownership
                announce()
            }.get(5, TimeUnit.SECONDS)
            assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(false, Transport.reports[restoredPeer to periodic]?.second)
            assertFalse(SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(periodic, queued / 1000L, 120_000L))
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
            val newSample = System.currentTimeMillis()
            Transport.ready = CountDownLatch(1)
            executor.submit {
                intermittent.connectForTest(); intermittent.accept(newSample); intermittent.ordinaryDisconnect()
            }.get(5, TimeUnit.SECONDS)
            assertTrue("new accepted reading should announce without a timer", Transport.ready.await(4, TimeUnit.SECONDS))
            assertEquals(true, Transport.reports[restoredPeer to periodic]?.second)
            assertEquals(newSample, Transport.reports[restoredPeer to periodic]?.third)
            assertEquals(newSample, SensorOwnershipRuntime.freshLocalReadingSample(periodic))
            assertTrue(SensorOwnershipRuntime.hasRecentLocalReadingAtWireTime(periodic, newSample / 1000L, 120_000L))
        } finally {
            removeReceiver.invoke(holder)
            started.setBoolean(SensorOwnershipRuntime, wasStarted)
            boundary.set(previousBoundary)
            org.robolectric.Shadows.shadowOf(adapter).setEnabled(true)
        }
    }

    @Test fun capableColdReceiverDoesNotGetPositiveRetainedReceiptAfterItsCadence() {
        val serial = "SIBI:AXPORTLIVE"
        val capable = "test-watch"
        val legacy = "second-watch"
        Transport.peers = setOf(capable, legacy)
        Transport.failures = false
        Transport.ready = CountDownLatch(2)
        WearProtocol.onPeerVersionReport("v:1\nauto-reading-lease-1".toByteArray(), capable)
        class Driver : SuperGattCallback(serial, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            fun connectForTest() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        android.provider.Settings.Global.putInt(Applic.app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        var sample = System.currentTimeMillis()
        executor.submit {
            driver.connectForTest()
            driver.accept(sample)
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue(Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[capable to serial]?.second)
        assertEquals(true, Transport.reports[legacy to serial]?.second)
        // No chart/history transfer at all. The real accepted-reading callback
        // alone must renew a capable peer's lease; neither an old peer nor a
        // duplicate callback should incur an extra radio wake.
        val firstReceipt = Transport.stamps[capable to serial]!!.receiptMs
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
        sample -= 1000L // real next accepted receipt, despite clock correction
        Transport.ready = CountDownLatch(1)
        executor.submit { driver.accept(sample) }.get(5, TimeUnit.SECONDS)
        assertTrue("accepted sample should reach the ownership plane", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(sample, Transport.reports[capable to serial]?.third)
        assertTrue(Transport.stamps[capable to serial]!!.receiptMs > firstReceipt)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
        executor.submit { driver.accept(sample); announce() }.get(5, TimeUnit.SECONDS)
        assertEquals(2, Transport.attempts[capable to serial])
        assertEquals(1, Transport.attempts[legacy to serial])
        // Sender still has the same accepted timestamp and connected GATT;
        // elapsed time, not its retained data/clock, invalidates the lease.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(181))
        Transport.ready = CountDownLatch(1)
        executor.submit {
            assertTrue("the real companion gate must remain enabled past its cache TTL", MessageSender.outgoingAllowed())
            announce()
        }.get(5, TimeUnit.SECONDS)
        assertTrue("new-capability peer must receive a negative transition", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(false, Transport.reports[capable to serial]?.second)
        assertEquals(sample, Transport.reports[capable to serial]?.third)
        assertEquals("older peer retains its ordinary status contract", true, Transport.reports[legacy to serial]?.second)
        assertEquals(1, Transport.attempts[legacy to serial])
        Transport.ready = CountDownLatch(1)
        executor.submit { driver.accept(sample + 1000L) }.get(5, TimeUnit.SECONDS)
        assertTrue("genuinely advancing acceptance must immediately restore the claim", Transport.ready.await(4, TimeUnit.SECONDS))
        assertEquals(true, Transport.reports[capable to serial]?.second)
        assertEquals(sample + 1000L, Transport.reports[capable to serial]?.third)
    }

}
