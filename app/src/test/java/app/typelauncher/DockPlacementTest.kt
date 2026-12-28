package app.typelauncher

import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Dock position" set to Top: Home places the personal dock (and the work dock
 * beneath it) below the top search bar and above the app list, without resizing
 * the app list. When the search bar is at the bottom, the dock sits at the top
 * edge above the app list and the search bar stays at the bottom.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class DockPlacementTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        context.getSharedPreferences("dock_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun fakeApp(name: String, isWorkApp: Boolean = false): InstalledApp =
        InstalledApp(
            name = name,
            packageName = "app.typelauncher.fake.$name",
            launchIntent = Intent(),
            user = Process.myUserHandle(),
            isWorkApp = isWorkApp,
            launchWithLauncherApps = false,
        )

    private var state by mutableStateOf(LauncherUiState())

    private fun setHome(
        dockPlacement: DockPlacement,
        searchBarPosition: SearchBarPosition = SearchBarPosition.Top,
        withWorkDock: Boolean = true,
    ) {
        val apps = (1..30).map { fakeApp("App%02d".format(it)) }
        val workApp = fakeApp("Work01", isWorkApp = true).copy(isWorkDocked = true)
        state = LauncherUiState(
            filteredApps = apps,
            dockedApps = listOf(fakeApp("Docked01").copy(isDocked = true)),
            workDockedApps = if (withWorkDock) listOf(workApp) else emptyList(),
            isDockEnabled = true,
            isWorkDockEnabled = withWorkDock,
            isWorkProfileConfigured = withWorkDock,
            isWorkProfileActive = withWorkDock,
            dockPlacement = dockPlacement,
            recentApps = apps.take(3),
            isRecentsOpen = true,
            isKeyboardAutoShown = false,
            searchBarPosition = searchBarPosition,
        )
        composeRule.setContent {
            TypeLauncherTheme {
                HomeScreen(
                    state = state,
                    innerPadding = PaddingValues(),
                    bodyReady = true,
                    primaryBottomPadding = 0.dp,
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

    @Test
    fun dockIsAtBottomByDefault() {
        setHome(dockPlacement = DockPlacement.Bottom)

        assertTrue(bounds(SEARCH_FIELD_TAG).bottom <= bounds(APPS_CARD_TAG).top)
        assertTrue(bounds(APPS_CARD_TAG).bottom <= bounds(DOCK_CARD_TAG).top)
        assertTrue(bounds(DOCK_CARD_TAG).bottom <= bounds(WORK_DOCK_CARD_TAG).top)
        assertTrue(bounds(WORK_DOCK_CARD_TAG).bottom <= bounds(HOME_BOTTOM_BAR_TAG).top)
    }

    @Test
    fun dockAtTopSitsBelowSearchBarAndAboveAppListWithWorkDockBetween() {
        setHome(dockPlacement = DockPlacement.Top, searchBarPosition = SearchBarPosition.Top)

        assertTrue(bounds(SEARCH_FIELD_TAG).bottom <= bounds(DOCK_CARD_TAG).top)
        assertTrue(bounds(DOCK_CARD_TAG).bottom <= bounds(WORK_DOCK_CARD_TAG).top)
        assertTrue(bounds(WORK_DOCK_CARD_TAG).bottom <= bounds(APPS_CARD_TAG).top)
        assertTrue(bounds(APPS_CARD_TAG).bottom <= bounds(HOME_BOTTOM_BAR_TAG).top)
    }

    @Test
    fun dockAtTopWithBottomSearchBarSitsAboveAppListWhileSearchStaysAtBottom() {
        setHome(dockPlacement = DockPlacement.Top, searchBarPosition = SearchBarPosition.Bottom)

        assertTrue(bounds(DOCK_CARD_TAG).bottom <= bounds(WORK_DOCK_CARD_TAG).top)
        assertTrue(bounds(WORK_DOCK_CARD_TAG).bottom <= bounds(APPS_CARD_TAG).top)
        assertTrue(bounds(APPS_CARD_TAG).bottom <= bounds(HOME_BOTTOM_BAR_TAG).top)
        assertTrue(bounds(HOME_BOTTOM_BAR_TAG).bottom <= bounds(SEARCH_FIELD_TAG).top)
    }

    @Test
    fun movingTheDockKeepsTheAppListHeight() {
        setHome(dockPlacement = DockPlacement.Bottom)
        val bottomHeight = bounds(APPS_CARD_TAG).height

        state = state.copy(dockPlacement = DockPlacement.Top)
        composeRule.waitForIdle()

        assertEquals(bottomHeight, bounds(APPS_CARD_TAG).height, 1f)
    }

    @Test
    fun storeDefaultsToBottomAndRoundTripsTop() {
        val store = DockSettingsStore(context)
        assertEquals(DockPlacement.Bottom, store.dockPlacement)

        store.dockPlacement = DockPlacement.Top
        assertEquals(DockPlacement.Top, DockSettingsStore(context).dockPlacement)

        context.getSharedPreferences("dock_settings", Context.MODE_PRIVATE)
            .edit()
            .putString("dock_placement", "UnknownFutureValue")
            .commit()
        assertEquals(DockPlacement.Bottom, DockSettingsStore(context).dockPlacement)
    }
}
