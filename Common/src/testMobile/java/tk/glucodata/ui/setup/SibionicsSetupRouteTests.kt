package tk.glucodata.ui.setup

import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.drivers.libre3.Libre3ReviewApplication
import tk.glucodata.drivers.libre3.Libre3ReviewNatives

/** Feejig supports one Sibionics type, so no way through its setup may show the list of types. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Libre3ReviewApplication::class,
    shadows = [Libre3ReviewNatives::class],
    qualifiers = "en-w480dp-h1000dp-mdpi",
)
class SibionicsSetupRouteTests {
    @get:Rule val compose = createComposeRule()

    private var dismissed = 0
    private lateinit var back: OnBackPressedDispatcher

    @Before
    fun openSetup() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        Libre3ReviewNatives.reset()
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            MaterialTheme { SibionicsSetupWizard(onDismiss = { dismissed++ }, onComplete = {}) }
        }
    }

    @Test
    fun setupOpensOnTheNewSensorQuestionWithNoScannerBehindIt() {
        text(R.string.sibionics_new_sensor_title).assertIsDisplayed()
        text(R.string.enter_code_manually).assertDoesNotExist()
        assertNoTypeList()
        assertEquals(0, dismissed)
    }

    @Test
    fun backOnTheQuestionLeavesSetup() {
        compose.runOnUiThread {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        assertLeftWithoutTypeList()
    }

    @Test
    fun theTopArrowOnTheScanPageLeavesSetup() {
        answer(R.string.sibionics_new_sensor_yes)
        compose.onNodeWithContentDescription(string(R.string.cancel)).performClick()
        assertLeftWithoutTypeList()
    }

    @Test
    fun theBackGestureOnTheScanPageLeavesSetup() {
        answer(R.string.sibionics_new_sensor_no)
        compose.runOnUiThread { back.onBackPressed() }
        assertLeftWithoutTypeList()
    }

    private fun answer(id: Int) {
        text(id).performClick()
        compose.waitForIdle()
        text(R.string.sibionics_new_sensor_title).assertDoesNotExist()
        assertNoTypeList()
        assertEquals(0, dismissed)
    }

    private fun assertLeftWithoutTypeList() {
        compose.waitForIdle()
        assertEquals(1, dismissed)
        assertNoTypeList()
    }

    private fun assertNoTypeList() {
        for (type in SibionicsType.entries) text(type.displayNameRes).assertDoesNotExist()
    }

    private fun text(id: Int) = compose.onNodeWithText(string(id))

    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)
}
