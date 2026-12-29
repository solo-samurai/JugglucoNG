package tk.glucodata.ui.components

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R
import tk.glucodata.SensorConnectionSound
import tk.glucodata.ui.alerts.SensorConnectionChimeRow
import tk.glucodata.ui.symbols.Symbols

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
class SettingsSwitchAccessibilityTests {
    @get:Rule val compose = createComposeRule()
    private val switch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @Test
    fun labeledRowsExposeOneSwitchEachAndReflectTheSavedState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val glucose = context.getString(R.string.speakglucose)
        val alarms = context.getString(R.string.speakalarms)
        val broadcast = context.getString(R.string.settings_xdrip_broadcast_title)
        var checked by mutableStateOf(false)
        var changes = 0
        compose.setContent {
            MaterialTheme {
                Column {
                    SettingsSwitchItem(glucose, checked = checked, onCheckedChange = { changes++; checked = it })
                    SettingsSwitchItem(alarms, checked = true, onCheckedChange = {}, enabled = false)
                    SettingsSwitchItem(broadcast, "xDrip", checked = true, onCheckedChange = {})
                    MasterSwitchCard("Server", "HTTPS", true, {}, Symbols.SettingsFilled)
                    DisclosingSwitchCard("Sync", "Device", Symbols.SettingsFilled, false, {}, CardPosition.SINGLE) {}
                }
            }
        }
        compose.onAllNodes(isToggleable()).assertCountEquals(5)
        compose.onAllNodes(hasClickAction()).assertCountEquals(5)
        compose.onNodeWithText(glucose).assert(switch).assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertEquals(1, changes) }
        compose.onNodeWithText(alarms).assert(switch).assertIsOn().assertIsNotEnabled()
        compose.onNodeWithText(broadcast).assert(switch).assertIsOn()
        compose.onNodeWithText("Server").assert(switch).assertIsOn()
        compose.onNodeWithText("Sync").assert(switch).assertIsOff()
    }

    @Test
    fun separateSwitchHasItsOwnNameAndDoesNotNavigate() {
        var checked by mutableStateOf(false)
        var opens = 0
        compose.setContent {
            MaterialTheme {
                SettingsNavSwitchItem("Mirror", checked, { checked = it }, { opens++ })
            }
        }
        compose.onNodeWithContentDescription("Mirror").assert(switch).assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertEquals(0, opens) }
        compose.onNodeWithText("Mirror").performClick()
        compose.runOnIdle { assertEquals(1, opens); assertTrue(checked) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sensorSoundIsOptInAndSurvivesReopeningVoice() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val title = context.getString(R.string.voice_sensor_connection_sound)
        var instance by mutableIntStateOf(0)
        compose.setContent {
            MaterialTheme {
                Column {
                    SettingsSwitchItem(context.getString(R.string.speakalarms), checked = false,
                        onCheckedChange = {}, position = CardPosition.MIDDLE)
                    key(instance) { SensorConnectionChimeRow() }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.voice_sensor_connection_desc)).assert(switch)
        compose.onNodeWithText(title).assert(switch).assertIsOff()
            .performSemanticsAction(SemanticsActions.OnClick).assertIsOn()
        compose.runOnIdle {
            assertTrue(SensorConnectionSound.isEnabled(context))
            instance++
        }
        compose.onNodeWithText(title).assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { assertFalse(SensorConnectionSound.isEnabled(context)) }
    }
}
