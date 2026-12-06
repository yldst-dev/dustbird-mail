package app.dustbird.mail.ui.accounts

import app.dustbird.mail.ui.theme.rememberHaptics
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.dustbird.mail.AppContainer
import app.dustbird.mail.R
import app.dustbird.mail.notify.AndroidNotifier
import app.dustbird.mail.ui.BackgroundDataAccess
import app.dustbird.mail.ui.BatteryExemption
import app.dustbird.mail.ui.DeliveryHealth
import app.dustbird.mail.ui.ExactAlarmAccess
import app.dustbird.mail.ui.NotificationAccess
import app.dustbird.mail.core.model.SyncMode
import app.dustbird.mail.update.AppUpdatePolicy
import app.dustbird.mail.update.AppUpdater
import app.dustbird.mail.update.ReleaseInfo
import app.dustbird.mail.update.UpdateFailure
import app.dustbird.mail.update.UpdateState
import app.dustbird.mail.ui.appViewModel
import app.dustbird.mail.ui.theme.FlatCard
import androidx.compose.material3.FilterChip
import app.dustbird.mail.ui.theme.Pill
import app.dustbird.mail.data.SettingsRepository
import app.dustbird.mail.ui.theme.CapsuleGap
import app.dustbird.mail.ui.theme.CapsulePadding
import app.dustbird.mail.ui.theme.GroupTitle
import app.dustbird.mail.ui.theme.cardItemShapes
import app.dustbird.mail.ui.theme.groupedTopAppBarColors
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale

