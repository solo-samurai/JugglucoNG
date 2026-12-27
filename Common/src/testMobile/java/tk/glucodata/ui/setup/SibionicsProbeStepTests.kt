package tk.glucodata.ui.setup

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.UnifiedScanActivity
import tk.glucodata.ui.SensorCard
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.ThemeMode
import tk.glucodata.ui.UndoSnackbarEffect
import tk.glucodata.ui.UndoSnackbarHost
import tk.glucodata.ui.viewmodel.SensorInfo
import tk.glucodata.ui.viewmodel.SensorViewModel
import tk.glucodata.drivers.libre3.Libre3ReviewApplication
import tk.glucodata.drivers.libre3.Libre3ReviewNatives

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Libre3ReviewApplication::class,
    shadows = [Libre3ReviewNatives::class],
    qualifiers = "en-w480dp-h1200dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SibionicsProbeStepTests {
    @get:Rule val compose = createComposeRule()
    private val snackbars = SnackbarHostState()
    private var nextScan = ""
    private val entries = mutableListOf<Triple<String, String?, String?>>()
    private val added get() = entries.lastOrNull()

    @Before
    fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        Libre3ReviewNatives.reset()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        )
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
    }

    @Test
    fun aNewSensorNeedsItsTransmitterAndItsProbe() {
        showStep(newSensor = true)
        compose.onNodeWithText(string(R.string.sibionics2_scan_new_sensor)).assertIsDisplayed()

        pickTransmitter()
        compose.onNodeWithText(string(R.string.sibionics2_scan_transmitter_done, NAME)).assertExists()
        proceed().performScrollTo().assertIsNotEnabled()
        capture("probe-missing")

        // The probe is the last of the two, so nothing is left to tap.
        scan(label(PROBE))
        compose.runOnIdle { assertEquals(listOf(Triple(NAME, ADDRESS, PROBE)), entries) }
    }

    @Test
    fun aTransmitterTappedLastWaitsForContinue() {
        showStep(newSensor = true)
        scan(label(PROBE))
        pickTransmitter()
        compose.runOnIdle { assertNull(added) }
        compose.onNodeWithText(string(R.string.sibionics2_scan_ready, NAME)).assertExists()
        capture("ready")
        proceed().performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Triple(NAME, ADDRESS, PROBE)), entries) }
    }

    @Test
    fun aTransmitterScannedLastGoesOnByItself() {
        showStep(newSensor = true)
        scan(label(PROBE))
        scan(label(NAME))
        compose.runOnIdle { assertEquals(listOf(Triple(NAME, null, PROBE)), entries) }
        // The camera may still be reading while the page leaves.
        scan(label(PROBE))
        compose.runOnIdle { assertEquals(1, entries.size) }
    }

    @Test
    fun aBoxHeldInViewPopsUpOnceAndLaterAgain() {
        showStep(newSensor = true)
        scan(label(PROBE))
        popUp(R.string.sibionics2_probe_scanned, "1.35").assertIsDisplayed()
        snackbars.currentSnackbarData!!.dismiss()
        settle()
        scan(label(PROBE))
        compose.runOnIdle { assertNull(snackbars.currentSnackbarData) }
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        scan(label(PROBE))
        popUp(R.string.sibionics2_probe_scanned, "1.35").assertIsDisplayed()
        compose.runOnIdle { assertNull(added) }
    }

    @Test
    @Config(qualifiers = "so-w480dp-h1200dp-mdpi")
    fun theScannedProbeIsNamedInSomali() {
        showStep(newSensor = true)
        scan(label(PROBE))
        compose.onNode(hasText("Sensorka waa la sawiray") and hasText("1.35")).assertIsDisplayed()
        capture("probe-first-so")
    }

    @Test
    fun theProbeCanComeFirstAndDoesNotFinishSetup() {
        showStep(newSensor = true, dark = true, fontScale = 1.5f)
        scan(label(PROBE))
        popUp(R.string.sibionics2_probe_scanned, "1.35").assertIsDisplayed()
        compose.onNodeWithText(string(R.string.sibionics2_scan_probe_done)).assertExists()
        compose.runOnIdle { assertNull(added) }
        capture("probe-first-dark-large-text")
    }

    @Test
    fun aSensorAlreadyWornNeedsOnlyItsTransmitter() {
        showStep(newSensor = false)
        pickTransmitter()
        useBluetooth().performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(Triple(NAME, ADDRESS, null), added) }
    }

    @Test
    fun aWrongCodeStaysOnThePageUntilTheRightOne() {
        showStep(newSensor = true)
        scan("https://example.invalid")
        compose.onNodeWithText(string(R.string.invalid_code_format)).assertExists()
        scan(label("EU2VCZUQPSHD5R"))
        compose.onNodeWithText(string(R.string.sibionics2_probe_code_unreadable)).assertExists()
        capture("wrong-code")
        scan(label(PROBE))
        compose.onNodeWithText(string(R.string.sibionics2_scan_probe_done)).assertExists()
    }

    @Test
    fun aScannedTransmitterCountsToo() {
        showStep(newSensor = true)
        scan(label(NAME))
        popUp(R.string.sibionics2_transmitter_scanned, NAME).assertIsDisplayed()
        capture("transmitter-first")
        proceed().performScrollTo().assertIsNotEnabled()
        scan(label(PROBE))
        compose.runOnIdle { assertEquals(Triple(NAME, null, PROBE), added) }
    }

    @Test
    fun aTypedSerialWithoutANumberIsRefused() {
        var serial by mutableStateOf("")
        show { SibionicsProbeSerialField(serial) { serial = it } }
        compose.onNode(hasSetTextAction()).performTextInput("p2260201678kkw78")
        compose.runOnIdle { assertEquals("P2260201678KKW78", serial) }
        compose.onNodeWithText(string(R.string.sibionics2_probe_serial_invalid)).assertExists()
        compose.runOnIdle { serial = PROBE }
        compose.onNodeWithText(string(R.string.sibionics2_probe_serial_invalid)).assertDoesNotExist()
        capture("typed-serial")
    }

    @Test
    fun theCardOffersTheScanOnlyWhileTheNumberIsMissing() {
        var needed by mutableStateOf(true)
        val viewModel = SensorViewModel()
        show {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                SensorCard(sensor = card(needed), viewModel = viewModel)
            }
        }
        val action = compose.onNodeWithText(string(R.string.sibionics2_scan_probe_box))
        compose.onNodeWithText(string(R.string.reset_sensor)).performScrollTo()
        action.assertIsDisplayed()
        capture("card")
        action.performClick()
        compose.onNodeWithText(string(R.string.sibionics2_scan_probe_box_desc)).assertExists()
        nextScan = label(NAME)
        compose.onNodeWithText(string(R.string.scan_qr_button)).performClick()
        compose.onNodeWithText(string(R.string.sibionics2_transmitter_not_probe)).assertExists()
        compose.onNodeWithText(string(R.string.cancel)).performClick()
        compose.runOnIdle { needed = false }
        action.assertDoesNotExist()
    }

    @Test
    fun theRestrictedCardShowsWhenTheTransmitterWasFirstSeen() {
        var sensor by mutableStateOf(wornCard())
        showRestrictedCard { sensor }
        val line = compose.onNodeWithText(firstSeenText(), useUnmergedTree = true)
        line.assertIsDisplayed()
        capture("restricted-card")

        // Unknown date, or a sensor without a reusable transmitter: no line.
        compose.runOnIdle { sensor = wornCard().copy(transmitterFirstSeenMs = 0L) }
        line.assertDoesNotExist()
        compose.onNodeWithText(string(R.string.sibionics_transmitter_first_seen), substring = true, useUnmergedTree = true)
            .assertDoesNotExist()
        compose.runOnIdle { sensor = wornCard().copy(isSibionics2 = false) }
        line.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "so-w480dp-h1200dp-mdpi")
    fun theRestrictedCardShowsTheTransmitterInSomaliDarkAndLarge() {
        showRestrictedCard(dark = true, fontScale = 1.5f) { wornCard() }
        compose.onNodeWithText("Gudbiyaha", substring = true, useUnmergedTree = true).assertIsDisplayed()
        capture("restricted-card-so-dark-large-text")
    }

    private fun showRestrictedCard(dark: Boolean = false, fontScale: Float = 1f, sensor: () -> SensorInfo) {
        val viewModel = SensorViewModel()
        show(dark, fontScale) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                SensorCard(sensor = sensor(), viewModel = viewModel, restricted = true, allowDisconnect = true)
            }
        }
    }

    private fun wornCard(): SensorInfo {
        val day = 24L * 3_600_000L
        val start = System.currentTimeMillis() - 3 * day
        return card(probeScanNeeded = false).copy(
            startMs = start, officialEndMs = start + 14 * day, expectedEndMs = start + 14 * day,
            transmitterFirstSeenMs = FIRST_SEEN_MS,
        )
    }

    private fun firstSeenText() = string(R.string.sibionics_transmitter_first_seen) + ": " +
        java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, java.util.Locale.ENGLISH)
            .format(java.util.Date(FIRST_SEEN_MS))

    private fun card(probeScanNeeded: Boolean) = SensorInfo(
        serial = "SIBI:$NAME", displayName = NAME, deviceAddress = ADDRESS, connectionStatus = "Connected",
        starttime = "", streaming = true, rssi = -50, dataptr = 0L, officialEnd = "", expectedEnd = "",
        viewMode = 0, autoResetDays = 300, isSibionics = true, isSibionics2 = true, isAidex = false,
        startMs = 0L, officialEndMs = 0L, expectedEndMs = 0L, customCalEnabled = false, customCalIndex = 0,
        customCalAutoReset = false, algorithmSensitivity = 1.44f, automaticAlgorithmSensitivity = 1.44f,
        supportsHardwareReset = true, probeScanNeeded = probeScanNeeded,
    )

    private fun showStep(newSensor: Boolean, dark: Boolean = false, fontScale: Float = 1f) =
        show(dark, fontScale) {
            ScanSensorStep(
                compact = false,
                selectedType = SibionicsType.SIBIONICS2,
                onManagedEntry = { _, _ -> error("not for Sibionics 2") },
                onBleDeviceEntry = { error("not for Sibionics 2") },
                newSensor = newSensor,
                onSibionics2Entry = { name, address, probe -> entries += Triple(name, address, probe) },
            )
        }

    private fun show(
        dark: Boolean = false,
        fontScale: Float = 1f,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) = compose.setContent {
        CompositionLocalProvider(
            LocalDensity provides Density(1f, fontScale),
            LocalActivityResultRegistryOwner provides scanner,
        ) {
            JugglucoTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT) {
                Box(Modifier.size(400.dp, 900.dp).background(MaterialTheme.colorScheme.surface).testTag("step")) {
                    content()
                    // As at the app's root, where the pop-up is shown.
                    UndoSnackbarEffect(snackbars)
                    UndoSnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    private fun pickTransmitter() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = adapter.getRemoteDevice(ADDRESS)
        shadowOf(device).setName(NAME)
        compose.waitUntil(5_000) { shadowOf(adapter.bluetoothLeScanner).scanCallbacks.isNotEmpty() }
        // Flags of the advertisement are irrelevant; the wizard looks for service FF30.
        val record = org.robolectric.util.ReflectionHelpers.callStaticMethod<android.bluetooth.le.ScanRecord>(
            android.bluetooth.le.ScanRecord::class.java, "parseFromBytes",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(ByteArray::class.java, byteArrayOf(3, 3, 0x30, -1)),
        )
        @Suppress("DEPRECATION")
        val result = ScanResult(device, record, -50, System.nanoTime())
        compose.runOnIdle { shadowOf(adapter.bluetoothLeScanner).scanCallbacks.forEach { it.onScanResult(1, result) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(NAME).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(NAME).performScrollTo().performClick()
    }

    /** Through the full-screen scanner, whose result takes the same path as the camera's. */
    private fun scan(payload: String) {
        nextScan = payload
        compose.onNodeWithText(string(R.string.scan_qr_button)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private val scanner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                if (contract !is ActivityResultContracts.StartActivityForResult) return
                dispatchResult(requestCode, Activity.RESULT_OK, Intent().putExtra(UnifiedScanActivity.EXTRA_SCAN_TEXT, nextScan))
            }
        }
    }

    private fun label(serial: String) = "\u001D0106972831641476112602081727080710LT46260201C\u001D21$serial"

    private fun popUp(id: Int, detail: String) = compose.onNode(hasText(string(id)) and hasText(detail))

    private fun settle() { compose.mainClock.advanceTimeBy(500); compose.waitForIdle() }

    private fun proceed() = compose.onNodeWithText(string(R.string.continue_action))

    private fun useBluetooth() = compose.onNodeWithText("${string(R.string.use_bluetooth)} · $NAME")

    private fun string(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    private fun capture(name: String) {
        val output = File("build/outputs/layout-regressions/sibionics2-$name.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onNodeWithTag("step").captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private companion object {
        const val NAME = "P225043JMV"
        const val PROBE = "P2250671014ATR89" // 1.35, as in SibionicsProbeSetupTest
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
        const val FIRST_SEEN_MS = 1_796_904_000_000L // 2026-12-10 12:00 UTC
    }
}
