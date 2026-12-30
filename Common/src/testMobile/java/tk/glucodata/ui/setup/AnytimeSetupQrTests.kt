package tk.glucodata.ui.setup

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tk.glucodata.R
import tk.glucodata.drivers.anytime.AnytimeConstants
import tk.glucodata.drivers.anytime.AnytimeRegistry

/** A scanned code used to show its K/R and stop there: nothing said it still had to be tied to a sensor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w320dp-h720dp-mdpi")
class AnytimeSetupQrTests {
    @get:Rule val compose = createComposeRule()

    private fun candidate(address: String, name: String, likely: Boolean = true) = AnytimeScanCandidate(
        address = address,
        displayName = name,
        isLikelyAnytime = likely,
        advertisesPrimaryService = false,
        familyEntry = AnytimeConstants.resolveFamily(name),
    )

    private val added = candidate("AA:BB:CC:DD:EE:01", "SN9900000001")

    @Test
    fun anAddedSensorIsOfferedOnceEvenWhenItIsAlsoInRange() {
        val inRange = listOf(
            candidate("aa:bb:cc:dd:ee:01", "Generic"),
            candidate("AA:BB:CC:DD:EE:02", "SN9600000002"),
            candidate("AA:BB:CC:DD:EE:03", "Headphones", likely = false),
        )
        assertEquals(listOf("SN9900000001", "SN9600000002"), anytimeQrTargets(listOf(added), inRange).map { it.displayName })
    }

    @Test
    fun aScannedCodeOffersTheSensorToUseItWith() {
        var used: AnytimeScanCandidate? = null
        compose.setContent { MaterialTheme { Column { AnytimeQrNextStep(listOf(added)) { used = it } } } }
        compose.onNodeWithText("Use with SN9900000001").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(added, used)
    }

    @Test
    fun withoutASensorItSaysTheCodeIsNotInUse() {
        compose.setContent { MaterialTheme { Column { AnytimeQrNextStep(emptyList()) {} } } }
        val waiting = RuntimeEnvironment.getApplication().getString(R.string.anytime_setup_qr_waiting)
        compose.onNodeWithText(waiting).assertIsDisplayed()
    }

    @Test
    fun aWornSensorIsKeptRunningAndANewOneIsStarted() {
        val answers = mutableListOf<Boolean>()
        compose.setContent { MaterialTheme { AnytimeRunningSensorDialog(onDismiss = {}) { answers += it } } }
        compose.onNodeWithText("Keep it running").assertIsDisplayed().performClick()
        compose.onNodeWithText("New sensor").assertIsDisplayed().performClick()
        assertEquals(listOf(true, false), answers)
    }

    @Test
    fun aNewSensorNeedsItsOwnCodeAndAWornOneKeepsTheSavedCode() {
        val context = RuntimeEnvironment.getApplication()
        fun warns(scannedQr: String?, joinRunning: Boolean?) = warnsAboutMissingQr(context, added, scannedQr, joinRunning)
        assertTrue("no code at all", warns(null, true))

        AnytimeRegistry.saveQrContent(context, AnytimeConstants.canonicalSensorId(added.address), "B120900000000128070X9")

        assertFalse(warns(null, true))
        assertFalse(warns(null, null))
        assertTrue("the saved code is the previous sensor's", warns(null, false))
        assertFalse(warns("B120900000000135070X9", false))
    }

    @Test
    fun anSn99FamilySensorThisPhoneIsNotRunningIsAskedAbout() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(asksWhetherRunning(context, added))
        assertFalse(asksWhetherRunning(context, candidate("AA:BB:CC:DD:EE:02", "SN5600000002")))
        AnytimeRegistry.saveBound(context, AnytimeConstants.canonicalSensorId(added.address), true)
        assertTrue("disconnected, its state kept", asksWhetherRunning(context, added))
    }
}
