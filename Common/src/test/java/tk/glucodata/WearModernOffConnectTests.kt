package tk.glucodata

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothDevice

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, WearModernOffConnectTests.DeviceStub::class])
class WearModernOffConnectTests {
    private val first = "SIBI:SYNTHADMISSION"
    private val second = "ICAN:SYNTHADMISSION"
    private val drivers = mutableListOf<SuperGattCallback>()
    private var previousBlue: SensorBluetooth? = null
    private var previousRoster = emptyList<SuperGattCallback>()
    private val setupPrefs get() = Applic.app.getSharedPreferences("wear_direct_setup", Context.MODE_PRIVATE)
    private val legacyPrefs get() = Applic.app.getSharedPreferences("wear_sensor_claim", Context.MODE_PRIVATE)
    private val prefs get() = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
    private val autoPrefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    @Implements(BluetoothDevice::class)
    class DeviceStub : ShadowBluetoothDevice() {
        @Implementation public override fun connectGatt(context: Context, autoConnect: Boolean,
            callback: BluetoothGattCallback, transport: Int): BluetoothGatt {
            attempts++
            return Shadow.newInstanceOf(BluetoothGatt::class.java)
        }
        companion object { var attempts = 0 }
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        prefs.edit().clear().commit()
        setupPrefs.edit().clear().commit()
        legacyPrefs.edit().clear().commit()
        previousRoster = SensorBluetooth.mygatts().toList()
        SensorBluetooth.gattcallbacks.clear()
        auto(false)
        previousBlue = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth()
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        DeviceStub.attempts = 0
    }

    @After fun finish() {
        drivers.forEach { it.setPause(true); it.close() }
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.gattcallbacks.addAll(previousRoster)
        prefs.edit().clear().commit()
        setupPrefs.edit().clear().commit()
        legacyPrefs.edit().clear().commit()
        autoPrefs.edit().remove(AutoSensorSwitch.PREF_KEY).remove("icanhealth_sensors").remove("anytime_sensors").commit()
        SensorIdentity.invalidateCaches()
        SensorBluetooth.blueone = previousBlue
    }

