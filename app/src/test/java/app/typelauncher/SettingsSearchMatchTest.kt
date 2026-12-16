package app.typelauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchMatchTest {
    private val entries = listOf(
        SettingsSearchEntry(SettingsSearchTarget.Theme, "Theme", "Appearance", options = listOf("System", "Light", "Dark"), keywords = listOf("dark mode", "night mode")),
        SettingsSearchEntry(SettingsSearchTarget.IconShape, "Icon shape", "Appearance", options = listOf("System", "Circle", "Squircle"), keywords = listOf("round", "rounded")),
        SettingsSearchEntry(SettingsSearchTarget.ShowDock, "Show dock", "Dock"),
        SettingsSearchEntry(SettingsSearchTarget.DockStyle, "Dock style", "Dock"),
        SettingsSearchEntry(SettingsSearchTarget.LandscapeDock, "Landscape dock", "Dock"),
        SettingsSearchEntry(SettingsSearchTarget.KeyboardAutoShow, "Show keyboard automatically", "Search", keywords = listOf("typing")),
        SettingsSearchEntry(SettingsSearchTarget.ShowWallpaper, "Show wallpaper", "Home screen", keywords = listOf("background")),
        SettingsSearchEntry(SettingsSearchTarget.KioskMode, "Kiosk mode", "Home screen › Kiosk mode"),
        SettingsSearchEntry(SettingsSearchTarget.KioskLock, "Lock screen automatically", "Home screen › Kiosk mode"),
    )

    private fun targets(query: String) = searchSettings(entries, query).map { it.target }

    @Test
    fun aTitleStartingWithTheQueryComesFirstThenWordStartsInPageOrder() {
        assertEquals(
            listOf(SettingsSearchTarget.DockStyle, SettingsSearchTarget.ShowDock, SettingsSearchTarget.LandscapeDock),
            targets("dock"),
        )
    }

    @Test
    fun aWordStartInALowercaseTitleIsHighlighted() {
        val showDock = searchSettings(entries, "dock").single { it.target == SettingsSearchTarget.ShowDock }
        assertEquals(listOf(5, 6, 7, 8), showDock.titleHighlight)
    }

    @Test
    fun anOptionFindsItsSettingAndSaysWhichOption() {
        val result = searchSettings(entries, "dark").single()
        assertEquals(SettingsSearchTarget.Theme, result.target)
        assertEquals(SettingsSearchAlso(isOption = true, text = "Dark", highlight = listOf(0, 1, 2, 3)), result.also)
    }

    @Test
    fun anotherWordFindsItsSetting() {
        val result = searchSettings(entries, "night").single()
        assertEquals(SettingsSearchTarget.Theme, result.target)
        assertEquals("night mode", result.also?.text)
        assertEquals(false, result.also?.isOption)
    }

    @Test
    fun otherWordsMatchOnlyFromAWordStart() {
        // "background" holds "round", but that isn't what anyone typing "round" means.
        assertEquals(listOf(SettingsSearchTarget.IconShape), targets("round"))
    }

    @Test
    fun aLooseTitleMatchComesAfterEveryPreciseOne() {
        // "kbd" reaches "Show keyboard automatically" only loosely.
        val results = searchSettings(entries, "kbd")
        assertEquals(listOf(SettingsSearchTarget.KeyboardAutoShow), results.map { it.target })
        assertEquals(listOf(5, 8, 12), results.single().titleHighlight)
    }

    @Test
    fun theLocationFindsTheSettingsOnAPageAfterTitleMatches() {
        assertEquals(listOf(SettingsSearchTarget.KioskMode, SettingsSearchTarget.KioskLock), targets("kiosk"))
        assertNull(searchSettings(entries, "kiosk").last().also)
    }

    @Test
    fun casingDoesNotMatter() {
        assertEquals(targets("dock"), targets("DOCK"))
    }

    @Test
    fun aBlankQueryFindsNothing() {
        assertTrue(targets("  ").isEmpty())
    }

    @Test
    fun nothingMatchesNothing() {
        assertTrue(targets("zzz").isEmpty())
    }

    @Test
    fun theKeyStartsEveryWordWithACapitalAndKeepsItsLength() {
        assertEquals("App List/Grid Style", settingsSearchKey("App list/grid style"))
        assertEquals("Re-Sort All Apps", settingsSearchKey("Re-sort all apps"))
        assertEquals("Don't", settingsSearchKey("don't"))
    }
}
