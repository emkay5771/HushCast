package app.podiumpodcasts.podium.ui.route.oobe

import androidx.annotation.StringRes
import app.podiumpodcasts.podium.R

data class StarterShow(
    val id: String,
    val title: String,
    val author: String,
    @param:StringRes val categoryRes: Int,
    val feedUrl: String
)

/**
 * Starter podcasts for the wizard's last step, so new users can subscribe with one tap.
 * Chosen for a clean-listening audience: broad, well-known shows whose feeds mark almost no
 * episodes explicit (checked Nov 2026: NPR News Now 0, Short Wave 0 of 1,596, TED Radio Hour
 * 0 of 300, 99% Invisible 2 of 844, Planet Money 8 of 355).
 */
object OobeStarterShows {
    val catalog: List<StarterShow> = listOf(
        StarterShow(
            id = "npr_news_now",
            title = "NPR News Now",
            author = "NPR",
            categoryRes = R.string.oobe_category_news,
            feedUrl = "https://feeds.npr.org/500005/podcast.xml"
        ),
        StarterShow(
            id = "short_wave",
            title = "Short Wave",
            author = "NPR",
            categoryRes = R.string.oobe_category_science,
            feedUrl = "https://feeds.npr.org/510351/podcast.xml"
        ),
        StarterShow(
            id = "ted_radio_hour",
            title = "TED Radio Hour",
            author = "NPR",
            categoryRes = R.string.oobe_category_ideas,
            feedUrl = "https://feeds.npr.org/510298/podcast.xml"
        ),
        StarterShow(
            id = "99_percent_invisible",
            title = "99% Invisible",
            author = "Roman Mars",
            categoryRes = R.string.oobe_category_design,
            feedUrl = "https://feeds.simplecast.com/BqbsxVfO"
        ),
        StarterShow(
            id = "planet_money",
            title = "Planet Money",
            author = "NPR",
            categoryRes = R.string.oobe_category_economics,
            feedUrl = "https://feeds.npr.org/510289/podcast.xml"
        )
    )

    fun toggleSelection(selectedIds: Set<String>, showId: String): Set<String> =
        if (showId in selectedIds) selectedIds - showId else selectedIds + showId

    fun selectedShows(
        selectedIds: Set<String>,
        shows: List<StarterShow> = catalog
    ): List<StarterShow> = shows.filter { it.id in selectedIds }
}