class SettingsViewModel(private val container: AppContainer) : ViewModel() {
    val hideLockScreen = container.settings.hideLockScreenContent.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val accounts = container.accounts.accounts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val sendDelay = container.settings.sendDelaySeconds.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SettingsRepository.DEFAULT_SEND_DELAY)
    val updateState = container.updater.state

    fun setSendDelay(seconds: Int) {
        viewModelScope.launch { container.settings.setSendDelaySeconds(seconds) }
    }

    fun setHideLockScreen(value: Boolean) {
        viewModelScope.launch { container.settings.setHideLockScreenContent(value) }
    }

    fun enableRealTimeForAll() {
        viewModelScope.launch { container.accounts.enableRealTimeForAll() }
    }

    fun checkUpdate() {
        viewModelScope.launch { container.updater.check(notifyIfNew = false) }
    }

    fun syncPendingUpdate(currentVersion: String) {
        viewModelScope.launch {
            if (container.updater.state.value != UpdateState.Idle) return@launch
            val notified = container.settings.lastNotifiedUpdateVersion.first()
            if (AppUpdatePolicy.isNewer(currentVersion, notified)) {
                container.updater.check(notifyIfNew = false)
            }
        }
    }

    fun installUpdate(release: ReleaseInfo) {
        container.scope.launch { container.updater.downloadAndInstall(release) }
    }

    fun resetEverything(done: () -> Unit) {
        viewModelScope.launch {
            container.maintenance.resetEverything()
            done()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsRoute(onBack: () -> Unit, onOpenLicenses: () -> Unit) {
    val haptics = rememberHaptics()
    val viewModel = appViewModel { SettingsViewModel(it) }
    val context = LocalContext.current
    val hideLockScreen by viewModel.hideLockScreen.collectAsStateWithLifecycle()
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val sendDelay by viewModel.sendDelay.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val installedVersion = remember(context) { versionName(context) }
    var health by remember { mutableStateOf(DeliveryHealth.inspect(context, emptyList())) }
    var canInstall by remember { mutableStateOf(AppUpdater.canInstall(context)) }
    var confirmReset by remember { mutableStateOf(false) }
    val notifyingIds = accounts.filter { it.notificationsEnabled }.map { it.id }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        health = DeliveryHealth.inspect(context, notifyingIds)
    }
    LaunchedEffect(installedVersion) {
        viewModel.syncPendingUpdate(installedVersion)
    }
    LifecycleResumeEffect(notifyingIds) {
        health = DeliveryHealth.inspect(context, notifyingIds)
        canInstall = AppUpdater.canInstall(context)
        onPauseOrDispose { }
    }
    val notificationsOn = health.notificationsEnabled
    val batteryExempt = health.batteryExempt
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            TopAppBar(
                colors = groupedTopAppBarColors(),
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.settings_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(CapsuleGap),
        ) {
            if (isUpdateBannerVisible(updateState)) {
                GroupTitle(stringResource(R.string.settings_update_heading))
                UpdateCard(
                    state = updateState,
                    canInstall = canInstall,
                    onCheck = { haptics.tick(); viewModel.checkUpdate() },
                    onInstall = { haptics.tick(); viewModel.installUpdate(it) },
                    onAllowInstall = { AppUpdater.openInstallPermissionSettings(context) },
                )
            }
            GroupTitle(stringResource(R.string.settings_section_notifications))
            FlatCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(if (notificationsOn) R.string.settings_notifications_allowed else R.string.settings_notifications_blocked),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (!notificationsOn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Button(onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            Text(stringResource(R.string.settings_notifications_allow))
                        }
                    }
                    OutlinedButton(onClick = { NotificationAccess.openSettings(context) }) {
                        Text(stringResource(R.string.settings_notifications_open))
                    }
                }
            }
            ListItem(
                onClick = { haptics.toggle(!hideLockScreen); viewModel.setHideLockScreen(!hideLockScreen) },
                shapes = cardItemShapes(),
                contentPadding = CapsulePadding,
                modifier = Modifier.semantics {
                    role = Role.Switch
                    toggleableState = ToggleableState(hideLockScreen)
                },
                supportingContent = { Text(stringResource(R.string.settings_hide_lock_text)) },
                trailingContent = { Switch(checked = hideLockScreen, onCheckedChange = null) },
            ) { Text(stringResource(R.string.settings_hide_lock_title)) }

            GroupTitle(stringResource(R.string.settings_section_send))
            FlatCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_send_delay_title), style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(
                        stringResource(R.string.settings_send_delay_text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsRepository.SEND_DELAY_CHOICES.forEach { seconds ->
                            FilterChip(
                                selected = sendDelay == seconds,
                                onClick = { haptics.tick(); viewModel.setSendDelay(seconds) },
                                label = {
                                    Text(if (seconds == 0) stringResource(R.string.settings_send_delay_off) else stringResource(R.string.settings_send_delay_seconds, seconds))
                                },
                                shape = Pill,
                            )
                        }
                    }
                }
            }

            GroupTitle(stringResource(R.string.settings_section_sync))
            FlatCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_sync_modes_title), style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(stringResource(R.string.settings_sync_manual), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.settings_sync_periodic), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.settings_sync_idle), style = MaterialTheme.typography.bodyMedium)
                }
            }
            FlatCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (accounts.isEmpty()) {
                        Text(stringResource(R.string.settings_sync_no_accounts), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    accounts.forEach { account ->
                        val mode = when (account.syncMode) {
                            SyncMode.MANUAL -> R.string.settings_mode_manual
                            SyncMode.PERIODIC -> R.string.settings_mode_periodic
                            SyncMode.IDLE -> R.string.settings_mode_idle
                        }
                        Text(
                            stringResource(R.string.settings_sync_account_mode, account.label.ifBlank { account.displayName }, stringResource(mode)),
                            style = MaterialTheme.typography.bodyLargeEmphasized,
                        )
                    }
                    if (accounts.any { it.syncMode != SyncMode.IDLE }) {
                        OutlinedButton(onClick = { haptics.tick(); viewModel.enableRealTimeForAll() }) {
                            Text(stringResource(R.string.settings_sync_all_realtime))
                        }
                    }
                }
            }
            FlatCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.settings_battery_title), style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(stringResource(R.string.settings_battery_text), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(if (batteryExempt) R.string.settings_battery_exempt else R.string.settings_battery_optimized),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (batteryExempt) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    )
                    if (!batteryExempt) {
                        Button(onClick = { BatteryExemption.request(context) }) {
                            Text(stringResource(R.string.settings_battery_request))
                        }
                    } else {
                        OutlinedButton(onClick = { BatteryExemption.openSettings(context) }) {
                            Text(stringResource(R.string.settings_battery_open))
                        }
                    }
                    Text(
                        stringResource(if (health.exactAlarmAllowed) R.string.settings_exact_alarm_ok else R.string.settings_exact_alarm_needed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (health.exactAlarmAllowed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    )
                    if (!health.exactAlarmAllowed) {
                        OutlinedButton(onClick = { ExactAlarmAccess.openSettings(context) }) {
                            Text(stringResource(R.string.settings_exact_alarm_open))
                        }
                    }
                    Text(
                        stringResource(if (health.backgroundDataUnrestricted) R.string.settings_bg_data_ok else R.string.settings_bg_data_restricted),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (health.backgroundDataUnrestricted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    )
                    if (!health.backgroundDataUnrestricted) {
                        OutlinedButton(onClick = { BackgroundDataAccess.openSettings(context) }) {
                            Text(stringResource(R.string.settings_bg_data_open))
                        }
                    }
                    if (health.mutedChannelIds.isNotEmpty()) {
                        Text(
                            stringResource(R.string.settings_channel_muted, health.mutedChannelIds.size),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(onClick = { AndroidNotifier.openChannelSettings(context, AndroidNotifier.accountChannelId(health.mutedChannelIds.first())) }) {
                            Text(stringResource(R.string.settings_channel_open))
                        }
                    }
                    Text(stringResource(R.string.settings_galaxy_guide_title), style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(
                        stringResource(R.string.settings_galaxy_guide_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            GroupTitle(stringResource(R.string.settings_section_privacy))
            FlatCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.settings_privacy_text), style = MaterialTheme.typography.bodyMedium)
                    Button(
                        onClick = { confirmReset = true },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    ) { Text(stringResource(R.string.settings_reset_action)) }
                }
            }

            GroupTitle(stringResource(R.string.settings_section_about))
            if (!isUpdateBannerVisible(updateState)) {
                UpdateCard(
                    state = updateState,
                    canInstall = canInstall,
                    onCheck = { haptics.tick(); viewModel.checkUpdate() },
                    onInstall = { haptics.tick(); viewModel.installUpdate(it) },
                    onAllowInstall = { AppUpdater.openInstallPermissionSettings(context) },
                )
            }
            ListItem(
                onClick = onOpenLicenses,
                shapes = cardItemShapes(),
                contentPadding = CapsulePadding,
                trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
            ) { Text(stringResource(R.string.settings_licenses)) }
            ListItem(shapes = cardItemShapes(), contentPadding = CapsulePadding) {
                Text(
                    stringResource(R.string.settings_version, installedVersion),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.settings_reset_title)) },
            text = { Text(stringResource(R.string.settings_reset_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    viewModel.resetEverything { (context as? Activity)?.recreate() }
                }) { Text(stringResource(R.string.settings_reset_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.settings_reset_cancel)) } },
        )
    }
}

