package app.podiumpodcasts.podium.ui.route.oobe

import app.hushcast.automute.dsp.AdPolicyMode
import app.hushcast.automute.dsp.MuteActionMode
import app.hushcast.automute.matcher.FilterSettings
import app.hushcast.automute.matcher.ProfanityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OobeFilterPresetsTest {

    @Test
    fun `family friendly preset enables strict profanity explicit religious and sponsor skip`() {
        val cfg = OobeFilterPresets.configFor(OobeFilterPreset.FAMILY_FRIENDLY, MuteActionMode.VOLUME_DUCK)
        assertEquals(ProfanityLevel.STRICT, cfg.profanity)
        assertTrue(cfg.explicit)
        assertTrue(cfg.religious)
        assertTrue(cfg.sponsorSkipEnabled)
        assertEquals(MuteActionMode.VOLUME_DUCK, cfg.muteStyle)
        assertEquals(OobeFilterPreset.FAMILY_FRIENDLY, OobeFilterPresets.matchingPreset(cfg))
    }

    @Test
    fun `balanced and sponsors only presets map accurately`() {
        val balanced = OobeFilterPresets.configFor(OobeFilterPreset.BALANCED)
        assertEquals(ProfanityLevel.STANDARD, balanced.profanity)
        assertFalse(balanced.explicit)
        assertFalse(balanced.religious)
        assertTrue(balanced.sponsorSkipEnabled)
        assertEquals(OobeFilterPreset.BALANCED, OobeFilterPresets.matchingPreset(balanced))

        val sponsorsOnly = OobeFilterPresets.configFor(OobeFilterPreset.SPONSORS_ONLY)
        assertEquals(ProfanityLevel.OFF, sponsorsOnly.profanity)
        assertFalse(sponsorsOnly.explicit)
        assertFalse(sponsorsOnly.religious)
        assertTrue(sponsorsOnly.sponsorSkipEnabled)
        assertEquals(OobeFilterPreset.SPONSORS_ONLY, OobeFilterPresets.matchingPreset(sponsorsOnly))
    }

    @Test
    fun `custom combination returns null matchingPreset`() {
        val custom = OobeFilterConfig(
            profanity = ProfanityLevel.LIGHT,
            explicit = true,
            religious = false,
            sponsorSkipEnabled = false,
            muteStyle = MuteActionMode.BEEP
        )
        assertNull(OobeFilterPresets.matchingPreset(custom))
        assertEquals(AdPolicyMode.OFF, OobeFilterPresets.toAdPolicyMode(custom.sponsorSkipEnabled))
        val fs = OobeFilterPresets.toFilterSettings(custom)
        assertEquals(ProfanityLevel.LIGHT, fs.profanity)
        assertTrue(fs.explicit)
        assertFalse(fs.religious)
    }

    @Test
    fun `muteStyleOptions covers all 4 user-friendly mute modes`() {
        val modes = OobeFilterPresets.muteStyleOptions.map { it.mode }
        assertEquals(
            listOf(
                MuteActionMode.HARD_SILENCE,
                MuteActionMode.VOLUME_DUCK,
                MuteActionMode.BEEP,
                MuteActionMode.SAMPLE_DROP_MICRO_SKIP
            ),
            modes
        )
    }

    @Test
    fun `the filter step starts from the current settings`() {
        // A new install: every word filter off, ad skipping as configured.
        val fresh = OobeFilterPresets.fromCurrent(
            filters = FilterSettings(profanity = ProfanityLevel.OFF, explicit = false, religious = false),
            muteStyle = MuteActionMode.HARD_SILENCE,
            adPolicy = AdPolicyMode.OFF
        )
        assertEquals(ProfanityLevel.OFF, fresh.profanity)
        assertFalse(fresh.sponsorSkipEnabled)
        assertNull(OobeFilterPresets.matchingPreset(fresh))

        // An existing user's own choices, including a mute style the wizard doesn't list.
        val existing = OobeFilterPresets.fromCurrent(
            filters = FilterSettings(profanity = ProfanityLevel.STRICT, explicit = true, religious = false),
            muteStyle = MuteActionMode.CUSTOM_SOUND,
            adPolicy = AdPolicyMode.MARK_ONLY
        )
        assertEquals(ProfanityLevel.STRICT, existing.profanity)
        assertTrue(existing.explicit)
        assertTrue(existing.sponsorSkipEnabled)
        assertEquals(MuteActionMode.CUSTOM_SOUND, existing.muteStyle)
    }

    @Test
    fun `a custom sound is offered only to someone already using it`() {
        assertFalse(
            OobeFilterPresets.muteStyleOptionsFor(MuteActionMode.HARD_SILENCE)
                .any { it.mode == MuteActionMode.CUSTOM_SOUND }
        )
        val withCustom = OobeFilterPresets.muteStyleOptionsFor(MuteActionMode.CUSTOM_SOUND)
        assertEquals(5, withCustom.size)
        assertTrue(withCustom.any { it.mode == MuteActionMode.CUSTOM_SOUND })
    }

    @Test
    fun `mark-only ad policy survives while skipping stays on`() {
        assertEquals(AdPolicyMode.MARK_ONLY, OobeFilterPresets.adPolicyFor(true, AdPolicyMode.MARK_ONLY))
        assertEquals(AdPolicyMode.AUTO_SKIP, OobeFilterPresets.adPolicyFor(true, AdPolicyMode.OFF))
        assertEquals(AdPolicyMode.OFF, OobeFilterPresets.adPolicyFor(false, AdPolicyMode.MARK_ONLY))
    }

    @Test
    fun `turning every built-in filter off keeps the user's own words muted`() {
        val allOff = OobeFilterConfig(profanity = ProfanityLevel.OFF, explicit = false, religious = false)
        assertTrue(OobeFilterPresets.wordMutingEnabled(allOff, hasOwnWords = true))
        assertFalse(OobeFilterPresets.wordMutingEnabled(allOff, hasOwnWords = false))
        assertTrue(OobeFilterPresets.wordMutingEnabled(allOff.copy(religious = true), hasOwnWords = false))
    }
}
