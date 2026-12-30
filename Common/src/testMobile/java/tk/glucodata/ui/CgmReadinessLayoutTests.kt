package tk.glucodata.ui

import android.Manifest.permission
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.compose.rememberNavController
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowSettings
import tk.glucodata.Applic
import tk.glucodata.MainActivity.NearbyPrompt
import tk.glucodata.R
import tk.glucodata.drivers.libre3.Libre3ReviewApplication
import tk.glucodata.drivers.libre3.Libre3ReviewNatives
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Libre3ReviewApplication::class,
    shadows = [Libre3ReviewNatives::class],
    qualifiers = "en-w448dp-h900dp-xhdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CgmReadinessLayoutTests {
    @get:Rule val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun onlyNotificationPermissionMissing() {
        clearCgmReadinessSnapshotCacheForTest()
        Applic.app = app as Applic
        Libre3ReviewNatives.reset()
        shadowOf(app).grantPermissions(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT, permission.BLUETOOTH_ADVERTISE)
        shadowOf(app).denyPermissions(permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(BluetoothManager::class.java)!!.adapter).setEnabled(true)
        shadowOf(app.getSystemService(PowerManager::class.java)!!).setIgnoringBatteryOptimizations(app.packageName, true)
        shadowOf(app.getSystemService(NotificationManager::class.java)!!).setNotificationPolicyAccessGranted(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        ShadowSettings.setCanDrawOverlays(true)
    }

    @Test
    fun settingsPromotesTheTopIssueAndRefreshesTheSubtitleOnReturn() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val data = shadowOf(app.getSystemService(ConnectivityManager::class.java)!!)
        data.setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
        ShadowSettings.setCanDrawOverlays(false)
        var opens = 0
        show(ThemeMode.DARK, width = 448) {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val summary = rememberSettingsReadiness()
                val subtitle = summary.subtitle()
                LazyColumn {
                    item { SettingsSearchField("", {}, Modifier.padding(bottom = 16.dp)) }
                    readinessShortcut(summary) { opens++ }
                    item {
                        SettingsItem(
                            title = app.getString(R.string.theme_title),
                            subtitle = app.getString(R.string.theme_system),
                            icon = Symbols.DarkModeFilled,
                            iconTint = MaterialTheme.colorScheme.secondary,
                            onClick = {},
                        )
                    }
                    item {
                        SettingsItem(
                            title = app.getString(R.string.cgm_readiness_title),
                            subtitle = subtitle,
                            icon = Symbols.SecurityFilled,
                            iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 24.dp),
                            onClick = { opens++ },
                        )
                    }
                }
            }
        }
        // Visible on first composition before RESUMED (e.g. during back-navigation transition).
        compose.onNodeWithText("Critical · Notifications are off").assertIsDisplayed()
        text(R.string.cgm_readiness_notifications_off).assertIsDisplayed()
        fun resumeWith(expected: String) {
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            compose.onNodeWithText(expected).assertIsDisplayed()
        }
        resumeWith("Critical · Notifications are off")
        capture("settings-critical")
        text(R.string.cgm_readiness_notifications_off).assertHasClickAction().performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
            owner.lifecycle.currentState = Lifecycle.State.STARTED
        }
        // Refreshes as soon as the screen starts returning, before RESUMED settles.
        compose.onNodeWithText("Recommended · Background data").assertIsDisplayed()
        resumeWith("Recommended · Background data")
        capture("settings-recommended")
        text(R.string.cgm_readiness_notifications_off).assertDoesNotExist()
        text(R.string.cgm_readiness_data_saver_title).assertDoesNotExist()
        compose.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            data.setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED)
        }
        resumeWith("Ready")
        capture("settings-ready")
        text(R.string.cgm_readiness_overlay_title).assertDoesNotExist()
    }

    @Test
    fun dashboardExplainsTheMissingPermissionAndKeepsReviewAndDismissSeparate() {
        var reviews = 0
        show(ThemeMode.DARK) { DashboardCgmReadinessBanner { reviews++ } }
        waitForText(R.string.cgm_readiness_notifications_off).assertIsDisplayed()
        text(R.string.cgm_readiness_notification_permission_detail).assertIsDisplayed()
        text(R.string.cgm_readiness_status_critical).assertDoesNotExist()
        val allow = text(R.string.cgm_readiness_allow_action).assertHasClickAction()
        val review = text(R.string.cgm_readiness_review_action)
        assertEquals(allow.getBoundsInRoot().top, review.getBoundsInRoot().top)
        capture("dashboard-dark")
        review.performClick()
        compose.runOnIdle { assertEquals(1, reviews) }
        compose.onNode(hasContentDescription(app.getString(R.string.cgm_readiness_dismiss_action)) and hasClickAction())
            .performClick()
        review.assertDoesNotExist()
    }

    @Test
    fun criticalBannerTintsTheCardAndMakesAllowMoreProminentThanReview() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        show(ThemeMode.DARK, width = 448) { DashboardCgmReadinessBanner {} }
        val allow = waitForText(R.string.cgm_readiness_allow_action).fetchSemanticsNode().boundsInRoot
        val review = compose.onNodeWithText(app.getString(R.string.cgm_readiness_review_count, 2))
            .assertHasClickAction().fetchSemanticsNode().boundsInRoot
        assertTrue(review.width < allow.width)
        val pixels = compose.onNodeWithTag("readiness").captureToImage().toPixelMap()
        // Sample the gap above the actions and the leading end of the recovery button.
        val card = pixels[pixels.width / 2, (allow.top - allow.height / 8).toInt()]
        val fill = pixels[(allow.left + allow.width / 8).toInt(), allow.center.y.toInt()]
        assertTrue(card.red > card.green && card.red > card.blue)
        assertTrue(fill.red > fill.green && fill.red > fill.blue)
        capture("dashboard-multiple-dark")
    }

    @Test
    fun multipleIssuesKeepTheQuickFixAndStackActionsAtLargeScaleInRtl() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        show(ThemeMode.LIGHT, width = 300, scale = 2f, rtl = true) { CgmReadinessSetupBanner {} }
        val layouts = mutableListOf<TextLayoutResult>()
        text(R.string.cgm_readiness_notifications_off).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().getLineEnd(0) >= "Notifications".length)
        val allow = text(R.string.cgm_readiness_allow_action)
        val review = compose.onNodeWithText(app.getString(R.string.cgm_readiness_review_count, 2))
        for (button in listOf(allow, review)) {
            button.assertIsDisplayed().assertHasClickAction()
            assertEquals(button.getUnclippedBoundsInRoot(), button.getBoundsInRoot())
        }
        assertTrue(review.getBoundsInRoot().top >= allow.getBoundsInRoot().bottom + 8.dp)
        capture("setup-light-rtl")
    }

    @Test
    fun blockedAppNotificationsOfferSettingsInsteadOfAnotherPermissionRequest() {
        shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(NotificationManager::class.java)!!).setNotificationsEnabled(false)
        show(ThemeMode.LIGHT) { SensorsCgmReadinessBanner {} }
        waitForText(R.string.cgm_readiness_notifications_off).assertIsDisplayed()
        text(R.string.cgm_readiness_open_notifications_action).assertIsDisplayed().assertHasClickAction()
        text(R.string.cgm_readiness_allow_action).assertDoesNotExist()
        capture("sensors-light")
    }

    @Test
    fun bluetoothOffComesBeforeReadyChecksAndOffersItsOwnFix() {
        shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(BluetoothManager::class.java)!!.adapter).setEnabled(false)
        show(ThemeMode.DARK, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        val bluetooth = text(R.string.cgm_readiness_bluetooth_off).assertIsDisplayed()
        bluetooth.assertHasClickAction().assertActionLabel(R.string.cgm_readiness_enable_bluetooth_action)
        assertTrue(bluetooth.getBoundsInRoot().bottom < readyCheck(R.string.cgm_readiness_nearby_title).getBoundsInRoot().top)
        capture("review-dark")
    }

    @Test
    fun systemCheckGroupsProblemsFirstAndRefreshMovesResolvedChecksToReady() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        show(ThemeMode.LIGHT, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        val critical = text(R.string.cgm_readiness_status_critical)
        val readyHeading = text(R.string.cgm_readiness_status_ready).assertIsDisplayed()
        val ready = readyCheck(R.string.cgm_readiness_nearby_title)
        assertTrue(critical.getBoundsInRoot().bottom < readyHeading.getBoundsInRoot().top)
        assertTrue(readyHeading.getBoundsInRoot().bottom < ready.getBoundsInRoot().top)
        text(R.string.cgm_readiness_notifications_off).assertActionLabel(R.string.cgm_readiness_allow_action)
        text(R.string.cgm_readiness_exact_alarm_title).assertActionLabel(R.string.cgm_readiness_open_alarm_action)
        capture("review-light")
        shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        compose.onNode(hasContentDescription(app.getString(R.string.refresh)) and hasClickAction()).performClick()
        critical.assertDoesNotExist()
        readyCheck(R.string.cgm_readiness_notifications_title).assertIsDisplayed()
        text(R.string.cgm_readiness_notifications_off).assertDoesNotExist()
        readyCheck(R.string.cgm_readiness_exact_alarm_title).assertIsDisplayed()
        text(R.string.cgm_readiness_allow_action).assertDoesNotExist()
        readyCheck(R.string.cgm_readiness_notification_permission_title).assertHasClickAction()
        capture("ready-light")
        for ((id, destination) in listOf(
            R.string.cgm_readiness_nearby_title to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            R.string.settings_bluetooth_section to Settings.ACTION_BLUETOOTH_SETTINGS,
            R.string.cgm_readiness_notification_permission_title to Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            R.string.cgm_readiness_notifications_title to Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            R.string.cgm_readiness_exact_alarm_title to Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            R.string.cgm_readiness_battery_unrestricted to Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            R.string.cgm_readiness_overlay_title to Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            R.string.cgm_readiness_data_saver_title to Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS,
        )) {
            readyCheck(id).performScrollTo().performClick()
            assertEquals(destination, shadowOf(app).nextStartedActivity.action)
        }
    }

    private fun restrictBackgroundWork() {
        shadowOf(app.getSystemService(PowerManager::class.java)!!)
            .setIgnoringBatteryOptimizations(app.packageName, false)
        shadowOf(app.getSystemService(ConnectivityManager::class.java)!!)
            .setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
    }

    @Test
    fun reviewWithBatteryAndDataRestrictions() {
        restrictBackgroundWork()
        shadowOf(app).denyPermissions(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT, permission.BLUETOOTH_ADVERTISE)
        ShadowSettings.setCanDrawOverlays(false)
        show(ThemeMode.DARK, width = 448, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        fun textStart(id: Int) = compose.onNodeWithText(app.getString(id), useUnmergedTree = true).getBoundsInRoot().left
        assertEquals(textStart(R.string.cgm_readiness_status_critical), textStart(R.string.cgm_readiness_nearby_title))
        assertEquals(textStart(R.string.cgm_readiness_status_recommended), textStart(R.string.cgm_readiness_data_saver_title))
        val overlay = text(R.string.cgm_readiness_overlay_title).getBoundsInRoot()
        val advice = text(R.string.cgm_readiness_manufacturer_detail).getBoundsInRoot()
        val readyHeading = text(R.string.cgm_readiness_status_ready).getBoundsInRoot()
        val completed = readyCheck(R.string.cgm_readiness_exact_alarm_title).getBoundsInRoot()
        assertTrue(text(R.string.cgm_readiness_data_saver_title).getBoundsInRoot().bottom < advice.top)
        assertTrue(advice.bottom < overlay.top)
        assertTrue(overlay.bottom < readyHeading.top)
        assertTrue(readyHeading.bottom < completed.top)
        val notification = text(R.string.cgm_readiness_notifications_off).assertHasClickAction()
        val bounds = notification.getBoundsInRoot()
        assertEquals(416.dp, bounds.right - bounds.left)
        assertEquals(bounds, text(R.string.cgm_readiness_notification_permission_detail).getBoundsInRoot())
        capture("mixed-dark")
        text(R.string.cgm_readiness_battery_restricted).performTouchInput { click(androidx.compose.ui.geometry.Offset(8f, center.y)) }
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, shadowOf(app).nextStartedActivity.action)
        text(R.string.cgm_readiness_data_saver_title).performClick()
        assertEquals(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun newCriticalChecksAppearAboveTheReadyListWhenAtTheTop() {
        shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
        show(ThemeMode.DARK, width = 448, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        capture("ready-dark")
        shadowOf(app).denyPermissions(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT)
        restrictBackgroundWork()
        ShadowSettings.setCanDrawOverlays(false)
        compose.onNode(hasContentDescription(app.getString(R.string.refresh)) and hasClickAction()).performClick()
        text(R.string.cgm_readiness_status_critical).assertIsDisplayed()
        text(R.string.cgm_readiness_nearby_title).assertIsDisplayed().assertHasClickAction()
        capture("permissions-dark")
    }

    @Test
    fun grantingNotificationsMovesTheRemainingChecksIntoPlace() {
        restrictBackgroundWork()
        show(ThemeMode.DARK, width = 448, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        val battery = text(R.string.cgm_readiness_battery_restricted)
        val before = battery.getBoundsInRoot().top
        shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
        compose.mainClock.autoAdvance = false
        compose.onNode(hasContentDescription(app.getString(R.string.refresh)) and hasClickAction()).performClick()
        compose.mainClock.advanceTimeBy(96)
        val moving = battery.getBoundsInRoot().top
        compose.mainClock.autoAdvance = true
        val after = battery.getBoundsInRoot().top
        assertTrue("Battery row should move upward ($before, $moving, $after)", before > moving && moving > after)
        readyCheck(R.string.cgm_readiness_notification_permission_title).assertHasClickAction()
        capture("updated-dark")
    }

    @Test
    fun healthyChecksLeadEvenWhenTheOverlayIsInactive() {
        shadowOf(app).grantPermissions(permission.POST_NOTIFICATIONS)
        ShadowSettings.setCanDrawOverlays(false)
        show(ThemeMode.DARK, width = 448, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        val heading = text(R.string.cgm_readiness_status_ready).assertIsDisplayed().getBoundsInRoot()
        val first = readyCheck(R.string.cgm_readiness_nearby_title).getBoundsInRoot()
        val last = readyCheck(R.string.cgm_readiness_data_saver_title).getBoundsInRoot()
        val advice = text(R.string.cgm_readiness_manufacturer_detail).getBoundsInRoot()
        val overlay = text(R.string.cgm_readiness_overlay_not_needed_detail).assertHasClickAction().getBoundsInRoot()
        assertTrue(heading.bottom < first.top)
        assertTrue(last.bottom < advice.top)
        assertTrue(advice.bottom < overlay.top)
        capture("healthy-inactive-dark")
    }

    @Test
    fun inactiveOverlayRemainsAccessibleWithoutAnUnnecessaryWarning() {
        ShadowSettings.setCanDrawOverlays(false)
        show(ThemeMode.LIGHT, inset = 0) { CgmReadinessScreen(rememberNavController()) }
        text(R.string.cgm_readiness_status_warning).assertDoesNotExist()
        text(R.string.cgm_readiness_overlay_not_needed_detail).performScrollTo().performClick()
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun narrowReviewKeepsEveryActionReachableWithLargeText() {
        restrictBackgroundWork()
        show(ThemeMode.LIGHT, width = 320, scale = 1.5f, rtl = true, inset = 0) {
            CgmReadinessScreen(rememberNavController())
        }
        capture("mixed-rtl")
        val list = compose.onNode(hasScrollToIndexAction())
        for (id in listOf(
            R.string.cgm_readiness_notifications_off,
            R.string.cgm_readiness_battery_restricted,
            R.string.cgm_readiness_data_saver_title,
        )) {
            list.performScrollToNode(hasText(app.getString(id)))
            val row = text(id).performScrollTo().assertHasClickAction().assertIsDisplayed()
            assertEquals(row.getUnclippedBoundsInRoot(), row.getBoundsInRoot())
        }
        list.performScrollToNode(hasText(app.getString(R.string.cgm_readiness_manufacturer_detail)))
        text(R.string.cgm_readiness_manufacturer_detail).performScrollTo().assertIsDisplayed()
        list.performScrollToNode(hasText(app.getString(R.string.cgm_readiness_exact_alarm_title)))
        readyCheck(R.string.cgm_readiness_exact_alarm_title).performScrollTo().assertIsDisplayed().assertHasClickAction()
    }

    @Test
    fun blockedNearbyPromptOffersSettingsAndCanBeCancelled() {
        var choice: Boolean? = null
        show(ThemeMode.DARK) { NearbyPermissionDialog(NearbyPrompt.BLOCKED) { choice = it } }
        text(R.string.app_updates_permission_action).assertHasClickAction()
        text(R.string.cancel).performClick()
        compose.runOnIdle { assertEquals(false, choice) }
    }

    private fun readyCheck(id: Int) = compose.onNode(
        hasText(app.getString(id)) and hasStateDescription(app.getString(R.string.cgm_readiness_status_ready))
    )

    private fun SemanticsNodeInteraction.assertActionLabel(id: Int) =
        assert(SemanticsMatcher("click label") { it.config[SemanticsActions.OnClick].label == app.getString(id) })

    private fun text(id: Int) = compose.onNodeWithText(app.getString(id))

    private fun waitForText(id: Int): SemanticsNodeInteraction {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(app.getString(id)).fetchSemanticsNodes().isNotEmpty() }
        return text(id)
    }

    private fun show(
        theme: ThemeMode,
        width: Int = 412,
        scale: Float = 1f,
        rtl: Boolean = false,
        inset: Int = 16,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            JugglucoTheme(theme) {
                CompositionLocalProvider(
                    LocalDensity provides Density(2f, scale),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Box(Modifier.width(width.dp).background(MaterialTheme.colorScheme.surface)
                        .testTag("readiness").padding(inset.dp)) { content() }
                }
            }
        }
    }

    private fun capture(name: String) {
        val target = File("build/outputs/layout-regressions/readiness-$name.png")
        target.parentFile?.mkdirs()
        target.outputStream().use {
            compose.onNodeWithTag("readiness").captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
