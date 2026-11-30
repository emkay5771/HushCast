package app.hushpod.ui.route.settings

import android.annotation.SuppressLint
import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.hushpod.ui.DetailPaneKey
import app.hushpod.ui.component.common.BackButton
import app.hushpod.ui.navigation.OpmlImporting
import app.hushpod.ui.navigation.Restore
import app.hushpod.ui.route.settings.pane.SettingsAppearanceKey
import app.hushpod.ui.route.settings.pane.SettingsAppearancePane
import app.hushpod.ui.route.settings.pane.SettingsBackgroundActivityKey
import app.hushpod.ui.route.settings.pane.SettingsBackgroundActivityPane
import app.hushpod.ui.route.settings.pane.SettingsDatabaseKey
import app.hushpod.ui.route.settings.pane.SettingsDatabasePane
import app.hushpod.ui.route.settings.pane.SettingsDebugKey
import app.hushpod.ui.route.settings.pane.SettingsDebugPane
import app.hushpod.ui.route.settings.pane.SettingsDownloadsAndStorageKey
import app.hushpod.ui.route.settings.pane.SettingsDownloadsAndStoragePane
import app.hushpod.ui.route.settings.pane.SettingsHushCastKey
import app.hushpod.ui.route.settings.pane.SettingsHushCastPane
import app.hushpod.ui.route.settings.pane.SettingsPlaybackKey
import app.hushpod.ui.route.settings.pane.SettingsPlaybackPane
import app.hushpod.ui.route.settings.pane.SettingsPrivacyKey
import app.hushpod.ui.route.settings.pane.SettingsPrivacyPane
import app.hushpod.ui.route.settings.pane.SettingsSynchronizationKey
import app.hushpod.ui.route.settings.pane.SettingsSynchronizationPane
import kotlinx.serialization.Serializable

@Serializable
abstract class SettingsPaneKey : android.os.Parcelable

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun SettingsPane(
    showBackButton: Boolean,

    contentKey: SettingsPaneKey,
    backStack: NavBackStack<NavKey>,

    onClose: () -> Unit,
    /** Opens another settings pane on top of this one (Back returns here). */
    onOpenPane: (SettingsPaneKey) -> Unit = {},
    /** Back to the previous settings pane (the toolbar's back arrow on a sub-pane). */
    onBack: () -> Unit = onClose
) {
    @Composable
    fun NavigationIcon() {
        if(showBackButton) BackButton {
            onClose()
        }
    }

    when(contentKey) {
        is SettingsDatabaseKey -> {
            SettingsDatabasePane(
                navigationIcon = {
                    NavigationIcon()
                },

                onRestore = {
                    onClose()
                    backStack.add(Restore)
                },
                onOpmlImport = {
                    onClose()
                    backStack.add(OpmlImporting)
                }
            )
        }

        is SettingsAppearanceKey -> {
            val isHub = contentKey.section == app.hushpod.ui.route.settings.pane.AppearanceSettingsSection.HUB
            SettingsAppearancePane(
                section = contentKey.section,
                navigationIcon = {
                    if (!isHub) {
                        BackButton { onBack() }
                    } else {
                        NavigationIcon()
                    }
                },
                onNavigate = { onOpenPane(it) }
            )
        }

        is SettingsHushCastKey -> {
            // Each section (Muting, Sponsor skipping, …) is its own settings destination, pushed on
            // the list-detail navigator like any other settings pane.  System Back (including the
            // predictive back gesture) and the back arrow then return to the hub the standard way,
            // instead of a local BackHandler swapping the section in place.
            val isHub = contentKey.section == app.hushpod.ui.route.settings.pane.HushCastSettingsSection.HUB
            SettingsHushCastPane(
                section = contentKey.section,
                navigationIcon = {
                    if (!isHub) {
                        BackButton { onBack() }
                    } else {
                        NavigationIcon()
                    }
                },
                onNavigate = { key -> onOpenPane(key) }
            )
        }

        is SettingsPlaybackKey -> {
            SettingsPlaybackPane(
                navigationIcon = {
                    NavigationIcon()
                }
            )
        }

        is SettingsBackgroundActivityKey -> {
            SettingsBackgroundActivityPane(
                navigationIcon = {
                    NavigationIcon()
                }
            )
        }

        is SettingsDownloadsAndStorageKey -> {
            SettingsDownloadsAndStoragePane(
                navigationIcon = {
                    NavigationIcon()
                }
            )
        }

        is SettingsSynchronizationKey -> {
            SettingsSynchronizationPane(
                navigationIcon = {
                    NavigationIcon()
                }
            )
        }

        is SettingsPrivacyKey -> {
            SettingsPrivacyPane(
                navigationIcon = {
                    NavigationIcon()
                }
            )
        }

        is SettingsDebugKey -> {
            SettingsDebugPane(
                navigationIcon = {
                    NavigationIcon()
                }
            )
        }

        else -> throw Exception("Unknown instance of SettingsPaneKey")
    }
}