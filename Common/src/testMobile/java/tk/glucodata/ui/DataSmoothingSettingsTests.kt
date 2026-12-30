package tk.glucodata.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.DataSmoothing
import tk.glucodata.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DataSmoothingSettingsTests {
    @get:Rule val compose = createComposeRule()

    private val initial = DataSmoothing.Targets(chart = true, current = false, sent = false, fewerSent = true, intervalMinutes = 3)
    private var targets by mutableStateOf(initial)
    private var causal by mutableStateOf(true)
    private val app get() = RuntimeEnvironment.getApplication()

    private fun show(minutes: Int = 3) {
        compose.setContent {
            MaterialTheme {
                DataSmoothingSettingsContent(
                    smoothingMinutes = minutes, lastEnabledMinutes = 3, targets = targets, causal = causal,
                    onEnabledChange = {}, onMinutesChange = {}, onTargetsChange = { targets = it },
                    onCausalChange = { causal = it }, onNavigateBack = {}
                )
            }
        }
    }

    @Test
    fun movingAverageShowsTheWindowValueAndRangeWithoutAMethodHeading() {
        causal = false
        targets = initial.copy(fewerSent = false)
        show()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_method)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_window_desc)).assertExists()
        for (minutes in listOf(2, 3, 13)) {
            compose.onNodeWithText(app.getString(R.string.minutes_short_format, minutes)).assertExists()
        }
        compose.onNodeWithText(app.getString(R.string.data_smoothing_causal_title)).performClick()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_method)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_window_desc)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_causal_desc)).assertExists()
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h720dp-mdpi")
    fun switchingMethodsPreservesChartOnlySmoothingAndIndependentSentThinning() {
        show(minutes = 13)
        val window = app.getString(R.string.data_smoothing_window_title)
        val interval = app.getString(R.string.data_smoothing_collapse_desc_match, 3)
        compose.onNodeWithText(window).assertDoesNotExist()
        compose.onNodeWithText(interval).assertExists()
        compose.onNode(
            hasText(app.getString(R.string.data_smoothing_target_chart_title)) and
                hasText(app.getString(R.string.data_smoothing_target_chart_desc))
        ).assertIsOn()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_target_sent_title)).assertIsOff()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_average)).performScrollTo().performClick()
        compose.onNodeWithText(window).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_on_desc, 13)).assertExists()
        compose.onNodeWithText(interval).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_causal_title)).performScrollTo().performClick()
        compose.onNodeWithText(window).assertDoesNotExist()
        compose.runOnIdle { assertEquals(initial, targets) }
    }

    @Test
    fun changingIntervalAndSentTargetLeavesCurrentAndMethodAlone() {
        show(minutes = 13)
        val sent = app.getString(R.string.data_smoothing_target_sent_title)
        compose.onNodeWithText(sent).performScrollTo().assertIsEnabled().performClick()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(3f, 2f..5f, 2)))
            .performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        compose.onNodeWithText(app.getString(R.string.data_smoothing_collapse_desc_match, 4)).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_causal_desc)).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_target_current_title)).assertIsOff()
        compose.runOnIdle { assertEquals(initial.copy(sent = true, intervalMinutes = 4), targets) }
        compose.onNodeWithText(app.getString(R.string.data_smoothing_collapse_title)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.voice_every_reading)).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_collapse_desc_match, 4)).assertDoesNotExist()
    }
}
