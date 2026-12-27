package tk.glucodata.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import tk.glucodata.Log
import tk.glucodata.R
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.IconTileDefaults
import tk.glucodata.ui.symbols.Symbols

/**
 * The one place a deletion's "… deleted · Undo" snackbar is shown, whichever screen or sheet
 * did the deleting.
 *
 * The host lives at the app's root ([UndoSnackbarEffect] in MainNavigation), so the message and
 * its Undo outlive what triggered them: a sheet that deletes and closes in the same tap, or a
 * screen the user backs out of while the snackbar is still up. A newer message replaces the one
 * on screen instead of queueing behind it.
 */
object UndoSnackbar {
    class Request(
        val message: String,
        /** Null for a plain notice; otherwise run, in the app's scope, when Undo is tapped. */
        val onUndo: (suspend () -> Unit)?,
        /** Set for a finished step: [message] is then the card's title and this the line under it. */
        val doneDetail: String? = null,
    )

    /** What [UndoSnackbarHost] draws as a card with a check mark instead of the plain bar. */
    internal class DoneVisuals(val title: String, val detail: String) : SnackbarVisuals {
        override val message = "$title: $detail"
        override val actionLabel: String? = null
        override val withDismissAction = false
        override val duration = SnackbarDuration.Short
    }

    private val requests = MutableSharedFlow<Request>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Shows [message] with an Undo action that runs [onUndo]. */
    fun show(message: String, onUndo: suspend () -> Unit) {
        requests.tryEmit(Request(message, onUndo))
    }

    /** Shows [message] alone, in the same place, replacing any undo still on screen. */
    fun notice(message: String) {
        requests.tryEmit(Request(message, null))
    }

    /** Confirms a finished step, such as a scanned code, on a card in the same place. */
    fun done(title: String, detail: String) {
        requests.tryEmit(Request(title, null, detail))
    }

    internal suspend fun collect(hostState: SnackbarHostState, undoLabel: () -> String): Unit = coroutineScope {
        val undoScope = this
        // collectLatest: a new request cancels the one being shown, which dismisses it. Without
        // this, each request waited its full turn behind the last, so one action seen twice
        // played its snackbar twice, one after the other.
        requests.collectLatest { request ->
            hostState.currentSnackbarData?.dismiss()
            request.doneDetail?.let { detail ->
                hostState.showSnackbar(DoneVisuals(request.message, detail))
                return@collectLatest
            }
            val undo = request.onUndo
            val result = hostState.showSnackbar(
                message = request.message,
                actionLabel = if (undo != null) undoLabel() else null,
                duration = SnackbarDuration.Short,
            )
            if (undo != null && result == SnackbarResult.ActionPerformed) {
                // Outside collectLatest: the next snackbar must not cancel a restore under way.
                undoScope.launch {
                    try {
                        undo()
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        Log.stack("UndoSnackbar", "undo", failure)
                    }
                }
            }
        }
    }
}

/** Where [UndoSnackbar] messages appear: the plain bar, or the card of [UndoSnackbar.done]. */
@Composable
fun UndoSnackbarHost(hostState: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(hostState, modifier) { data ->
        val visuals = data.visuals
        if (visuals is UndoSnackbar.DoneVisuals) DoneCard(visuals) else Snackbar(data)
    }
}

@Composable
private fun DoneCard(visuals: UndoSnackbar.DoneVisuals) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        // It lies over the page, unlike the app's other cards.
        shadowElevation = 6.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(IconTileDefaults.Gap),
        ) {
            IconTile(icon = Symbols.CheckCircleFilled, tint = StatusPalette.success())
            Column {
                Text(visuals.title, style = MaterialTheme.typography.titleMediumEmphasized)
                Text(
                    visuals.detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Shows [UndoSnackbar] requests on [hostState] for as long as this stays composed. */
@Composable
fun UndoSnackbarEffect(hostState: SnackbarHostState) {
    val undoLabel by rememberUpdatedState(stringResource(R.string.undo))
    LaunchedEffect(hostState) { UndoSnackbar.collect(hostState) { undoLabel } }
}
