package tk.glucodata.ui.alerts

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.WearAlertDelivery
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.ThemeMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WatchAlarmsScreenTests {
    @get:Rule val compose = createComposeRule()

    private fun defaultPhoneConfigs() = AlertType.settingsEntries.associateWith { type ->
        AlertDefaults.defaultConfig(type, isMmol = true)
    }

    private fun defaultDeliveries(sound: Boolean = true, vibrate: Boolean = true) =
        AlertType.settingsEntries.associateWith { WearAlertDelivery(sound, vibrate) }

    private fun capture(name: String) {
        val output = File("build/outputs/layout-regressions/watch-alarms-$name.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun masterSwitchOffHidesWatchControlsAndLinksToPhoneAlerts() {
        val independent = mutableStateOf(false)
        val deliveries = mutableStateMapOf<AlertType, WearAlertDelivery>().apply {
            putAll(defaultDeliveries(sound = true, vibrate = true))
        }
        var openedPhoneAlerts = 0

        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                WatchAlarmsContent(
                    independentEnabled = independent.value,
                    isMmol = true,
                    phoneConfigs = defaultPhoneConfigs(),
                    deliveries = deliveries,
                    onBack = {},
                    onIndependentChange = { independent.value = it },
                    onAllSoundChange = {},
                    onAllVibrationChange = {},
                    onAlertDeliveryChange = { type, updated -> deliveries[type] = updated },
                    onOpenPhoneAlerts = { openedPhoneAlerts++ },
                )
            }
        }

        val switchRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        compose.onNodeWithText("Separate sound and vibration").assert(switchRole).assertIsOff()
        compose.onNodeWithText("Watch uses phone alarm sound and vibration").assertIsDisplayed()
        compose.onNodeWithText("All watch alarms").assertDoesNotExist()
        capture("off-light")

        compose.onNodeWithText("Alerts and alarms").performClick()
        assertEquals(1, openedPhoneAlerts)

        compose.onNodeWithText("Separate sound and vibration").performClick()
        assertTrue(independent.value)
        compose.onNodeWithText("All watch alarms").assertIsDisplayed()
        compose.onNodeWithText("Thresholds and alert conditions stay synced with phone").assertIsDisplayed()
        compose.onAllNodesWithText("On for all alarms").assertCountEquals(2)
        capture("on-light")
    }

    @Test
    fun bulkAndPerAlertTogglesUpdateSummariesAndChannelsIndependently() {
        val deliveries = mutableStateMapOf<AlertType, WearAlertDelivery>().apply {
            putAll(defaultDeliveries(sound = true, vibrate = true))
        }

        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                WatchAlarmsContent(
                    independentEnabled = true,
                    isMmol = true,
                    phoneConfigs = defaultPhoneConfigs(),
                    deliveries = deliveries,
                    onBack = {},
                    onIndependentChange = {},
                    onAllSoundChange = { enabled ->
                        AlertType.settingsEntries.forEach { type ->
                            deliveries[type] = deliveries[type]!!.copy(soundEnabled = enabled)
                        }
                    },
                    onAllVibrationChange = { enabled ->
                        AlertType.settingsEntries.forEach { type ->
                            deliveries[type] = deliveries[type]!!.copy(vibrationEnabled = enabled)
                        }
                    },
                    onAlertDeliveryChange = { type, updated -> deliveries[type] = updated },
                    onOpenPhoneAlerts = {},
                )
            }
        }

        val switchRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        // Turn off Sound for all watch alarms (keeps Vibration on for all).
        compose.onAllNodes(switchRole)[1].assertIsOn().performClick()
        assertTrue(deliveries.values.none { it.soundEnabled })
        assertTrue(deliveries.values.all { it.vibrationEnabled })
        compose.onNodeWithText("Off").assertIsDisplayed()
        compose.onNodeWithText("On for all alarms").assertIsDisplayed()
        capture("vibrate-only-dark")

        // Turn Sound back on for a single alert (High) via its per-alert button and verify mixed count summary.
        compose.onAllNodesWithText("Sound")[1].performClick()
        compose.onNodeWithText("1 of 13 alarms").assertIsDisplayed()
        assertTrue(deliveries[AlertType.HIGH]!!.soundEnabled)
        assertFalse(deliveries[AlertType.LOW]!!.soundEnabled)
        assertTrue(deliveries[AlertType.LOW]!!.vibrationEnabled)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h720dp-mdpi")
    fun narrowLargeFontRtlRendersCleanly() {
        val deliveries = defaultDeliveries(sound = false, vibrate = true)
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, 1.4f),
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    WatchAlarmsContent(
                        independentEnabled = true,
                        isMmol = true,
                        phoneConfigs = defaultPhoneConfigs(),
                        deliveries = deliveries,
                        onBack = {},
                        onIndependentChange = {},
                        onAllSoundChange = {},
                        onAllVibrationChange = {},
                        onAlertDeliveryChange = { _, _ -> },
                        onOpenPhoneAlerts = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Separate sound and vibration").assertIsDisplayed()
        compose.onNodeWithText("All watch alarms").performScrollTo().assertIsDisplayed()
        capture("narrow-large-rtl")
    }
}
