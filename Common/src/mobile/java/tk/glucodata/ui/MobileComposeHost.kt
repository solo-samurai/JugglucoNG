package tk.glucodata.ui

import android.content.res.Configuration
import android.view.View
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tk.glucodata.MainActivity
import tk.glucodata.MainActivity.NearbyPrompt
import tk.glucodata.R

/**
 * Mobile Compose entry point (plan P1/Q1, category R). Registered from the
 * mobile `Specific.registerBridges`; MainActivity calls it through [ComposeHost]
 * instead of resolving `ComposeHostKt` by name.
 */
object MobileComposeHost : ComposeHost {
    override fun setComposeContent(activity: AppCompatActivity, legacyView: View?) {
        // Hide the native legacy view (histogram/nanovg) to prevent double-rendering,
        // GPU overdraw, and visual glitches (bleeding through navbar).
        legacyView?.visibility = View.GONE
        activity.window.decorView.optOutOfForceDark()

        val initialThemeMode = MobileThemePreferences.read(activity)
        val systemDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val initialDarkTheme = when (initialThemeMode) {
            ThemeMode.SYSTEM -> systemDark
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = !initialDarkTheme
        controller.isAppearanceLightNavigationBars = !initialDarkTheme

        // Starts reading the saved sensor drawings off the main thread before the first frame.
        tk.glucodata.ui.components.SensorImages.attach(activity.applicationContext)
        activity.setContent {
            var themeMode by remember { mutableStateOf(initialThemeMode) }

            JugglucoTheme(themeMode = themeMode) {
                MainApp(
                    themeMode = themeMode,
                    onThemeChanged = { newMode ->
                        themeMode = newMode
                        MobileThemePreferences.write(activity, newMode)
                    }
                )
                if (activity is MainActivity) {
                    val prompt by activity.nearbyPrompt.collectAsStateWithLifecycle()
                    prompt?.let { current ->
                        NearbyPermissionDialog(current) { activity.finishNearbyPrompt(current, it) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun NearbyPermissionDialog(prompt: NearbyPrompt, onResult: (Boolean) -> Unit) {
    val action = when (prompt) {
        NearbyPrompt.RATIONALE -> R.string.cgm_readiness_allow_action
        NearbyPrompt.BLOCKED -> R.string.app_updates_permission_action
        NearbyPrompt.DENIED -> R.string.close
    }
    AlertDialog(
        onDismissRequest = { onResult(false) },
        title = { Text(stringResource(R.string.cgm_readiness_nearby_title)) },
        text = {
            Text(stringResource(
                if (prompt == NearbyPrompt.RATIONALE) R.string.permission_details_nearby_why
                else R.string.permission_details_nearby_without
            ))
        },
        confirmButton = {
            TextButton(onClick = { onResult(true) }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(action))
            }
        },
        dismissButton = if (prompt == NearbyPrompt.DENIED) null else {
            {
                TextButton(onClick = { onResult(false) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    )
}
