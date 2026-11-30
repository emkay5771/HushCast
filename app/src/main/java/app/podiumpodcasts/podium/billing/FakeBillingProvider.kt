package app.podiumpodcasts.podium.billing

import android.app.Activity
import app.hushcast.automute.desktop.CloudEntitlementState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Deterministic in-memory [BillingProvider] for unit tests and debug builds.
 */
class FakeBillingProvider(
    initialState: CloudEntitlementState = CloudEntitlementState(),
    initialPlans: List<SubscriptionPlan> = HushCastPlans.defaultPlans
) : BillingProvider {

    private val _availablePlans = MutableStateFlow(initialPlans)
    override val availablePlans: StateFlow<List<SubscriptionPlan>> = _availablePlans.asStateFlow()

    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<CloudEntitlementState> = _state.asStateFlow()

    var nextFailureMessage: String? = null
    var simulateCancel: Boolean = false
    var restoreStateOverride: CloudEntitlementState? = null
    val purchasedPlanIds = mutableListOf<String>()

    override suspend fun launchPurchase(activity: Activity, planId: String): PurchaseResult {
        return purchasePlan(planId)
    }

    /** Pure-JVM-callable helper (doesn't require an Android Activity instance). */
    fun purchasePlan(planId: String): PurchaseResult {
        nextFailureMessage?.let { msg ->
            nextFailureMessage = null
            return PurchaseResult.Failure(msg)
        }
        if (simulateCancel) {
            simulateCancel = false
            return PurchaseResult.Cancelled
        }

        val current = _state.value
        val nowSec = System.currentTimeMillis() / 1000L
        val next = when (planId) {
            HushCastPlans.PLAN_FREE -> current.copy(
                planId = HushCastPlans.PLAN_FREE,
                status = "EXPIRED",
                provider = "NONE",
                includedSeconds = 0,
                usedSeconds = 0,
                remainingSeconds = current.topupSeconds,
                lastSyncedEpochSec = nowSec
            )
            HushCastPlans.PLAN_TRIAL -> CloudEntitlementState(
                planId = HushCastPlans.PLAN_TRIAL,
                status = "ACTIVE",
                provider = "TRIAL",
                periodEndEpochSec = nowSec + 14L * 86400L,
                includedSeconds = 4 * 3600,
                usedSeconds = 0,
                topupSeconds = current.topupSeconds,
                remainingSeconds = 4 * 3600 + current.topupSeconds,
                lastSyncedEpochSec = nowSec
            )
            HushCastPlans.PLAN_PLUS -> CloudEntitlementState(
                planId = HushCastPlans.PLAN_PLUS,
                status = "ACTIVE",
                provider = "PLAY",
                periodEndEpochSec = nowSec + 30L * 86400L,
                includedSeconds = 25 * 3600,
                usedSeconds = 0,
                topupSeconds = current.topupSeconds,
                remainingSeconds = 25 * 3600 + current.topupSeconds,
                lastSyncedEpochSec = nowSec
            )
            HushCastPlans.PLAN_PRO -> CloudEntitlementState(
                planId = HushCastPlans.PLAN_PRO,
                status = "ACTIVE",
                provider = "PLAY",
                periodEndEpochSec = nowSec + 30L * 86400L,
                includedSeconds = 65 * 3600,
                usedSeconds = 0,
                topupSeconds = current.topupSeconds,
                remainingSeconds = 65 * 3600 + current.topupSeconds,
                lastSyncedEpochSec = nowSec
            )
            HushCastPlans.PLAN_TOPUP_20H -> {
                val added = 20 * 3600
                current.copy(
                    status = if (current.status == "EXPIRED") "ACTIVE" else current.status,
                    topupSeconds = current.topupSeconds + added,
                    remainingSeconds = current.remainingSeconds + added,
                    lastSyncedEpochSec = nowSec
                )
            }
            else -> return PurchaseResult.Failure("Unknown plan: $planId")
        }

        purchasedPlanIds += planId
        _state.value = next
        return PurchaseResult.Success(next)
    }

    override suspend fun restorePurchases(): Result<CloudEntitlementState> {
        nextFailureMessage?.let { msg ->
            nextFailureMessage = null
            return Result.failure(IllegalStateException(msg))
        }
        val restored = restoreStateOverride ?: _state.value
        _state.value = restored
        return Result.success(restored)
    }
}
