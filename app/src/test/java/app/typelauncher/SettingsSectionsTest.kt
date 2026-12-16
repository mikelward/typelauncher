package app.typelauncher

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
        val privacy = SettingsSection.Privacy

        composeRule.onNodeWithTag(privacy.chipTag).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ANALYTICS_SWITCH_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(privacy.chipTag).assertIsSelected()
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
        assertEquals(SettingsSection.AppList, currentSettingsSection(offsets, 0, 16, canScrollForward = true))
    }

    @Test
    fun itIsTheLastHeaderAtOrAboveTheTop() {
        assertEquals(SettingsSection.Appearance, currentSettingsSection(offsets, 700, 16, canScrollForward = true))
    }

    @Test
    fun aHeaderJustBelowTheTopCountsWithinTheSlack() {
        assertEquals(SettingsSection.Dock, currentSettingsSection(offsets, 990, 16, canScrollForward = true))
    }

    @Test
    fun atTheBottomItIsTheLastSection() {
        assertEquals(SettingsSection.Privacy, currentSettingsSection(offsets, 2000, 16, canScrollForward = false))
    }

    @Test
    fun aPageThatDoesNotScrollStaysOnTheFirstSection() {
        assertEquals(SettingsSection.AppList, currentSettingsSection(offsets, 0, 16, canScrollForward = false))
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
