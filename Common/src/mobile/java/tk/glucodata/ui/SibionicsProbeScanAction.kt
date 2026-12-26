@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tk.glucodata.MainActivity
import tk.glucodata.R
import tk.glucodata.drivers.sibionics.SibionicsProbeLabel
import tk.glucodata.drivers.sibionics.SibionicsProbeScan
import tk.glucodata.drivers.sibionics.SibionicsRegistry
import tk.glucodata.ui.setup.rememberUnifiedQrScanLauncher
import tk.glucodata.ui.symbols.Symbols

/**
 * For a Sibionics 2 whose probe box was never scanned: reads it now, on the running sensor.
 * Shown on the full card and the restricted one, since the reading is off on either.
 */
@Composable
internal fun SibionicsProbeScanAction(serial: String, onProbeAttached: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var showDialog by remember(serial) { mutableStateOf(false) }
    var error by remember(serial) { mutableStateOf<Int?>(null) }
    val scan = rememberUnifiedQrScanLauncher(
        requestCode = MainActivity.REQUEST_BARCODE,
        title = stringResource(R.string.sibionics2_scan_probe_box),
        onScanResult = { raw ->
            val result = SibionicsProbeLabel.readScan(raw)
            val attached = result is SibionicsProbeScan.Probe &&
                SibionicsRegistry.attachProbe(context.applicationContext, serial, result.code)
            error = when {
                attached -> null
                result is SibionicsProbeScan.Transmitter -> R.string.sibionics2_transmitter_not_probe
                else -> R.string.sibionics2_probe_code_unreadable
            }
            showDialog = !attached
            if (attached) onProbeAttached()
        },
    )

    FilledTonalButton(
        onClick = {
            error = null
            showDialog = true
        },
        modifier = modifier.fillMaxWidth(),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
        shapes = ButtonDefaults.shapes(),
        contentPadding = ButtonDefaults.ContentPadding,
    ) {
        Icon(Symbols.QrCodeScannerFilled, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.sibionics2_scan_probe_box))
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text(stringResource(R.string.sibionics2_scan_probe_box)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.sibionics2_scan_probe_box_desc))
                    error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDialog = false
                        scan()
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.scan_qr_button)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDialog = false },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
