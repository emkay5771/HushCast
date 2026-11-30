@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package app.podiumpodcasts.podium.ui.route.oobe

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.hushcast.automute.desktop.DesktopWorkerClient
import app.hushcast.automute.desktop.DesktopWorkerDiscovery
import app.hushcast.automute.dsp.MuteActionMode
import app.hushcast.automute.engine.HushCastPrefs
import app.hushcast.automute.engine.ModelManager
import app.hushcast.automute.matcher.ProfanityLevel
import app.hushcast.automute.storage.AutoMuteDatabase
import app.hushcast.automute.worker.ModelDownloadWorker
import app.hushcast.automute.worker.RuleReevaluationWorker
import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.background.HushCastEngineBridge
import app.podiumpodcasts.podium.billing.HushCastCloudFeature
import app.podiumpodcasts.podium.manager.PodcastManager
import app.podiumpodcasts.podium.ui.helper.LocalDatabase
import app.podiumpodcasts.podium.ui.helper.LocalSettingsRepository
import app.podiumpodcasts.podium.ui.theme.AppMotion
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The setup wizard.  It starts from the user's current settings and saves only what they
 * change, when they move on from a step: tapping a card never changes anything by itself, and
 * replaying the wizard from Settings can't reset a choice the user doesn't touch.
 */
