@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.alerts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import tk.glucodata.R
import tk.glucodata.alerts.AlertConfig
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.WearAlertDelivery
import tk.glucodata.alerts.WearAlertDeliveryPreferences
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconTile
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.cardShape
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.isAppInDarkTheme
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ConnectedButtonGroup

private enum class WatchFeedbackChannel {
    SOUND,
    VIBRATION,
}

private data class WatchAlertGroup(
    val titleResId: Int,
    val types: List<AlertType>,
)

private val WATCH_ALERT_GROUPS = listOf(
    WatchAlertGroup(
        R.string.high_alerts_title,
        listOf(AlertType.HIGH, AlertType.VERY_HIGH, AlertType.PERSISTENT_HIGH),
    ),
    WatchAlertGroup(
        R.string.low_alerts_title,
        listOf(AlertType.LOW, AlertType.VERY_LOW),
    ),
    WatchAlertGroup(
        R.string.predictive_alerts,
        listOf(AlertType.FALLING_FAST, AlertType.RISING_FAST, AlertType.PRE_LOW, AlertType.PRE_HIGH),
    ),
    WatchAlertGroup(
        R.string.other_alerts,
        listOf(AlertType.MISSED_READING, AlertType.LOSS, AlertType.SIGNAL_RESTORED, AlertType.SENSOR_EXPIRY),
    ),
)

@Composable
fun WatchAlarmsScreen(navController: NavController) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var isMmol by remember { mutableStateOf(WearAlertDeliveryPreferences.isMmolDisplayUnit()) }
    var independentEnabled by remember { mutableStateOf(WearAlertDeliveryPreferences.isIndependentEnabled()) }
    val phoneConfigs = remember {
        mutableStateMapOf<AlertType, AlertConfig>().apply {
            AlertType.settingsEntries.forEach { put(it, AlertRepository.loadConfig(it)) }
        }
    }
    val deliveries = remember {
        mutableStateMapOf<AlertType, WearAlertDelivery>().apply {
            putAll(WearAlertDeliveryPreferences.loadAll(phoneConfigs))
        }
    }

    fun reloadFromStore() {
        isMmol = WearAlertDeliveryPreferences.isMmolDisplayUnit()
        independentEnabled = WearAlertDeliveryPreferences.isIndependentEnabled()
        AlertType.settingsEntries.forEach { type ->
            phoneConfigs[type] = AlertRepository.loadConfig(type)
        }
        deliveries.clear()
        deliveries.putAll(WearAlertDeliveryPreferences.loadAll(phoneConfigs))
    }

    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            reloadFromStore()
        }
    }

    WatchAlarmsContent(
        independentEnabled = independentEnabled,
        isMmol = isMmol,
        phoneConfigs = phoneConfigs,
        deliveries = deliveries,
        onBack = { navController.popBackStack() },
        onIndependentChange = { enabled ->
            WearAlertDeliveryPreferences.setIndependentEnabled(enabled)
            reloadFromStore()
        },
        onAllSoundChange = { enabled ->
            WearAlertDeliveryPreferences.setAllSound(enabled)
            AlertType.settingsEntries.forEach { type ->
                val current = deliveries[type]
                    ?: WearAlertDeliveryPreferences.loadForType(type, phoneConfigs[type] ?: AlertRepository.loadConfig(type))
                deliveries[type] = current.copy(soundEnabled = enabled)
            }
        },
        onAllVibrationChange = { enabled ->
            WearAlertDeliveryPreferences.setAllVibration(enabled)
            AlertType.settingsEntries.forEach { type ->
                val current = deliveries[type]
                    ?: WearAlertDeliveryPreferences.loadForType(type, phoneConfigs[type] ?: AlertRepository.loadConfig(type))
                deliveries[type] = current.copy(vibrationEnabled = enabled)
            }
        },
        onAlertDeliveryChange = { type, updated ->
            deliveries[type] = updated
            WearAlertDeliveryPreferences.saveForType(type, updated)
        },
        onOpenPhoneAlerts = { navController.navigate("settings/alerts") },
    )
}

