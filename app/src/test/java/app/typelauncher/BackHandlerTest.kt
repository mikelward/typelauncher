package app.typelauncher

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Covers the launcher's back-press chain. Without an in-app handler the
 * system default for back is `Activity.finish()` — as the default home the
 * system immediately relaunches the finished activity, so backing out of
 * settings *looked* like it worked while actually tearing down and
 * rebuilding the whole activity + ViewModel; as a non-default app it simply
 * exited the launcher. The handler must close the topmost launcher surface
 * (settings → widget picker → recents tray) and stay unregistered when
 * nothing is open so the system default still applies on a bare Home.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class BackHandlerTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var closeSettingsCount = 0
    private var dismissPickerCount = 0
    private val recentsOpenChanges = mutableListOf<Boolean>()

    private fun setLauncherContent(initialState: LauncherUiState) {
        var state by mutableStateOf(initialState)
        composeRule.setContent {
            TypeLauncherTheme {
                TypeLauncherApp(
                    state = state,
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
                    onUnhideApp = {},
                    onOpenSettings = {},
                    onCloseSettings = {
                        closeSettingsCount += 1
                        state = state.copy(isSettingsOpen = false)
                    },
                    onRequestDefaultLauncher = {},
                    onDockEnabledChanged = {},
                    onAppListLayoutChanged = {},
                    onDockVisibleIconCountChanged = {},
                    onAppListSortOrderChanged = {},
                    onShowAgenda = {},
                    onShowWidgets = {},
                    onShowHome = {},
                    onSetRecentsOpen = { open ->
                        recentsOpenChanges += open
                        state = state.copy(isRecentsOpen = open)
                    },
                    appWidgetHost = null,
                    appWidgetManager = null,
                    onAddWidget = {},
                    onDismissWidgetPicker = {
                        dismissPickerCount += 1
                        state = state.copy(isAddingWidget = false)
                    },
                    onSelectWidget = {},
                    onRemoveWidget = {},
                    onRequestCalendarPermission = {},
                    onOpenAgendaEvent = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun pressBack() {
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    @Test
    fun backClosesSettingsPage() {
        setLauncherContent(LauncherUiState(filteredApps = emptyList(), isSettingsOpen = true))

        pressBack()

        assertEquals(1, closeSettingsCount)
        assertEquals(0, dismissPickerCount)
        assertEquals(emptyList<Boolean>(), recentsOpenChanges)
    }

    @Test
    fun backFromASettingsPageReturnsToSettings() {
        setLauncherContent(LauncherUiState(filteredApps = emptyList(), isSettingsOpen = true))
        composeRule.onNodeWithText("Folders").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_FOLDERS_SCREEN_TAG).assertExists()

        pressBack()
        composeRule.onNodeWithTag(SETTINGS_FOLDERS_SCREEN_TAG).assertDoesNotExist()
        assertEquals(0, closeSettingsCount)

        pressBack()
        assertEquals(1, closeSettingsCount)
    }

    @Test
    fun theKioskDisplayStartsOnlyOnceABackSwipeFromSettingsCommits() {
        // The kiosk display hides the bars and sets the window's brightness:
        // beneath Settings, under a swipe the user may cancel, it mustn't
        // (Codex on PR #941).
        setLauncherContent(
            LauncherUiState(
                filteredApps = emptyList(),
                isSettingsOpen = true,
                isKioskMode = true,
                isHomeWidgetsShown = true,
            ),
        )
        val dispatcher = composeRule.activity.onBackPressedDispatcher
        val swipe = { progress: Float ->
            BackEventCompat(touchX = 0f, touchY = 0f, progress = progress, swipeEdge = BackEventCompat.EDGE_LEFT)
        }
        composeRule.runOnUiThread {
            dispatcher.dispatchOnBackStarted(swipe(0f))
            dispatcher.dispatchOnBackProgressed(swipe(0.4f))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(KIOSK_SCREEN_TAG).assertDoesNotExist()

        composeRule.runOnUiThread { dispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, closeSettingsCount)
        composeRule.onNodeWithTag(KIOSK_SCREEN_TAG).assertExists()
    }

    @Test
    fun backClosesSettingsBeforeDismissingThePicker() {
        // Settings overlays the whole carousel, so it is the topmost surface
        // even while the widget picker is open underneath.
        setLauncherContent(
            LauncherUiState(
                filteredApps = emptyList(),
                isSettingsOpen = true,
                isAddingWidget = true,
            ),
        )

        pressBack()
        assertEquals(1, closeSettingsCount)
        assertEquals(0, dismissPickerCount)

        pressBack()
        assertEquals(1, closeSettingsCount)
        assertEquals(1, dismissPickerCount)
    }

    @Test
    fun backClosesRecentsTray() {
        setLauncherContent(LauncherUiState(filteredApps = emptyList(), isRecentsOpen = true))

        pressBack()

        assertEquals(listOf(false), recentsOpenChanges)
        assertEquals(0, closeSettingsCount)
    }

    @Test
    fun backFallsThroughToTheSystemWhenNothingIsOpen() {
        setLauncherContent(LauncherUiState(filteredApps = emptyList()))

        // The handler must not even be registered, so the system default
        // (no-op for the default home) applies instead of a swallowed event.
        composeRule.runOnUiThread {
            assertFalse(composeRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        }
    }
}
