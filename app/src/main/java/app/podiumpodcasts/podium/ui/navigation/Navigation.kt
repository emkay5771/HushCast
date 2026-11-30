package app.podiumpodcasts.podium.ui.navigation

import androidx.activity.BackEventCompat
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import app.podiumpodcasts.podium.api.db.model.PodcastEpisodeModel
import app.podiumpodcasts.podium.ui.DetailPaneKey
import app.podiumpodcasts.podium.ui.route.add.AddPodcastRoute
import app.podiumpodcasts.podium.ui.route.content.ContinuePlayingRoute
import app.podiumpodcasts.podium.ui.route.content.LocallyAvailableRoute
import app.podiumpodcasts.podium.ui.route.content.NewEpisodesRoute
import app.podiumpodcasts.podium.ui.route.content.SubscriptionsRoute
import app.podiumpodcasts.podium.ui.route.discover.DiscoverRoute
import app.podiumpodcasts.podium.ui.route.downloads.DownloadsRoute
import app.podiumpodcasts.podium.ui.route.history.HistoryRoute
import app.podiumpodcasts.podium.ui.route.home.HomeRoute
import app.podiumpodcasts.podium.ui.route.importing.OpmlImportingRoute
import app.podiumpodcasts.podium.ui.route.library.LibraryRoute
import app.podiumpodcasts.podium.ui.route.licenses.LicensesRoute
import app.podiumpodcasts.podium.ui.route.list.ListRoute
import app.podiumpodcasts.podium.ui.route.oobe.OobeRoute
import app.podiumpodcasts.podium.ui.route.restore.RestoreRoute
import app.podiumpodcasts.podium.ui.route.settings.SettingsRoute
import kotlinx.serialization.Serializable

// Routes
@Serializable
open class PodiumNavKey(
    val showNavBar: Boolean = true,
    val showMediaPlayer: Boolean = true
) : NavKey

@Serializable
data object Home : PodiumNavKey()
@Serializable
data object Discover : PodiumNavKey()
@Serializable
data object Library : PodiumNavKey()

@Serializable
data object History : PodiumNavKey(showNavBar = false)
@Serializable
data object Downloads : PodiumNavKey(showNavBar = false)
@Serializable
data object Subscriptions : PodiumNavKey(showNavBar = false)
@Serializable
data object ContinuePlaying : PodiumNavKey(showNavBar = false)
@Serializable
data object NewEpisodes : PodiumNavKey(showNavBar = false)
@Serializable
data object LocallyAvailable : PodiumNavKey(showNavBar = false)

@Serializable
data class List(val listId: Int) : PodiumNavKey(showNavBar = false)

@Serializable
data object AddPodcast : PodiumNavKey(showNavBar = false, showMediaPlayer = false)
@Serializable
data object Settings : PodiumNavKey(showNavBar = false, showMediaPlayer = false)
@Serializable
data object Licenses : PodiumNavKey(showNavBar = false, showMediaPlayer = false)
@Serializable
data object Restore : PodiumNavKey(showNavBar = false, showMediaPlayer = false)

@Serializable
data object OpmlImporting : PodiumNavKey(showNavBar = false, showMediaPlayer = false)

@Serializable
data object Oobe : PodiumNavKey(showNavBar = false, showMediaPlayer = false)

/** I14: the library search, opened from Home's top bar. */
@Serializable
data object Search : PodiumNavKey(showNavBar = false)
@Serializable
data object Unknown : PodiumNavKey()

