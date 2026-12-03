@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)

package app.hushpod.ui.route.oobe

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.work.WorkInfo
import app.hushpod.automute.matcher.FilterSettings
import app.hushpod.automute.matcher.ProfanityLevel
import app.hushpod.R
import app.hushpod.ui.component.common.ConnectedSingleChoiceGroup
import app.hushpod.ui.route.settings.pane.FilterWordsSheet
import app.hushpod.ui.route.settings.pane.FilterWordsSheetKind

@Composable
internal fun OobeWelcomeStep(cloudOffered: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(MaterialShapes.Cookie12Sided.toShape())
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.GraphicEq,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(44.dp)
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.oobe_welcome_title),
                style = MaterialTheme.typography.displaySmallEmphasized,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.oobeHeading()
            )
            Text(
                text = stringResource(R.string.oobe_welcome_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        val features = listOf(
            Triple(Icons.AutoMirrored.Rounded.VolumeOff, R.string.oobe_feature_mute_title, R.string.oobe_feature_mute_body),
            Triple(Icons.Rounded.FastForward, R.string.oobe_feature_skip_title, R.string.oobe_feature_skip_body),
            Triple(
                Icons.Rounded.Lock,
                R.string.oobe_feature_private_title,
                if (cloudOffered) R.string.oobe_feature_private_body_cloud else R.string.oobe_feature_private_body
            )
        )
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            features.forEachIndexed { index, (icon, titleRes, bodyRes) ->
                val title = stringResource(titleRes)
                val body = stringResource(bodyRes)
                // Information, not a control: read as one piece of text, not as a button.
                SegmentedListItem(
                    onClick = {},
                    modifier = Modifier.clearAndSetSemantics { contentDescription = "$title. $body" },
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = features.size),
                    colors = ListItemDefaults.colors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ),
                    leadingContent = {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    },
                    content = {
                        Text(text = title, style = MaterialTheme.typography.titleMedium)
                    },
                    supportingContent = {
                        Text(
                            text = body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                )
            }
        }
    }
}

@Composable
internal fun OobeAiModeStep(
    selectedMode: OobeAiMode?,
    cloudOffered: Boolean,
    onSelectMode: (OobeAiMode) -> Unit,
    onOpenCloudPaywall: () -> Unit,
    workerUrl: String,
    workerToken: String,
    workerStatus: String?,
    workerBusy: Boolean,
    workerVerified: Boolean,
    onWorkerUrlChange: (String) -> Unit,
    onWorkerTokenChange: (String) -> Unit,
    onScanQr: () -> Unit,
    onFindOnWifi: () -> Unit,
    onVerifyWorker: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.oobe_mode_title),
            style = MaterialTheme.typography.headlineMediumEmphasized,
            modifier = Modifier.oobeHeading()
        )
        Text(
            text = stringResource(R.string.oobe_mode_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        AiModeCard(
            selected = selectedMode == OobeAiMode.ON_DEVICE,
            icon = Icons.Rounded.PhoneAndroid,
            title = stringResource(R.string.oobe_mode_device_title),
            badge = stringResource(R.string.oobe_mode_device_badge),
            description = stringResource(
                R.string.oobe_mode_device_body,
                OobeDownloadGate.formatMb(OobeDownloadGate.ESTIMATED_MODEL_DOWNLOAD_BYTES)
            ),
            onClick = { onSelectMode(OobeAiMode.ON_DEVICE) }
        )

        if (cloudOffered) {
            AiModeCard(
                selected = selectedMode == OobeAiMode.HUSHCAST_CLOUD,
                icon = Icons.Rounded.CloudQueue,
                title = stringResource(R.string.oobe_mode_cloud_title),
                badge = stringResource(R.string.oobe_mode_cloud_badge),
                description = stringResource(R.string.oobe_mode_cloud_body),
                onClick = { onSelectMode(OobeAiMode.HUSHCAST_CLOUD) },
                expandedContent = if (selectedMode == OobeAiMode.HUSHCAST_CLOUD) {
                    {
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = onOpenCloudPaywall,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.oobe_mode_cloud_plans))
                        }
                    }
                } else null
            )
        }

        AiModeCard(
            selected = selectedMode == OobeAiMode.OWN_COMPUTER,
            icon = Icons.Rounded.Computer,
            title = stringResource(R.string.oobe_mode_computer_title),
            badge = stringResource(R.string.oobe_mode_computer_badge),
            description = stringResource(R.string.oobe_mode_computer_body),
            onClick = { onSelectMode(OobeAiMode.OWN_COMPUTER) },
            expandedContent = if (selectedMode == OobeAiMode.OWN_COMPUTER) {
                {
                    Spacer(Modifier.height(12.dp))
                    // Stacked, so long translations never squeeze the labels.
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onScanQr,
                            enabled = !workerBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.oobe_scan_qr))
                        }
                        OutlinedButton(
                            onClick = onFindOnWifi,
                            enabled = !workerBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.oobe_find_wifi))
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = workerUrl,
                        onValueChange = onWorkerUrlChange,
                        label = { Text(stringResource(R.string.oobe_server_address)) },
                        placeholder = { Text(stringResource(R.string.oobe_server_address_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = workerToken,
                        onValueChange = onWorkerTokenChange,
                        label = { Text(stringResource(R.string.oobe_access_token)) },
                        // Masked, as in Settings: it's a secret for the user's own computer.
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onVerifyWorker,
                        enabled = !workerBusy && workerUrl.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (workerBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                        } else if (workerVerified) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            stringResource(if (workerVerified) R.string.oobe_connected else R.string.oobe_test_connection)
                        )
                    }

                    if (!workerStatus.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = workerStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (workerVerified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else null
        )
    }
}

