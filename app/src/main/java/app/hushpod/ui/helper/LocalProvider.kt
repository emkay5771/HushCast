package app.hushpod.ui.helper

import androidx.compose.runtime.staticCompositionLocalOf
import app.hushpod.SettingsRepository
import app.hushpod.api.db.AppDatabase

val LocalDatabase = staticCompositionLocalOf<AppDatabase> { error("LocalDatabase not provided") }
val LocalSettingsRepository = staticCompositionLocalOf<SettingsRepository> { error("LocalSettingsRepository not provided") }