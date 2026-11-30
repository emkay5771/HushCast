package app.podiumpodcasts.podium.ui.route.oobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OobeStarterShowsTest {

    @Test
    fun `catalog contains unique ids and valid https feed urls`() {
        val catalog = OobeStarterShows.catalog
        assertTrue(catalog.isNotEmpty())
        assertEquals(catalog.size, catalog.map { it.id }.toSet().size)
        assertTrue(catalog.all { it.feedUrl.startsWith("https://") })
    }

    @Test
    fun `toggleSelection adds and removes show ids`() {
        val first = OobeStarterShows.catalog.first().id
        val second = OobeStarterShows.catalog[1].id

        var selected = emptySet<String>()
        selected = OobeStarterShows.toggleSelection(selected, first)
        assertEquals(setOf(first), selected)

        selected = OobeStarterShows.toggleSelection(selected, second)
        assertEquals(setOf(first, second), selected)

        selected = OobeStarterShows.toggleSelection(selected, first)
        assertEquals(setOf(second), selected)

        val resolved = OobeStarterShows.selectedShows(selected)
        assertEquals(listOf(OobeStarterShows.catalog[1]), resolved)
    }
}
