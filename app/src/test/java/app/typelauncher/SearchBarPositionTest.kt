package app.typelauncher

import android.content.Intent
import android.os.Process
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Search bar" set to Bottom: Home puts the search bar under the app list, dock and
 * recents bar, resting on the bottom edge with the keyboard closed and just
 * above the keyboard's reserved space with it open, without resizing the list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class SearchBarPositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun fakeApp(name: String): InstalledApp =
        InstalledApp(
            name = name,
            packageName = "app.typelauncher.fake.$name",
            launchIntent = Intent(),
            user = Process.myUserHandle(),
            isWorkApp = false,
            launchWithLauncherApps = false,
        )

    private var state by mutableStateOf(LauncherUiState())

    private fun setHome(isSearchBarAtBottom: Boolean, keyboardReservation: Dp = 0.dp) {
        val apps = (1..30).map { fakeApp("App%02d".format(it)) }
        state = LauncherUiState(
            filteredApps = apps,
            dockedApps = listOf(fakeApp("Docked01").copy(isDocked = true)),
            isDockEnabled = true,
            recentApps = apps.take(3),
            isRecentsOpen = true,
            isKeyboardAutoShown = false,
            searchBarPosition = if (isSearchBarAtBottom) SearchBarPosition.Bottom else SearchBarPosition.Top,
        )
        composeRule.setContent {
            TypeLauncherTheme {
                HomeScreen(
                    state = state,
                    innerPadding = PaddingValues(),
                    bodyReady = true,
                    primaryBottomPadding = keyboardReservation,
                    onQueryChanged = {},
                    onClearQuery = {},
                    onLaunchActiveApp = {},
                    onLaunchApp = {},
                    onOpenAppInfo = {},
                    onToggleDock = { _, _ -> },
                    onResetRank = {},
                    onRenameApp = { _, _ -> },
                    onHideApp = {},
                    onUninstallApp = {},
                    onDismissRecent = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun bounds(tag: String): Rect =
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun rootHeightPx(): Float = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.bottom

    private fun dpToPx(dp: Dp): Float = dp.value * composeRule.density.density

    @Test
    fun searchBarIsAtTopByDefault() {
        setHome(isSearchBarAtBottom = false)

        assertTrue(bounds(SEARCH_FIELD_TAG).bottom <= bounds(APPS_CARD_TAG).top)
    }

    @Test
    fun searchBarSitsBelowListDockAndRecentsAtTheBottomEdge() {
        setHome(isSearchBarAtBottom = true)

        val search = bounds(SEARCH_FIELD_TAG)
        assertTrue(bounds(APPS_CARD_TAG).bottom <= bounds(DOCK_CARD_TAG).top)
        assertTrue(bounds(DOCK_CARD_TAG).bottom <= bounds(HOME_BOTTOM_BAR_TAG).top)
        assertTrue(bounds(HOME_BOTTOM_BAR_TAG).bottom <= search.top)
        // Only the card's own padding and Home's content inset below it.
        val gapBelow = rootHeightPx() - search.bottom
        assertTrue("gap below search bar: $gapBelow", gapBelow in 0f..dpToPx(BOTTOM_SLACK))
    }

    @Test
    fun searchBarSitsJustAboveTheKeyboard() {
        val keyboard = 300.dp
        setHome(isSearchBarAtBottom = true, keyboardReservation = keyboard)

        val search = bounds(SEARCH_FIELD_TAG)
        val keyboardTop = rootHeightPx() - dpToPx(keyboard)
        val gapAboveKeyboard = keyboardTop - search.bottom
        assertTrue("gap above keyboard: $gapAboveKeyboard", gapAboveKeyboard in 0f..dpToPx(BOTTOM_SLACK))
        assertTrue(bounds(DOCK_CARD_TAG).bottom <= search.top)
    }

    @Test
    fun movingTheSearchBarKeepsTheAppListHeight() {
        setHome(isSearchBarAtBottom = false)
        val topHeight = bounds(APPS_CARD_TAG).height

        state = state.copy(searchBarPosition = SearchBarPosition.Bottom)
        composeRule.waitForIdle()

        assertEquals(topHeight, bounds(APPS_CARD_TAG).height, 1f)
    }

    private companion object {
        val BOTTOM_SLACK = 24.dp
    }
}