@Composable
private fun AiModeCard(
    selected: Boolean,
    icon: ImageVector,
    title: String,
    badge: String,
    description: String,
    onClick: () -> Unit,
    expandedContent: (@Composable () -> Unit)? = null
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    OutlinedCard(
        onClick = onClick,
        // One choice of several: TalkBack reads it as a radio button, selected or not.
        modifier = Modifier.semantics {
            role = Role.RadioButton
            this.selected = selected
        },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = containerColor),
        border = CardDefaults.outlinedCardBorder(enabled = true)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            expandedContent?.invoke()
        }
    }
}

@Composable
internal fun OobeModelDownloadStep(
    gateEval: OobeDownloadGate.Evaluation,
    downloadState: WorkInfo.State?,
    bytesDone: Long,
    pausedByUser: Boolean,
    allowCellular: Boolean,
    cloudOffered: Boolean,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onAllowCellular: () -> Unit,
    onSwitchToCloud: () -> Unit,
    onDownloadLater: () -> Unit,
    onRefreshChecks: () -> Unit
) {
    val totalLabel = OobeDownloadGate.formatMb(OobeDownloadGate.ESTIMATED_MODEL_DOWNLOAD_BYTES)
    val running = downloadState == WorkInfo.State.RUNNING
    val queued = downloadState == WorkInfo.State.ENQUEUED || downloadState == WorkInfo.State.BLOCKED

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Text(
            text = stringResource(R.string.oobe_models_title),
            style = MaterialTheme.typography.headlineMediumEmphasized,
            modifier = Modifier.oobeHeading()
        )
        Text(
            text = stringResource(R.string.oobe_models_body, totalLabel),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when {
                    gateEval.status == OobeDownloadGate.Status.ALREADY_DOWNLOADED -> {
                        DownloadStatusRow(
                            icon = Icons.Rounded.CheckCircle,
                            title = stringResource(R.string.oobe_models_ready_title),
                            body = stringResource(R.string.oobe_models_ready_body)
                        )
                    }

                    gateEval.status == OobeDownloadGate.Status.LOW_STORAGE && !running -> {
                        DownloadStatusRow(
                            icon = Icons.Rounded.Storage,
                            title = stringResource(R.string.oobe_models_low_storage_title),
                            body = stringResource(
                                if (cloudOffered) R.string.oobe_models_low_storage_body_cloud
                                else R.string.oobe_models_low_storage_body,
                                "${gateEval.availableMb} MB",
                                "${gateEval.requiredMb} MB"
                            ),
                            isError = true
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onRefreshChecks, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.oobe_models_check_again))
                            }
                            if (cloudOffered) {
                                Button(onClick = onSwitchToCloud, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.oobe_models_switch_cloud))
                                }
                            }
                        }
                    }

                    running -> {
                        val fraction = (bytesDone.toFloat() / OobeDownloadGate.ESTIMATED_MODEL_DOWNLOAD_BYTES.toFloat())
                            .coerceIn(0f, 0.99f)
                        DownloadStatusRow(
                            icon = Icons.Rounded.Download,
                            title = stringResource(R.string.oobe_models_downloading),
                            body = stringResource(
                                R.string.oobe_models_progress,
                                OobeDownloadGate.formatMb(bytesDone),
                                totalLabel
                            )
                        )
                        LinearWavyProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = stringResource(R.string.oobe_models_background),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(onClick = onPause, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.oobe_models_pause))
                        }
                    }

                    queued && !allowCellular && gateEval.status == OobeDownloadGate.Status.WAITING_FOR_WIFI -> {
                        DownloadStatusRow(
                            icon = Icons.Rounded.Wifi,
                            title = stringResource(R.string.oobe_models_wifi_title),
                            body = stringResource(R.string.oobe_models_wifi_body, totalLabel)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRefreshChecks, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.oobe_models_on_wifi))
                            }
                            OutlinedButton(onClick = onAllowCellular, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.oobe_models_use_mobile))
                            }
                        }
                        Text(
                            text = stringResource(R.string.oobe_models_background),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    queued -> {
                        DownloadStatusRow(
                            icon = Icons.Rounded.Download,
                            title = stringResource(R.string.oobe_models_starting),
                            body = stringResource(R.string.oobe_models_background)
                        )
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    downloadState == WorkInfo.State.FAILED -> {
                        DownloadStatusRow(
                            icon = Icons.Rounded.ErrorOutline,
                            title = stringResource(R.string.oobe_models_failed_title),
                            body = stringResource(R.string.oobe_models_failed_body),
                            isError = true
                        )
                        Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.oobe_models_try_again))
                        }
                    }

                    else -> {
                        DownloadStatusRow(
                            icon = Icons.Rounded.Download,
                            title = stringResource(
                                if (pausedByUser) R.string.oobe_models_paused else R.string.oobe_models_ready_to_start
                            ),
                            body = stringResource(R.string.oobe_models_size, totalLabel)
                        )
                        Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                stringResource(if (pausedByUser) R.string.oobe_models_resume else R.string.oobe_models_start)
                            )
                        }
                    }
                }
            }
        }

        if (gateEval.status != OobeDownloadGate.Status.ALREADY_DOWNLOADED) {
            TextButton(
                onClick = onDownloadLater,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Text(stringResource(R.string.oobe_models_later))
            }
        }
    }
}

