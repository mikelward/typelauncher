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

    @Test
    fun aRowScrollsToJustBelowTheTop() {
        assertEquals(492, settingsSearchScrollTarget(rowTop = 500, topMarginPx = 8))
        assertEquals(0, settingsSearchScrollTarget(rowTop = 4, topMarginPx = 8))
    }

    @Test
    fun thePageGrowsOnlyWhenItCantScrollFarEnough() {
        // Long enough already: 2000 tall on an 800 screen scrolls 1200.
        assertEquals(2000, settingsSearchPageHeight(contentHeight = 2000, reach = 300, viewportHeight = 800))
        assertEquals(2000, settingsSearchPageHeight(contentHeight = 2000, reach = 0, viewportHeight = 800))
        // Too short to scroll 1500: grows by 300.
        assertEquals(2300, settingsSearchPageHeight(contentHeight = 2000, reach = 1500, viewportHeight = 800))
        // Shorter than the screen: grows past its unused space too.
        assertEquals(1100, settingsSearchPageHeight(contentHeight = 500, reach = 300, viewportHeight = 800))
        // The keyboard closing makes the screen taller: the page grows with it.
        assertEquals(2700, settingsSearchPageHeight(contentHeight = 2000, reach = 1500, viewportHeight = 1200))
    }

    @Test
    fun theAlertsTakeAtMostHalfAndLeaveRoomForSearch() {
        // A tall screen: half.
        assertEquals(400, settingsAlertsMaxHeight(available = 800, reserve = 232))
        // The keyboard open on a short screen: what the field and results leave.
        assertEquals(68, settingsAlertsMaxHeight(available = 300, reserve = 232))
        // Not even that: none.
        assertEquals(0, settingsAlertsMaxHeight(available = 112, reserve = 232))
    }

    @Test
    fun aRowFlashesTwiceThenGoesDark() {
        assertEquals(0f, settingsSearchFlashAlpha(0f), 0f)
        assertEquals(1f, settingsSearchFlashAlpha(0.2f), 0.001f)
        assertEquals(0f, settingsSearchFlashAlpha(0.5f), 0.001f)
        assertEquals(1f, settingsSearchFlashAlpha(0.7f), 0.001f)
        assertEquals(0f, settingsSearchFlashAlpha(1f), 0f)
    }
}
