package app.podiumpodcasts.podium.ui.route.settings.pane

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ExploreOff
import androidx.compose.material.icons.rounded.Policy
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.hushcast.automute.engine.HushCastPrefs
import app.hushcast.automute.engine.WorkerMode
import app.podiumpodcasts.podium.DATA_SAFETY_URL
import app.podiumpodcasts.podium.PRIVACY_POLICY_URL
import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.TERMS_OF_SERVICE_URL
import app.podiumpodcasts.podium.billing.HushCastBillingGraph
import app.podiumpodcasts.podium.billing.HushCastCloudFeature
import app.podiumpodcasts.podium.ui.component.settings.SettingsListItem
import app.podiumpodcasts.podium.ui.component.settings.SettingsSwitchListItem
import app.podiumpodcasts.podium.ui.component.settings.settingsGroup
import app.podiumpodcasts.podium.ui.helper.LocalDatabase
import app.podiumpodcasts.podium.ui.helper.LocalSettingsRepository
import app.podiumpodcasts.podium.ui.route.settings.SettingsPaneKey
import app.podiumpodcasts.podium.ui.vm.SettingsViewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@kotlinx.parcelize.Parcelize
@Serializable
class SettingsPrivacyKey : SettingsPaneKey()

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SettingsPrivacyPane(
    navigationIcon: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Configuration-aware resources for text set from callbacks (lint: LocalContextGetResourceValueCall).
    val resources = LocalResources.current
    val uriHandler = LocalUriHandler.current
    val snackbarHostState = remember { SnackbarHostState() }

    val db = LocalDatabase.current
    val settingsRepository = LocalSettingsRepository.current
    val cloudOffered = HushCastCloudFeature.enabled
    val entitlementRepo = remember(context) { HushCastBillingGraph.entitlementRepository(context) }

    val vm = viewModel { SettingsViewModel(db, settingsRepository) }
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }
    var isDeletingAccount by remember { mutableStateOf(false) }

    if (showDeleteConfirmDialog) {
        AlertDialog(
            onDismissRequest = {
                if (!isDeletingAccount) showDeleteConfirmDialog = false
            },
            icon = {
                Icon(
                    Icons.Rounded.DeleteForever,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text(stringResource(R.string.privacy_cloud_delete_title)) },
            text = { Text(stringResource(R.string.privacy_cloud_delete_text)) },
            confirmButton = {
                TextButton(
                    enabled = !isDeletingAccount,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    onClick = {
                        isDeletingAccount = true
                        scope.launch {
                            val result = entitlementRepo.deleteCloudAccount()
                            isDeletingAccount = false
                            showDeleteConfirmDialog = false
                            result.onSuccess {
                                if (HushCastPrefs.getWorkerMode(context) == WorkerMode.HUSHCAST_CLOUD) {
                                    HushCastPrefs.setWorkerMode(context, WorkerMode.OFF)
                                }
                                snackbarHostState.showSnackbar(resources.getString(R.string.privacy_cloud_deleted))
                            }.onFailure {
                                snackbarHostState.showSnackbar(resources.getString(R.string.privacy_cloud_delete_failed))
                            }
                        }
                    }
                ) {
                    Text(
                        stringResource(
                            if (isDeletingAccount) R.string.privacy_cloud_deleting else R.string.privacy_cloud_delete_confirm
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeletingAccount,
                    onClick = { showDeleteConfirmDialog = false }
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                navigationIcon = navigationIcon,
                title = {
                    Text(stringResource(R.string.route_settings_privacy))
                }
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        }
    ) {
        LazyColumn(
            Modifier
                .padding(it)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
        ) {
            settingsGroup(spaceAbove = 0.dp) {
                row { pos ->
                    val disableApplePodcastsApi =
                        vm.repository.privacy.disableApplePodcastsApi.collectAsState(false)

                    SettingsSwitchListItem(
                        checked = disableApplePodcastsApi.value,
                        onCheckedChange = {
                            scope.launch {
                                vm.repository.privacy.setDisableApplePodcastsApi(it)
                            }
                        },
                        icon = {
                            Icon(Icons.Rounded.ExploreOff, "")
                        },
                        label = stringResource(R.string.route_settings_privacy_disable_apple_podcasts_api),
                        description = stringResource(R.string.route_settings_privacy_disable_apple_podcasts_api_description),
                        index = pos.index,
                        count = pos.count
                    )
                }
            }

            settingsGroup(header = resources.getString(R.string.privacy_section_data)) {
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(Icons.Rounded.CloudDone, contentDescription = null)
                        },
                        label = stringResource(R.string.privacy_data_title),
                        // Says exactly what leaves the phone, and nothing it can't promise.
                        description = stringResource(
                            if (cloudOffered) R.string.privacy_data_body_cloud else R.string.privacy_data_body_device
                        ),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            uriHandler.openUri(DATA_SAFETY_URL)
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(Icons.Rounded.Policy, contentDescription = null)
                        },
                        label = stringResource(R.string.privacy_policy),
                        description = stringResource(R.string.privacy_policy_body),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            uriHandler.openUri(PRIVACY_POLICY_URL)
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(Icons.Rounded.Description, contentDescription = null)
                        },
                        label = stringResource(R.string.privacy_terms),
                        description = stringResource(
                            if (cloudOffered) R.string.privacy_terms_body_cloud else R.string.privacy_terms_body
                        ),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            uriHandler.openUri(TERMS_OF_SERVICE_URL)
                        }
                    )
                }
            }

            // Only once the cloud is offered: without it there is no cloud account to delete.
            if (cloudOffered) settingsGroup(header = resources.getString(R.string.privacy_cloud_section)) {
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                        },
                        label = stringResource(R.string.privacy_cloud_delete),
                        description = stringResource(R.string.privacy_cloud_delete_body),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            showDeleteConfirmDialog = true
                        }
                    )
                }
            }
        }
    }
}