@Composable
private fun DownloadStatusRow(
    icon: ImageVector,
    title: String,
    body: String,
    isError: Boolean = false
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(32.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@StringRes
private fun levelLabel(level: ProfanityLevel): Int = when (level) {
    ProfanityLevel.OFF -> R.string.oobe_level_off
    ProfanityLevel.LIGHT -> R.string.oobe_level_light
    ProfanityLevel.STANDARD -> R.string.oobe_level_standard
    ProfanityLevel.STRICT -> R.string.oobe_level_strict
}

@StringRes
private fun levelDescription(level: ProfanityLevel): Int = when (level) {
    ProfanityLevel.OFF -> R.string.oobe_level_off_body
    ProfanityLevel.LIGHT -> R.string.oobe_level_light_body
    ProfanityLevel.STANDARD -> R.string.oobe_level_standard_body
    ProfanityLevel.STRICT -> R.string.oobe_level_strict_body
}

@Composable
internal fun OobeContentFilterStep(
    config: OobeFilterConfig,
    onConfigChange: (OobeFilterConfig) -> Unit
) {
    val activePreset = remember(config) { OobeFilterPresets.matchingPreset(config) }
    var showProfanityWords by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Text(
            text = stringResource(R.string.oobe_filters_title),
            style = MaterialTheme.typography.headlineMediumEmphasized,
            modifier = Modifier.oobeHeading()
        )
        Text(
            text = stringResource(R.string.oobe_filters_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Quick presets: wrap to a second line on narrow screens or long translations.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OobeFilterPreset.entries.forEach { preset ->
                FilterChip(
                    selected = activePreset == preset,
                    onClick = { onConfigChange(OobeFilterPresets.configFor(preset, config.muteStyle)) },
                    label = { Text(stringResource(preset.labelRes)) }
                )
            }
        }

        // Profanity level: on its own, full width, so four choices always fit.
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.oobe_filter_profanity),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { showProfanityWords = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Visibility,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.oobe_filter_see_muted))
                }
            }
            ConnectedSingleChoiceGroup(
                options = listOf(
                    ProfanityLevel.OFF,
                    ProfanityLevel.LIGHT,
                    ProfanityLevel.STANDARD,
                    ProfanityLevel.STRICT
                ),
                selected = config.profanity,
                onSelect = { level -> onConfigChange(config.copy(profanity = level)) }
            ) { level ->
                Text(
                    text = stringResource(levelLabel(level)),
                    maxLines = 1,
                    style = MaterialTheme.typography.labelMedium
                )
            }
            Text(
                text = stringResource(levelDescription(config.profanity)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            FilterSwitchRow(
                index = 0,
                title = stringResource(R.string.oobe_filter_explicit),
                body = stringResource(R.string.oobe_filter_explicit_body),
                checked = config.explicit,
                onCheckedChange = { onConfigChange(config.copy(explicit = it)) }
            )
            FilterSwitchRow(
                index = 1,
                title = stringResource(R.string.oobe_filter_religious),
                body = stringResource(R.string.oobe_filter_religious_body),
                checked = config.religious,
                onCheckedChange = { onConfigChange(config.copy(religious = it)) }
            )
            FilterSwitchRow(
                index = 2,
                title = stringResource(R.string.oobe_filter_ads),
                body = stringResource(R.string.oobe_filter_ads_body),
                checked = config.sponsorSkipEnabled,
                onCheckedChange = { onConfigChange(config.copy(sponsorSkipEnabled = it)) }
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.oobe_mute_style_title),
                style = MaterialTheme.typography.titleMedium
            )
            val options = OobeFilterPresets.muteStyleOptionsFor(config.muteStyle)
            val selectedOption = options.first { it.mode == config.muteStyle }
            ConnectedSingleChoiceGroup(
                options = options,
                selected = selectedOption,
                onSelect = { opt -> onConfigChange(config.copy(muteStyle = opt.mode)) }
            ) { opt ->
                Text(
                    text = stringResource(opt.labelRes),
                    maxLines = 1,
                    style = MaterialTheme.typography.labelLarge
                )
            }
            Text(
                text = stringResource(selectedOption.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showProfanityWords) {
        FilterWordsSheet(
            kind = FilterWordsSheetKind.PROFANITY,
            filters = FilterSettings(
                profanity = config.profanity,
                explicit = config.explicit,
                religious = config.religious
            ),
            onDismiss = { showProfanityWords = false }
        )
    }
}

/** A switch row whose whole surface toggles it: one control for TalkBack, not two. */
@Composable
private fun FilterSwitchRow(
    index: Int,
    title: String,
    body: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    SegmentedListItem(
        onClick = { onCheckedChange(!checked) },
        modifier = Modifier.semantics(mergeDescendants = true) { role = Role.Switch },
        shapes = ListItemDefaults.segmentedShapes(index = index, count = 3),
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        content = { Text(title) },
        supportingContent = { Text(body) },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = null)
        }
    )
}

