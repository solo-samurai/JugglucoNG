package tk.glucodata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.alerts.AlertDeliveryMode
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.WearAlertDelivery
import tk.glucodata.alerts.WearAlertDeliveryPreferences

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearAlertConfigSyncTests.TestApplication::class,
    shadows = [WearAlertConfigSyncTests.NativeAlarmSink::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WearAlertDeliverySyncTests {

    private var savedUnit = 0

    @Before
    fun setup() {
        val app = ApplicationProvider.getApplicationContext<WearAlertConfigSyncTests.TestApplication>()
        Applic.app = app
        savedUnit = Applic.unit
        Applic.unit = 1
        Log.doLog = false
        WearAlertConfigSyncTests.NativeAlarmSink.reset()
        app.getSharedPreferences("tk.glucodata.alerts", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("wear_alert_config_sync", Context.MODE_PRIVATE).edit().clear().commit()
        resetAlertRepositoryFlags()
    }

    @After
    fun tearDown() {
        Applic.unit = savedUnit
        Applic.app.getSharedPreferences("tk.glucodata.alerts", Context.MODE_PRIVATE).edit().clear().commit()
        Applic.app.getSharedPreferences("wear_alert_config_sync", Context.MODE_PRIVATE).edit().clear().commit()
        resetAlertRepositoryFlags()
    }

    @Test
    fun disabledIndependentModeMirrorsPhoneSoundAndVibrationVerbatim() {
        val phoneLow = AlertRepository.loadConfig(AlertType.LOW).copy(
            enabled = true,
            threshold = 3.9f,
            soundEnabled = false,
            vibrationEnabled = false,
        )
        AlertRepository.saveConfig(phoneLow)

        assertFalse(WearAlertDeliveryPreferences.isIndependentEnabled())
        val resolved = WearAlertDeliveryPreferences.resolveForWatch(phoneLow)
        assertFalse(resolved.soundEnabled)
        assertFalse(resolved.vibrationEnabled)

        val snapshot = WearAlertConfigSync.currentSnapshot()
        val syncedLow = snapshot.configs.first { it.type == AlertType.LOW }
        assertEquals(3.9f, syncedLow.threshold!!, 0.01f)
        assertFalse(syncedLow.soundEnabled)
        assertFalse(syncedLow.vibrationEnabled)
    }

    @Test
    fun independentModeSyncsWatchVibrationWhilePhoneStaysSilentAndPreservesThresholds() {
        // Issue #1297 scenario: Phone sound OFF + vibration OFF, Watch sound OFF + vibration ON,
        // while thresholds and other alarm conditions stay synchronized.
        val phoneLow = AlertRepository.loadConfig(AlertType.LOW).copy(
            enabled = true,
            threshold = 3.8f,
            soundEnabled = false,
            vibrationEnabled = false,
            overrideDND = true,
            deliveryMode = AlertDeliveryMode.SYSTEM_ALARM,
            defaultSnoozeMinutes = 20,
        )
        AlertRepository.saveConfig(phoneLow)

        WearAlertDeliveryPreferences.setIndependentEnabled(true)
        // Turning independent mode on seeds from current phone settings first.
        assertEquals(
            WearAlertDelivery(soundEnabled = false, vibrationEnabled = false),
            WearAlertDeliveryPreferences.loadForType(AlertType.LOW),
        )

        WearAlertDeliveryPreferences.setAllSound(false)
        WearAlertDeliveryPreferences.setAllVibration(true)

        // Phone's own alert storage must remain untouched.
        val phoneReloaded = AlertRepository.loadConfig(AlertType.LOW)
        assertFalse(phoneReloaded.soundEnabled)
        assertFalse(phoneReloaded.vibrationEnabled)

        if (!Applic.isWearable) {
            val encoded = WearAlertConfigSync.encode(WearAlertConfigSync.currentSnapshot())
            val decoded = WearAlertConfigSync.decode(encoded)
            assertNotNull(decoded)
            val watchLow = decoded!!.configs.first { it.type == AlertType.LOW }
            assertTrue(watchLow.enabled)
            assertEquals(3.8f, watchLow.threshold!!, 0.01f)
            assertTrue(watchLow.overrideDND)
            assertEquals(20, watchLow.defaultSnoozeMinutes)
            assertFalse(watchLow.soundEnabled)
            assertTrue(watchLow.vibrationEnabled)

            // Updating a phone threshold later still updates the watch threshold without
            // clobbering the watch's independent vibration setting.
            AlertRepository.saveConfig(phoneReloaded.copy(threshold = 4.1f))
            val updatedWatchLow = WearAlertConfigSync.currentSnapshot().configs.first { it.type == AlertType.LOW }
            assertEquals(4.1f, updatedWatchLow.threshold!!, 0.01f)
            assertFalse(updatedWatchLow.soundEnabled)
            assertTrue(updatedWatchLow.vibrationEnabled)
        } else {
            // On Wear itself, resolveForWatch is always a no-op.
            val resolved = WearAlertDeliveryPreferences.resolveForWatch(phoneReloaded)
            assertFalse(resolved.soundEnabled)
            assertFalse(resolved.vibrationEnabled)
        }
    }

    @Test
    fun bulkUpdatesPreserveTheOtherChannelAndTogglingOffRetainsSavedWatchOverrides() {
        val phoneHigh = AlertRepository.loadConfig(AlertType.HIGH).copy(
            enabled = true,
            threshold = 10.5f,
            soundEnabled = true,
            vibrationEnabled = false,
        )
        AlertRepository.saveConfig(phoneHigh)

        WearAlertDeliveryPreferences.setIndependentEnabled(true)
        WearAlertDeliveryPreferences.saveForType(
            AlertType.HIGH,
            WearAlertDelivery(soundEnabled = true, vibrationEnabled = true),
        )
        WearAlertDeliveryPreferences.saveForType(
            AlertType.LOW,
            WearAlertDelivery(soundEnabled = false, vibrationEnabled = true),
        )

        // Turning all sound off must keep per-alert vibration intact.
        WearAlertDeliveryPreferences.setAllSound(false)
        assertEquals(
            WearAlertDelivery(soundEnabled = false, vibrationEnabled = true),
            WearAlertDeliveryPreferences.loadForType(AlertType.HIGH),
        )
        assertEquals(
            WearAlertDelivery(soundEnabled = false, vibrationEnabled = true),
            WearAlertDeliveryPreferences.loadForType(AlertType.LOW),
        )

        // Turning independent mode off reverts watch snapshot to phone sound/vibration.
        WearAlertDeliveryPreferences.setIndependentEnabled(false)
        if (!Applic.isWearable) {
            val revertedHigh = WearAlertConfigSync.currentSnapshot().configs.first { it.type == AlertType.HIGH }
            assertTrue(revertedHigh.soundEnabled)
            assertFalse(revertedHigh.vibrationEnabled)
        }

        // Turning it back on restores the previously saved watch choices.
        WearAlertDeliveryPreferences.setIndependentEnabled(true)
        assertEquals(
            WearAlertDelivery(soundEnabled = false, vibrationEnabled = true),
            WearAlertDeliveryPreferences.loadForType(AlertType.HIGH),
        )
        if (!Applic.isWearable) {
            val restoredHigh = WearAlertConfigSync.currentSnapshot().configs.first { it.type == AlertType.HIGH }
            assertFalse(restoredHigh.soundEnabled)
            assertTrue(restoredHigh.vibrationEnabled)
        }
    }

    @Test
    fun watchAppliesPhoneSyncedIndependentSoundAndVibrationIntoLocalStorage() {
        val phoneLow = AlertRepository.loadConfig(AlertType.LOW).copy(
            enabled = true,
            threshold = 3.7f,
            soundEnabled = false,
            vibrationEnabled = false,
        )
        val watchPayload = WearAlertConfigSync.encode(
            WearAlertConfigSync.Snapshot(
                sourceIsMmol = true,
                configs = listOf(phoneLow.copy(soundEnabled = false, vibrationEnabled = true)),
            ),
        )

        // Simulate watch receiving the snapshot.
        val decoded = requireNotNull(WearAlertConfigSync.decode(watchPayload))
        assertEquals(1, WearAlertConfigSync.apply(decoded, targetIsMmol = true))

        val loadedOnWatch = AlertRepository.loadConfig(AlertType.LOW)
        assertEquals(3.7f, loadedOnWatch.threshold!!, 0.01f)
        assertFalse(loadedOnWatch.soundEnabled)
        assertTrue(loadedOnWatch.vibrationEnabled)
        assertEquals(false, WearAlertConfigSyncTests.NativeAlarmSink.sound[AlertType.LOW.id])
        assertEquals(true, WearAlertConfigSyncTests.NativeAlarmSink.vibrate[AlertType.LOW.id])
    }

    @Test
    fun staleRevisionDoesNotOverwriteNewerWatchSelection() {
        val baseLow = AlertRepository.loadConfig(AlertType.LOW).copy(
            enabled = true,
            threshold = 3.9f,
        )
        val newerPayload = WearAlertConfigSync.encode(
            WearAlertConfigSync.Snapshot(
                sourceIsMmol = true,
                configs = listOf(baseLow.copy(soundEnabled = false, vibrationEnabled = true)),
                revision = 200L,
            ),
        )
        val stalePayload = WearAlertConfigSync.encode(
            WearAlertConfigSync.Snapshot(
                sourceIsMmol = true,
                configs = listOf(baseLow.copy(soundEnabled = true, vibrationEnabled = false)),
                revision = 199L,
            ),
        )

        val newer = requireNotNull(WearAlertConfigSync.decode(newerPayload))
        assertEquals(200L, newer.revision)
        var receipts = 0
        assertEquals(1, WearAlertConfigSync.apply(newer, targetIsMmol = true) { receipts++ })
        assertEquals(1, receipts)

        // Late-arriving older snapshot must be ignored and leave watch state intact.
        val stale = requireNotNull(WearAlertConfigSync.decode(stalePayload))
        assertEquals(199L, stale.revision)
        assertEquals(0, WearAlertConfigSync.apply(stale, targetIsMmol = true) { receipts++ })
        assertEquals(1, receipts)

        val onWatch = AlertRepository.loadConfig(AlertType.LOW)
        assertFalse(onWatch.soundEnabled)
        assertTrue(onWatch.vibrationEnabled)

        // Re-sending the same revision (e.g. Sync now / reconnect) remains idempotent.
        assertEquals(1, WearAlertConfigSync.apply(newer, targetIsMmol = true) { receipts++ })
        assertEquals(2, receipts)

        // A newer revision advances the state cleanly.
        val newest = newer.copy(
            configs = listOf(baseLow.copy(soundEnabled = true, vibrationEnabled = true)),
            revision = 201L,
        )
        assertEquals(1, WearAlertConfigSync.apply(newest, targetIsMmol = true) { receipts++ })
        assertEquals(3, receipts)
        assertTrue(AlertRepository.loadConfig(AlertType.LOW).soundEnabled)

        // Legacy phones omit rev=; those payloads still apply.
        val legacyWire = WearAlertConfigSync.encode(
            WearAlertConfigSync.Snapshot(
                sourceIsMmol = true,
                configs = listOf(baseLow.copy(soundEnabled = false, vibrationEnabled = true)),
            ),
        )
        assertFalse(legacyWire.toString(Charsets.UTF_8).contains("rev="))
        val legacyDecoded = requireNotNull(WearAlertConfigSync.decode(legacyWire))
        assertEquals(null, legacyDecoded.revision)
        assertEquals(1, WearAlertConfigSync.apply(legacyDecoded, targetIsMmol = true) { receipts++ })
        assertEquals(4, receipts)
        assertFalse(AlertRepository.loadConfig(AlertType.LOW).soundEnabled)
    }

    @Test
    fun coalescingDeliverySerializesAndCollapsesRapidToggleBurstsIntoLatestState() = runBlocking {
        var latestSound = true
        var latestVibrate = true
        var rev = 100L
        var activeSends = 0
        var maxConcurrentSends = 0
        val firstSendStarted = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val sentSnapshots = mutableListOf<WearAlertConfigSync.Snapshot>()
        val jobs = mutableListOf<kotlinx.coroutines.Job>()

        val delivery = WearAlertConfigSync.CoalescingDelivery(
            encode = {
                val low = AlertRepository.loadConfig(AlertType.LOW).copy(
                    enabled = true,
                    soundEnabled = latestSound,
                    vibrationEnabled = latestVibrate,
                )
                WearAlertConfigSync.encode(
                    WearAlertConfigSync.Snapshot(
                        sourceIsMmol = true,
                        configs = listOf(low),
                        revision = ++rev,
                    ),
                )
            },
            send = { _, payload ->
                activeSends++
                if (activeSends > maxConcurrentSends) maxConcurrentSends = activeSends
                val decoded = requireNotNull(WearAlertConfigSync.decode(payload))
                sentSnapshots += decoded
                if (sentSnapshots.size == 1) {
                    firstSendStarted.complete(Unit)
                    releaseFirstSend.await()
                }
                activeSends--
            },
            launch = { block -> jobs += launch { block() } },
        )

        // First toggle starts in-flight delivery.
        latestSound = false
        latestVibrate = false
        delivery.push()
        firstSendStarted.await()

        // Rapid burst of 4 more toggles while send #1 is still in flight.
        latestSound = true; delivery.push()
        latestVibrate = true; delivery.push()
        latestSound = false; delivery.push()
        latestVibrate = true; delivery.push()

        releaseFirstSend.complete(Unit)
        jobs.forEach { it.join() }

        assertEquals("sends must never overlap", 1, maxConcurrentSends)
        assertEquals("rapid burst collapses into 1 in-flight + 1 latest follow-up", 2, sentSnapshots.size)
        assertTrue(sentSnapshots[1].revision!! > sentSnapshots[0].revision!!)
        val finalLow = sentSnapshots.last().configs.single()
        assertFalse(finalLow.soundEnabled)
        assertTrue(finalLow.vibrationEnabled)
    }
}
