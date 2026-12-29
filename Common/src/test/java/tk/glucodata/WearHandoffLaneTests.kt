package tk.glucodata

import android.content.Context
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Config

/** Exercise the real standby wire encoder/receiver with two synthetic driver records. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class WearHandoffLaneTests {
    private val first = "SIBI:TESTPRIMARY"
    private val second = "SIBI:TESTSECONDARY"
    private val record = { id: String -> "$id||Demo|eu|TEST||" }
    private val prefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    private var previousBluetooth: SensorBluetooth? = null

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        prefs.edit().clear().commit()
        Applic.app.getSharedPreferences("wear_routing_request", Context.MODE_PRIVATE).edit().clear().commit()
        Applic.app.getSharedPreferences("wear_direct_setup", Context.MODE_PRIVATE).edit().clear().commit()
        WearDirectSetup.cancelAll()

        // These fixtures explicitly supply the callback or exercise the no-callback
        // path. A running singleton would materialize another driver from the roster.
        previousBluetooth = SensorBluetooth.blueone
        SensorBluetooth.blueone = null
        SensorBluetooth.gattcallbacks.clear()
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
    }
    @After fun finish() {
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = previousBluetooth
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
    }

    @Test @Config(shadows = [WearProvisioningShadow::class])
    fun nativeOnlyRouteRetainsBoundedLegacyTransportWithoutClaimingAppliedSetup() {
        WearProvisioningShadow.active = emptyArray()
        WearProvisioningShadow.kind = 0
        val sensor = "TESTLIBRE2"
        val wire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, sensor))
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor))
        val callback = Libre2GattCallback(sensor, 42L)
        SensorBluetooth.gattcallbacks.add(callback)
        try {
            // A plain history store takes this same concrete callback on a watch.
            assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor))
            WearProvisioningShadow.kind = SensorSourceResolver.SENSOR_KIND_LIBRE2
            assertTrue(ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, sensor))
            assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, "OTHERLIBRE2"))
            assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor))
            assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, "OTHERLIBRE2"))
            val request = WearDirectSetup.begin("watch-a", sensor)!!
            assertFalse(WearDirectSetup.awaitKnownCapability(request, wire, null, { true },
                { fail("unknown capability sent setup"); false }, {}))
            assertTrue(WearDirectSetup.awaitKnownCapability(request, wire, true, { true },
                { assertArrayEquals(wire, it); true }, { fail("native-only route incorrectly waits for setup ACK") }))
            assertFalse(WearRoutingRequest.directRequested("watch-a"))
            val strict = WearDirectSetup.begin("watch-a", sensor)!!
            assertFalse(WearDirectSetup.awaitKnownCapability(strict, wire, false, { true },
                { fail("new set sent native setup to old peer"); false }, {}, allowNativeLegacy = false))
            assertFalse(WearDirectSetup.awaitKnownCapability(strict, wire, true, { true },
                { assertTrue(JSONObject(it.toString(Charsets.UTF_8)).has("directSetupRequest")); true },
                { WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(strict.ticket, false)) }, allowNativeLegacy = false))
            val ticket = WearDirectSetup.Ticket(120, sensor)
            fun receive() = WearDirectSetup.applyReceived(Applic.app, "phone", wire, ticket,
                ready = { ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor) }) {
                ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor)
            }
            assertEquals(true, receive()?.applied)
            SensorBluetooth.gattcallbacks.remove(callback)
            assertEquals(false, receive()?.applied)
            SensorBluetooth.gattcallbacks.add(callback)
            val managed = JSONObject(wire.toString(Charsets.UTF_8)).put("managedSensorId", sensor)
            assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(managed.toString().toByteArray(), sensor))
            val malformed = JSONObject(wire.toString(Charsets.UTF_8))
            malformed.getJSONArray("entries").put(JSONObject().put("prefs", "tk.glucodata_preferences")
                .put("key", "sibionics_test_cursor_$sensor").put("type", "long").put("value", 1L))
            assertFalse(ManagedSensorHandoff.nativeOnlyLegacyRoute(malformed.toString().toByteArray(), sensor))
            val managedRequest = WearDirectSetup.begin("watch-b", first)!!
            var strictAttempts = 0
            assertFalse(WearDirectSetup.awaitKnownCapability(managedRequest, wire, true, { true },
                { strictAttempts++; assertTrue(JSONObject(it.toString(Charsets.UTF_8)).has("directSetupRequest")); true }, {}))
            assertEquals(3, strictAttempts)
        } finally { SensorBluetooth.gattcallbacks.remove(callback) }
    }

    @Test
    @Config(shadows = [WearProvisioningShadow::class])
    fun nativeBackedCareSensCanPrepareAnActiveProvisionedRecordBeforeRadioStartup() {
        WearProvisioningShadow.active = emptyArray()
        WearProvisioningShadow.kind = SensorSourceResolver.SENSOR_KIND_CARESENS_AIR
        val sensor = "SYNTHETIC123"
        val wire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        fun ready() = ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor)
        fun legacy() = ManagedSensorHandoff.nativeOnlyLegacyRoute(wire, sensor)
        assertFalse(ready())
        assertFalse(legacy())
        val unrelated = CareSensAirGattCallback.create("SYNTHETIC456", 43L)
        val noPointer = CareSensAirGattCallback.create(sensor, 0L)
        val exact = CareSensAirGattCallback.create(sensor, 42L)
        SensorBluetooth.gattcallbacks.add(unrelated)
        SensorBluetooth.gattcallbacks.add(noPointer)
        try {
            assertFalse(ready())
            assertFalse(legacy())
            SensorBluetooth.gattcallbacks.add(exact)
            assertTrue(ready())
            assertTrue(legacy())
            assertTrue(ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor))
            SensorBluetooth.gattcallbacks.remove(exact)
            assertFalse(ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor))
            WearProvisioningShadow.active = arrayOf(sensor)
            assertTrue(ready()) // records-only/BT off; no callback, no radio startup
            assertTrue(ManagedSensorHandoff.directReceiptReady(Applic.app, wire, sensor))
            assertFalse(legacy()) // sender legacy bypass still requires its own live callback
            WearProvisioningShadow.kind = 0
            assertFalse(ready()) // active mirrored history alone is insufficient
        } finally {
            SensorBluetooth.gattcallbacks.removeAll(listOf(unrelated, noPointer, exact))
        }
    }

    @Test fun directPreparationNeverReplacesADifferentMedtrumSetupBeforeCommit() {
        val ctx = Applic.app
        val med = tk.glucodata.drivers.medtrum.MedtrumPersistence
        val old = "177195435"
        val next = "493008040"
        val storage = ctx.getSharedPreferences(med.PREFS_NAME, Context.MODE_PRIVATE)
        try {
            med.setSerialNumber(ctx, next.toLong()); med.setSensorId(ctx, next)
            val direct = ManagedSensorHandoff.forSelectedSensor(ctx, next)
            val standby = ManagedSensorHandoff.createStandbyPayload(ctx, next)
            // Initial and periodic primary Auto setup use the same safe v2
            // envelope when the watch is known to speak the modern protocol.
            assertNull(AutoSensorSwitch.primarySetupPayload(ctx, next, refresh = false, modern = null))
            val oldPeer = AutoSensorSwitch.primarySetupPayload(ctx, next, refresh = false, modern = false)!!
            assertEquals(1, JSONObject(oldPeer.decodeToString()).getInt("version"))
            val modernAuto = AutoSensorSwitch.primarySetupPayload(ctx, next, refresh = false, modern = true)!!
            val modernRoot = JSONObject(modernAuto.decodeToString())
            assertEquals(2, modernRoot.getInt("version"))
            assertFalse(modernRoot.getBoolean("refresh"))
            assertTrue(JSONObject(AutoSensorSwitch.primarySetupPayload(ctx, next, refresh = true, modern = true)!!
                .decodeToString()).getBoolean("refresh"))
            med.setSerialNumber(ctx, old.toLong()); med.setSensorId(ctx, old)
            med.setSensorStartMs(ctx, 1_700_000_000_000L)
            med.setPendingArchive(ctx, "123456789", 1_700_001_000_000L)
            val oldSetup = storage.all.toMap()
            ManagedSensorHandoff.applyIncoming(ctx, standby)
            assertEquals(oldSetup, storage.all)
            ManagedSensorHandoff.applyIncoming(ctx, modernAuto)
            assertEquals(oldSetup, storage.all)
            // Connected proof is absent; the existing transmitter may simply
            // be between readings. A negative setup receipt must change nothing.
            assertFalse(SensorOwnershipRuntime.readsLocally(old))
            fun apply(ticket: WearDirectSetup.Ticket) =
                WearDirectSetup.applyReceived(ctx, "medtrum-watch-test", direct, ticket,
                    ready = { ManagedSensorHandoff.directReceiptReady(ctx, direct, next) }) {
                    ManagedSensorHandoff.applyIncomingForDirect(ctx, direct, next)
                }
            val rejected = WearDirectSetup.Ticket(120, next)
            assertEquals(false, apply(rejected)?.applied)
            assertEquals(false, apply(rejected)?.applied)
            assertEquals(oldSetup, storage.all)
            // The user explicitly cleared the obsolete local configuration.
            med.clear(ctx)
            assertEquals(false, apply(rejected)?.applied) // cannot revive a failed ticket
            val accepted = WearDirectSetup.Ticket(121, next)
            assertEquals(true, apply(accepted)?.applied)
            assertEquals(next, med.getSensorId(ctx))
            assertEquals(true, apply(accepted)?.applied)
            med.setSensorId(ctx, old)
            assertEquals(false, apply(accepted)?.applied) // receipt is no longer ready
        } finally { storage.edit().clear().commit() }
    }

    @Test @Config(shadows = [WearProvisioningShadow::class])
    fun dexcomWaitsForItsOwnFirstSampleNotAnInventedAnchorOrOtherSensorsSample() {
        val start = 1_700_000_000_000L
        val cb = DexGattCallback("SYNTHETICDEX", 42L)
        WearProvisioningShadow.expectedDriverLock = cb
        WearProvisioningShadow.anchored = false
        try {
            val left = cb.watchSetupWaitMillis(start + 10 * 60_000)
            assertEquals(25 * 60_000L, left)
            assertEquals(0L, cb.watchSetupWaitMillis(start + 36 * 60_000))
            WearProvisioningShadow.anchored = true
            assertEquals(0L, cb.watchSetupWaitMillis(start + 10 * 60_000))
        } finally {
            WearProvisioningShadow.anchored = true
            WearProvisioningShadow.expectedDriverLock = null
        }
    }

    @Test @Config(shadows = [WearProvisioningShadow::class])
    fun secondaryDexcomSetupTravelsInNonSelectingStandbyEnvelope() {
        // The sender creates the actual wire in the Mobile flavor.
        org.junit.Assume.assumeFalse(Applic.isWearable)
        val serial = "SYNTHETICDEX"
        val cb = DexGattCallback(serial, 42L)
        SensorBluetooth.gattcallbacks.add(cb)
        WearProvisioningShadow.expectedDriverLock = cb
        try {
            WearProvisioningShadow.anchored = false
            assertFalse(DexcomWatchSetup.canSendToWatch(serial))
            WearProvisioningShadow.anchored = true
            assertTrue(DexcomWatchSetup.canSendToWatch(serial))
            val root = JSONObject(AutoSensorSwitch.primarySetupPayload(Applic.app, serial, refresh = false, modern = true)!!.decodeToString())
            assertEquals(2, root.getInt("version"))
            assertFalse(root.getBoolean("refresh"))
            assertEquals(serial, DexcomWatchSetup.incomingSerial(root))
            assertTrue(DexcomWatchSetup.carriesSetup(root))
            assertTrue(root.isNull("managedSensorId"))
        } finally {
            WearProvisioningShadow.expectedDriverLock = null
            WearProvisioningShadow.anchored = true
            SensorBluetooth.gattcallbacks.remove(cb)
        }
    }

    @Test @Config(shadows = [WearProvisioningShadow::class])
    fun watchDexcomConvertsOnlyItsExactMirrorCallbackWithoutStartingCollection() {
        org.junit.Assume.assumeTrue(Applic.isWearable)
        val serial = "SYNTHETICDEX"
        val mirror = Libre2GattCallback(serial, 42L)
        val unrelated = Libre2GattCallback("SYNTHETICOTHER", 43L)
        val blue = SensorBluetooth().apply { bluetoothStarted = true }
        SensorBluetooth.blueone = blue
        SensorBluetooth.gattcallbacks.addAll(listOf(unrelated, mirror))
        WearProvisioningShadow.nativeDexcomConversion = true
        WearProvisioningShadow.freed.clear()
        val root = JSONObject().put("dexcom", JSONObject()
            .put("serial", serial).put("scan", "SYNTHETIC TEST SCAN").put("phoneSlot", 2)
            .put("anchor", org.json.JSONArray(listOf(1234L, 1L, 1534L, 110L, 0L, 0L))))
        try {
            assertFalse(WearSensorClaim.prefersSensor(serial)) // no route has committed
            assertEquals(DexcomWatchSetup.Result.SET_UP, DexcomWatchSetup.applyOnWatch(root))
            val drivers = SensorBluetooth.mygatts()
            assertEquals(2, drivers.size)
            assertSame(unrelated, drivers[0])
            assertEquals(43L, unrelated.dataptr)
            val converted = drivers[1] as DexGattCallback
            assertEquals(serial, converted.SerialNumber)
            assertEquals(84L, converted.dataptr)
            assertEquals(0L, mirror.dataptr)
            assertEquals(listOf(42L), WearProvisioningShadow.freed)
            assertFalse(WearSensorClaim.prefersSensor(serial))
            assertFalse(SensorBluetooth.scanActiveOrPending())
            assertFalse(converted.hasLocallyConnectedGatt())
            assertFalse(converted.connectScheduled())
            // A setup refresh reuses the already-converted callback.
            assertEquals(DexcomWatchSetup.Result.ALREADY_SET_UP, DexcomWatchSetup.applyOnWatch(root))
            assertSame(converted, SensorBluetooth.mygatts()[1])
            assertEquals(listOf(42L), WearProvisioningShadow.freed)
            assertFalse(SensorBluetooth.scanActiveOrPending())
            // Even a persisted Bluetooth-ON flag must not start a cold
            // Direct-only radio before the route has actually activated.
            assertFalse(AutoSensorSwitch.isEnabled())
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = null
            assertEquals(DexcomWatchSetup.Result.SET_UP, DexcomWatchSetup.applyOnWatch(root))
            assertNull(SensorBluetooth.blueone)
            assertFalse(SensorBluetooth.scanActiveOrPending())
        } finally {
            WearProvisioningShadow.nativeDexcomConversion = false
            WearProvisioningShadow.nativeDexcomInstalled = false
            WearProvisioningShadow.freed.clear()
        }
    }

    @Test @Config(shadows = [WearProvisioningShadow::class])
    fun strictDexcomImportPersistsStandbyThroughColdRosterAndKeepsStandalone() {
        org.junit.Assume.assumeTrue(Applic.isWearable)
        val serial = "SYNTHETICDEX"
        val root = JSONObject().put("version", 1).put("takeover", true)
            .put("entries", org.json.JSONArray())
            .put("dexcom", JSONObject().put("serial", serial).put("scan", "SYNTHETIC TEST SCAN")
                .put("phoneSlot", 2).put("anchor", org.json.JSONArray(listOf(1234L, 1L, 1534L, 110L, 0L, 0L))))
        val setup = Applic.app.getSharedPreferences("wear_direct_setup", Context.MODE_PRIVATE)
        val wire = root.toString().encodeToByteArray()
        fun receive(generation: Long) = WearDirectSetup.applyReceived(Applic.app, "phone", wire,
            WearDirectSetup.Ticket(generation, serial),
            ready = { ManagedSensorHandoff.directReceiptReady(Applic.app, wire, serial) }) {
            ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, serial)
        }
        val before = WearProvisioningShadow.active
        try {
            WearProvisioningShadow.nativeDexcomConversion = true // retained Bluetooth ON
            WearProvisioningShadow.nativeDexcomInstalled = false
            WearProvisioningShadow.active = arrayOf(serial) // history shell, not native Dexcom setup
            assertFalse(AutoSensorSwitch.isEnabled())
            assertFalse(WearSensorClaim.prefersSensor(serial))
            assertEquals(null, WearDirectSet.watchPrefers(serial))
            assertEquals(true, receive(101)?.applied)
            assertTrue(WearDirectSetup.isPreparedLane(serial))
            assertNull(SensorBluetooth.blueone)
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
            // Cold startup prunes only absent prepared records before building
            // the BLE roster. The imported Dexcom must remain standby.
            WearDirectSetup.prunePreparedLanesOnRestore()
            val barrier = java.util.concurrent.CountDownLatch(1)
            MessageReceiver.runNativeOp("prepared Dexcom prune test") { barrier.countDown() }
            assertTrue(barrier.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(WearDirectSetup.isPreparedLane(serial))
            // Registry removal may run before native record retirement.
            WearDirectSetup.forgetPreparedLane(Applic.app, serial)
            assertTrue(WearDirectSetup.isPreparedLane(serial))
            val cb = DexGattCallback(serial, 84L)
            SensorBluetooth.gattcallbacks.add(cb)
            assertFalse(cb.connectDevice(60_000L))
            assertFalse(cb.connectScheduled())
            SensorBluetooth.gattcallbacks.clear()
            // Finished native records retain their history/header. Only a
            // still-provisioned sensor should keep the preparation marker.
            WearProvisioningShadow.nativeDexcomFinished = true
            WearDirectSetup.forgetPreparedLane(Applic.app, serial)
            assertFalse(WearDirectSetup.isPreparedLane(serial))
            WearProvisioningShadow.nativeDexcomFinished = false

            // Same cold roster, but a pre-existing, independently provisioned
            // native Dexcom: no preparation provenance and no route lockout.
            setup.edit().clear().commit()
            assertEquals(true, receive(102)?.applied)
            assertFalse(WearDirectSetup.isPreparedLane(serial))
            assertFalse(SensorOwnershipRuntime.blocksLocalConnection(serial))

            // A failed import which never created a native record cannot fence
            // a later standalone setup under the same sensor name.
            setup.edit().clear().commit()
            WearProvisioningShadow.nativeDexcomConversion = false
            WearProvisioningShadow.nativeDexcomInstalled = false
            WearProvisioningShadow.active = emptyArray()
            assertEquals(false, receive(103)?.applied)
            assertFalse(WearDirectSetup.isPreparedLane(serial))
        } finally {
            WearProvisioningShadow.nativeDexcomConversion = false
            WearProvisioningShadow.nativeDexcomInstalled = false
            WearProvisioningShadow.nativeDexcomFinished = false
            WearProvisioningShadow.active = before
            setup.edit().clear().commit()
        }
    }

    @Test fun standbyCarriesOnlyItsOwnRosterAndNeverChangesSelection() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second)))
            .putLong("sibionics_test_cursor_$first", 12L)
            .putLong("sibionics_test_cursor_$second", 25L).commit()
        ManagedCurrentSensor.set(first)
        // Even when this is the phone's selected primary, modern background
        // setup does not replace the independently synchronized selection.
        assertNull(AutoSensorSwitch.primarySetupPayload(Applic.app, second, refresh = false, modern = null))
        assertEquals(1, JSONObject(AutoSensorSwitch.primarySetupPayload(Applic.app, second, refresh = false, modern = false)!!
            .decodeToString()).getInt("version"))
        val bytes = AutoSensorSwitch.primarySetupPayload(Applic.app, second, refresh = false, modern = true)!!
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        assertFalse(root.getBoolean("refresh"))
        assertEquals(2, root.getInt("version"))
        assertEquals(second, root.getString("managedSensorId"))
        assertFalse(String(bytes, Charsets.UTF_8).contains(first))
        assertTrue(String(bytes, Charsets.UTF_8).contains("sibionics_test_cursor_$second"))

        // A receiver with a different selected sensor must keep it. The merge
        // adds only the standby record and retains its own primary cursor.
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first)))
            .putLong("sibionics_test_cursor_$first", 500L).remove("sibionics_test_cursor_$second").commit()
        assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, bytes))
        assertEquals(first, ManagedCurrentSensor.get())
        assertEquals(setOf(record(first), record(second)), prefs.getStringSet("sibionics_managed_sensors", emptySet()))
        assertEquals(500L, prefs.getLong("sibionics_test_cursor_$first", -1L))
        assertEquals(25L, prefs.getLong("sibionics_test_cursor_$second", -1L))
    }

    @Test fun staleICanHandoffCannotRewindReceiverCoveredEdge() {
        val sensor = "0123456789ABCDEF"
        val seq = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor
        val time = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor
        val base = 1_700_000_000_000L
        prefs.edit().putStringSet("icanhealth_sensors", setOf("$sensor|AA:BB:CC:DD:EE:FF|iCan"))
            .putInt(seq, 30).putLong(time, base).commit()
        SensorIdentity.invalidateCaches()
        assertFalse(SensorOwnershipRuntime.readsLocally(sensor))
        val wire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        val standby = ManagedSensorHandoff.createStandbyPayload(Applic.app, sensor)
        val root = JSONObject(String(wire, Charsets.UTF_8))
        assertEquals(sensor, root.getString("managedSensorId"))
        val entries = root.getJSONArray("entries")
        assertTrue((0 until entries.length()).any { entries.getJSONObject(it).optString("key") == seq })
        assertTrue((0 until entries.length()).any { entries.getJSONObject(it).optString("key") == time })
        // Receiver previously collected a newer reading, now stood down; source
        // only has the older edge from before that interval.
        prefs.edit().putInt(seq, 33).putLong(time, base + 180_000).commit()
        assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, sensor))
        assertEquals(33, prefs.getInt(seq, -1))
        assertEquals(base + 180_000, prefs.getLong(time, -1))
        // Both existing envelope versions are kept; older sender's legacy transfer
        // and standby setup cannot rewind the receiver either.
        for (oldWire in listOf(wire, standby)) {
            assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, oldWire))
            assertEquals(33, prefs.getInt(seq, -1))
            assertEquals(base + 180_000, prefs.getLong(time, -1))
        }
    }

    @Test fun iCanHandoffCoveredEdgeRequiresCompleteAdvancingPairForExistingOrNewCallback() {
        val sensor = "0123456789ABCDEF"
        val seq = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor
        val time = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor
        val base = 1_700_000_000_000L
        prefs.edit().putStringSet("icanhealth_sensors", setOf("$sensor|AA:BB:CC:DD:EE:FF|iCan")).commit()
        SensorIdentity.invalidateCaches()
        fun setEdge(sequence: Int, stamp: Long) = prefs.edit().putInt(seq, sequence).putLong(time, stamp).commit()
        fun wire(sequence: Int, stamp: Long): JSONObject {
            setEdge(sequence, stamp)
            return JSONObject(ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor).toString(Charsets.UTF_8))
        }
        fun apply(root: JSONObject) = assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, root.toString().toByteArray(), sensor))
        fun assertEdge(sequence: Int, stamp: Long) {
            assertEquals(sequence, prefs.getInt(seq, -1))
            assertEquals(stamp, prefs.getLong(time, -1))
        }
        val equal = wire(33, base + 250_000)
        val invalid = wire(36, 0L)
        val advance = wire(36, base + 360_000)
        val partial = JSONObject(advance.toString())
        val fields = partial.getJSONArray("entries")
        for (i in fields.length() - 1 downTo 0) if (fields.getJSONObject(i).optString("key") == time) fields.remove(i)
        val split = JSONObject(advance.toString())
        val splitFields = split.getJSONArray("entries")
        for (i in 0 until splitFields.length()) if (splitFields.getJSONObject(i).optString("key") == time)
            splitFields.getJSONObject(i).put("key", time.replace(sensor, sensor.lowercase()))
        setEdge(33, base + 180_000)
        for (ignored in listOf(equal, invalid, partial, split)) {
            apply(ignored)
            assertEdge(33, base + 180_000)
        }
        // Both existing and absent callback paths use the same monotonic pair merge.
        val callback = tk.glucodata.drivers.icanhealth.ICanHealthBleManager(sensor, 0L)
        SensorBluetooth.gattcallbacks.add(callback)
        try {
            assertFalse(SensorOwnershipRuntime.readsLocally(sensor))
            val cache = callback.javaClass.getDeclaredField("persistedCoveredSequence").apply { isAccessible = true }
            val cachedTime = callback.javaClass.getDeclaredField("persistedCoveredTimestampMs").apply { isAccessible = true }
            apply(equal)
            assertEdge(33, base + 180_000)
            assertEquals(33, cache.getInt(callback))
            apply(advance)
            assertEdge(36, base + 360_000)
            assertEquals(36, cache.getInt(callback))
            assertEquals(base + 360_000, cachedTime.getLong(callback))
            // Ownership may have changed after the outer handoff guard ran. The
            // driver's synchronized adoption must check its current local link too.
            val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
            val connected = SuperGattCallback::class.java.getDeclaredField("locallyConnectedGatt").apply { isAccessible = true }
            callback.mBluetoothGatt = gatt
            connected.set(callback, gatt)
            try {
                assertTrue(SensorOwnershipRuntime.readsLocally(sensor))
                assertTrue(tk.glucodata.drivers.icanhealth.ICanHealthRegistry.importHandoffCoveredEdge(Applic.app, sensor, 39, base + 540_000))
                assertEdge(36, base + 360_000)
                assertEquals(36, cache.getInt(callback))
            } finally {
                connected.set(callback, null)
                callback.mBluetoothGatt = null
            }
        } finally {
            SensorBluetooth.gattcallbacks.remove(callback)
            callback.destroy()
        }
        prefs.edit().remove(seq).remove(time).commit()
        apply(advance)
        assertEdge(36, base + 360_000)
        // If a callback retains a case variant, adopt using its actual persisted
        // key. A greater sequence remains valid even when its timestamp is older,
        // matching the existing covered-edge writer rather than inventing a clock rule.
        val lower = sensor.lowercase()
        val lowerSeq = seq.replace(sensor, lower)
        val lowerTime = time.replace(sensor, lower)
        prefs.edit().putInt(lowerSeq, 33).putLong(lowerTime, base + 180_000).commit()
        val caseCallback = tk.glucodata.drivers.icanhealth.ICanHealthBleManager(lower, 0L)
        SensorBluetooth.gattcallbacks.add(caseCallback)
        try {
            assertTrue(tk.glucodata.drivers.icanhealth.ICanHealthRegistry.importHandoffCoveredEdge(Applic.app, sensor, 39, base + 120_000))
            assertEquals(39, prefs.getInt(lowerSeq, -1))
            assertEquals(base + 120_000, prefs.getLong(lowerTime, -1))
            assertEdge(36, base + 360_000)
        } finally {
            SensorBluetooth.gattcallbacks.remove(caseCallback)
            caseCallback.destroy()
        }
    }

    @Test fun handoffUpdatesAutoRestoredICanCallbackWithoutCreatingDuplicate() {
        val sensor = "0123456789ABCDEF"
        val seq = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX + sensor
        val time = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX + sensor
        val base = 1_700_000_000_000L
        prefs.edit().putStringSet("icanhealth_sensors", setOf("$sensor|AA:BB:CC:DD:EE:FF|iCan"))
            .putInt(seq, 30).putLong(time, base).commit()
        SensorIdentity.invalidateCaches()
        val firstWire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        prefs.edit().putInt(seq, 33).putLong(time, base + 180_000).commit()
        val nextWire = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        prefs.edit().remove(seq).remove(time).commit()
        SensorBluetooth.blueone = SensorBluetooth()
        try {
            assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, firstWire, sensor))
            val callback = SensorBluetooth.mygatts().filterIsInstance<tk.glucodata.drivers.icanhealth.ICanHealthBleManager>().single()
            val cache = callback.javaClass.getDeclaredField("persistedCoveredSequence").apply { isAccessible = true }
            val cachedTime = callback.javaClass.getDeclaredField("persistedCoveredTimestampMs").apply { isAccessible = true }
            assertEquals(30, cache.getInt(callback))
            assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, nextWire, sensor))
            assertSame(callback, SensorBluetooth.mygatts().filterIsInstance<tk.glucodata.drivers.icanhealth.ICanHealthBleManager>().single())
            assertEquals(33, prefs.getInt(seq, -1))
            assertEquals(base + 180_000, prefs.getLong(time, -1))
            assertEquals(33, cache.getInt(callback))
            assertEquals(base + 180_000, cachedTime.getLong(callback))
        } finally {
            SensorBluetooth.mygatts().filterIsInstance<tk.glucodata.drivers.icanhealth.ICanHealthBleManager>().forEach { it.destroy() }
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = null
        }
    }

    @Test fun legacyUnscopedICanSetupKeepsEveryValidPairIndependent() {
        val a = "0123456789ABCDEF"
        val b = "FEDCBA9876543210"
        val seq = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_SEQUENCE_PREFIX
        val time = tk.glucodata.drivers.icanhealth.ICanHealthConstants.PREF_HISTORY_EDGE_TIMESTAMP_PREFIX
        val base = 1_700_000_000_000L
        prefs.edit().putStringSet("icanhealth_sensors", setOf("$a|AA:BB:CC:DD:EE:FF|iCan", "$b|AA:BB:CC:DD:EE:01|iCan"))
            .putInt(seq + a, 30).putLong(time + a, base).putInt(seq + b, 12).putLong(time + b, base).commit()
        SensorIdentity.invalidateCaches()
        val root = JSONObject(ManagedSensorHandoff.forSelectedSensor(Applic.app, a).toString(Charsets.UTF_8))
        val sibling = JSONObject(ManagedSensorHandoff.forSelectedSensor(Applic.app, b).toString(Charsets.UTF_8)).getJSONArray("entries")
        for (i in 0 until sibling.length()) {
            val field = sibling.getJSONObject(i)
            if (field.optString("key") == seq + b || field.optString("key") == time + b) {
                field.put("key", field.optString("key").replace(b, b.lowercase()))
            }
            root.getJSONArray("entries").put(field)
        }
        for (managed in listOf(JSONObject.NULL, a)) {
            prefs.edit().putInt(seq + a, 33).putLong(time + a, base + 180_000)
                .putInt(seq + b, 9).putLong(time + b, base - 180_000).commit()
            root.put("managedSensorId", managed)
            assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, root.toString().toByteArray()))
            assertEquals(33, prefs.getInt(seq + a, -1))
            assertEquals(base + 180_000, prefs.getLong(time + a, -1))
            assertEquals(12, prefs.getInt(seq + b, -1))
            assertEquals(base, prefs.getLong(time + b, -1))
        }
    }

    @Test fun legacyRoutePersistsLocalIntentBeforeDispatchingTheReleasedBoolean() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second))).commit()
        ManagedCurrentSensor.set(first)
        val frames = mutableListOf<WearRoutingRequest.LegacyIntent>()
        val changes = mutableListOf<Pair<Boolean, String?>>()
        fun apply(direct: Boolean, target: String?, force: Boolean): Boolean =
            WearRoutingRequest.applyPreparedRoute("watch-a", direct, true, target, force,
                sendNetInfo = {
                    assertEquals(direct, WearRoutingRequest.directRequested("watch-a"))
                    assertEquals(direct, WearRoutingRequest.currentLegacyIntent("watch-a")?.direct)
                },
                sendRoute = { command ->
                    assertEquals(command, WearRoutingRequest.currentLegacyIntent("watch-a"))
                    assertArrayEquals(byteArrayOf(if (command.direct) 1 else 0), WearRouteProtocol.legacyCommand(command.direct))
                    frames.add(command)
                    true
                },
                onChanged = { onWatch, sensor -> changes.add(onWatch to sensor) },
            )

        assertTrue(apply(true, first, false)) // modern setup pinned first
        val on = frames.single()
        ManagedCurrentSensor.set(second)
        assertTrue(apply(false, null, true)) // legacy Phone button
        val off = frames.last()
        assertTrue(off.generation > on.generation)
        assertFalse(off.direct)
        assertEquals(first, off.serial)
        assertEquals(false to first, changes.last())
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(apply(true, second, true)) // legacy Watch uses its selected setup
        val next = frames.last()
        assertTrue(next.direct)
        assertEquals(second, next.serial)
        assertTrue(next.generation > off.generation)

        val before = frames.size
        assertFalse(WearRoutingRequest.applyPreparedRoute("watch-a", false, true, null, true,
            mayApply = { false }, sendNetInfo = { fail("superseded legacy request sent netinfo") },
            sendRoute = { fail("superseded legacy request sent route"); false },
            onChanged = { _, _ -> fail("superseded legacy request changed route") }))
        assertEquals(before, frames.size)
        assertEquals(next, WearRoutingRequest.currentLegacyIntent("watch-a"))
    }

    @Test fun directRouteWaitsForMatchingAppliedSetupReceiptAndRetransmitsSamePayload() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second))).commit()
        ManagedCurrentSensor.set(first)
        val request = WearDirectSetup.begin("watch-a", first)!!
        val payload = ManagedSensorHandoff.forSelectedSensor(Applic.app, first)
        val wires = mutableListOf<ByteArray>()
        assertTrue(WearDirectSetup.awaitKnownCapability(request, payload, true, allowed = { true },
            send = { data ->
                assertFalse(WearRoutingRequest.directRequested("watch-a"))
                wires += data
                true // transport took the setup, but receiver hasn't applied it yet
            },
            wait = {
                if (wires.size == 2) {
                    assertFalse(WearDirectSetup.acceptReceipt("watch-b", WearDirectSetup.Receipt(request.ticket, true)))
                    assertFalse(WearDirectSetup.acceptReceipt("watch-a",
                        WearDirectSetup.Receipt(request.ticket.copy(sensor = second), true)))
                    assertTrue(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(request.ticket, true)))
                    assertFalse(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(request.ticket, false)))
                }
            }))
        assertEquals(2, wires.size)
        assertArrayEquals(wires.first(), wires.last())
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.applyPreparedRoute("watch-a", true, false, first,
            mayApply = { WearDirectSetup.current(request) }, sendNetInfo = {},
            sendRoute = { assertEquals(first, it.serial); true }, onChanged = { _, _ -> }))
        assertTrue(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearDirectSetup.current(request))
    }

    @Test fun failedTimedOutUnknownAndSupersededSetupCannotActivateRoute() {
        val payload = "{}".toByteArray()
        val failed = WearDirectSetup.begin("watch-a", first)!!
        assertFalse(WearDirectSetup.awaitKnownCapability(failed, payload, true, { true }, { true },
            { WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(failed.ticket, false)) }))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        val timed = WearDirectSetup.begin("watch-a", first)!!
        var sends = 0
        assertFalse(WearDirectSetup.awaitKnownCapability(timed, payload, true, { true }, { sends++; true }, {}))
        assertEquals(3, sends)
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearDirectSetup.awaitKnownCapability(timed, payload, null, { true }, { fail("unknown peer sent setup"); false }, {}))
        val oldPeer = WearDirectSetup.begin("watch-b", second)!!
        assertTrue(WearDirectSetup.awaitKnownCapability(oldPeer, payload, false, { true },
            { assertArrayEquals(payload, it); true }, { fail("old peer waited for ACK") }))
        // Explicit Phone while a setup waits cancels that node, not another lane.
        WearRoutingRequest.record("watch-a", false, false, first)
        assertFalse(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(timed.ticket, true)))
        assertTrue(WearDirectSetup.current(oldPeer))
        val firstRequest = WearDirectSetup.begin("watch-a", first)!!
        val reassigned = WearDirectSetup.begin("watch-a", second)!!
        assertFalse(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(firstRequest.ticket, true)))
        assertTrue(WearDirectSetup.acceptReceipt("watch-a", WearDirectSetup.Receipt(reassigned.ticket, true)))
        assertFalse(WearRoutingRequest.applyPreparedRoute("watch-a", true, false, first,
            mayApply = { WearDirectSetup.current(firstRequest) }, sendNetInfo = { fail("stale setup sent netinfo") },
            sendRoute = { fail("stale setup sent route"); false }, onChanged = { _, _ -> fail("stale route applied") }))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearDirectSetup.current(oldPeer))
    }

    @Test fun watchReceiptReflectsActualApplicationAndDuplicateNeverReapplies() {
        val context = Applic.app
        val ticket = WearDirectSetup.Ticket(10, first)
        val payload = "{}".toByteArray()
        var applies = 0
        assertEquals(WearDirectSetup.Receipt(ticket, true),
            WearDirectSetup.applyReceived(context, "phone", payload, ticket) { applies++; true })
        assertEquals(WearDirectSetup.Receipt(ticket, true),
            WearDirectSetup.applyReceived(context, "phone", payload, ticket) { fail("duplicate applied"); false })
        assertEquals(1, applies)
        assertEquals(WearDirectSetup.Receipt(ticket, false),
            WearDirectSetup.applyReceived(context, "phone", payload, ticket, ready = { false }) { fail("duplicate reapplied"); true })
        assertNull(WearDirectSetup.applyReceived(context, "phone", "different".toByteArray(), ticket) { fail("changed duplicate applied"); true })
        assertNull(WearDirectSetup.applyReceived(context, "phone", payload, ticket.copy(generation = 9)) { fail("old setup applied"); true })
        val next = ticket.copy(generation = 11)
        assertEquals(WearDirectSetup.Receipt(next, false),
            WearDirectSetup.applyReceived(context, "phone", payload, next) { false })
        assertEquals(WearDirectSetup.Receipt(next, false),
            WearDirectSetup.applyReceived(context, "phone", payload, next) { fail("failed duplicate reapplied"); true })
    }

    @Test fun strictDirectSetupImportsOnlySelectedLaneAndPreservesCurrentOtherSensor() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second)))
            .putLong("sibionics_test_cursor_$first", 11L).putLong("sibionics_test_cursor_$second", 22L).commit()
        ManagedCurrentSensor.set(first)
        val payload = ManagedSensorHandoff.forSelectedSensor(Applic.app, second)
        // Simulate the receiver owning/provisioning another lane.
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first)))
            .putLong("sibionics_test_cursor_$first", 500L).remove("sibionics_test_cursor_$second").commit()
        assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, payload, second))
        assertEquals(first, ManagedCurrentSensor.get())
        assertEquals(500L, prefs.getLong("sibionics_test_cursor_$first", -1L))
        assertEquals(22L, prefs.getLong("sibionics_test_cursor_$second", -1L))
        val malicious = JSONObject(payload.toString(Charsets.UTF_8))
        malicious.getJSONArray("entries").put(JSONObject().put("prefs", "tk.glucodata_preferences")
            .put("key", "sibionics_test_cursor_$first").put("type", "long").put("value", 1L))
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, malicious.toString().toByteArray(), second))
        assertEquals(500L, prefs.getLong("sibionics_test_cursor_$first", -1L))
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, payload, first))
    }

    @Test fun selectedDirectSetupDoesNotFollowAChangedMainSensor() {
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(first), record(second))).commit()
        val selected = first
        ManagedCurrentSensor.set(second)
        val root = JSONObject(String(ManagedSensorHandoff.forSelectedSensor(Applic.app, selected), Charsets.UTF_8))
        assertEquals(first, root.getString("managedSensorId"))
        // The global selector itself is not a transferable per-lane value.
        val entries = root.getJSONArray("entries")
        for (i in 0 until entries.length()) {
            val value = entries.getJSONObject(i)
            if (value.getString("key") == "sibionics_managed_sensors") {
                assertFalse(value.toString().contains(second))
            }
        }
    }

    @Test fun localLegacyRevisionFencesMigrationAcrossOffOnOfTheSameSensor() {
        val old = WearRoutingRequest.record("watch-a", true, true, first)!!
        val stopped = WearRoutingRequest.record("watch-a", false, true, first)!!
        val current = WearRoutingRequest.record("watch-a", true, true, first)!!
        assertTrue(old.generation < stopped.generation && stopped.generation < current.generation)
        assertNotEquals(old, WearRoutingRequest.currentLegacyIntent("watch-a"))
        assertEquals(current, WearRoutingRequest.currentLegacyIntent("watch-a"))
        assertTrue(WearRoutingRequest.directRequested("watch-a"))
        assertTrue(WearRoutingRequest.enterRequested("watch-a"))
    }

    @Test fun defaultsPersistALocalOffBeforeAnyResetMessageCanBeSent() {
        val assigned = WearRoutingRequest.record("watch-a", true, true, first)!!
        WearRoutingRequest.clear("watch-a")
        val off = WearRoutingRequest.stopLegacyIntent("watch-a")!!
        assertFalse(off.direct)
        assertTrue(off.generation > assigned.generation)
        assertEquals(off, WearRoutingRequest.currentLegacyIntent("watch-a"))
        assertFalse(WearRoutingRequest.directRequested("watch-a"))
        assertFalse(WearRoutingRequest.enterRequested("watch-a"))
        assertEquals(off, WearRoutingRequest.stopLegacyIntent("watch-a"))
        val next = WearRoutingRequest.record("watch-a", true, false, first)!!
        assertTrue(next.generation > off.generation)
    }

}

@Implements(value = Natives::class, callThroughByDefault = false)
class WearProvisioningShadow {
    companion object {
        var active = emptyArray<String>()
        var kind = 0
        var expectedDriverLock: DexGattCallback? = null
        private fun assertDriverLocked() {
            expectedDriverLock?.let { assertTrue("native setup read must hold driver lifetime lock", Thread.holdsLock(it)) }
        }
        @JvmStatic @Implementation fun dexScanPayload(pointer: Long): String {
            assertDriverLocked()
            return "SYNTHETIC TEST SCAN"
        }
        var anchored = true
        @JvmStatic @Implementation fun getSensorStartmsec(pointer: Long): Long {
            assertDriverLocked()
            return 1_700_000_000_000L
        }
        @JvmStatic @Implementation fun getSensorWarmupMinutes(pointer: Long): Int {
            assertDriverLocked()
            return 30
        }
        @JvmStatic @Implementation fun dexPeerAnchor(pointer: Long): LongArray? {
            assertDriverLocked()
            return if (anchored) longArrayOf(1234L, 1L, 1534L, 110L, 0L, 0L) else null
        }
        var nativeDexcomConversion = false
        var nativeDexcomInstalled = false
        var nativeDexcomFinished = false
        val freed = mutableListOf<Long>()
        @JvmStatic @Implementation fun addDexcomScanFromPeer(scan: String, anchor: LongArray): String? =
            if (nativeDexcomConversion) {
                nativeDexcomInstalled = true
                "SYNTHETICDEX"
            } else null
        @JvmStatic @Implementation fun sensorFinishedById(id: String): Boolean =
            id == "SYNTHETICDEX" && nativeDexcomFinished
        @JvmStatic @Implementation fun getSensorUiSnapshot(id: String): LongArray? =
            if (id == "SYNTHETICDEX" && nativeDexcomInstalled) longArrayOf(0x40L, 0, 0, 0, 0, 0, 0)
            else if (active.contains(id)) longArrayOf(2L, 0, 0, 0, 0, 0, 0) else null
        @JvmStatic @Implementation fun getdataptr(id: String): Long =
            if (nativeDexcomConversion && id == "SYNTHETICDEX") 84L else 0L
        @JvmStatic @Implementation fun getLibreVersion(ptr: Long): Int = if (ptr == 84L) 0x40 else 2
        @JvmStatic @Implementation fun sameSensor(first: Long, second: Long): Boolean =
            first == second || (first == 84L && second == 42L) || (first == 42L && second == 84L)
        @JvmStatic @Implementation fun freedataptr(ptr: Long) { if (nativeDexcomConversion) freed.add(ptr) }
        @JvmStatic @Implementation fun getusebluetooth() = nativeDexcomConversion
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun activeSensors() = active
        @JvmStatic @Implementation fun wearNativeSetupKind(id: String): Int =
            if (id == "SYNTHETIC123" || id == "TESTLIBRE2") kind else 0
    }
}