@Composable
internal fun WatchAlarmsContent(
    independentEnabled: Boolean,
    isMmol: Boolean,
    phoneConfigs: Map<AlertType, AlertConfig>,
    deliveries: Map<AlertType, WearAlertDelivery>,
    onBack: () -> Unit,
    onIndependentChange: (Boolean) -> Unit,
    onAllSoundChange: (Boolean) -> Unit,
    onAllVibrationChange: (Boolean) -> Unit,
    onAlertDeliveryChange: (AlertType, WearAlertDelivery) -> Unit,
    onOpenPhoneAlerts: () -> Unit,
) {
    val allEntries = AlertType.settingsEntries
    val totalCount = allEntries.size
    val soundCount = allEntries.count { type ->
        (deliveries[type] ?: phoneConfigs[type]?.let { WearAlertDelivery(it.soundEnabled, it.vibrationEnabled) })?.soundEnabled == true
    }
    val vibrationCount = allEntries.count { type ->
        (deliveries[type] ?: phoneConfigs[type]?.let { WearAlertDelivery(it.soundEnabled, it.vibrationEnabled) })?.vibrationEnabled == true
    }

    AppScaffold(
        topBar = {
            AppTopBar(
                title = stringResource(R.string.wear_alarms_title),
                onNavigateBack = onBack,
            )
        },
    ) { padding ->
        val listState = rememberLazyListState().scrollsUnderTopBar()
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item(key = "independent-master") {
                MasterSwitchCard(
                    title = stringResource(R.string.wear_alarms_independent_title),
                    subtitle = stringResource(
                        if (independentEnabled) {
                            R.string.wear_alarms_independent_on_desc
                        } else {
                            R.string.wear_alarms_independent_off_desc
                        }
                    ),
                    checked = independentEnabled,
                    onCheckedChange = onIndependentChange,
                    icon = Symbols.WatchFilled,
                )
            }

            if (independentEnabled) {
                item(key = "all-watch-alarms-header") {
                    SectionLabel(stringResource(R.string.wear_alarms_all_title))
                }
                item(key = "all-watch-sound") {
                    SettingsSwitchItem(
                        title = stringResource(R.string.soundname),
                        subtitle = watchBulkChannelSummary(soundCount, totalCount),
                        checked = soundCount > 0,
                        onCheckedChange = onAllSoundChange,
                        icon = if (soundCount > 0) Symbols.VolumeUpFilled else Symbols.VolumeOffFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.TOP,
                    )
                }
                item(key = "all-watch-vibration") {
                    SettingsSwitchItem(
                        title = stringResource(R.string.vibrationname),
                        subtitle = watchBulkChannelSummary(vibrationCount, totalCount),
                        checked = vibrationCount > 0,
                        onCheckedChange = onAllVibrationChange,
                        icon = Symbols.VibrationFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.BOTTOM,
                    )
                }

                WATCH_ALERT_GROUPS.forEach { group ->
                    item(key = "group-header-${group.titleResId}") {
                        SectionLabel(stringResource(group.titleResId))
                    }
                    itemsIndexed(
                        items = group.types,
                        key = { _, type -> "watch-alert-${type.id}" },
                    ) { index, type ->
                        val config = phoneConfigs[type] ?: return@itemsIndexed
                        val delivery = deliveries[type]
                            ?: WearAlertDelivery(config.soundEnabled, config.vibrationEnabled)
                        val position = when {
                            group.types.size == 1 -> CardPosition.SINGLE
                            index == 0 -> CardPosition.TOP
                            index == group.types.lastIndex -> CardPosition.BOTTOM
                            else -> CardPosition.MIDDLE
                        }
                        WatchAlertDeliveryRow(
                            config = config,
                            delivery = delivery,
                            isMmol = isMmol,
                            position = position,
                            onDeliveryChange = { updated -> onAlertDeliveryChange(type, updated) },
                        )
                    }
                }
            }

            item(key = "phone-alerts-link") {
                Spacer(Modifier.height(24.dp))
                SettingsItem(
                    title = stringResource(R.string.glucose_alerts_title),
                    subtitle = stringResource(R.string.wear_alarms_phone_settings_desc),
                    icon = Symbols.NotificationsFilled,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    onClick = onOpenPhoneAlerts,
                )
            }
        }
    }
}

