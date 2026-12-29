package tk.glucodata

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Actual protocol and accepted-reading entrypoints with only the Wear send stubbed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [WearProvisioningShadow::class, AutoProvisionSenderShadow::class])
class AutoSensorSwitchProvisionEntryTests {
    private val watch = "auto-provision-watch"
    private val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
    private val executor get() = AutoSensorSwitch::class.java.getDeclaredField("provisionExecutor")
        .apply { isAccessible = true }.get(AutoSensorSwitch) as ExecutorService
    private val prefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", 0)
    private val cache get() = Applic.app.getSharedPreferences("wear_auto_switch_provisioned", 0)
    private var savedSender: Any? = null
    private var savedHolder: SensorBluetooth? = null

    @Before fun init() {
        assumeFalse(Applic.isWearable)
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        prefs.edit().clear().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        cache.edit().clear().commit()
        savedHolder = SensorBluetooth.blueone
        SensorBluetooth.blueone = null
        SensorBluetooth.gattcallbacks.clear()
        SensorIdentity.invalidateCaches()
        ManagedCurrentSensor.invalidate()
        WearProtocol.resetForTest()
        WearProvisioningShadow.active = emptyArray()
        AutoProvisionSenderShadow.sent.clear()
        AutoProvisionSenderShadow.succeeds = false
        savedSender = senderField.get(null)
        MessageSender.onCompanionEnabledChanged(true)
        senderField.set(null, MessageSender(Applic.app).apply {
            nodes = setOf(object : Node {
                override fun getId() = watch
                override fun getDisplayName() = watch
                override fun isNearby() = true
            })
        })
    }

    @After fun finish() {
        if (Applic.isWearable) return
        drain()
        senderField.set(null, savedSender)
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = savedHolder
        WearProvisioningShadow.expectedDriverLock = null
        WearProvisioningShadow.anchored = true
        WearProvisioningShadow.active = emptyArray()
        WearProtocol.resetForTest()
        SensorIdentity.invalidateCaches()
        ManagedCurrentSensor.invalidate()
    }

    private fun drain() { executor.submit {}.get(10, TimeUnit.SECONDS) }
    private fun reply() = MessageReceiver().onMessageReceived(object : MessageEvent {
        override fun getRequestId() = 1
        override fun getPath() = WearMessagePath.PROTOCOL.wire
        override fun getData() = WearProtocol.handshake()
        override fun getSourceNodeId() = watch
    })

    @Test fun deferredPrimarySetupRetriesOnProtocolReplyAndOnlyCachesSuccessfulSend() {
        val sensor = "SIBI:AUTOREADYTEST"
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf("$sensor||Test|eu|TEST||")).commit()
        WearProvisioningShadow.active = arrayOf(sensor)
        ManagedCurrentSensor.set(sensor)
        AutoSensorSwitch.provisionIfNeeded(watch)
        drain()
        assertTrue(AutoProvisionSenderShadow.sent.isEmpty())
        assertFalse(cache.contains(watch))
        reply(); drain()
        assertEquals(1, AutoProvisionSenderShadow.sent.size)
        assertEquals(2, JSONObject(AutoProvisionSenderShadow.sent.single().decodeToString()).getInt("version"))
        assertFalse(cache.contains(watch)) // a failed send is not a cache entry
        AutoProvisionSenderShadow.succeeds = true
        reply(); drain()
        assertEquals(sensor, cache.getString(watch, null))
        reply(); drain()
        assertEquals(2, AutoProvisionSenderShadow.sent.size) // no provision/handshake loop
    }

    @Test fun firstAcceptedDexcomAnchorProvisionsWithoutReconnectAndLaterReadingsDoNotResend() {
        val sensor = "DEXCOMAUTOREADY"
        val callback = object : DexGattCallback(sensor, 42L) {
            fun accepted(sample: Long) = markLocalReadingAccepted(sample)
        }
        SensorBluetooth.gattcallbacks.add(callback)
        WearProvisioningShadow.active = arrayOf(sensor)
        WearProvisioningShadow.expectedDriverLock = callback
        WearProvisioningShadow.anchored = false
        AutoProvisionSenderShadow.succeeds = true
        reply(); drain()
        assertTrue(AutoProvisionSenderShadow.sent.isEmpty())
        assertFalse(cache.contains(watch))

        assertNull(AutoSensorSwitch.primarySetupPayload(Applic.app, sensor, refresh = false, modern = true))
        // The native receiver has stored its first genuine slot before the
        // accepted live callback, as DexGattCallback.getdata does.
        WearProvisioningShadow.anchored = true
        val now = System.currentTimeMillis()
        callback.accepted(now)
        // Dexcom's per-reading receipt remains authoritative when its short
        // connection has already closed.
        assertTrue(SensorOwnershipRuntime.readsLocally(sensor))
        drain()
        assertEquals(1, AutoProvisionSenderShadow.sent.size)
        assertEquals(sensor, DexcomWatchSetup.incomingSerial(JSONObject(AutoProvisionSenderShadow.sent.single().decodeToString())))
        assertEquals(sensor, cache.getString(watch, null))
        callback.accepted(now + 1L)
        drain()
        assertEquals(1, AutoProvisionSenderShadow.sent.size)
    }
}

@Implements(value = MessageSender::class, callThroughByDefault = true)
class AutoProvisionSenderShadow {
    companion object {
        val sent = mutableListOf<ByteArray>()
        var succeeds = false
    }
    @Implementation fun sendSensorHandoff(node: String, data: ByteArray, timeoutSeconds: Long): Boolean {
        sent += data
        return succeeds
    }
}
