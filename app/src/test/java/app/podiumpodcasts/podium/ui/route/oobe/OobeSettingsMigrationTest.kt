package app.podiumpodcasts.podium.ui.route.oobe

import app.podiumpodcasts.podium.resolveOobeCompleted
import app.podiumpodcasts.podium.shouldSkipOobeForUpdatedInstall
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OobeSettingsMigrationTest {

    @Test
    fun `fresh install with no keys returns false`() {
        assertFalse(resolveOobeCompleted(oobeCompleted = null, legacySetupCompleted = null))
    }

    @Test
    fun `upgrading user with legacy setup completed returns true when oobe key is absent`() {
        assertTrue(resolveOobeCompleted(oobeCompleted = null, legacySetupCompleted = true))
    }

    @Test
    fun `upgrading user with legacy setup false returns false when oobe key is absent`() {
        assertFalse(resolveOobeCompleted(oobeCompleted = null, legacySetupCompleted = false))
    }

    @Test
    fun `explicit oobeCompleted true returns true`() {
        assertTrue(resolveOobeCompleted(oobeCompleted = true, legacySetupCompleted = false))
    }

    @Test
    fun `explicit oobeCompleted false overrides legacy setup completed`() {
        assertFalse(resolveOobeCompleted(oobeCompleted = false, legacySetupCompleted = true))
    }

    @Test
    fun `an existing user updating without a wizard record skips it`() {
        // Everyone updating from v1.0.50 or earlier: the legacy flag was never written.
        assertTrue(shouldSkipOobeForUpdatedInstall(oobeCompleted = null, isExistingUser = true))
    }

    @Test
    fun `a fresh, unused or cleared install still sees the wizard`() {
        assertFalse(shouldSkipOobeForUpdatedInstall(oobeCompleted = null, isExistingUser = false))
    }

    @Test
    fun `an install that already recorded the wizard is left alone`() {
        assertFalse(shouldSkipOobeForUpdatedInstall(oobeCompleted = false, isExistingUser = true))
        assertFalse(shouldSkipOobeForUpdatedInstall(oobeCompleted = true, isExistingUser = true))
    }
}