@Composable
internal fun OobePodcastAndPermissionsStep(
    selectedShowIds: Set<String>,
    onToggleShow: (String) -> Unit,
    onImportOpml: () -> Unit,
    notificationsGranted: Boolean,
    onNotificationsResult: (Boolean) -> Unit,
    analyzeOnlyWhileCharging: Boolean,
    onAnalyzeOnlyWhileChargingChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val powerManager = remember(context) {
        context.getSystemService(PowerManager::class.java)
    }
    val ignoringBatteryOpt = remember(powerManager) {
        powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }

    var grantedState by remember(notificationsGranted) { mutableStateOf(notificationsGranted) }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        grantedState = granted
        onNotificationsResult(granted)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.oobe_shows_title),
                    style = MaterialTheme.typography.headlineMediumEmphasized,
                    modifier = Modifier.oobeHeading()
                )
                Text(
                    text = stringResource(R.string.oobe_shows_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            OutlinedButton(
                onClick = onImportOpml,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.oobe_import_opml))
            }
        }

        item {
            Text(
                text = stringResource(R.string.oobe_starter_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.oobeHeading()
            )
        }

        itemsIndexed(OobeStarterShows.catalog, key = { _, show -> show.id }) { index, show ->
            val checked = show.id in selectedShowIds
            SegmentedListItem(
                onClick = { onToggleShow(show.id) },
                modifier = Modifier.semantics(mergeDescendants = true) { role = Role.Checkbox },
                shapes = ListItemDefaults.segmentedShapes(index = index, count = OobeStarterShows.catalog.size),
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                content = { Text(show.title) },
                supportingContent = { Text("${show.author} · ${stringResource(show.categoryRes)}") },
                trailingContent = {
                    Checkbox(checked = checked, onCheckedChange = null)
                }
            )
        }

        item {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.oobe_permissions_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.oobeHeading()
            )
        }

        item {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Rounded.NotificationsActive,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.oobe_notifications_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = stringResource(R.string.oobe_notifications_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (grantedState) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.oobe_notifications_on),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                val already = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS
                                ) == PackageManager.PERMISSION_GRANTED
                                if (already) {
                                    grantedState = true
                                    onNotificationsResult(true)
                                } else {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.oobe_notifications_allow))
                        }
                    }
                }
            }
        }

        item {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Rounded.BatteryChargingFull,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.oobe_battery_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = stringResource(
                                    if (ignoringBatteryOpt) R.string.oobe_battery_ok else R.string.oobe_battery_limited
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Switch) {
                                onAnalyzeOnlyWhileChargingChange(!analyzeOnlyWhileCharging)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.oobe_charging_only),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = analyzeOnlyWhileCharging,
                            onCheckedChange = null
                        )
                    }

                    if (!ignoringBatteryOpt) {
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                runCatching { context.startActivity(intent) }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.oobe_battery_open))
                        }
                    }
                }
            }
        }
    }
}