    private class Driver(serial: String) : SuperGattCallback(serial, 1L, 0) {
        init {
            mActiveDeviceAddress = "02:00:00:00:00:42"
            mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mActiveDeviceAddress)
        }
    }
    private fun driver(serial: String) = Driver(serial).also(drivers::add)

    private fun auto(enabled: Boolean) {
        autoPrefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, enabled).commit()
    }

    // Persist exactly the route frame's stored form, before the asynchronous
    // ownership executor sees the newly arrived/just-restored callback roster.
    private fun persist(route: WearDirectSet.Snapshot) {
        val encoded = WearDirectSet.encode(route)
        prefs.edit().putString("watch.node", "phone")
            .putString("watch.snapshot", encoded.copyOfRange(1, encoded.size).toString(Charsets.UTF_8))
            .remove("watch.active").commit()
    }

    @Test fun persistedOffCannotScheduleLateCallbackBeforeReleaseMapCatchesUp() {
        persist(WearDirectSet.Snapshot(17, false, emptyMap()))
        val late = driver(first)
        assertFalse(SensorOwnershipRuntime.hasStoodDown(first)) // no process-local release yet
        assertEquals(!Applic.isWearable, late.connectDevice(60_000L))
        assertEquals(0, DeviceStub.attempts)
    }

    @Test fun queuedConnectStillChecksPersistedOffAtGattAdmission() {
        assumeTrue(Applic.isWearable)
        val route = WearDirectSet.Snapshot(17, true, mapOf(first to 17L))
        persist(route)
        assertTrue(WearDirectSet.activateWatch("phone", route))
        val callback = driver(first)
        // This is the actual runnable connectDevice queues on Applic.scheduler.
        val queued = SuperGattCallback::class.java.getDeclaredMethod("getConnectDevice")
            .apply { isAccessible = true }.invoke(callback) as Runnable
        persist(WearDirectSet.Snapshot(18, false, emptyMap()))
        assertFalse(SensorOwnershipRuntime.hasStoodDown(first))
        queued.run()
        assertEquals(0, DeviceStub.attempts)
    }

    @Test fun activeDirectExactLaneAndAutoAndLegacyKeepTheirExistingAdmission() {
        assumeTrue(Applic.isWearable)
        val selected = driver(first)
        val unassigned = driver(second)
        // Legacy standalone still has no authoritative modern route.
        assertTrue(selected.connectDevice(60_000L))
        selected.setPause(true); selected.setPause(false)
        val route = WearDirectSet.Snapshot(17, true, mapOf(first to 17L))
        persist(route)
        assertFalse(selected.connectDevice(60_000L)) // delivered ACK required
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertTrue(selected.connectDevice(60_000L))
        assertFalse(unassigned.connectDevice(60_000L))
        selected.setPause(true); selected.setPause(false)
        auto(true)
        assertTrue(unassigned.connectDevice(60_000L))
        unassigned.setPause(true); unassigned.setPause(false)
        persist(WearDirectSet.Snapshot(18, false, emptyMap()))
        assertTrue(selected.connectDevice(60_000L)) // Auto remains an independent permission
        assertTrue(unassigned.connectDevice(60_000L))
    }

    @Test fun firstDirectSetupMaterializesEveryManagedLaneWithoutDialingBeforeRoute() {
        assumeTrue(Applic.isWearable)
        val ids = listOf("0123456789ABCDEF", "FEDCBA9876543210")
        autoPrefs.edit().putStringSet("icanhealth_sensors", ids.mapIndexed { i, id ->
            "$id|02:00:00:00:00:4${i + 2}|Demo"
        }.toSet()).commit()
        SensorIdentity.invalidateCaches()
        val payloads = ids.map { ManagedSensorHandoff.forSelectedSensor(Applic.app, it) }
        // Receiver has a running radio, but neither a setup nor a route nor an ownership report.
        autoPrefs.edit().remove("icanhealth_sensors").commit()
        SensorIdentity.invalidateCaches()
        SensorBluetooth.blueone!!.bluetoothStarted = true
        val pending = SuperGattCallback::class.java.getDeclaredField("connectPending").apply { isAccessible = true }
        val gatt = SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }
        fun noDial(callback: SuperGattCallback) = synchronized(callback) {
            assertFalse("setup queued a connection", pending.getBoolean(callback))
            assertNull("setup opened a GATT", gatt.get(callback))
        }
        ids.forEachIndexed { index, id ->
            val ticket = WearDirectSetup.Ticket(120L + index, id)
            val wire = WearDirectSetup.requestPayload(payloads[index], ticket)
            assertEquals(true, WearDirectSetup.applyReceived(Applic.app, "phone", wire, ticket) {
                ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, id)
            }?.applied)
            val callback = SensorBluetooth.mygatts().single { SensorIdentity.matches(it.SerialNumber, id) }
            drivers += callback
            noDial(callback)
        }
        assertNull(WearDirectSet.watchSnapshot())
        assertEquals(0, DeviceStub.attempts)
        val prepared = SensorBluetooth.mygatts().toList()
        prepared.forEach {
            assertFalse(SensorOwnershipRuntime.hasStoodDown(it.SerialNumber)) // no release executor ran
            assertFalse(it.connectDevice(60_000L)) // second receipt must not forget the first lane
            it.setPause(true); it.close(); drivers.remove(it)
        }
        // Process/roster recreation with the same persisted setup but no route.
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.ensurePersistedManagedCallbacks()
        drivers += SensorBluetooth.mygatts()
        assertEquals(2, SensorBluetooth.mygatts().size)
        SensorBluetooth.mygatts().forEach(::noDial)
        val lane = SensorBluetooth.mygatts().single { SensorIdentity.matches(it.SerialNumber, ids.first()) }
        val sibling = SensorBluetooth.mygatts().single { SensorIdentity.matches(it.SerialNumber, ids.last()) }
        assertTrue(driver(first).connectDevice(60_000L)) // unrelated standalone lane
        auto(true)
        assertTrue(sibling.connectDevice(60_000L))
        sibling.setPause(true); sibling.setPause(false)
        auto(false)
        // The released single-lane format still permits an explicitly requested legacy lane.
        legacyPrefs.edit().putBoolean("direct_requested", true).putString("target_sensor", ids.first()).commit()
        assertTrue(lane.connectDevice(60_000L))
        assertFalse(sibling.connectDevice(60_000L))
        lane.setPause(true); lane.setPause(false)
        legacyPrefs.edit().clear().commit()
        val route = WearDirectSet.Snapshot(17, true, ids.associateWith { 17L })
        persist(route)
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertTrue(lane.connectDevice(60_000L))
        assertTrue(sibling.connectDevice(60_000L))
    }

    @Test fun receivedSetupDoesNotMarkPreExistingStandaloneOrNonImportedRecord() {
        assumeTrue(Applic.isWearable)
        val local = "0102030405060708"
        autoPrefs.edit().putStringSet("icanhealth_sensors", setOf("$local|02:00:00:00:00:42|Local")).commit()
        SensorIdentity.invalidateCaches()
        val payload = ManagedSensorHandoff.forSelectedSensor(Applic.app, local)
        // The receiver already has its own persistent configuration. A refresh
        // must not turn it into a phone-provisioned standby lane.
        assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, payload, local))
        drivers += SensorBluetooth.mygatts()
        assertFalse(WearDirectSetup.isPreparedLane(local))
        assertTrue(SensorBluetooth.mygatts().single { SensorIdentity.matches(it.SerialNumber, local) }.connectDevice(60_000L))

        val missing = "1213141516171819"
        val entry = org.json.JSONObject().put("prefs", "tk.glucodata_preferences")
            .put("key", "icanhealth_test_$missing").put("type", "int").put("value", 1)
        val incomplete = org.json.JSONObject().put("version", 1).put("takeover", true)
            .put("managedSensorId", missing).put("entries", org.json.JSONArray().put(entry)).toString().toByteArray()
        assertFalse(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, incomplete, missing))
        assertFalse(WearDirectSetup.isPreparedLane(missing)) // nothing was imported
        assertTrue(driver(missing).connectDevice(60_000L))
    }

    @Test fun ambiguousRemovalRetainsPreparedLaneUntilRecordActuallyRemoved() {
        assumeTrue(Applic.isWearable)
        val id = "0123456789ABCDEF"
        val registry = tk.glucodata.drivers.ManagedSensorIdentityRegistry
        autoPrefs.edit().putStringSet("icanhealth_sensors", setOf("$id|02:00:00:00:00:42|iCan"))
            .putStringSet("anytime_sensors", setOf("$id|02:00:00:00:00:43|Anytime")).commit()
        SensorIdentity.invalidateCaches()
        assertEquals(2, registry.all.count { id in it.persistedSensorIds(Applic.app) })
        assertTrue(WearDirectSetup.rememberPreparedLane(Applic.app, id))
        val callback = driver(id)
        assertFalse(callback.connectDevice(60_000L))

        registry.removePersistedSensor(Applic.app, id)
        assertEquals(2, registry.all.count { id in it.persistedSensorIds(Applic.app) })
        assertTrue("refused removal must retain standby provenance", WearDirectSetup.isPreparedLane(id))
        assertFalse(callback.connectDevice(60_000L))

        // Once the conflicting record is gone, removing the sole remaining
        // record should allow a future, independently paired standalone lane.
        autoPrefs.edit().remove("anytime_sensors").commit()
        SensorIdentity.invalidateCaches()
        registry.removePersistedSensor(Applic.app, id)
        assertNull(registry.resolvePersistedFamily(id))
        assertFalse(WearDirectSetup.isPreparedLane(id))
        assertTrue(callback.connectDevice(60_000L))
    }
}
