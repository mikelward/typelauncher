package app.typelauncher

import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import android.content.ComponentName
import android.content.Intent
import android.os.Process
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Settings in sections: a titled card per group, quick-nav chips that jump to
 * them, and the Folders and Kiosk mode pages that open in place of the page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp")
class SettingsSectionsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun show(state: LauncherUiState = LauncherUiState()) {
        composeRule.setContent {
            TypeLauncherTheme {
                SettingsScreen(
                    state = state,
                    innerPadding = PaddingValues(),
                    onCloseSettings = {},
                    onRequestDefaultLauncher = {},
                    onDockEnabledChanged = {},
                    onAppListLayoutChanged = {},
                    onDockVisibleIconCountChanged = {},
                    onAppListSortOrderChanged = {},
                    onUnhideApp = {},
                    onOpenLauncherAppInfo = {},
                    onOpenPlayUpdate = {},
                    onCompletePlayUpdate = {},
                    onDismissPlayUpdate = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun theFoldersRowOpensTheFoldersPageAndBackReturns() {
        show(LauncherUiState(isAppFoldersEnabled = true))
        // Folder settings live on their own page, not the main one.
        composeRule.onNodeWithTag(APP_FOLDERS_SWITCH_TAG).assertDoesNotExist()

        composeRule.onNodeWithTag(SETTINGS_FOLDERS_ROW_TAG).performScrollTo().performClick()

        composeRule.onNodeWithTag(SETTINGS_FOLDERS_SCREEN_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(APP_FOLDERS_SWITCH_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(APP_FOLDERS_EDIT_TAG).assertIsDisplayed()

        composeRule.onNodeWithTag(SETTINGS_SUBPAGE_BACK_BUTTON_TAG).performClick()

        composeRule.onNodeWithTag(SETTINGS_FOLDERS_SCREEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG).assertIsDisplayed()
    }

    @Test
    fun theKioskRowOpensTheKioskPage() {
        show(LauncherUiState(isHomeWidgetsShown = true, isKioskMode = true))
        composeRule.onNodeWithTag(KIOSK_LOCK_SWITCH_TAG).assertDoesNotExist()

        composeRule.onNodeWithTag(SETTINGS_KIOSK_ROW_TAG).performScrollTo().performClick()

        composeRule.onNodeWithTag(SETTINGS_KIOSK_SCREEN_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(KIOSK_MODE_SWITCH_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(KIOSK_LOCK_SWITCH_TAG).assertIsDisplayed()
    }

    @Test
    fun theHiddenAppsRowOpensTheHiddenAppsList() {
        show()

        composeRule.onNodeWithTag(SETTINGS_MANAGE_HIDDEN_APPS_BUTTON_TAG).performScrollTo().performClick()

        composeRule.onNodeWithTag(SETTINGS_HIDDEN_APPS_DIALOG_TAG).assertIsDisplayed()
    }

    @Test
    fun backFromTheKioskPageReturnsToTheKioskRow() {
        show(LauncherUiState(isHomeWidgetsShown = true))
        composeRule.onNodeWithTag(SETTINGS_KIOSK_ROW_TAG).performScrollTo().performClick()

        composeRule.onNodeWithTag(SETTINGS_SUBPAGE_BACK_BUTTON_TAG).performClick()
        composeRule.waitForIdle()

        // Still where the user left the page, not back at the top.
        composeRule.onNodeWithTag(SETTINGS_KIOSK_ROW_TAG).assertIsDisplayed()
    }

    @Test
    fun aChipJumpsToItsSectionAndIsSelected() {
        show()
        val search = SettingsSection.Search
        composeRule.onNodeWithTag(SettingsSection.AppList.chipTag).assertIsSelected()

        composeRule.onNodeWithTag(search.chipTag).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(search.headerTag).assertIsDisplayed()
        composeRule.onNodeWithTag(search.chipTag).assertIsSelected()
        composeRule.onNodeWithTag(SettingsSection.AppList.chipTag).assertIsNotSelected()
    }

    @Test
    fun theLastChipStaysSelectedThoughItsSectionCannotReachTheTop() {
        show()
        val experimental = SettingsSection.Experimental

        composeRule.onNodeWithTag(experimental.chipTag).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(EARLY_KEYBOARD_OPEN_SWITCH_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(experimental.chipTag).assertIsSelected()
    }

    /**
     * Scrolling by hand from top to bottom selects every chip on the way, even
     * the short sections near the end whose headers can't reach the top.
     */
    @Test
    fun scrollingThroughThePageSelectsEveryChip() {
        show()
        val seen = linkedSetOf<SettingsSection>()
        repeat(400) {
            seen += SettingsSection.entries.single { section ->
                composeRule.onNodeWithTag(section.chipTag).fetchSemanticsNode()
                    .config.getOrElseNullable(SemanticsProperties.Selected) { false } == true
            }
            composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG)
                .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 40f) }
            composeRule.waitForIdle()
        }
        assertEquals(SettingsSection.entries.toList(), seen.toList())
    }

    /**
     * The chip row slides with the page: the first chip at the start edge at
     * the top, the last at the end edge at the bottom, part way in between, so
     * chips on both sides stay in view.
     */
    @Test
    @Config(qualifiers = "w320dp-h891dp")
    fun theChipRowSlidesWithThePage() {
        show()
        val first = SettingsSection.entries.first().chipTag
        val last = SettingsSection.entries.last().chipTag
        val row = bounds(SETTINGS_QUICK_NAV_TAG)
        val rowPad = with(composeRule.density) { 16.dp.toPx() }
        val minTouch = with(composeRule.density) { 48.dp.toPx() }
        val startInset = bounds(first).left - row.left
        assertTrue("the first chip starts the row", startInset in 0f..with(composeRule.density) { 24.dp.toPx() })
        assertTrue("the chips overflow the row", bounds(last).right > row.right)

        scrollPageBy(1_200f)
        assertTrue("part way, the first chip has slid off", bounds(first).left < row.left + startInset - 1f)
        assertTrue("part way, the last chip is still off the end", bounds(last).right > row.right - rowPad + 1f)

        scrollPageBy(100_000f)
        val lastBounds = bounds(last)
        val lastTouchInset = ((minTouch - lastBounds.width) / 2f).coerceAtLeast(0f)
        assertEquals(row.right - rowPad - lastTouchInset, lastBounds.right, 1f)
    }

    /**
     * Dragging the chip row while the page moves must not stop the row from
     * following the page afterwards.
     */
    @Test
    @Config(qualifiers = "w320dp-h891dp")
    fun theChipRowKeepsFollowingAfterTheUserDragsIt() {
        show()
        val first = SettingsSection.entries.first().chipTag
        composeRule.onNodeWithTag(SETTINGS_QUICK_NAV_TAG).performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(-40f, 0f))
        }
        scrollPageBy(600f)
        composeRule.onNodeWithTag(SETTINGS_QUICK_NAV_TAG).performTouchInput { up() }
        composeRule.waitForIdle()
        val afterDrag = bounds(first).left

        scrollPageBy(600f)

        assertTrue("the row moved on with the page", bounds(first).left < afterDrag - 1f)
    }

    private fun scrollPageBy(px: Float) {
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, px) }
        composeRule.waitForIdle()
    }

    /** Unclipped bounds: a chip slid past the row's edge keeps its real position. */
    private fun bounds(tag: String): androidx.compose.ui.geometry.Rect {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return androidx.compose.ui.geometry.Rect(node.positionInRoot, node.size.toSize())
    }

    @Test
    fun iconsPerRowSitsUnderAppearanceBeforeDock() {
        show()

        composeRule.onNodeWithTag(SettingsSection.Appearance.chipTag).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(DOCK_ICON_COUNT_SLIDER_TAG).performScrollTo().assertIsDisplayed()
        // Unclipped positions: on a short screen a header can sit scrolled
        // out from under the pinned banners, search field and chips.
        val sliderTop = composeRule.onNodeWithTag(DOCK_ICON_COUNT_SLIDER_TAG).fetchSemanticsNode().positionInRoot.y
        val appearanceTop = composeRule.onNodeWithTag(SettingsSection.Appearance.headerTag)
            .fetchSemanticsNode().positionInRoot.y
        val dockTop = composeRule.onNodeWithTag(SettingsSection.Dock.headerTag)
            .fetchSemanticsNode().positionInRoot.y
        assertEquals(true, sliderTop > appearanceTop && sliderTop < dockTop)
    }

    @Test
    fun theAppListPreviewShowsFoldersWhenTheyAreOn() {
        val apps = listOf(app("Chess", AppCategory.Games), app("Sudoku", AppCategory.Games), app("Mail"))
        val gamesInPreview = hasTestTag("$APP_LIST_FOLDER_TAG:games") and
            hasAnyAncestor(hasTestTag(SETTINGS_APP_LIST_PREVIEW_TAG))

        show(LauncherUiState(filteredApps = apps, isAppFoldersEnabled = true))
        composeRule.onNode(gamesInPreview, useUnmergedTree = true).assertExists()
    }

    @Test
    fun theAppListPreviewShowsNoFoldersWhenTheyAreOff() {
        val apps = listOf(app("Chess", AppCategory.Games), app("Sudoku", AppCategory.Games), app("Mail"))
        val gamesInPreview = hasTestTag("$APP_LIST_FOLDER_TAG:games") and
            hasAnyAncestor(hasTestTag(SETTINGS_APP_LIST_PREVIEW_TAG))

        show(LauncherUiState(filteredApps = apps, isAppFoldersEnabled = false))
        composeRule.onNode(gamesInPreview, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun theAppListPreviewFitsAsManyIconsPerRowAsHome() {
        // Twelve apps in the icon grid: Home fits the same count per row as the
        // dock, so the preview's first row should too.
        val apps = (1..12).map { app("App $it") }
        show(LauncherUiState(filteredApps = apps, appListLayout = AppListLayout.IconOnly))
        composeRule.onNodeWithTag(SETTINGS_APP_LIST_PREVIEW_TAG, useUnmergedTree = true).performScrollTo()
        val tops = apps.mapNotNull { app ->
            composeRule.onAllNodes(hasTestTag("$APP_ICON_ONLY_BUTTON_TAG:${app.name}"), useUnmergedTree = true)
                .fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.top
        }
        val firstRow = tops.count { kotlin.math.abs(it - tops.min()) < 1f }
        val expected = dockIconSizing(411, LauncherUiState().dockIconSizeDp).slotCount
        assertEquals(expected, firstRow)
    }

    @Test
    fun theAppListPreviewShowsOneWholeListRowWhateverTheIconSize() {
        assertThePreviewShowsOneWholeRow(listOf("App 1", "App 2", "App 3"), dockIconSizeDp = 32)
    }

    @Test
    @Config(fontScale = 2f)
    fun theAppListPreviewShowsOneWholeListRowAtALargeFontSize() {
        assertThePreviewShowsOneWholeRow(listOf("A rather long app name that wraps", "App 2", "App 3"))
    }

    @Test
    fun theAppListPreviewShowsOneRowOfFoldersInTheGrid() {
        // Two apps in each of twelve categories: more folders than a row holds.
        val apps = AppCategory.entries.take(12).flatMap { category ->
            listOf(app("${category.name} 1", category), app("${category.name} 2", category))
        }
        show(LauncherUiState(filteredApps = apps, isAppFoldersEnabled = true, appListLayout = AppListLayout.IconOnly))
        val preview = composeRule.onNodeWithTag(SETTINGS_APP_LIST_PREVIEW_TAG, useUnmergedTree = true)
            .performScrollTo().fetchSemanticsNode()
        val tile = composeRule.onAllNodes(
            hasTestTag("$APP_LIST_FOLDER_TAG:${AppCategory.entries.first().storageKey}"),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().first()
        assertTrue(preview.size.height < 2 * tile.size.height)
    }

    private fun assertThePreviewShowsOneWholeRow(names: List<String>, dockIconSizeDp: Int = LauncherUiState().dockIconSizeDp) {
        val apps = names.map { app(it) }
        show(LauncherUiState(filteredApps = apps, appListLayout = AppListLayout.NameBeside, dockIconSizeDp = dockIconSizeDp))
        // Unclipped sizes and positions: the preview's list clips a row cut
        // short, which clipped bounds would hide.
        val preview = composeRule.onNodeWithTag(SETTINGS_APP_LIST_PREVIEW_TAG, useUnmergedTree = true)
            .performScrollTo().fetchSemanticsNode()
        val previewBottom = preview.positionInRoot.y + preview.size.height
        val rows = apps.mapNotNull { app ->
            composeRule.onAllNodes(hasTestTag("$APP_ROW_TAG:${app.name}"), useUnmergedTree = true)
                .fetchSemanticsNodes().firstOrNull()
        }.filter { it.positionInRoot.y < previewBottom - 1f }
        assertEquals(1, rows.size)
        assertEquals(rows[0].size.height.toFloat(), preview.size.height.toFloat(), 1f)
    }

    @Test
    fun theKioskRowShowsWithWidgetsOffAndSaysWhatItNeeds() {
        show(LauncherUiState(isHomeWidgetsShown = false))
        composeRule.onNodeWithTag(SETTINGS_KIOSK_ROW_TAG).performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText("Needs widgets on home screen").assertIsDisplayed()
    }

    private fun app(name: String, category: AppCategory? = null): InstalledApp = InstalledApp(
        name = name,
        packageName = "com.example.${name.lowercase()}",
        launchIntent = Intent.makeMainActivity(ComponentName("com.example.${name.lowercase()}", "Main")),
        user = Process.myUserHandle(),
        isWorkApp = false,
        launchWithLauncherApps = false,
        declaredCategory = category,
    )
}

/** Which section the page counts as on screen, from where the headers sit. */
class CurrentSettingsSectionTest {
    private val offsets = mapOf(
        SettingsSection.AppList to 100,
        SettingsSection.Appearance to 600,
        SettingsSection.Dock to 1000,
        SettingsSection.Search to 1400,
        SettingsSection.HomeScreen to 1800,
        SettingsSection.Privacy to 2300,
    )

    @Test
    fun aboveTheFirstHeaderItIsTheFirstSection() {
        assertEquals(SettingsSection.AppList, currentSettingsSection(offsets, 0, 16, maxScroll = 5000))
    }

    @Test
    fun itIsTheLastHeaderAtOrAboveTheTop() {
        assertEquals(SettingsSection.Appearance, currentSettingsSection(offsets, 700, 16, maxScroll = 5000))
    }

    @Test
    fun aHeaderJustBelowTheTopCountsWithinTheSlack() {
        assertEquals(SettingsSection.Dock, currentSettingsSection(offsets, 990, 16, maxScroll = 5000))
    }

    @Test
    fun atTheBottomItIsTheLastSection() {
        assertEquals(SettingsSection.Privacy, currentSettingsSection(offsets, 2000, 16, maxScroll = 2000))
    }

    /** Home screen (1784) and Privacy (2284) can't reach the top of a page that stops at 1700. */
    @Test
    fun sectionsThatCannotReachTheTopShareTheLastStretch() {
        assertEquals(SettingsSection.Search, currentSettingsSection(offsets, 1300, 16, maxScroll = 1700))
        assertEquals(SettingsSection.HomeScreen, currentSettingsSection(offsets, 1500, 16, maxScroll = 1700))
        assertEquals(SettingsSection.Privacy, currentSettingsSection(offsets, 1700, 16, maxScroll = 1700))
    }

    @Test
    fun progressCountsThePartOfTheSectionScrolledPast() {
        // AppList's turn starts at 84, Appearance's at 584.
        assertEquals(0f, settingsSectionProgress(offsets, 0, 16, maxScroll = 5000))
        assertEquals(0.5f, settingsSectionProgress(offsets, 334, 16, maxScroll = 5000), 0.001f)
        assertEquals(1f, settingsSectionProgress(offsets, 584, 16, maxScroll = 5000), 0.001f)
    }

    @Test
    fun progressReachesTheLastSectionAtTheBottom() {
        assertEquals(5f, settingsSectionProgress(offsets, 1700, 16, maxScroll = 1700), 0.001f)
    }

    @Test
    fun aPageThatDoesNotScrollStaysOnTheFirstSection() {
        assertEquals(SettingsSection.AppList, currentSettingsSection(offsets, 0, 16, maxScroll = 0))
    }
}

/** The chip row fades at the physical edge that has more chips past it. */
class SettingsQuickNavFadesTest {
    @Test
    fun leftToRight_fadesTheRightEdgeWhileMoreChipsFollow() {
        assertEquals(
            SettingsQuickNavFades(left = false, right = true),
            settingsQuickNavFades(canScrollBackward = false, canScrollForward = true, LayoutDirection.Ltr),
        )
    }

    @Test
    fun rightToLeft_fadesTheLeftEdgeWhileMoreChipsFollow() {
        // The row starts at the right, so the chips still to come are off the left.
        assertEquals(
            SettingsQuickNavFades(left = true, right = false),
            settingsQuickNavFades(canScrollBackward = false, canScrollForward = true, LayoutDirection.Rtl),
        )
    }

    @Test
    fun rightToLeft_fadesTheRightEdgeOnceScrolledPastTheFirstChip() {
        assertEquals(
            SettingsQuickNavFades(left = false, right = true),
            settingsQuickNavFades(canScrollBackward = true, canScrollForward = false, LayoutDirection.Rtl),
        )
    }
}