private fun isUpdateBannerVisible(state: UpdateState): Boolean = when (state) {
    is UpdateState.Available,
    is UpdateState.Downloading,
    is UpdateState.Verifying,
    is UpdateState.Installing,
    is UpdateState.Installed,
    is UpdateState.Failed,
    -> true
    UpdateState.Idle,
    UpdateState.Checking,
    UpdateState.UpToDate,
    -> false
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UpdateCard(
    state: UpdateState,
    canInstall: Boolean,
    onCheck: () -> Unit,
    onInstall: (ReleaseInfo) -> Unit,
    onAllowInstall: () -> Unit,
) {
    FlatCard {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.settings_update_heading), style = MaterialTheme.typography.titleSmallEmphasized)
            when (state) {
                UpdateState.Idle -> {
                    Text(stringResource(R.string.settings_update_idle), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onCheck) { Text(stringResource(R.string.settings_update_check)) }
                }
                UpdateState.Checking -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        LoadingIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.settings_update_checking), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                UpdateState.UpToDate -> {
                    Text(stringResource(R.string.settings_update_uptodate), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = onCheck) { Text(stringResource(R.string.settings_update_check)) }
                }
                is UpdateState.Available -> {
                    val megabytes = String.format(Locale.US, "%.1f", state.release.apkSize / (1024.0 * 1024.0))
                    Text(stringResource(R.string.settings_update_available, state.release.version, megabytes), style = MaterialTheme.typography.bodyLargeEmphasized)
                    if (state.release.notes.isNotBlank()) {
                        Text(state.release.notes, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!canInstall) {
                        Text(stringResource(R.string.settings_update_permission_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = onAllowInstall) { Text(stringResource(R.string.settings_update_allow_install)) }
                    } else {
                        Button(onClick = { onInstall(state.release) }) { Text(stringResource(R.string.settings_update_install)) }
                    }
                }
                is UpdateState.Downloading -> {
                    val percent = if (state.totalBytes > 0L) ((state.downloadedBytes * 100L) / state.totalBytes).toInt().coerceIn(0, 100) else 0
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        LoadingIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.settings_update_downloading, percent), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                is UpdateState.Verifying -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        LoadingIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.settings_update_verifying), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                is UpdateState.Installing -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        LoadingIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.settings_update_installing), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                is UpdateState.Installed -> {
                    Text(stringResource(R.string.settings_update_installed), style = MaterialTheme.typography.bodyMedium)
                }
                is UpdateState.Failed -> {
                    val message = when (state.reason) {
                        UpdateFailure.NETWORK -> R.string.settings_update_err_network
                        UpdateFailure.INVALID_RELEASE -> R.string.settings_update_err_invalid
                        UpdateFailure.CHECKSUM_MISMATCH -> R.string.settings_update_err_checksum
                        UpdateFailure.SIGNATURE_MISMATCH -> R.string.settings_update_err_signature
                        UpdateFailure.DOWNGRADE -> R.string.settings_update_err_downgrade
                        UpdateFailure.PERMISSION_REQUIRED -> R.string.settings_update_err_permission
                        UpdateFailure.INSTALL_FAILED -> R.string.settings_update_err_install
                    }
                    Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    if (state.reason == UpdateFailure.PERMISSION_REQUIRED) {
                        Button(onClick = onAllowInstall) { Text(stringResource(R.string.settings_update_allow_install)) }
                    } else if (state.release != null) {
                        OutlinedButton(onClick = { onInstall(state.release) }) { Text(stringResource(R.string.settings_update_retry)) }
                    } else {
                        OutlinedButton(onClick = onCheck) { Text(stringResource(R.string.settings_update_check)) }
                    }
                }
            }
        }
    }
}

private fun versionName(context: Context): String =
    context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