@Composable
private fun watchBulkChannelSummary(enabledCount: Int, totalCount: Int): String = when {
    enabledCount <= 0 -> stringResource(R.string.off)
    enabledCount >= totalCount -> stringResource(R.string.wear_alarms_all_enabled)
    else -> stringResource(R.string.wear_alarms_some_enabled, enabledCount, totalCount)
}

@Composable
private fun WatchAlertDeliveryRow(
    config: AlertConfig,
    delivery: WearAlertDelivery,
    isMmol: Boolean,
    position: CardPosition,
    onDeliveryChange: (WearAlertDelivery) -> Unit,
) {
    val isDark = isAppInDarkTheme()
    val (icon, accentColor) = getAlertIconAndColor(config.type, isDark, MaterialTheme.colorScheme)
    val subtitle = buildString {
        config.threshold?.let { append(formatThreshold(it, isMmol)) }
        config.durationMinutes?.let {
            if (isNotEmpty()) append(" · ")
            append(stringResource(R.string.minutes_short_format, it))
        }
        config.deltaThreshold?.let { dt ->
            if (isNotEmpty()) append(" · ")
            append(formatThreshold(dt, isMmol))
            append(" ×")
            append(config.deltaCount ?: AlertDefaults.DELTA_COUNT_DEFAULT)
        }
        if (!config.enabled) {
            if (isNotEmpty()) append(" · ")
            append(stringResource(R.string.disabled_status))
        }
    }
    val selected = buildList {
        if (delivery.soundEnabled) add(WatchFeedbackChannel.SOUND)
        if (delivery.vibrationEnabled) add(WatchFeedbackChannel.VIBRATION)
    }
    val soundLabel = stringResource(R.string.soundname)
    val vibrationLabel = stringResource(R.string.vibrationname)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape(position),
        color = if (config.enabled) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconTile(icon = icon, tint = accentColor)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(config.type.nameResId),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            ConnectedButtonGroup(
                options = listOf(WatchFeedbackChannel.SOUND, WatchFeedbackChannel.VIBRATION),
                selectedOptions = selected,
                multiSelect = true,
                onOptionSelected = { channel ->
                    val updated = when (channel) {
                        WatchFeedbackChannel.SOUND -> delivery.copy(soundEnabled = !delivery.soundEnabled)
                        WatchFeedbackChannel.VIBRATION -> delivery.copy(vibrationEnabled = !delivery.vibrationEnabled)
                    }
                    onDeliveryChange(updated)
                },
                labelText = { channel ->
                    when (channel) {
                        WatchFeedbackChannel.SOUND -> soundLabel
                        WatchFeedbackChannel.VIBRATION -> vibrationLabel
                    }
                },
                label = { channel ->
                    Text(
                        when (channel) {
                            WatchFeedbackChannel.SOUND -> soundLabel
                            WatchFeedbackChannel.VIBRATION -> vibrationLabel
                        }
                    )
                },
                icon = { channel ->
                    when (channel) {
                        WatchFeedbackChannel.SOUND -> if (delivery.soundEnabled) {
                            Symbols.VolumeUpFilled
                        } else {
                            Symbols.VolumeOffFilled
                        }
                        WatchFeedbackChannel.VIBRATION -> if (delivery.vibrationEnabled) {
                            Symbols.VibrationFilled
                        } else {
                            null
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                selectedContainerColor = MaterialTheme.colorScheme.primary,
                selectedContentColor = MaterialTheme.colorScheme.onPrimary,
                unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                unselectedContentColor = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
