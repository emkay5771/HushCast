package app.podiumpodcasts.podium.ui.route.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.Construction
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.VolunteerActivism
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.podiumpodcasts.podium.BuildConfig
import app.podiumpodcasts.podium.GITHUB_LINK
import app.podiumpodcasts.podium.KOFI_LINK
import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.ui.component.common.BackButton
import app.podiumpodcasts.podium.ui.component.common.ExperimentalBadge
import app.podiumpodcasts.podium.ui.component.settings.SettingsListItem
import app.podiumpodcasts.podium.ui.component.settings.settingsGroup
import app.podiumpodcasts.podium.ui.helper.LocalDatabase
import app.podiumpodcasts.podium.ui.helper.LocalSettingsRepository
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsAppearanceKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsBackgroundActivityKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsDatabaseKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsDebugKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsDownloadsAndStorageKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsHushCastKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsPlaybackKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsPrivacyKey
import app.podiumpodcasts.podium.ui.route.settings.pane.SettingsSynchronizationKey
import app.podiumpodcasts.podium.ui.vm.RoamingWarningDialogState
import app.podiumpodcasts.podium.ui.vm.SettingsViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsRoute(
    onLicenses: () -> Unit,
    onPane: (key: SettingsPaneKey) -> Unit,
    onReplayOobe: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val db = LocalDatabase.current
    val settingsRepository = LocalSettingsRepository.current

    val uriHandler = LocalUriHandler.current

    val vm = viewModel { SettingsViewModel(db, settingsRepository) }

    val updatePodcastsIntervalMinutesState =
        vm.repository.behavior.updatePodcastsIntervalMinutes.collectAsState(60)
    LaunchedEffect(updatePodcastsIntervalMinutesState.value) {
        vm.updateUpdatePodcastsIntervalMinutesSlider(
            updatePodcastsIntervalMinutesState.value
        )
    }

    val deleteDownloadsAfterSecondsState =
        vm.repository.behavior.deleteDownloadsAfterSeconds.collectAsState(-1)
    LaunchedEffect(deleteDownloadsAfterSecondsState.value) {
        vm.updateDeleteDownloadsAfterSlider(
            deleteDownloadsAfterSecondsState.value
        )
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scope = rememberCoroutineScope()
    val devMode by settingsRepository.hushCast.devMode.collectAsState(initial = false)
    val versionTapCount = remember { androidx.compose.runtime.mutableIntStateOf(0) }

    Scaffold(
        Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            CenterAlignedTopAppBar(
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    BackButton {
                        onBack()
                    }
                },
                title = {
                    Text(stringResource(R.string.route_settings))
                }
            )
        }
    ) { inset ->
        val aboutHeader = stringResource(R.string.route_settings_about)

        LazyColumn(
            Modifier
                .padding(inset)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),

            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
        ) {

            settingsGroup(header = "HushCast", key = "hushcast", spaceAbove = 0.dp) {
                row { pos ->
                    val wordMuting by settingsRepository.hushCast.wordMutingEnabled.collectAsState(initial = true)
                    val adPolicy by settingsRepository.hushCast.adPolicyMode.collectAsState(initial = app.hushcast.automute.dsp.AdPolicyMode.AUTO_SKIP)
                    val workerConfigured = remember {
                        app.hushcast.automute.engine.HushCastPrefs.isWorkerActive(context)
                    }
                    val modelsReady = remember { app.hushcast.automute.engine.ModelManager(context).areAllModelsReady() }
                    // Same wording as the HushCast page's status: name the worker that's in use.
                    val whereLabel = when {
                        workerConfigured && app.hushcast.automute.engine.HushCastPrefs.getWorkerMode(context) ==
                            app.hushcast.automute.engine.WorkerMode.HUSHCAST_CLOUD -> "HushCast Cloud"
                        workerConfigured -> "BYO Desktop / Modal"
                        modelsReady -> "This phone"
                        else -> null
                    }
                    val statusDesc = if (whereLabel == null) {
                        "Set up muting, sponsor skipping & processing"
                    } else {
                        val mStr = if (wordMuting) "Muting on" else "Muting off"
                        val sStr = when (adPolicy) {
                            app.hushcast.automute.dsp.AdPolicyMode.AUTO_SKIP -> "Skipping on"
                            app.hushcast.automute.dsp.AdPolicyMode.MARK_ONLY -> "Marking only"
                            app.hushcast.automute.dsp.AdPolicyMode.OFF -> "Skipping off"
                        }
                        "$mStr · $sStr · $whereLabel"
                    }
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.AutoMirrored.Rounded.VolumeOff,
                                contentDescription = ""
                            )
                        },
                        label = "HushCast",
                        description = statusDesc,
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsHushCastKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.AutoAwesome,
                                contentDescription = ""
                            )
                        },
                        label = stringResource(R.string.settings_setup_wizard),
                        description = stringResource(R.string.settings_setup_wizard_description),
                        index = pos.index,
                        count = pos.count,
                        onClick = onReplayOobe
                    )
                }
            }


            settingsGroup(key = "main") {
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.ColorLens,
                                stringResource(R.string.route_settings_appearance)
                            )
                        },
                        label = stringResource(R.string.route_settings_appearance),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsAppearanceKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.PlayArrow,
                                stringResource(R.string.route_settings_playback)
                            )
                        },
                        label = stringResource(R.string.route_settings_playback),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsPlaybackKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Storage,
                                stringResource(R.string.route_settings_database_and_backup)
                            )
                        },
                        label = stringResource(R.string.route_settings_database_and_backup),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsDatabaseKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Construction,
                                "Updates & notifications"
                            )
                        },
                        label = "Updates & notifications",
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsBackgroundActivityKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Download,
                                stringResource(R.string.route_settings_downloads_and_storage)
                            )
                        },
                        label = stringResource(R.string.route_settings_downloads_and_storage),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsDownloadsAndStorageKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Sync,
                                stringResource(R.string.route_settings_synchronization)
                            )
                        },
                        label = stringResource(R.string.route_settings_synchronization),
                        trailingContent = {
                            ExperimentalBadge()
                        },
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsSynchronizationKey())
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Visibility,
                                stringResource(R.string.route_settings_privacy)
                            )
                        },
                        label = stringResource(R.string.route_settings_privacy),
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onPane(SettingsPrivacyKey())
                        }
                    )
                }
            }



            settingsGroup(header = aboutHeader, key = "about") {
                row { pos ->
                    val version = remember {
                        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                        Pair(packageInfo.versionName, packageInfo.longVersionCode)
                    }

                    SettingsListItem(
                        icon = {
                            Icon(
                                painterResource(R.drawable.ic_notification_icon),
                                contentDescription = "",
                                modifier = Modifier.size(24.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        },
                        label = stringResource(R.string.app_name),
                        description = "v${version.first} (${version.second})",
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            versionTapCount.intValue++
                            if (versionTapCount.intValue >= 7 && !devMode) {
                                scope.launch { settingsRepository.hushCast.setDevMode(true) }
                                android.widget.Toast.makeText(context, "Developer mode enabled", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Code,
                                contentDescription = ""
                            )
                        },
                        label = "Source code",
                        description = "View HushCast on GitHub",
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            uriHandler.openUri("https://github.com/emkay5771/HushCast")
                        }
                    )
                }
                row { pos ->
                    SettingsListItem(
                        icon = {
                            Icon(
                                Icons.Rounded.Balance,
                                contentDescription = ""
                            )
                        },
                        label = "Open-source licenses",
                        description = "See used software and their licenses",
                        index = pos.index,
                        count = pos.count,
                        onClick = {
                            onLicenses()
                        }
                    )
                }
                if (BuildConfig.ALLOW_DONATIONS) {
                    row { pos ->
                        SettingsListItem(
                            icon = {
                                Icon(
                                    Icons.Rounded.VolunteerActivism,
                                    contentDescription = ""
                                )
                            },
                            label = "Support HushCast on Ko-fi",
                            description = "Help keep HushCast free and open source — buy me a coffee :)",
                            index = pos.index,
                            count = pos.count,
                            onClick = {
                                uriHandler.openUri(KOFI_LINK)
                            }
                        )
                    }
                }
            }

            if (devMode) {
                settingsGroup(key = "debug") {
                    row { pos ->
                        SettingsListItem(
                            icon = {
                                Icon(Icons.Rounded.Work, "Debug")
                            },
                            label = "Debug",
                            index = pos.index,
                            count = pos.count,
                            onClick = {
                                onPane(SettingsDebugKey())
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RoamingWarningDialog(vm: SettingsViewModel) {
    val scope = rememberCoroutineScope()

    val context = LocalContext.current
    val db = LocalDatabase.current

    if(vm.roamingWarningDialogState.value != RoamingWarningDialogState.Hide) AlertDialog(
        onDismissRequest = {
            vm.roamingWarningDialogState.value = RoamingWarningDialogState.Hide
        },

        icon = {
            Icon(Icons.Rounded.Warning, contentDescription = null)
        },
        title = {
            Text(
                when (vm.roamingWarningDialogState.value) {
                    is RoamingWarningDialogState.ShowDownload -> "Download while roaming?"
                    else -> "Refresh podcasts while roaming?"
                }
            )
        },
        text = {
            Text(stringResource(R.string.route_settings_roaming_warning_description))
        },

        containerColor = MaterialTheme.colorScheme.errorContainer,
        iconContentColor = MaterialTheme.colorScheme.error,
        titleContentColor = MaterialTheme.colorScheme.onErrorContainer,
        textContentColor = MaterialTheme.colorScheme.onErrorContainer,

        dismissButton = {
            TextButton(
                onClick = {
                    vm.roamingWarningDialogState.value = RoamingWarningDialogState.Hide
                },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Text("Cancel")
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        when(vm.roamingWarningDialogState.value) {
                            is RoamingWarningDialogState.ShowUpdate -> {
                                vm.repository.behavior.setUpdatePodcastsInRoaming(true)
                                vm.requeueUpdates(context)
                            }

                            is RoamingWarningDialogState.ShowDownload -> {
                                vm.repository.behavior.setDownloadInRoaming(true)
                                vm.requeueDownloads(context, db)
                            }
                        }

                        vm.roamingWarningDialogState.value = RoamingWarningDialogState.Hide
                    }
                },

                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) {
                Text("Allow")
            }
        }
    )
}