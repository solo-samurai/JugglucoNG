package tk.glucodata

import android.content.Context
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CopyOnWriteArrayList

/** Exercise production discovery; stop at the real Wear transport send boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [LegacyUpgradeNativeShadow::class, LegacyUpgradeSenderShadow::class])
class WearLegacyUpgradeEntryTests {
    private val watch = "legacy-upgrade-watch"
    private val existing = "SIBI:LEGACYUPGRADE"
    private val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
    private var savedSender: Any? = null

    @Before fun init() {
        assumeFalse(Applic.isWearable)
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearDirectSetup.cancelAll()
        SensorBluetooth.gattcallbacks.clear()
        WearProtocol.resetForTest()
        LegacyUpgradeSenderShadow.sent.clear()
        LegacyUpgradeSenderShadow.netinfo.clear()
        LegacyUpgradeNativeShadow.netinfo.clear()
        LegacyUpgradeNativeShadow.enableNetinfo = false
        // Exact public release preference shape; the upgraded watch may not
        // yet know this sensor (or may have a different current primary).
        Applic.app.getSharedPreferences("wear_routing_request", Context.MODE_PRIVATE).edit()
            .putBoolean("direct.$watch", true).putBoolean("enter.$watch", true).putString("sensor.$watch", existing).commit()
        savedSender = senderField.get(null)
        MessageSender.onCompanionEnabledChanged(true)
        senderField.set(null, MessageSender(Applic.app))
    }

    @After fun finish() {
        if (Applic.isWearable) return
        senderField.set(null, savedSender)
        WearDirectSetup.cancelAll()
        WearProtocol.resetForTest()
    }

    private fun discover(capabilities: ByteArray) {
        WearProtocol.onPeerVersionReport(capabilities, watch)
        val scope = MessageSender.scope.coroutineContext[Job]!!
        val before = scope.children.toSet()
        WearRoutingRequest.onPeerAvailable(watch, reconnected = true)
        runBlocking { withTimeout(5_000) { scope.children.filterNot { it in before }.toList().joinAll() } }
    }

    @Test fun upgradeDoesNotSendUnscopedOnWhileFullSetupIsUnavailable() {
        val legacy = WearRoutingRequest.currentLegacyIntent(watch)!!
        discover(WearProtocol.handshake())
        assertTrue("Legacy ON/modern route is not safe before setup", LegacyUpgradeSenderShadow.sent.isEmpty())
        assertNull(WearDirectSet.phoneIntent(watch))
        assertEquals(legacy, WearRoutingRequest.currentLegacyIntent(watch))
        assertEquals(setOf(existing), WearRoutingRequest.effectiveAssignedSensors(watch))
        assertTrue(WearRoutingRequest.enterRequested(watch))
    }

    @Test fun legacyDialogClosePreservesAcknowledgedDirectDespiteNativeCompanionFlags() {
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), watch)
        val modern = WearDirectSet.begin(watch, true)!!
        val roster = setOf(existing, "ICAN:LEGACYUPGRADESECOND")
        val prepared = roster.map { serial ->
            WearDirectSetup.begin(watch, serial, modern.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(watch, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
        }
        val route = WearDirectSet.commitPreparedAll(watch, modern.epoch, prepared, eligible = { roster })!!
        assertTrue(WearDirectSet.acknowledge(watch, route))
        val before = WearDirectSet.phoneIntent(watch)
        val node = object : com.google.android.gms.wearable.Node {
            override fun getId() = watch
            override fun getDisplayName() = "Watch"
            override fun isNearby() = true
        }
        val direct = Array(2) { android.widget.RadioButton(Applic.app) }
        val amounts = Array(2) { android.widget.RadioButton(Applic.app) }
        Backup.setradio(direct)
        Backup.setradio(amounts)
        assertEquals(0, Natives.directsensorwatch(watch)) // Native companion mode, not Direct.
        Wearos.remake(direct, amounts, node)
        assertTrue(direct[1].isEnabled)
        assertTrue(direct[1].isChecked)
        assertFalse(direct[0].isChecked)
        assertTrue(amounts[1].isChecked)
        var initialDirect = direct[1].isChecked
        var initialAmounts = amounts[1].isChecked
        val scope = MessageSender.scope.coroutineContext[Job]!!
        fun close() {
            val children = scope.children.toSet()
            Wearos.applySettingsOnClose(node, direct[1].isChecked, amounts[1].isChecked, initialDirect, initialAmounts)
            runBlocking { withTimeout(5_000) { scope.children.filterNot { it in children }.toList().joinAll() } }
        }
        close()
        // The unchanged Close must leave the exact entire acknowledged route
        // alone (not just persist ON again or renew the setup generation).
        assertEquals(before, WearDirectSet.phoneIntent(watch))
        assertEquals(roster, WearDirectSet.effectiveAssigned(watch))
        assertTrue(LegacyUpgradeSenderShadow.sent.isEmpty())

        LegacyUpgradeNativeShadow.enableNetinfo = true
        amounts[0].isChecked = true
        close()
        assertFalse(WearRoutingRequest.enterRequested(watch))
        assertEquals(before, WearDirectSet.phoneIntent(watch))
        assertEquals(roster, WearDirectSet.effectiveAssigned(watch))
        assertEquals(listOf(-1 to -1), LegacyUpgradeNativeShadow.netinfo.toList())
        assertArrayEquals(byteArrayOf(-1), LegacyUpgradeSenderShadow.netinfo.single())

        // Reopening now reflects the changed amounts preference. An intentional
        // Phone selection still executes the real OFF transaction.
        Wearos.remake(direct, amounts, node)
        initialDirect = direct[1].isChecked
        initialAmounts = amounts[1].isChecked
        direct[0].isChecked = true
        close()
        assertFalse(WearDirectSet.enabled(watch)!!)
        assertTrue(WearDirectSet.effectiveAssigned(watch).orEmpty().isEmpty())
        assertFalse(WearRoutingRequest.enterRequested(watch))
        assertEquals(0, WearRoutingRequest.legacyDialogDirectMode(watch, 1)) // Modern OFF wins too.
    }

    @Test fun legacyDialogAmountsOnlyDoesNotCancelAnInFlightModernSetup() {
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), watch)
        val intent = WearDirectSet.begin(watch, true)!!
        val setup = WearDirectSetup.begin(watch, existing, intent.epoch)!!
        val node = object : com.google.android.gms.wearable.Node {
            override fun getId() = watch
            override fun getDisplayName() = "Watch"
            override fun isNearby() = true
        }
        val direct = Array(2) { android.widget.RadioButton(Applic.app) }
        val amounts = Array(2) { android.widget.RadioButton(Applic.app) }
        Backup.setradio(direct)
        Backup.setradio(amounts)
        Wearos.remake(direct, amounts, node)
        assertTrue(direct[1].isChecked)
        assertTrue(amounts[1].isChecked)
        LegacyUpgradeNativeShadow.enableNetinfo = true
        val scope = MessageSender.scope.coroutineContext[Job]!!
        val children = scope.children.toSet()
        amounts[0].isChecked = true
        Wearos.applySettingsOnClose(node, direct[1].isChecked, amounts[1].isChecked, true, true)
        runBlocking { withTimeout(5_000) { scope.children.filterNot { it in children }.toList().joinAll() } }
        assertFalse(WearRoutingRequest.enterRequested(watch))
        assertEquals(intent, WearDirectSet.phoneIntent(watch))
        assertTrue(WearDirectSetup.current(setup))
        assertTrue(WearDirectSetup.acceptReceipt(watch, WearDirectSetup.Receipt(setup.ticket, true)))
        assertEquals(listOf(-1 to -1), LegacyUpgradeNativeShadow.netinfo.toList())
        assertArrayEquals(byteArrayOf(-1), LegacyUpgradeSenderShadow.netinfo.single())
        WearDirectSetup.finish(setup)
    }

    @Test fun legacyDialogRetainsUnknownSetupAndTheReleasedIntentFallback() {
        val unknown = "unconfigured-watch"
        assertNull(WearRoutingRequest.modernDirectRequested(unknown))
        assertEquals(-1, WearRoutingRequest.legacyDialogDirectMode(unknown, -1))
        assertEquals(1, WearRoutingRequest.legacyDialogDirectMode(unknown, 1))
        assertEquals(0, WearRoutingRequest.legacyDialogDirectMode(unknown, 0))
        assertEquals(1, WearRoutingRequest.legacyDialogDirectMode(watch, 0)) // known legacy request
        assertEquals(-1, WearRoutingRequest.legacyDialogDirectMode(watch, -1)) // stale/unconfigured native host
    }

    @Test fun queuedLegacyOnCannotLeaveAfterModernCapabilityReport() {
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), watch)
        val sender = MessageSender.getMessageSender()!!
        val legacy = WearRoutingRequest.currentLegacyIntent(watch)!!
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), watch)
        assertFalse(sender.sendLegacyDirectRoute(watch, legacy.direct))
        assertTrue(LegacyUpgradeSenderShadow.sent.isEmpty())
        // The narrow ON guard must not block a legacy safety OFF.
        assertTrue(sender.sendLegacyDirectRoute(watch, false))
        assertArrayEquals(byteArrayOf(0), LegacyUpgradeSenderShadow.sent.single())
        assertEquals(legacy, WearRoutingRequest.currentLegacyIntent(watch))
    }

    @Test fun releasedPeerStillReceivesExistingSingleByteOn() {
        val legacy = WearRoutingRequest.currentLegacyIntent(watch)!!
        discover("v:1".toByteArray())
        assertArrayEquals(byteArrayOf(1), LegacyUpgradeSenderShadow.sent.single())
        assertEquals(legacy, WearRoutingRequest.currentLegacyIntent(watch))
    }
}

@Implements(value = MessageSender::class, callThroughByDefault = true)
class LegacyUpgradeSenderShadow {
    companion object {
        val sent = CopyOnWriteArrayList<ByteArray>()
        val netinfo = CopyOnWriteArrayList<ByteArray>()
    }
    @Implementation fun sendnetinfo(node: String, data: ByteArray) {
        netinfo.add(data.copyOf())
    }
    @Implementation fun nameSendMessageResult(node: String, path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
        if (path == WearMessagePath.BLUETOOTH) sent.add(data.copyOf())
        return true
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class LegacyUpgradeNativeShadow {
    companion object {
        @Volatile var enableNetinfo = false
        val netinfo = CopyOnWriteArrayList<Pair<Int, Int>>()
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun getmynetinfo(
            node: String, create: Boolean, watchHasSensor: Int, galaxy: Boolean, enter: Int,
        ): ByteArray? {
            if (!enableNetinfo) return null
            netinfo.add(watchHasSensor to enter)
            return byteArrayOf(enter.toByte())
        }
    }
}
