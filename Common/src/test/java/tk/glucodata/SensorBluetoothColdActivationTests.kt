package tk.glucodata

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import tk.glucodata.drivers.medtrum.MedtrumBleManager
import tk.glucodata.drivers.medtrum.MedtrumPersistence

/** Exercise the real records-only -> start(true) transition used after a route ACK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [ColdActivationNatives::class, ScanRetryOwnershipShadow::class])
class SensorBluetoothColdActivationTests {
    private lateinit var app: Applic
    private lateinit var manager: BluetoothManager
    private var previousApp: Applic? = null
    private var previousBlue: SensorBluetooth? = null
    private var previousAlarms: GlucoseAlarmHandler? = null
    private var previousRoster = emptyList<SuperGattCallback>()
    private var previousKeepRunning = false
    private var previousHardware = emptyList<Pair<java.lang.reflect.Field, Any?>>()
    private val nativeNames = arrayOf("SYNTHDEXCOM", "SYNTHACCUCK", "SYNTHCARESENS")
    private val medtrumId = "493008040"
    private val address = "02:00:00:00:00:42"

    @Before fun init() {
        // The real init path populates static Android service references.
        // Restore them to avoid leaking this sandbox's Bluetooth shadow into
        // tests that use a custom manager shadow.
        previousApp = Applic.app
        previousBlue = SensorBluetooth.blueone
        previousAlarms = SuperGattCallback.glucosealarms
        previousRoster = SensorBluetooth.mygatts()
        previousKeepRunning = keeprunning.started
        keeprunning.started = true
        previousHardware = listOf("mBluetoothManager", "mBluetoothAdapter").map { name ->
            SensorBluetooth::class.java.getDeclaredField(name).let { field ->
                field.isAccessible = true
                val previous = field.get(null)
                field.set(null, null)
                field to previous
            }
        }
        app = RuntimeEnvironment.getApplication() as Applic
        Applic.app = app
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        shadowOf(manager.adapter).setEnabled(true)
        SensorBluetooth.blueone = null
        SensorBluetooth.gattcallbacks.clear()
        ColdActivationNatives.active = emptyArray()
        ColdActivationNatives.useBluetooth = false
        ColdActivationNatives.radioChanges = 0
        ColdActivationNatives.nativeLookups.clear()
        listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request").forEach {
            app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        WearDirectSetup.cancelAll()
        app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean(AutoSensorSwitch.PREF_KEY, false).commit()
        ScanRetryOwnershipShadow.blockedSerials.clear()
        SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
            override fun setLossAlarm() = Unit
            override fun handlealarm() = Unit
            override fun setagealarm(numsec: Long, showtime: Long) = Unit
        }
        MedtrumPersistence.clear(app)
        SensorIdentity.invalidateCaches()
    }

    @After fun finish() {
        SensorBluetooth.destructor()
        WearDirectSetup.cancelAll()
        WearProtocol.resetForTest()
        keeprunning.started = previousKeepRunning
        SensorBluetooth.gattcallbacks.clear()
        MedtrumPersistence.clear(app)
        ScanRetryOwnershipShadow.blockedSerials.clear()
        ColdActivationNatives.active = emptyArray()
        previousHardware.forEach { (field, value) -> field.set(null, value) }
        SensorBluetooth.blueone = previousBlue
        SensorBluetooth.gattcallbacks.addAll(previousRoster)
        SuperGattCallback.glucosealarms = previousAlarms
        Applic.app = previousApp
        SensorIdentity.invalidateCaches()
    }

    private fun receivers(blue: SensorBluetooth): List<BroadcastReceiver?> =
        listOf("mBluetoothAdapterReceiver", "bondStateReceiver", "pairingRequestReceiver").map { name ->
            SensorBluetooth::class.java.getDeclaredField(name).let { field ->
                field.isAccessible = true
                field.get(blue) as? BroadcastReceiver
            }
        }

    private fun storeMedtrum() {
        MedtrumPersistence.setSerialNumber(app, medtrumId.toLong())
        MedtrumPersistence.setSensorId(app, medtrumId)
    }

    private inner class RecordingLink : SuperGattCallback("SYNTHRECEIVER", 0L, 0) {
        var connects = 0
        var bonds = 0
        var pairings = 0
        var startedWithReceivers = false
        var startedWithRequiredReceivers = false
        val started = CountDownLatch(1)
        init { mActiveDeviceAddress = address }
        override fun connectDevice(delayMillis: Long): Boolean {
            connects++
            val blue = SensorBluetooth.blueone
            val registered = blue?.let(::receivers).orEmpty()
            startedWithReceivers = blue?.bluetoothStarted == true && registered.all { it != null }
            startedWithRequiredReceivers = blue?.bluetoothStarted == true && registered.take(2).all { it != null }
            if (startedWithRequiredReceivers) started.countDown()
            return true
        }
        override fun bonded() { bonds++ }
        override fun pairingRequest(): Boolean { pairings++; return false }
    }

    /** Actual records-only native roster and completed per-lane provisioning. */
    private fun preparedReturn(node: String): Pair<SensorBluetooth, RecordingLink> {
        ColdActivationNatives.active = arrayOf(nativeNames.first())
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        ScanRetryOwnershipShadow.blockedSerials.add(nativeNames.first())
        val roster = setOf(nativeNames.first(), link.SerialNumber)
        val intent = WearDirectSet.begin(node, true)!!
        val tickets = roster.map { serial ->
            val pending = WearDirectSetup.begin(node, serial, intent.epoch)!!
            assertTrue(WearDirectSetup.acceptReceipt(node, WearDirectSetup.Receipt(pending.ticket, true)))
            WearDirectSetup.finish(pending)
            pending
        }
        val route = WearDirectSet.commitPreparedAll(node, intent.epoch, tickets, eligible = { roster })!!
        assertTrue(WearDirectSet.acknowledge(node, route))
        assertFalse(holder.bluetoothStarted)
        assertFalse(Natives.getusebluetooth())
        assertTrue(receivers(holder).all { it == null })
        return holder to link
    }

    private fun assertPhoneRearmed(holder: SensorBluetooth, link: RecordingLink, node: String) {
        assertFalse(WearDirectSet.enabled(node)!!)
        assertTrue("actual radio startup must connect through required receivers", link.started.await(5, TimeUnit.SECONDS))
        drainNativeSlot()
        assertTrue(Natives.getusebluetooth())
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertTrue(receivers(holder).take(2).all { it != null })
        assertEquals(1, ColdActivationNatives.radioChanges)
    }

    private fun drainNativeSlot() {
        val barrier = CountDownLatch(1)
        MessageReceiver.runNativeOp("test Direct return barrier") { barrier.countDown() }
        assertTrue(barrier.await(5, TimeUnit.SECONDS))
    }

    @Test fun modernSettingsOffRearmsRecordsOnlyPhoneWithAutoDisabled() {
        assumeFalse(Applic.isWearable)
        val node = "modern-off-cold"
        val (holder, link) = preparedReturn(node)
        // The real settings entry point persists OFF even with unavailable transport.
        WearDirectSet.apply(MessageSender(app), node, false, false, { true }, { null })
        assertPhoneRearmed(holder, link, node)
        // Repeated OFF with a live phone is a no-op; never restart another active lane.
        val existing = receivers(holder)
        WearDirectSet.apply(MessageSender(app), node, false, true, { true }, { null })
        drainNativeSlot()
        assertEquals(existing, receivers(holder))
        assertEquals(1, ColdActivationNatives.radioChanges)
    }

    @Test fun globalAcquisitionAbortRearmsRecordsOnlyPhoneWithAutoDisabled() {
        assumeFalse(Applic.isWearable)
        val node = "modern-abort-cold"
        val (holder, link) = preparedReturn(node)
        val epoch = WearDirectSet.phoneIntent(node)!!.epoch
        ColdActivationNatives.useBluetooth = true // enabled preference alone does not arm a records-only holder
        assertTrue(WearDirectSet.abortGlobal(node, epoch))
        assertPhoneRearmed(holder, link, node)
        assertFalse(WearDirectSet.abortGlobal(node, epoch))
        assertEquals(1, ColdActivationNatives.radioChanges)
    }

    @Test fun companionStopPayloadRearmsUnarmedPhoneButRepeatedOffDoesNotOverrideRadioPreference() {
        assumeFalse(Applic.isWearable)
        val node = "modern-stop-cold"
        val (holder, link) = preparedReturn(node)
        assertNotNull(WearDirectSet.stopPayload(node))
        assertPhoneRearmed(holder, link, node)
        // User deliberately turns the local controller off after the real return.
        ColdActivationNatives.useBluetooth = false
        SensorBluetooth.destructor()
        assertNotNull(WearDirectSet.stopPayload(node))
        drainNativeSlot()
        assertFalse(Natives.getusebluetooth())
        assertEquals(1, ColdActivationNatives.radioChanges)
    }

    @Test fun abortWithAlreadyArmedPhoneDoesNotRestartRadio() {
        assumeFalse(Applic.isWearable)
        val node = "modern-abort-armed"
        val (holder, link) = preparedReturn(node)
        ColdActivationNatives.useBluetooth = true
        SensorBluetooth.start(true)
        assertTrue(link.startedWithRequiredReceivers)
        val existing = receivers(holder)
        assertTrue(WearDirectSet.abortGlobal(node, WearDirectSet.phoneIntent(node)!!.epoch))
        drainNativeSlot()
        assertEquals(existing, receivers(holder))
        assertEquals(0, ColdActivationNatives.radioChanges)
    }

    @Test fun recordsOnlyNativeAndManagedRosterArmsBondingExactlyOnceAtActivation() {
        ColdActivationNatives.active = nativeNames
        storeMedtrum()
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        val roster = SensorBluetooth.mygatts()
        assertEquals(4, roster.size)
        assertTrue(roster.any { it is DexGattCallback })
        assertTrue(roster.any { it is AccuGattCallback })
        assertTrue(roster.any { it is CareSensAirGattCallback })
        assertTrue(roster.any { it is MedtrumBleManager })
        assertFalse(holder.bluetoothStarted)
        assertTrue(receivers(holder).all { it == null })
        assertFalse(SensorBluetooth.scanActiveOrPending())
        assertTrue(roster.none { it.connectScheduled() })

        // Keep real vendor callbacks from dialing in a JVM test; an allowed
        // synthetic callback records that the real radio path is now usable.
        ScanRetryOwnershipShadow.blockedSerials.addAll(nativeNames + medtrumId)
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertEquals(roster + link, SensorBluetooth.mygatts())
        assertEquals(nativeNames.toList(), ColdActivationNatives.nativeLookups)
        assertTrue(link.startedWithReceivers)
        assertEquals(1, link.connects)
        val initialReceivers = receivers(holder)
        assertTrue(initialReceivers.all { it != null })

        // Prove the receivers were actually registered and route both system
        // broadcasts to the callback, rather than only filling the fields.
        val device = manager.adapter.getRemoteDevice(address)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED))
        app.sendOrderedBroadcast(Intent(BluetoothDevice.ACTION_PAIRING_REQUEST)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device), null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, link.bonds)
        assertEquals(1, link.pairings)

        SensorBluetooth.start(true)
        assertEquals(initialReceivers, receivers(holder))
        assertEquals(roster + link, SensorBluetooth.mygatts())
        assertEquals(nativeNames.toList(), ColdActivationNatives.nativeLookups)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, link.bonds)
    }

    @Test
    @Config(application = PairingDeniedTestApplication::class)
    fun optionalPairingReceiverRejectionDoesNotBlockOrdinaryBluetooth() {
        val rejectingApp = app as PairingDeniedTestApplication
        ColdActivationNatives.active = arrayOf(nativeNames.first())
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        val roster = SensorBluetooth.mygatts()
        assertTrue(roster.single() is DexGattCallback)
        assertFalse(holder.bluetoothStarted)
        assertTrue(receivers(holder).all { it == null })
        ScanRetryOwnershipShadow.blockedSerials.add(nativeNames.first())
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        // The real optional registration throws; Android still accepts the
        // ordinary adapter-state and bond-state registrations.
        rejectingApp.rejectPairingRequests = true
        SensorBluetooth.start(true)
        assertEquals(1, rejectingApp.pairingRejections)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertTrue(receivers(holder).take(2).all { it != null })
        assertNull(receivers(holder).last())
        assertEquals(roster + link, SensorBluetooth.mygatts())
        assertEquals(1, link.connects)
        assertTrue(link.startedWithRequiredReceivers)
        assertFalse(link.startedWithReceivers)

        val device = manager.adapter.getRemoteDevice(address)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, link.bonds)
    }

    @Test fun managedOnlyRecordsInitializeAndConnectAfterControllerStarts() {
        storeMedtrum()
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        assertFalse(holder.bluetoothStarted)
        assertFalse(SensorBluetooth.scanActiveOrPending())
        assertTrue(receivers(holder).all { it == null })
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        ScanRetryOwnershipShadow.blockedSerials.add(medtrumId)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertTrue(link.startedWithReceivers)
        assertEquals(1, link.connects)
        assertSame(link, SensorBluetooth.mygatts().first())
        assertEquals(1, SensorBluetooth.mygatts().count { it is MedtrumBleManager })
        assertTrue(ColdActivationNatives.nativeLookups.isEmpty())
    }
}

