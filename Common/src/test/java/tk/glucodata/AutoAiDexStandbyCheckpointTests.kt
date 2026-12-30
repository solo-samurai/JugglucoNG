package tk.glucodata

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Actual Auto envelope and receiver, with synthetic native preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
class AutoAiDexStandbyCheckpointTests {
    @get:Rule val testName = TestName()
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16).uppercase()
    private val sensor get() = "X-TESTAUTOAIDEX$suffix"
    // Distinct tail too: native managed aliases can use trailing serial characters.
    private val unrelated get() = "X-OTHERTESTAIDEX" + (testName.methodName.hashCode() xor 0x5a5a5a5a).toUInt().toString(16).uppercase()
    private val setupKey get() = "testSetup_$sensor"
    private val pairKey get() = "pairKey_v1_" + sensor.removePrefix("X-")
    private val prefixes = listOf("historyRawNextIndex_", "historyBriefNextIndex_", "historyFallbackIndex_", "historyFallbackGlucose_")
    private val keys get() = prefixes.map { it + sensor }
    private val source = listOf(50, 40, 40, 110)
    private val advanced = listOf(150, 140, 140, 120)
    private val prefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", 0)
    private val native get() = Applic.app.getSharedPreferences("AiDexNativePrefs", 0)
    private val vault get() = Applic.app.getSharedPreferences("AiDexPairKeysPrimary", 0)
    private var oldHolder: SensorBluetooth? = null
    private var oldBoundary = -1L
    private var ownedKeys = emptyList<String>()
    private fun runtimeField(name: String): Any = SensorOwnershipRuntime::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(SensorOwnershipRuntime)
    private val adapterBoundary get() = runtimeField("adapterProofAfterElapsed") as AtomicLong
    private fun drainOwnership() = (runtimeField("executor") as ScheduledExecutorService)
        .submit {}.get(5, TimeUnit.SECONDS)

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        drainOwnership()
        oldBoundary = adapterBoundary.get()
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.blueone = null
        SensorBluetooth.gattcallbacks.clear()
        prefs.edit().clear().putStringSet("aidex_sensors", setOf("$sensor|AA:BB:CC:DD:EE:FF", "$unrelated|AA:BB:CC:DD:EE:00")).commit()
        native.edit().clear().putString(setupKey, "synthetic-setup").commit()
        vault.edit().clear().putString(pairKey, "synthetic-pair-token").commit()
        checkpoint(source)
        NativeHistoryNames.fullNames.clear()
        ManagedCurrentSensor.invalidate()
        SensorIdentity.invalidateCaches()
        ownedKeys = listOf(sensor, unrelated).map { (SensorIdentity.canonicalSensorId(it) ?: it).lowercase() }
        radioRestart()
    }

    @After fun finish() {
        try {
            drainOwnership()
            // Remove only receipts from this synthetic fixture. Robolectric can
            // retain the runtime across tests while resetting elapsedRealtime.
            for (field in listOf("localReadingSeenAt", "localReadings")) {
                val receipts = runtimeField(field) as MutableMap<*, *>
                receipts.keys.removeAll(ownedKeys.toSet())
            }
            (runtimeField("establishedLanes") as MutableSet<*>).removeAll(ownedKeys.toSet())
        } finally {
            adapterBoundary.set(oldBoundary)
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            native.edit().clear().commit()
            vault.edit().clear().commit()
            NativeHistoryNames.fullNames.clear()
            ManagedCurrentSensor.invalidate()
            SensorIdentity.invalidateCaches()
        }
    }

    private fun radioRestart() {
        SensorOwnershipRuntime.onBluetoothAdapterStateChanged(false)
        SensorOwnershipRuntime.onBluetoothAdapterStateChanged(true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    }
    private fun checkpoint(values: List<Int>) {
        native.edit().apply { keys.zip(values).forEach { (key, value) -> putInt(key, value) } }.commit()
    }
    private fun readCheckpoint() = keys.map { native.getInt(it, -1) }
    private fun wire(modern: Boolean = true, refresh: Boolean = false) =
        AutoSensorSwitch.primarySetupPayload(Applic.app, sensor, refresh, modern)!!
    private fun entries(payload: ByteArray): Map<String, Any> {
        val array = JSONObject(payload.decodeToString()).getJSONArray("entries")
        return (0 until array.length()).associate { array.getJSONObject(it).let { e -> e.getString("key") to e.get("value") } }
    }
    private fun driver(id: String = sensor) = object : SuperGattCallback(id, 0L, 0) {
        override fun getReadingIntervalMinutes() = 1
    }.also { callback ->
        SensorBluetooth.gattcallbacks.add(callback)
        // Deliberately use the real connection callback, not a stored timestamp.
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        SuperGattCallback::class.java.getDeclaredField("mBluetoothGatt").apply { isAccessible = true }.set(callback, gatt)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
    }
    private fun accept(id: String = sensor) = SensorOwnershipRuntime.noteLocalReading(id, System.currentTimeMillis())
    private fun assertSetupWithoutCheckpoint(payload: ByteArray) {
        val fields = entries(payload)
        assertEquals("synthetic-setup", fields[setupKey])
        assertEquals("synthetic-pair-token", fields[pairKey])
        assertTrue("aidex_sensors" in fields)
        assertTrue(keys.none(fields::containsKey))
    }
    private fun receiver(values: List<Int>) {
        SensorBluetooth.gattcallbacks.clear()
        checkpoint(values)
        native.edit().putString(setupKey, "local-setup").commit()
    }

    @Test fun coldGattOnlyFreshAndLostReceiptAllSendSetupWithoutProgress() {
        assertSetupWithoutCheckpoint(wire())
        driver(unrelated)
        accept(unrelated)
        assertSetupWithoutCheckpoint(wire())
        driver()
        assertTrue(SensorOwnershipRuntime.readsLocally(sensor))
        assertSetupWithoutCheckpoint(wire())
        accept()
        assertTrue(SensorOwnershipRuntime.hasFreshLocalReadingProof(sensor))
        for (modern in listOf(true, false)) for (refresh in listOf(true, false)) {
            assertSetupWithoutCheckpoint(wire(modern, refresh))
        }
        radioRestart()
        assertFalse(SensorOwnershipRuntime.hasFreshLocalReadingProof(sensor))
        assertSetupWithoutCheckpoint(wire())
    }

    @Test fun autoSetupKeepsExistingReceiverProgressIncludingIntentionalReset() {
        for (refresh in listOf(true, false)) {
            checkpoint(source)
            native.edit().putString(setupKey, "synthetic-setup").commit()
            val payload = wire(refresh = refresh)
            for (existing in listOf(advanced, listOf(0, 0, 0, 0))) {
                receiver(existing)
                assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, payload))
                assertEquals(existing, readCheckpoint())
                assertEquals("synthetic-setup", native.getString(setupKey, null))
            }
        }
    }

    @Test fun oldStandbyAndLegacyRefreshCannotOverwriteLocalProgress() {
        fun oldWire(version: Int, refresh: Boolean) = JSONObject(
            ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor, refresh).decodeToString())
            .put("version", version).toString().toByteArray()
        val partial = JSONObject(oldWire(2, true).decodeToString()).apply {
            val entries = getJSONArray("entries")
            val index = (0 until entries.length()).first { entries.getJSONObject(it).getString("key") == keys.last() }
            entries.remove(index)
        }.toString().toByteArray()
        val oldPayloads = listOf(oldWire(2, false), oldWire(2, true), oldWire(1, true), partial)
        for (payload in oldPayloads) {
            assertEquals(source[0], entries(payload)[keys[0]])
            receiver(advanced)
            assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, payload))
            assertEquals(advanced, readCheckpoint())
            assertEquals("synthetic-setup", native.getString(setupKey, null))
        }
    }

    @Test fun pristineReceiverGetsSetupWithoutSkippingMissingHistoryEvenFromOldPeer() {
        val old = JSONObject(ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor).decodeToString())
            .put("version", 2).toString().toByteArray()
        val payload = wire()
        for (initial in listOf(old, payload)) {
            native.edit().clear().commit()
            prefs.edit().clear().commit()
            SensorIdentity.invalidateCaches()
            assertTrue(ManagedSensorHandoff.applyIncoming(Applic.app, initial))
            assertEquals(List(4) { -1 }, readCheckpoint())
            assertEquals("synthetic-setup", native.getString(setupKey, null))
        }
    }

    @Test fun scopedDirectKeepsExistingTransferAndUnrelatedLaneIsNotExported() {
        native.edit().putString("testSetup_$unrelated", "unrelated-setup")
            .putInt(prefixes[0] + unrelated, 777).commit()
        assertSetupWithoutCheckpoint(wire())
        assertFalse(entries(wire()).containsKey("testSetup_$unrelated"))
        val explicit = ManagedSensorHandoff.forSelectedSensor(Applic.app, sensor)
        assertEquals(source, keys.map { entries(explicit)[it] })
        assertFalse(entries(explicit).containsKey(prefixes[0] + unrelated))
        receiver(advanced)
        assertTrue(ManagedSensorHandoff.applyIncomingForDirect(Applic.app, explicit, sensor))
        assertEquals(source, readCheckpoint())
        assertEquals(777, native.getInt(prefixes[0] + unrelated, -1))
    }
}