@Composable
fun OobeRoute(
    onComplete: () -> Unit,
    onOpenCloudPaywall: () -> Unit = {},
    onImportOpml: () -> Unit = {},
    cloudPlanActivatedSignal: Int = 0,
    cloudLocalFreeSignal: Int = 0
) {
    val context = LocalContext.current
    val db = LocalDatabase.current
    // Configuration-aware resources for text set from callbacks (lint: LocalContextGetResourceValueCall).
    val resources = LocalResources.current
    val settingsRepository = LocalSettingsRepository.current
    val scope = rememberCoroutineScope()
    val cloudOffered = HushCastCloudFeature.enabled

    val modelManager = remember(context) { ModelManager(context.applicationContext) }
    var modelsReady by remember { mutableStateOf(modelManager.areAllModelsReady()) }

    // Own computer pairing: prefilled from what is already saved.
    var workerUrl by rememberSaveable { mutableStateOf(HushCastPrefs.getSelfHostedWorkerUrl(context)) }
    var workerToken by rememberSaveable { mutableStateOf(HushCastPrefs.getSelfHostedWorkerToken(context)) }
    var workerStatus by rememberSaveable { mutableStateOf<String?>(null) }
    var workerBusy by remember { mutableStateOf(false) }

    var currentStep by rememberSaveable { mutableStateOf(OobeStep.WELCOME) }
    var selectedAiMode by rememberSaveable {
        mutableStateOf(
            OobeStepNavigator.initialAiMode(
                workerMode = HushCastPrefs.getWorkerMode(context),
                selfHostedUrlSet = HushCastPrefs.getSelfHostedWorkerUrl(context).isNotBlank(),
                modelsReady = modelsReady,
                cloudOffered = cloudOffered
            )
        )
    }
    // A computer that is already paired counts as checked.
    var workerVerified by rememberSaveable { mutableStateOf(selectedAiMode == OobeAiMode.OWN_COMPUTER) }

    LaunchedEffect(cloudPlanActivatedSignal) {
        if (cloudPlanActivatedSignal > 0) selectedAiMode = OobeAiMode.HUSHCAST_CLOUD
    }
    LaunchedEffect(cloudLocalFreeSignal) {
        if (cloudLocalFreeSignal > 0) selectedAiMode = OobeAiMode.ON_DEVICE
    }

    // On-device models: downloaded by ModelDownloadWorker, so the download has a notification,
    // waits for Wi-Fi by itself, and keeps going after the wizard (or the app) is closed.
    var modelDownloadSkipped by rememberSaveable { mutableStateOf(false) }
    var downloadPausedByUser by rememberSaveable { mutableStateOf(false) }
    var allowCellularOverride by rememberSaveable { mutableStateOf(false) }
    var gateRefreshNonce by remember { mutableIntStateOf(0) }
    val workManager = remember(context) { WorkManager.getInstance(context.applicationContext) }
    val downloadWork by remember(workManager) {
        workManager.getWorkInfosForUniqueWorkFlow(ModelDownloadWorker.UNIQUE_NAME)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val latestDownload = downloadWork.firstOrNull { !it.state.isFinished } ?: downloadWork.lastOrNull()
    val downloadState = latestDownload?.state
    val downloadQueued = downloadState == WorkInfo.State.ENQUEUED ||
        downloadState == WorkInfo.State.RUNNING ||
        downloadState == WorkInfo.State.BLOCKED
    val downloadBytes = latestDownload?.progress?.getLong(ModelDownloadWorker.KEY_BYTES_DONE, 0L) ?: 0L

    LaunchedEffect(downloadState) {
        if (downloadState == WorkInfo.State.SUCCEEDED) {
            modelsReady = modelManager.areAllModelsReady()
        }
        gateRefreshNonce++
    }

    val gateEval = remember(gateRefreshNonce, allowCellularOverride, modelsReady) {
        OobeDownloadGate.evaluate(
            availableStorageBytes = queryAvailableStorageBytes(context),
            isUnmeteredWifi = isUnmeteredWifiConnected(context),
            allowCellularOverride = allowCellularOverride,
            modelsAlreadyReady = modelsReady
        )
    }

    fun startModelDownload(policy: ExistingWorkPolicy) {
        downloadPausedByUser = false
        ModelDownloadWorker.enqueue(
            context = context.applicationContext,
            includeAdModels = true,
            allowMetered = allowCellularOverride,
            policy = policy
        )
    }

    // Entering the download step starts the download (it waits for Wi-Fi unless the user allows
    // mobile data), unless the user paused it, chose to download later, or space is short.
    LaunchedEffect(currentStep, gateEval.status) {
        if (currentStep == OobeStep.MODEL_DOWNLOAD &&
            !modelsReady &&
            !downloadPausedByUser &&
            !modelDownloadSkipped &&
            gateEval.status != OobeDownloadGate.Status.LOW_STORAGE
        ) {
            startModelDownload(ExistingWorkPolicy.KEEP)
        }
    }

    // Filters: start from what the user has now (a new install: everything off).
    var filterConfig by rememberSaveable(stateSaver = OobeFilterConfigSaver) {
        mutableStateOf<OobeFilterConfig?>(null)
    }
    var savedFilterConfig by rememberSaveable(stateSaver = OobeFilterConfigSaver) {
        mutableStateOf<OobeFilterConfig?>(null)
    }
    LaunchedEffect(Unit) {
        if (savedFilterConfig == null) {
            val current = OobeFilterPresets.fromCurrent(
                filters = HushCastPrefs.getFilterSettings(context),
                muteStyle = settingsRepository.hushCast.muteActionMode.first(),
                adPolicy = settingsRepository.hushCast.adPolicyMode.first()
            )
            savedFilterConfig = current
            if (filterConfig == null) filterConfig = current
        }
    }

    // Starter shows & permissions
    var selectedShowIds by rememberSaveable(stateSaver = StringSetSaver) {
        mutableStateOf(setOf())
    }
    var analyzeOnlyWhileCharging by rememberSaveable {
        mutableStateOf(HushCastPrefs.isAnalyzeOnlyWhileCharging(context))
    }
    var notificationsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var finishing by remember { mutableStateOf(false) }

    /** Saves the AI choice, only if it differs from what is set now. */
    fun applyAiModeChoice() {
        val mode = selectedAiMode ?: return
        if (mode == OobeAiMode.OWN_COMPUTER && !workerVerified) return
        val target = OobeStepNavigator.workerModeFor(mode)
        if (HushCastPrefs.getWorkerMode(context) != target) {
            HushCastPrefs.setWorkerMode(context, target)
        }
    }

    /** Saves only the filter settings the user changed in this step. */
    suspend fun persistFilterChanges() {
        val edited = filterConfig ?: return
        val saved = savedFilterConfig ?: return
        if (edited == saved) return

        val filtersChanged = edited.profanity != saved.profanity ||
            edited.explicit != saved.explicit ||
            edited.religious != saved.religious
        if (filtersChanged) {
            HushCastPrefs.setFilterSettings(context, OobeFilterPresets.toFilterSettings(edited))
            val hasOwnWords = withContext(Dispatchers.IO) {
                AutoMuteDatabase.getInstance(context).dao().getAllRules().any { it.enabled }
            }
            val mutingOn = OobeFilterPresets.wordMutingEnabled(edited, hasOwnWords)
            settingsRepository.hushCast.setWordMutingEnabled(mutingOn)
            HushCastEngineBridge.wordMutingEnabled = mutingOn
        }
        if (edited.muteStyle != saved.muteStyle) {
            settingsRepository.hushCast.setMuteActionMode(edited.muteStyle)
            HushCastEngineBridge.defaultActionMode = edited.muteStyle
        }
        if (edited.sponsorSkipEnabled != saved.sponsorSkipEnabled) {
            val policy = OobeFilterPresets.adPolicyFor(
                sponsorSkipEnabled = edited.sponsorSkipEnabled,
                current = settingsRepository.hushCast.adPolicyMode.first()
            )
            settingsRepository.hushCast.setAdPolicyMode(policy)
            HushCastEngineBridge.defaultAdPolicy = policy
        }
        if (filtersChanged) {
            // Re-match stored transcripts with the new filters, as Settings does.
            RuleReevaluationWorker.enqueue(context = context, defaultActionMode = edited.muteStyle)
        }
        savedFilterConfig = edited
    }

    /** Skip: keeps whatever was already saved, and lets a running download finish. */
    fun skipOobe() {
        if (finishing) return
        finishing = true
        scope.launch {
            settingsRepository.hushCast.setOobeCompleted(true)
            finishing = false
            onComplete()
        }
    }

    fun finishOobe() {
        if (finishing) return
        finishing = true
        scope.launch {
            runCatching { persistFilterChanges() }
            if (selectedShowIds.isNotEmpty()) {
                val shows = OobeStarterShows.selectedShows(selectedShowIds)
                val manager = PodcastManager(db)
                val failed = withContext(Dispatchers.IO) {
                    shows.count { show -> runCatching { manager.addPodcast(show.feedUrl, null) }.isFailure }
                }
                if (failed > 0) {
                    Toast.makeText(context, R.string.oobe_shows_add_failed, Toast.LENGTH_LONG).show()
                }
            }
            settingsRepository.hushCast.setOobeCompleted(true)
            finishing = false
            onComplete()
        }
    }

    /** Checks the address and the access token, the same way Settings does. */
    fun verifyWorker(urlToVerify: String, tokenToVerify: String) {
        val trimmedUrl = urlToVerify.trim().trimEnd('/')
        val trimmedToken = tokenToVerify.trim()
        if (trimmedUrl.isBlank()) return
        workerBusy = true
        workerVerified = false
        workerStatus = resources.getString(R.string.oobe_status_connecting)
        scope.launch {
            try {
                val health = runCatching {
                    DesktopWorkerClient.healthCheck(trimmedUrl, trimmedToken)
                }.getOrNull()
                if (health == null) {
                    workerStatus = resources.getString(R.string.oobe_status_unreachable)
                    return@launch
                }
                val authError = runCatching {
                    DesktopWorkerClient.listReadyEpisodes(trimmedUrl, trimmedToken)
                }.exceptionOrNull()
                if (authError != null) {
                    workerStatus = resources.getString(R.string.oobe_status_auth_failed, health.hostname)
                    return@launch
                }
                HushCastPrefs.setSelfHostedWorkerUrl(context, trimmedUrl)
                HushCastPrefs.setSelfHostedWorkerToken(context, trimmedToken)
                workerVerified = true
                workerStatus = resources.getString(R.string.oobe_status_connected, health.hostname)
            } finally {
                workerBusy = false
            }
        }
    }

    val prevStep = OobeStepNavigator.previousStep(currentStep, selectedAiMode)
    BackHandler(enabled = !finishing && prevStep != null) {
        prevStep?.let { currentStep = it }
    }

    val snapshot = OobeStateSnapshot(
        currentStep = currentStep,
        selectedAiMode = selectedAiMode,
        modelsReady = modelsReady,
        modelDownloadSkipped = modelDownloadSkipped,
        modelDownloadQueued = downloadQueued,
        workerUrl = workerUrl,
        workerVerified = workerVerified
    )
    val canProceed = OobeStepNavigator.canProceed(snapshot) && !finishing
    val nextStep = OobeStepNavigator.nextStep(currentStep, selectedAiMode)
    val progress = OobeStepNavigator.progressFraction(currentStep, selectedAiMode)
    val stepLabel = stringResource(
        R.string.oobe_step_progress,
        OobeStepNavigator.stepNumber(currentStep, selectedAiMode),
        OobeStepNavigator.visibleSteps(selectedAiMode).size
    )

    Scaffold(
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(currentStep.titleRes),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { skipOobe() },
                        enabled = !finishing
                    ) {
                        Text(stringResource(R.string.oobe_skip))
                    }
                }
                LinearWavyProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { stateDescription = stepLabel }
                )
            }
        },
        bottomBar = {
            Surface(tonalElevation = 2.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (prevStep != null) {
                        TextButton(
                            onClick = { currentStep = prevStep },
                            enabled = !finishing
                        ) {
                            Text(stringResource(R.string.oobe_back))
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }

                    Button(
                        enabled = canProceed,
                        onClick = {
                            when (currentStep) {
                                OobeStep.AI_MODE -> applyAiModeChoice()
                                OobeStep.CONTENT_FILTERS -> scope.launch { runCatching { persistFilterChanges() } }
                                else -> Unit
                            }
                            if (nextStep != null) {
                                currentStep = nextStep
                            } else {
                                finishOobe()
                            }
                        }
                    ) {
                        if (finishing) {
                            CircularProgressIndicator(
                                modifier = Modifier.width(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            stringResource(if (nextStep == null) R.string.oobe_finish else R.string.oobe_next)
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AnimatedContent(
                targetState = currentStep,
                transitionSpec = AppMotion.contentSwap(),
                label = "oobe_step_transition"
            ) { step ->
                when (step) {
                    OobeStep.WELCOME -> OobeWelcomeStep(cloudOffered = cloudOffered)

                    OobeStep.AI_MODE -> OobeAiModeStep(
                        selectedMode = selectedAiMode,
                        cloudOffered = cloudOffered,
                        onSelectMode = { mode -> selectedAiMode = mode },
                        onOpenCloudPaywall = onOpenCloudPaywall,
                        workerUrl = workerUrl,
                        workerToken = workerToken,
                        workerStatus = workerStatus,
                        workerBusy = workerBusy,
                        workerVerified = workerVerified,
                        onWorkerUrlChange = {
                            workerUrl = it
                            workerVerified = false
                        },
                        onWorkerTokenChange = {
                            workerToken = it
                            workerVerified = false
                        },
                        onScanQr = {
                            workerBusy = true
                            workerStatus = resources.getString(R.string.oobe_status_opening_scanner)
                            val options = GmsBarcodeScannerOptions.Builder()
                                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                                .build()
                            GmsBarcodeScanning.getClient(context, options)
                                .startScan()
                                .addOnSuccessListener { barcode ->
                                    val parsed = OobeWorkerPairingParser.parse(barcode.rawValue.orEmpty())
                                    if (parsed == null) {
                                        workerStatus = resources.getString(R.string.oobe_status_qr_unrecognized)
                                        workerBusy = false
                                    } else {
                                        workerUrl = parsed.url
                                        if (parsed.token.isNotBlank()) workerToken = parsed.token
                                        verifyWorker(parsed.url, parsed.token.ifBlank { workerToken })
                                    }
                                }
                                .addOnCanceledListener {
                                    workerStatus = resources.getString(R.string.oobe_status_qr_cancelled)
                                    workerBusy = false
                                }
                                .addOnFailureListener {
                                    workerStatus = resources.getString(R.string.oobe_status_qr_unavailable)
                                    workerBusy = false
                                }
                        },
                        onFindOnWifi = {
                            workerBusy = true
                            workerStatus = resources.getString(R.string.oobe_status_searching)
                            scope.launch {
                                val found = DesktopWorkerDiscovery.discoverFirst(context)
                                if (found == null) {
                                    workerBusy = false
                                    workerStatus = resources.getString(R.string.oobe_status_not_found)
                                } else {
                                    workerUrl = found.url
                                    verifyWorker(found.url, workerToken)
                                }
                            }
                        },
                        onVerifyWorker = { verifyWorker(workerUrl, workerToken) }
                    )

                    OobeStep.MODEL_DOWNLOAD -> OobeModelDownloadStep(
                        gateEval = gateEval,
                        downloadState = downloadState,
                        bytesDone = downloadBytes,
                        pausedByUser = downloadPausedByUser,
                        allowCellular = allowCellularOverride,
                        cloudOffered = cloudOffered,
                        onStart = { startModelDownload(ExistingWorkPolicy.REPLACE) },
                        onPause = {
                            downloadPausedByUser = true
                            ModelDownloadWorker.cancel(context.applicationContext)
                        },
                        onAllowCellular = {
                            allowCellularOverride = true
                            // Restart with the mobile-data constraint lifted; it resumes the
                            // partial file.
                            ModelDownloadWorker.enqueue(
                                context = context.applicationContext,
                                includeAdModels = true,
                                allowMetered = true,
                                policy = ExistingWorkPolicy.REPLACE
                            )
                            downloadPausedByUser = false
                            gateRefreshNonce++
                        },
                        onSwitchToCloud = {
                            ModelDownloadWorker.cancel(context.applicationContext)
                            selectedAiMode = OobeAiMode.HUSHCAST_CLOUD
                            currentStep = OobeStep.AI_MODE
                        },
                        onDownloadLater = {
                            ModelDownloadWorker.cancel(context.applicationContext)
                            modelDownloadSkipped = true
                            OobeStepNavigator.nextStep(OobeStep.MODEL_DOWNLOAD, selectedAiMode)?.let {
                                currentStep = it
                            }
                        },
                        onRefreshChecks = { gateRefreshNonce++ }
                    )

                    OobeStep.CONTENT_FILTERS -> OobeContentFilterStep(
                        config = filterConfig ?: OobeFilterConfig(
                            profanity = ProfanityLevel.OFF,
                            muteStyle = MuteActionMode.HARD_SILENCE
                        ),
                        onConfigChange = { filterConfig = it }
                    )

                    OobeStep.PODCAST_AND_PERMISSIONS -> OobePodcastAndPermissionsStep(
                        selectedShowIds = selectedShowIds,
                        onToggleShow = { id ->
                            selectedShowIds = OobeStarterShows.toggleSelection(selectedShowIds, id)
                        },
                        onImportOpml = onImportOpml,
                        notificationsGranted = notificationsGranted,
                        onNotificationsResult = { granted ->
                            notificationsGranted = granted
                            if (granted) {
                                scope.launch {
                                    settingsRepository.behavior.setEnableNewEpisodeNotifications(true)
                                }
                            }
                        },
                        analyzeOnlyWhileCharging = analyzeOnlyWhileCharging,
                        onAnalyzeOnlyWhileChargingChange = { enabled ->
                            analyzeOnlyWhileCharging = enabled
                            HushCastPrefs.setAnalyzeOnlyWhileCharging(context, enabled)
                        }
                    )
                }
            }
        }
    }
}

/** Marks a step's headline as a heading for TalkBack. */
internal fun Modifier.oobeHeading(): Modifier = semantics { heading() }

private fun queryAvailableStorageBytes(context: Context): Long = runCatching {
    val dir = context.noBackupFilesDir ?: context.filesDir
    StatFs(dir.absolutePath).availableBytes
}.getOrDefault(0L)

private fun isUnmeteredWifiConnected(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
}

/** Saves a nullable filter config (null until the current settings are loaded). */
private val OobeFilterConfigSaver: Saver<OobeFilterConfig?, Any> = listSaver(
    save = { cfg ->
        if (cfg == null) {
            emptyList()
        } else {
            listOf(
                cfg.profanity.name,
                cfg.explicit.toString(),
                cfg.religious.toString(),
                cfg.sponsorSkipEnabled.toString(),
                cfg.muteStyle.name
            )
        }
    },
    restore = { saved ->
        if (saved.size < 5) {
            null
        } else {
            val profanity = runCatching { ProfanityLevel.valueOf(saved[0]) }.getOrNull()
            val muteStyle = runCatching { MuteActionMode.valueOf(saved[4]) }.getOrNull()
            if (profanity == null || muteStyle == null) {
                null
            } else {
                OobeFilterConfig(
                    profanity = profanity,
                    explicit = saved[1].toBooleanStrictOrNull() ?: false,
                    religious = saved[2].toBooleanStrictOrNull() ?: false,
                    sponsorSkipEnabled = saved[3].toBooleanStrictOrNull() ?: true,
                    muteStyle = muteStyle
                )
            }
        }
    }
)

private val StringSetSaver = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() }
)
