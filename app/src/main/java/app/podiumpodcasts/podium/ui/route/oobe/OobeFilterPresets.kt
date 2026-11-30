package app.podiumpodcasts.podium.ui.route.oobe

import androidx.annotation.StringRes
import app.hushcast.automute.dsp.AdPolicyMode
import app.hushcast.automute.dsp.MuteActionMode
import app.hushcast.automute.matcher.FilterSettings
import app.hushcast.automute.matcher.ProfanityLevel
import app.podiumpodcasts.podium.R

/**
 * Non-technical quick presets for the wizard's filter step.
 */
enum class OobeFilterPreset(@param:StringRes val labelRes: Int) {
    FAMILY_FRIENDLY(R.string.oobe_preset_family),
    BALANCED(R.string.oobe_preset_balanced),
    SPONSORS_ONLY(R.string.oobe_preset_ads_only)
}

data class OobeFilterConfig(
    val profanity: ProfanityLevel = ProfanityLevel.STANDARD,
    val explicit: Boolean = false,
    val religious: Boolean = false,
    val sponsorSkipEnabled: Boolean = true,
    val muteStyle: MuteActionMode = MuteActionMode.HARD_SILENCE
)

data class OobeMuteStyleOption(
    val mode: MuteActionMode,
    @param:StringRes val labelRes: Int,
    @param:StringRes val descriptionRes: Int
)

object OobeFilterPresets {

    val muteStyleOptions: List<OobeMuteStyleOption> = listOf(
        OobeMuteStyleOption(MuteActionMode.HARD_SILENCE, R.string.oobe_mute_silence, R.string.oobe_mute_silence_body),
        OobeMuteStyleOption(MuteActionMode.VOLUME_DUCK, R.string.oobe_mute_duck, R.string.oobe_mute_duck_body),
        OobeMuteStyleOption(MuteActionMode.BEEP, R.string.oobe_mute_beep, R.string.oobe_mute_beep_body),
        OobeMuteStyleOption(MuteActionMode.SAMPLE_DROP_MICRO_SKIP, R.string.oobe_mute_skip, R.string.oobe_mute_skip_body)
    )

    /** The user's own sound (picked in Settings): offered only to someone already using it. */
    val customSoundOption = OobeMuteStyleOption(
        MuteActionMode.CUSTOM_SOUND,
        R.string.oobe_mute_custom,
        R.string.oobe_mute_custom_body
    )

    /** The mute styles to show: the four basic ones, plus "your sound" if that's the current one. */
    fun muteStyleOptionsFor(current: MuteActionMode): List<OobeMuteStyleOption> =
        if (muteStyleOptions.any { it.mode == current }) muteStyleOptions
        else muteStyleOptions + customSoundOption.copy(mode = current)

    fun configFor(
        preset: OobeFilterPreset,
        currentMuteStyle: MuteActionMode = MuteActionMode.HARD_SILENCE
    ): OobeFilterConfig = when (preset) {
        OobeFilterPreset.FAMILY_FRIENDLY -> OobeFilterConfig(
            profanity = ProfanityLevel.STRICT,
            explicit = true,
            religious = true,
            sponsorSkipEnabled = true,
            muteStyle = currentMuteStyle
        )
        OobeFilterPreset.BALANCED -> OobeFilterConfig(
            profanity = ProfanityLevel.STANDARD,
            explicit = false,
            religious = false,
            sponsorSkipEnabled = true,
            muteStyle = currentMuteStyle
        )
        OobeFilterPreset.SPONSORS_ONLY -> OobeFilterConfig(
            profanity = ProfanityLevel.OFF,
            explicit = false,
            religious = false,
            sponsorSkipEnabled = true,
            muteStyle = currentMuteStyle
        )
    }

    /**
     * The wizard's starting point: what the user has now.  A new install shows its defaults
     * (every word filter off); an existing user replaying the wizard sees their own settings,
     * so walking through it changes nothing they don't touch.
     */
    fun fromCurrent(
        filters: FilterSettings,
        muteStyle: MuteActionMode,
        adPolicy: AdPolicyMode
    ): OobeFilterConfig = OobeFilterConfig(
        profanity = filters.profanity,
        explicit = filters.explicit,
        religious = filters.religious,
        sponsorSkipEnabled = adPolicy != AdPolicyMode.OFF,
        muteStyle = muteStyle
    )

    fun matchingPreset(config: OobeFilterConfig): OobeFilterPreset? =
        OobeFilterPreset.entries.firstOrNull { preset ->
            val expected = configFor(preset, config.muteStyle)
            expected.profanity == config.profanity &&
                expected.explicit == config.explicit &&
                expected.religious == config.religious &&
                expected.sponsorSkipEnabled == config.sponsorSkipEnabled
        }

    fun toFilterSettings(config: OobeFilterConfig): FilterSettings = FilterSettings(
        profanity = config.profanity,
        explicit = config.explicit,
        religious = config.religious
    )

    fun toAdPolicyMode(sponsorSkipEnabled: Boolean): AdPolicyMode =
        if (sponsorSkipEnabled) AdPolicyMode.AUTO_SKIP else AdPolicyMode.OFF

    /**
     * Ad policy to save when the switch was changed.  Turning skipping back on from Off means
     * skip; "mark only" (a Settings choice the wizard doesn't show) is kept while the switch
     * stays on.
     */
    fun adPolicyFor(sponsorSkipEnabled: Boolean, current: AdPolicyMode): AdPolicyMode = when {
        !sponsorSkipEnabled -> AdPolicyMode.OFF
        current == AdPolicyMode.OFF -> AdPolicyMode.AUTO_SKIP
        else -> current
    }

    /**
     * Word muting stays on while any built-in filter is on or the user has words of their own:
     * turning every built-in filter off must not silence the user's own list.
     */
    fun wordMutingEnabled(config: OobeFilterConfig, hasOwnWords: Boolean): Boolean =
        config.profanity != ProfanityLevel.OFF || config.explicit || config.religious || hasOwnWords
}
