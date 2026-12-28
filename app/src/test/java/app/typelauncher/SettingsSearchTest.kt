package app.typelauncher

import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings search: the field, its results, and where a result takes you. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp")
class SettingsSearchTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var appInfoOpened = 0
    private lateinit var dispatcher: OnBackPressedDispatcher

    private fun show(state: LauncherUiState = LauncherUiState()) {
        composeRule.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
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
                    onOpenLauncherAppInfo = { appInfoOpened++ },
                    onOpenPlayUpdate = {},
                    onCompletePlayUpdate = {},
                    onDismissPlayUpdate = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun search(query: String) {
        composeRule.onNodeWithTag(SETTINGS_SEARCH_FIELD_TAG).performTextInput(query)
        composeRule.waitForIdle()
    }

    private fun result(target: SettingsSearchTarget) = composeRule.onNodeWithTag(target.rowTag)

    @Test
    fun searchingShowsResultsInPlaceOfTheSections() {
        show()
        composeRule.onNodeWithTag(SettingsSection.AppList.chipTag).assertIsDisplayed()
        search("dark")
        result(SettingsSearchTarget.Theme).assertIsDisplayed()
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(SettingsSection.AppList.chipTag).assertDoesNotExist()
    }

    @Test
    fun clearingTheSearchBringsTheSectionsBack() {
        show()
        search("dark")
        composeRule.onNodeWithTag(SETTINGS_SEARCH_CLEAR_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(SETTINGS_SEARCH_RESULTS_TAG).assertDoesNotExist()
    }

    /** How far below the top of the scrolling page (under the chips) [tag] sits, in dp. */
    private fun dpBelowTheChips(tag: String): Float {
        val chips = composeRule.onNodeWithTag(SettingsSection.AppList.chipTag).fetchSemanticsNode().boundsInRoot
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        return (node.top - chips.bottom) / composeRule.density.density
    }

    @Test
    fun aResultScrollsItsSettingToTheTop() {
        show()
        search("keyboard")
        result(SettingsSearchTarget.KeyboardAutoShow).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_SEARCH_RESULTS_TAG).assertDoesNotExist()
        // The switch sits a little below its row's top; the row is at the top.
        assertTrue(dpBelowTheChips(KEYBOARD_AUTO_SHOW_SWITCH_TAG) in 0f..48f)
    }

    @Test
    fun aResultScrollsEvenTheLastSettingToTheTop() {
        show()
        search("analytics")
        result(SettingsSearchTarget.Analytics).performClick()
        composeRule.waitForIdle()
        assertTrue(dpBelowTheChips(ANALYTICS_SWITCH_TAG) in 0f..48f)
    }

    @Test
    fun aResultForADropdownOpensItsMenu() {
        show()
        search("dark")
        result(SettingsSearchTarget.Theme).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(THEME_MODE_OPTION_DARK_TAG).assertIsDisplayed()
    }

    @Test
    fun aResultForASwitchOpensNoMenu() {
        show()
        search("keyboard")
        result(SettingsSearchTarget.KeyboardAutoShow).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(THEME_MODE_OPTION_DARK_TAG).assertDoesNotExist()
    }

    @Test
    fun aResultOnAPageOpensThePage() {
        show(LauncherUiState(isHomeWidgetsShown = true, isKioskMode = true))
        search("camera")
        result(SettingsSearchTarget.KioskWakeOnCamera).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_KIOSK_SCREEN_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(KIOSK_DIM_WHEN_IDLE_SWITCH_TAG).assertIsDisplayed()
    }

    @Test
    fun aResultScrollsTheLastSettingOnAShortPageToTheTop() {
        show(LauncherUiState(isHomeWidgetsShown = true, isKioskMode = true))
        search("night")
        result(SettingsSearchTarget.KioskBlankAtNight).performClick()
        composeRule.waitForIdle()
        val back = composeRule.onNodeWithTag(SETTINGS_SUBPAGE_BACK_BUTTON_TAG).fetchSemanticsNode().boundsInRoot
        val row = composeRule.onNodeWithTag(KIOSK_BLANK_AT_NIGHT_SWITCH_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue((row.top - back.bottom) / composeRule.density.density in 0f..48f)
    }

    @Test
    fun aBackSwipeLeavesTheSearchedRowWhereItWas() {
        // Settings, revealed under the swipe, mustn't take the page's end
        // space: the row would drop, and stay dropped if the swipe is cancelled
        // (Codex on PR #941).
        show(LauncherUiState(isHomeWidgetsShown = true, isKioskMode = true))
        search("night")
        result(SettingsSearchTarget.KioskBlankAtNight).performClick()
        composeRule.waitForIdle()
        fun rowBelowBack(): Float {
            val back = composeRule.onNodeWithTag(SETTINGS_SUBPAGE_BACK_BUTTON_TAG).fetchSemanticsNode().boundsInRoot
            val row = composeRule.onNodeWithTag(KIOSK_BLANK_AT_NIGHT_SWITCH_TAG).fetchSemanticsNode().boundsInRoot
            return (row.top - back.bottom) / composeRule.density.density
        }
        val swipe = { progress: Float ->
            BackEventCompat(touchX = 0f, touchY = 0f, progress = progress, swipeEdge = BackEventCompat.EDGE_LEFT)
        }
        composeRule.runOnUiThread {
            dispatcher.dispatchOnBackStarted(swipe(0f))
            dispatcher.dispatchOnBackProgressed(swipe(0.4f))
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        composeRule.waitForIdle()
        assertTrue(rowBelowBack() in 0f..48f)
    }

    @Test
    fun aSettingThePageHidesIsNotFound() {
        // "Call using" shows only while contacts are searched.
        show()
        search("call using")
        result(SettingsSearchTarget.CallUsing).assertDoesNotExist()
        composeRule.onNodeWithTag(SETTINGS_SEARCH_NO_MATCH_TAG).assertIsDisplayed()
    }

    @Test
    fun aSettingThePageShowsIsFound() {
        show(LauncherUiState(isContactSearchEnabled = true))
        search("call using")
        result(SettingsSearchTarget.CallUsing).assertIsDisplayed()
    }

    @Test
    fun theDefaultLauncherButtonSitsAboveTheFieldEvenWhileSearching() {
        show()
        val field = composeRule.onNodeWithTag(SETTINGS_SEARCH_FIELD_TAG).fetchSemanticsNode().boundsInRoot
        val button = composeRule.onNodeWithTag(DEFAULT_LAUNCHER_BUTTON_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(button.bottom <= field.top)
        search("launcher")
        composeRule.onNodeWithTag(DEFAULT_LAUNCHER_BUTTON_TAG).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h480dp")
    fun theDefaultLauncherResultShowsTheButtonWhenTheAlertsOutgrowTheirSpace() {
        show(
            LauncherUiState(
                isTelemetryConsentPending = true,
                playUpdate = PlayUpdateState.Available(versionCode = 2),
            ),
        )
        search("launcher")
        result(SettingsSearchTarget.DefaultLauncher).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(DEFAULT_LAUNCHER_BUTTON_TAG).assertIsDisplayed()
        val banners = composeRule.onNodeWithTag(SETTINGS_BANNERS_TAG).fetchSemanticsNode().boundsInRoot
        val button = composeRule.onNodeWithTag(DEFAULT_LAUNCHER_BUTTON_TAG).fetchSemanticsNode()
        // Whole, not just a sliver at the stack's edge.
        assertEquals(button.size.height.toFloat(), button.boundsInRoot.height, 1f)
        assertTrue(button.boundsInRoot.bottom <= banners.bottom + 1f)
    }

    @Test
    fun anUpdateBannerSitsAboveTheField() {
        show(LauncherUiState(isDefaultLauncher = true, playUpdate = PlayUpdateState.Available(versionCode = 2)))
        val field = composeRule.onNodeWithTag(SETTINGS_SEARCH_FIELD_TAG).fetchSemanticsNode().boundsInRoot
        val banner = composeRule.onNodeWithTag(PLAY_UPDATE_BANNER_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(banner.bottom <= field.top)
    }

    @Test
    fun theDefaultLauncherIsNotFoundOnceItIsTheDefault() {
        show(LauncherUiState(isDefaultLauncher = true))
        composeRule.onNodeWithTag(DEFAULT_LAUNCHER_BUTTON_TAG).assertDoesNotExist()
        search("default launcher")
        result(SettingsSearchTarget.DefaultLauncher).assertDoesNotExist()
    }

    @Test
    fun aMenuResultDoesWhatTheMenuItemDoes() {
        show()
        search("app info")
        result(SettingsSearchTarget.AppInfo).performClick()
        composeRule.waitForIdle()
        assertEquals(1, appInfoOpened)
    }

    @Test
    fun aResultShowsWhatItIsSetToNow() {
        show(LauncherUiState(isDockEnabled = false))
        search("show dock")
        result(SettingsSearchTarget.ShowDock).assertIsDisplayed()
        composeRule.onNode(
            hasText("Off") and hasAnyAncestor(hasTestTag(SettingsSearchTarget.ShowDock.rowTag)),
            useUnmergedTree = true,
        ).assertIsDisplayed()
    }
}