@OptIn(ExperimentalMaterial3AdaptiveApi::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Navigation(
    backStack: NavBackStack<NavKey>,

    onOpenPane: (key: DetailPaneKey) -> Unit,
    onClosePane: () -> Unit,

    onBack: () -> Unit = { },

    /** B6: the startup destination; a screen's back arrow on another root returns here. */
    startKey: NavKey = Home,

    onClickPodcast: (origin: String) -> Unit,
    onClickEpisode: (episode: PodcastEpisodeModel) -> Unit
) {
    val popOrHome: () -> Unit = {
        when (val action = resolveUpButton(backStack.toList(), startKey)) {
            BackAction.Pop -> backStack.removeLastOrNull()
            is BackAction.ReplaceRoot -> {
                backStack.clear()
                backStack.add(action.key)
            }
            BackAction.None -> Unit
        }
    }

    val navSpatial = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val navEffects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val navScaleSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()

    // M2: fade-through between top-level destinations (M3 motion: the old screen fades out
    // quickly, then the new one fades in while scaling up slightly).  Pushes and pops inside a
    // tab keep the shared-axis slide.
    fun fadeThrough() = (
        fadeIn(tween(durationMillis = 210, delayMillis = 90, easing = LinearOutSlowInEasing)) +
            scaleIn(
                initialScale = 0.92f,
                animationSpec = tween(durationMillis = 210, delayMillis = 90, easing = LinearOutSlowInEasing)
            )
        ).togetherWith(fadeOut(tween(durationMillis = 90, easing = FastOutLinearInEasing)))
    fun androidx.compose.animation.AnimatedContentTransitionScope<androidx.navigation3.scene.Scene<NavKey>>.isTabSwitch(): Boolean =
        isTopLevelSwitch(
            initialKey = initialState.entries.lastOrNull()?.contentKey ?: initialState.key,
            initialPreviousKeys = initialState.previousEntries.map { it.contentKey },
            targetKey = targetState.entries.lastOrNull()?.contentKey ?: targetState.key,
            targetPreviousKeys = targetState.previousEntries.map { it.contentKey }
        )

    NavDisplay(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        backStack = backStack,
        onBack = onBack,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator()
        ),
        transitionSpec = {
            if (isTabSwitch()) fadeThrough()
            else (slideInHorizontally(animationSpec = navSpatial) { it / 12 } + fadeIn(animationSpec = navEffects))
                .togetherWith(
                    slideOutHorizontally(animationSpec = navSpatial) { -it / 16 } + fadeOut(animationSpec = navEffects)
                )
        },
        popTransitionSpec = {
            if (isTabSwitch()) fadeThrough()
            else (slideInHorizontally(animationSpec = navSpatial) { -it / 14 } + fadeIn(animationSpec = navEffects))
                .togetherWith(
                    slideOutHorizontally(animationSpec = navSpatial) { it / 10 } + fadeOut(animationSpec = navEffects)
                ).apply {
                    targetContentZIndex = -1f
                }
        },
        predictivePopTransitionSpec = { swipeEdge ->
            val fromLeft = swipeEdge == BackEventCompat.EDGE_LEFT
            (slideInHorizontally(animationSpec = navSpatial) { if (fromLeft) -it / 16 else it / 16 } +
                    scaleIn(initialScale = 0.96f, animationSpec = navScaleSpec) +
                    fadeIn(initialAlpha = 0.80f, animationSpec = navEffects))
                .togetherWith(
                    slideOutHorizontally(animationSpec = navSpatial) { if (fromLeft) it / 12 else -it / 12 } +
                            scaleOut(targetScale = 0.90f, animationSpec = navScaleSpec) +
                            fadeOut(targetAlpha = 0.0f, animationSpec = navEffects)
                ).apply {
                    targetContentZIndex = -1f
                }
        },
        entryProvider = { key ->
            when(key) {
                is Home -> NavEntry(key) {
                    HomeRoute(
                        onSettings = { backStack.add(Settings) },

                        onClickSubscriptions = { backStack.add(Subscriptions) },
                        onClickContinuePlaying = { backStack.add(ContinuePlaying) },
                        onClickNewEpisodes = { backStack.add(NewEpisodes) },
                        onClickLocallyAvailable = { backStack.add(LocallyAvailable) },

                        onClickAddPodcast = { backStack.add(AddPodcast) },

                        onClickDiscover = { backStack.add(Discover) },
                        onClickSearch = { backStack.add(Search) },

                        onClickPodcast = onClickPodcast,
                        onClickEpisode = onClickEpisode
                    )
                }

                is Discover -> NavEntry(key) {
                    DiscoverRoute(
                        onClickPodcast = { podcast -> onClickPodcast(podcast) },
                        onClickAddPodcast = { backStack.add(AddPodcast) }
                    )
                }

                is Library -> NavEntry(key) {
                    LibraryRoute(
                        onClickDownloads = { backStack.add(Downloads) },
                        onClickHistory = { backStack.add(History) },
                        onClickContinuePlaying = { backStack.add(ContinuePlaying) },
                        onClickNewEpisodes = { backStack.add(NewEpisodes) },

                        onClickPodcast = onClickPodcast,
                        onClickEpisode = onClickEpisode,

                        onClickList = {
                            backStack.add(List(it))
                        }
                    )
                }

                is Search -> NavEntry(key) {
                    app.podiumpodcasts.podium.ui.route.library.LibrarySearchRoute(
                        onClickPodcast = onClickPodcast,
                        onClickEpisode = onClickEpisode
                    ) {
                        popOrHome()
                    }
                }

                is History -> NavEntry(key) {
                    HistoryRoute(
                        onClickEpisode = onClickEpisode
                    ) {
                        popOrHome()
                    }
                }

                is Downloads -> NavEntry(key) {
                    DownloadsRoute(
                        onClickEpisode = onClickEpisode
                    ) {
                        popOrHome()
                    }
                }

                is Subscriptions -> NavEntry(key) {
                    SubscriptionsRoute(
                        onClickPodcast = onClickPodcast
                    ) {
                        popOrHome()
                    }
                }

                is ContinuePlaying -> NavEntry(key) {
                    ContinuePlayingRoute(
                        onClickEpisode = onClickEpisode
                    ) {
                        popOrHome()
                    }
                }

                is NewEpisodes -> NavEntry(key) {
                    NewEpisodesRoute(
                        onClickEpisode = onClickEpisode
                    ) {
                        popOrHome()
                    }
                }

                is LocallyAvailable -> NavEntry(key) {
                    LocallyAvailableRoute(
                        onClickPodcast = onClickPodcast
                    ) {
                        popOrHome()
                    }
                }


                is List -> NavEntry(key) {
                    ListRoute(
                        listId = key.listId,
                        onClickPodcast = onClickPodcast,
                        onClickEpisode = onClickEpisode
                    ) {
                        popOrHome()
                    }
                }


                is AddPodcast -> NavEntry(key) {
                    AddPodcastRoute(
                        onOpenPodcast = onClickPodcast,
                        onImportOpml = { backStack.add(OpmlImporting) }
                    ) {
                        backStack.removeLastOrNull()
                    }
                }

                is Settings -> NavEntry(key) {
                    SettingsRoute(
                        onLicenses = {
                            backStack.add(Licenses)
                        },
                        onPane = {
                            onOpenPane(
                                app.podiumpodcasts.podium.ui.DetailPaneKey.SettingsKey(it)
                            )
                        },
                        onReplayOobe = {
                            onClosePane()
                            backStack.add(Oobe)
                        }
                    ) {
                        onClosePane()
                        backStack.removeLastOrNull()
                    }
                }

                is Licenses -> NavEntry(key) {
                    LicensesRoute {
                        backStack.removeLastOrNull()
                    }
                }

                is Restore -> NavEntry(key) {
                    RestoreRoute()
                }

                is OpmlImporting -> NavEntry(key) {
                    OpmlImportingRoute {
                        backStack.removeLastOrNull()
                    }
                }

                is Oobe -> NavEntry(key) {
                    var showCloudPaywall by remember { mutableStateOf(false) }
                    var cloudPlanActivatedSignal by remember { mutableIntStateOf(0) }
                    var cloudLocalFreeSignal by remember { mutableIntStateOf(0) }
                    OobeRoute(
                        onComplete = {
                            if (backStack.size > 1) {
                                backStack.removeLastOrNull()
                            } else {
                                backStack.clear()
                                backStack.add(startKey)
                            }
                        },
                        onOpenCloudPaywall = { showCloudPaywall = true },
                        onImportOpml = { backStack.add(OpmlImporting) },
                        cloudPlanActivatedSignal = cloudPlanActivatedSignal,
                        cloudLocalFreeSignal = cloudLocalFreeSignal
                    )
                    app.podiumpodcasts.podium.billing.PaywallSheet(
                        visible = showCloudPaywall,
                        onDismiss = { showCloudPaywall = false },
                        onPlanActivated = {
                            cloudPlanActivatedSignal++
                            showCloudPaywall = false
                        },
                        onSelectLocalFree = {
                            cloudLocalFreeSignal++
                            showCloudPaywall = false
                        }
                    )
                }


                else -> NavEntry(Unknown) {
                    Text("Unknown route")
                }
            }
        }
    )
}