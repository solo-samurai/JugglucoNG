@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui.restricted

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.RestrictedModeState
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType

/**
 * The journal editor's save and delete on a restricted phone, shared by every place the
 * editor opens (dashboard, History, Journal).
 *
 * - Whoever may edit entries may delete one, after a question ([DeleteQuestion]): an editor
 *   that can blank an entry but not remove it leaves mistakes in the insulin on board. Readings
 *   and history stay closed to deletion.
 * - With "calibrate from journal BG" on, a blood-glucose entry is a calibration point. Adding,
 *   changing or removing one needs full mode unless calibration is allowed. With only
 *   "auto-calibrate from a connected meter" on, the same holds for an entry a meter pushed
 *   in: saving it through the editor rewrites its source, which would silently drop the
 *   calibration derived from it. Background meter imports do not come through here and
 *   keep working.
 *
 * Refused, the editor stays open with what was typed, and a short message says full mode is
 * in Settings: going there would throw the entry away.
 */
internal class RestrictedJournalGuard(private val needFullMode: (() -> Unit) -> Unit) {
    fun save(existing: JournalEntry?, savedTypes: Collection<JournalEntryType>, action: () -> Unit) {
        val state = RestrictedMode.current()
        val needsFullMode = state.locked && !state.canCalibrate &&
            journalSaveTouchesCalibration(
                existingType = existing?.type,
                existingSource = existing?.source,
                savedTypes = savedTypes,
                calibrateFromJournal = CalibrationManager.shouldCalibrateFromJournal(),
                autoMeterCalibration = CalibrationManager.shouldAutoMeterCalibration(),
            )
        if (needsFullMode) needFullMode(action) else action()
    }

    private var pendingDelete by mutableStateOf<PendingDelete?>(null)

    fun delete(existing: JournalEntry?, action: () -> Unit) {
        when (deleteStep(existing)) {
            JournalDeleteStep.DELETE -> action()
            JournalDeleteStep.ASK -> pendingDelete = PendingDelete(existing, action)
            JournalDeleteStep.FULL_MODE -> needFullMode(action)
        }
    }

    private fun deleteStep(existing: JournalEntry?) = journalDeleteStep(
        state = RestrictedMode.current(),
        touchesCalibration = journalSaveTouchesCalibration(
            existingType = existing?.type,
            existingSource = existing?.source,
            savedTypes = emptyList(),
            calibrateFromJournal = CalibrationManager.shouldCalibrateFromJournal(),
            autoMeterCalibration = CalibrationManager.shouldAutoMeterCalibration(),
        ),
    )

    /** Goes with the editor: closing that takes an unanswered question with it. */
    @Composable
    fun DeleteQuestion() {
        DisposableEffect(this) { onDispose { pendingDelete = null } }
        val pending = pendingDelete ?: return
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.journal_delete_entry_title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        // The adult's choices may have changed while the question was open.
                        if (deleteStep(pending.entry) == JournalDeleteStep.FULL_MODE) {
                            needFullMode(pending.action)
                        } else {
                            pending.action()
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDelete = null },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    private class PendingDelete(val entry: JournalEntry?, val action: () -> Unit)
}

internal enum class JournalDeleteStep { DELETE, ASK, FULL_MODE }

/** Full mode deletes as before; a restricted phone asks, or refuses what its choices close. */
internal fun journalDeleteStep(state: RestrictedModeState, touchesCalibration: Boolean): JournalDeleteStep = when {
    !state.locked -> JournalDeleteStep.DELETE
    !state.canEditJournal || (touchesCalibration && !state.canCalibrate) -> JournalDeleteStep.FULL_MODE
    else -> JournalDeleteStep.ASK
}

/** Whether saving these entries over [existingType] can add, move or drop a calibration point. */
internal fun journalChangeTouchesCalibration(
    existingType: JournalEntryType?,
    savedTypes: Collection<JournalEntryType>,
): Boolean = existingType == JournalEntryType.FINGERSTICK || JournalEntryType.FINGERSTICK in savedTypes

/**
 * Whether a journal save can touch a calibration under the modes currently on. The
 * journal-wide mode makes every blood-glucose entry a calibration point; the
 * meter-only mode only derives points from entries a connected meter pushed in, so
 * there only editing such an entry is guarded — typing a new entry by hand stays free.
 */
internal fun journalSaveTouchesCalibration(
    existingType: JournalEntryType?,
    existingSource: JournalEntrySource?,
    savedTypes: Collection<JournalEntryType>,
    calibrateFromJournal: Boolean,
    autoMeterCalibration: Boolean,
): Boolean {
    if (calibrateFromJournal) return journalChangeTouchesCalibration(existingType, savedTypes)
    return autoMeterCalibration &&
        existingType == JournalEntryType.FINGERSTICK &&
        existingSource == JournalEntrySource.METER
}

@Composable
internal fun rememberRestrictedJournalGuard(): RestrictedJournalGuard {
    val guard = rememberFullModeGuard()
    return remember(guard) { RestrictedJournalGuard(guard) }
}