/** Simulate platforms that deny just the optional PIN interception receiver. */
class PairingDeniedTestApplication : Applic() {
    var rejectPairingRequests = false
    var pairingRejections = 0

    override fun onCreate() {}

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        if (rejectPairingRequests && filter.hasAction(BluetoothDevice.ACTION_PAIRING_REQUEST)) {
            pairingRejections++
            throw SecurityException("synthetic pairing receiver rejection")
        }
        return super.registerReceiver(receiver, filter)
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class ColdActivationNatives {
    companion object {
        var active = emptyArray<String>()
        @Volatile var useBluetooth = false
        @Volatile var radioChanges = 0
        @JvmStatic @Implementation fun getusebluetooth() = useBluetooth
        @JvmStatic @Implementation fun setusebluetooth(on: Boolean) { useBluetooth = on; radioChanges++ }
        val nativeLookups = mutableListOf<String>()
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun activeSensors() = active
        @JvmStatic @Implementation fun getAndroid13() = false
        @JvmStatic @Implementation fun getdataptr(id: String): Long {
            nativeLookups.add(id)
            return (active.indexOf(id) + 1).toLong()
        }
        @JvmStatic @Implementation fun getLibreVersion(pointer: Long): Int = when (pointer) {
            1L -> 0x40
            2L -> 0x20
            3L -> SensorSourceResolver.SENSOR_KIND_CARESENS_AIR
            else -> 2
        }
    }
}
