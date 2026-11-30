package app.podiumpodcasts.podium.billing

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hushcast.automute.desktop.CloudEntitlementState
import app.hushcast.automute.engine.HushCastPrefs
import app.hushcast.automute.engine.WorkerMode
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PaywallSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    onPlanActivated: (CloudEntitlementState) -> Unit = {},
    onSelectLocalFree: () -> Unit = {}
) {
    if (!visible) return

    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    val entitlementRepo = remember(context) { HushCastBillingGraph.entitlementRepository(context) }
    val billingProvider = remember(context) { HushCastBillingGraph.billingProvider(context) }

    val entitlement by entitlementRepo.entitlementState.collectAsStateWithLifecycle()
    val plans by billingProvider.availablePlans.collectAsStateWithLifecycle()

    var selectedPlanId by remember(entitlement.planId) {
        mutableStateOf(
            when {
                entitlement.isQuotaExhausted -> HushCastPlans.PLAN_TOPUP_20H
                entitlement.planId == HushCastPlans.PLAN_FREE || entitlement.status == "EXPIRED" -> HushCastPlans.PLAN_TRIAL
                else -> HushCastPlans.PLAN_PLUS
            }
        )
    }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        billingProvider.refreshCatalog()
        entitlementRepo.refreshEntitlement()
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cloud,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Column {
                    Text(
                        text = "HushCast Cloud",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Instant cloud transcription & sponsor skipping — no phone battery drain or big downloads.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (entitlement.status == "ACTIVE" || entitlement.status == "GRACE" || entitlement.totalAvailableSeconds > 0) {
                CloudUsageMeterCard(entitlement = entitlement)
            }

            PlanPicker(
                plans = plans,
                selectedPlanId = selectedPlanId,
                currentPlanId = entitlement.planId,
                enabled = !busy,
                onSelect = {
                    selectedPlanId = it
                    errorMessage = null
                    statusMessage = null
                }
            )

            errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            statusMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            val selectedPlan = plans.firstOrNull { it.id == selectedPlanId }
            Button(
                enabled = !busy && selectedPlan != null,
                onClick = {
                    val plan = selectedPlan ?: return@Button
                    errorMessage = null
                    statusMessage = null
                    if (plan.kind == BillingKind.FREE_LOCAL) {
                        // Leave the processing mode as it is: this must never turn off a
                        // working self-hosted worker.
                        onSelectLocalFree()
                        onDismiss()
                        return@Button
                    }
                    val hostActivity = activity
                    if (hostActivity == null) {
                        errorMessage = "Unable to launch purchase flow without an active screen."
                        return@Button
                    }
                    busy = true
                    scope.launch {
                        when (val result = billingProvider.launchPurchase(hostActivity, plan.id)) {
                            is PurchaseResult.Success -> {
                                useCloudAfterPurchase(context)
                                statusMessage = "HushCast Cloud is active!"
                                onPlanActivated(result.entitlement)
                                onDismiss()
                            }
                            is PurchaseResult.PendingExternalCheckout -> {
                                statusMessage = "Complete checkout in your browser, then tap Restore purchases."
                            }
                            PurchaseResult.Cancelled -> {
                                statusMessage = "Purchase cancelled."
                            }
                            is PurchaseResult.Failure -> {
                                errorMessage = result.message
                            }
                        }
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) {
                    LoadingIndicator(modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    when (selectedPlan?.id) {
                        HushCastPlans.PLAN_TRIAL -> "Start 4-hour free trial"
                        HushCastPlans.PLAN_FREE -> "Use Free Local / BYO"
                        HushCastPlans.PLAN_TOPUP_20H -> "Buy 20-hour top-up (${selectedPlan.priceLabel})"
                        null -> "Continue"
                        else -> "Subscribe to ${selectedPlan.title} (${selectedPlan.priceLabel})"
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        errorMessage = null
                        scope.launch {
                            billingProvider.restorePurchases().fold(
                                onSuccess = { restored ->
                                    if (restored.hasActiveCloudAccess) {
                                        // Restoring only brings the plan back; it doesn't
                                        // change where episodes are processed.
                                        statusMessage = "Restored ${restored.planId} (${formatCloudDuration(restored.remainingSeconds)} left)."
                                        onPlanActivated(restored)
                                    } else {
                                        statusMessage = "No active cloud subscription found."
                                    }
                                },
                                onFailure = { errorMessage = it.message ?: "Restore failed" }
                            )
                            busy = false
                        }
                    }
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Restore purchases")
                }

                if (HushCastBillingGraph.managesSubscriptionsInPlay && entitlement.provider == "PLAY") {
                    TextButton(
                        enabled = !busy,
                        onClick = { openManageSubscription(context) }
                    ) {
                        Text("Manage subscription")
                    }
                }
            }

            val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { uriHandler.openUri(app.podiumpodcasts.podium.PRIVACY_POLICY_URL) }
                ) {
                    Text("Privacy Policy", style = MaterialTheme.typography.labelMedium)
                }
                Text(
                    "·",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = { uriHandler.openUri(app.podiumpodcasts.podium.TERMS_OF_SERVICE_URL) }
                ) {
                    Text("Terms of Service", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
fun PlanPicker(
    plans: List<SubscriptionPlan>,
    selectedPlanId: String,
    currentPlanId: String?,
    enabled: Boolean = true,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        plans.forEach { plan ->
            val selected = plan.id == selectedPlanId
            val isCurrent = plan.id == currentPlanId && plan.kind != BillingKind.FREE_LOCAL
            Surface(
                onClick = { if (enabled) onSelect(plan.id) },
                enabled = enabled,
                shape = RoundedCornerShape(16.dp),
                color = if (selected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
                border = if (selected) {
                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = plan.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            val tag = if (isCurrent) "Current" else plan.badge
                            if (!tag.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (plan.isRecommended) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.tertiaryContainer
                                    }
                                ) {
                                    Text(
                                        text = tag,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (plan.isRecommended) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        },
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${plan.hoursLabel} · ${plan.subtitle}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = plan.priceLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = "Selected",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CloudUsageMeterCard(
    entitlement: CloudEntitlementState,
    modifier: Modifier = Modifier,
    onActionClick: (() -> Unit)? = null,
    actionLabel: String? = null
) {
    val total = entitlement.totalAvailableSeconds.coerceAtLeast(1)
    val remaining = entitlement.remainingSeconds.coerceAtLeast(0)
    val used = entitlement.usedSeconds.coerceAtLeast(0)
    val fraction = (remaining.toFloat() / total.toFloat()).coerceIn(0f, 1f)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (entitlement.isQuotaExhausted) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (entitlement.isQuotaExhausted) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                    Text(
                        text = planDisplayName(entitlement.planId) +
                            if (entitlement.isGrace) " (Grace)" else if (entitlement.isStale) " (Offline cache)" else "",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = "${formatCloudDuration(remaining)} left",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }

            LinearWavyProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (entitlement.isQuotaExhausted) {
                        "Cloud hours used up — top up or upgrade to continue."
                    } else {
                        "${formatCloudDuration(used)} used of ${formatCloudDuration(entitlement.totalAvailableSeconds)}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entitlement.isQuotaExhausted) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f)
                )
                if (onActionClick != null && !actionLabel.isNullOrBlank()) {
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = onActionClick) {
                        Text(actionLabel)
                    }
                }
            }
        }
    }
}

fun formatCloudDuration(seconds: Int): String {
    val clamped = seconds.coerceAtLeast(0)
    val mins = clamped / 60
    if (mins < 60) return "${mins}m"
    val hours = mins / 60
    val remMins = mins % 60
    return if (remMins == 0) "${hours}h" else "${hours}h ${remMins}m"
}

private fun planDisplayName(planId: String): String = when (planId) {
    HushCastPlans.PLAN_TRIAL -> "Free Cloud Trial"
    HushCastPlans.PLAN_PLUS -> "HushCast Plus"
    HushCastPlans.PLAN_PRO -> "HushCast Pro"
    HushCastPlans.PLAN_FREE -> "Free Local / BYO"
    else -> planId.replaceFirstChar { it.uppercaseChar() }
}

fun openManageSubscription(context: Context) {
    val url = "https://play.google.com/store/account/subscriptions?package=${context.packageName}"
    val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

/**
 * After a purchase, switch to the cloud unless the user runs their own worker: a paid plan is
 * a clear wish to use the cloud, but it must not silently replace a working self-hosted setup
 * (that stays one tap away in Settings → Processing).
 */
internal fun useCloudAfterPurchase(context: Context) {
    if (HushCastPrefs.getWorkerMode(context) != WorkerMode.SELF_HOSTED) {
        HushCastPrefs.setWorkerMode(context, WorkerMode.HUSHCAST_CLOUD)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
