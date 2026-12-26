package tk.glucodata.ui.restricted

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.RestrictedModeConfig
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.ThemeMode
import tk.glucodata.ui.journal.JournalEntrySheet

/** The bin in the journal editor, through the same guard the app's three editors use. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(
    sdk = [33],
    application = RestrictedJournalDeleteTests.TestApplication::class,
    qualifiers = "en-w411dp-h900dp-mdpi",
)
class RestrictedJournalDeleteTests {
    class TestApplication : Applic() { override fun onCreate() {} }

    @get:Rule val compose = createComposeRule()
    private var deleted = 0

    @Before fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        calibrateFromJournal(false)
        restrict(RestrictedModeConfig(enabled = true))
    }

    @After fun tearDown() {
        calibrateFromJournal(false)
        RestrictedMode.update(Applic.app) { RestrictedModeConfig() }
    }

    @Test fun aRestrictedPhoneAsksBeforeDeleting() {
        show(JournalEntryType.INSULIN)
        bin().performClick()
        settle()
        question().assertIsDisplayed()
        assertEquals(0, deleted)
        capture("question")

        compose.onNodeWithText(string(R.string.cancel)).performClick()
        settle()
        question().assertDoesNotExist()
        assertEquals(0, deleted)

        bin().performClick()
        settle()
        compose.onNodeWithText(string(R.string.delete)).performClick()
        settle()
        question().assertDoesNotExist()
        assertEquals(1, deleted)
    }

    @Test
    @Config(qualifiers = "so-w411dp-h900dp-mdpi")
    fun theQuestionIsInSomali() {
        show(JournalEntryType.INSULIN)
        bin().performClick()
        settle()
        compose.onNodeWithText("Ma tirtirtaa qoraalkan?").assertIsDisplayed()
        capture("question-so")
    }

    @Test fun fullModeDeletesAsBefore() {
        RestrictedMode.unlock()
        show(JournalEntryType.INSULIN)
        bin().performClick()
        settle()
        assertEquals(1, deleted)
        question().assertDoesNotExist()
    }

    @Test fun anEntryThatIsACalibrationPointStillNeedsFullMode() {
        calibrateFromJournal(true)
        show(JournalEntryType.FINGERSTICK)
        bin().performClick()
        settle()
        question().assertDoesNotExist()
        assertEquals(0, deleted)
    }

    @Test fun theJournalSwitchedOffWhileAskingStopsTheDelete() {
        show(JournalEntryType.INSULIN)
        bin().performClick()
        settle()
        restrict(RestrictedModeConfig(enabled = true, allowJournal = false))
        compose.onNodeWithText(string(R.string.delete)).performClick()
        settle()
        assertEquals(0, deleted)
    }

    private fun show(type: JournalEntryType) {
        val entry = JournalEntry(
            id = 7, timestamp = 1_796_904_000_000L, sensorSerial = null, type = type, title = "", note = null,
            amount = 4f.takeIf { type == JournalEntryType.INSULIN },
            glucoseValueMgDl = 110f.takeIf { type == JournalEntryType.FINGERSTICK },
            durationMinutes = null, intensity = null, insulinPresetId = null, foodId = null,
            proteinGrams = null, fatGrams = null, source = JournalEntrySource.MANUAL, sourceRecordId = null,
            createdAt = 1L, updatedAt = 1L,
        )
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                val guard = rememberRestrictedJournalGuard()
                JournalEntrySheet(
                    unit = "mg/dL", selectedTimestamp = entry.timestamp, insulinPresets = emptyList(),
                    initialType = type, existingEntry = entry, onDismiss = {}, onSave = {},
                    onDelete = { guard.delete(entry) { deleted++ } },
                    sensorSerialProvider = { null },
                )
                guard.DeleteQuestion()
            }
        }
        settle()
    }

    private fun bin() = compose.onNodeWithContentDescription(string(R.string.delete))
    private fun question() = compose.onNodeWithText(string(R.string.journal_delete_entry_title))
    private fun settle() { compose.mainClock.advanceTimeBy(1_500); compose.waitForIdle() }
    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun restrict(config: RestrictedModeConfig) {
        RestrictedMode.update(Applic.app) { config }
        RestrictedMode.lock()
    }

    /** The switch alone: setting it for real would also start a calibration sync. */
    @Suppress("UNCHECKED_CAST")
    private fun calibrateFromJournal(on: Boolean) {
        CalibrationManager.shouldCalibrateFromJournal() // loads the stored settings first
        val flow = CalibrationManager::class.java.getDeclaredField("_calibrateFromJournal")
            .apply { isAccessible = true }.get(CalibrationManager) as MutableStateFlow<Boolean>
        flow.value = on
    }

    private fun capture(name: String) {
        val output = File("build/outputs/layout-regressions/restricted-journal-delete-$name.png")
        output.parentFile?.mkdirs()
        output.outputStream().use {
            compose.onNode(isDialog() and hasAnyDescendant(hasText(string(R.string.journal_delete_entry_title))))
                .captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
