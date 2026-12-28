package app.typelauncher

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.Process
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders Settings at the top of its scroll — where the bottom chevron says
 * more of the page follows — and again at the end, where only the top chevron
 * is left. `SettingsScrollChevronTest` covers which chevron shows when and
 * what a tap does; these are its pixels. Also the page after a quick-nav chip
 * jump, and the Folders and Kiosk mode pages it opens (`SettingsSectionsTest`
 * covers how they behave), and the Tellyport row shown with Tellyport installed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScrollChevronScreenshotTest {
    private val ioDispatcherRule = MainLooperIoDispatcherRule()
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ioDispatcherRule)
        .around(composeRule)

    @Test
    fun settings_showsTheBottomChevronWhileMorePageFollows() {
        showSettings()
        composeRule.onNodeWithTag(SETTINGS_SCROLL_BOTTOM_CHEVRON_TAG).assertExists()

        capture("compose_settings_scroll_chevron_top_robolectric.png")
    }

    @Test
    fun settings_showsOnlyTheTopChevronAtTheEndOfTheScroll() {
        showSettings()
        // Scroll far past the end: the scrollable clamps to its own maximum, so
        // this lands exactly at the bottom without depending on the page height.
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SETTINGS_SCROLL_TOP_CHEVRON_TAG).assertExists()

        capture("compose_settings_scroll_chevron_bottom_robolectric.png")
    }

    @Test
    fun settings_afterJumpingToAppearance() {
        showSettings()
        composeRule.onNodeWithTag(SettingsSection.Appearance.chipTag).performClick()
        composeRule.waitForIdle()

        capture("compose_settings_jump_appearance_robolectric.png")
    }

    @Test
    fun settings_foldersPage() {
        showSettings(LauncherUiState(isAppFoldersEnabled = true))
        composeRule.onNodeWithTag(SETTINGS_FOLDERS_ROW_TAG).performScrollTo().performClick()
        composeRule.waitForIdle()

        capture("compose_settings_folders_page_robolectric.png")
    }

    @Test
    fun settings_kioskPage() {
        showSettings(LauncherUiState(isHomeWidgetsShown = true, isKioskMode = true, isKioskBlankAtNight = true))
        composeRule.onNodeWithTag(SETTINGS_KIOSK_ROW_TAG).performScrollTo().performClick()
        composeRule.waitForIdle()

        capture("compose_settings_kiosk_page_robolectric.png")
    }

    @Test
    fun settings_appListPreviewWithFolders() {
        // Fixture apps only: a few in each of several folders, plus loose ones.
        val apps = listOf(
            app("Chess", AppCategory.Games), app("Sudoku", AppCategory.Games),
            app("Browser", AppCategory.Internet), app("Mail", AppCategory.Internet),
            app("Lessons", AppCategory.Learning), app("Quiz", AppCategory.Learning),
            app("Music", AppCategory.Media), app("Video", AppCategory.Media),
            app("Notes"), app("Clock"), app("Camera"),
        )
        showSettings(LauncherUiState(filteredApps = apps, isAppFoldersEnabled = true))
        composeRule.onNodeWithTag(SETTINGS_APP_LIST_PREVIEW_TAG, useUnmergedTree = true).performScrollTo()
        composeRule.waitForIdle()

        capture("compose_settings_app_list_preview_folders_robolectric.png")
    }

    @Test
    fun settings_openWithTellyport() {
        showSettings(LauncherUiState(isTellyportInstalled = true, isTellyportEnabled = true))
        // The end of the page, where Privacy is, clear of the bottom chevron.
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(TELLYPORT_SWITCH_TAG).assertExists()

        capture("compose_settings_tellyport_robolectric.png")
    }

    @Test
    fun settings_searchResults() {
        showSettings()
        composeRule.onNodeWithTag(SETTINGS_SEARCH_FIELD_TAG).performTextInput("dark")
        composeRule.waitForIdle()

        capture("compose_settings_search_results_robolectric.png")
    }

    @Test
    fun settings_searchResultsForAWordStart() {
        showSettings()
        composeRule.onNodeWithTag(SETTINGS_SEARCH_FIELD_TAG).performTextInput("dock")
        composeRule.waitForIdle()

        capture("compose_settings_search_results_dock_robolectric.png")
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

    private fun showSettings(state: LauncherUiState = LauncherUiState()) {
        composeRule.setContent {
            // Fixed scheme (no dynamic color) so the chevron's translucent plate
            // is compared against deterministic colors rather than device-tinted
            // ones.
            TypeLauncherTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                SettingsScreen(
                    state = state,
                    // Deliberately none: the chevrons must land on the page
                    // whatever the caller passes, since the band they overhang
                    // into is reserved inside the page rather than borrowed
                    // from the system-bar insets.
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

    // 1080x2400 is the window the `qualifiers` above actually compose into
    // (411dp x 914dp at 420dpi). Capturing at another height re-lays the decor
    // view out at a size Compose never scrolled against, which moves the scroll
    // position relative to the viewport and leaves the end-of-scroll capture
    // showing a page no longer at its end.
    private fun capture(name: String, widthPx: Int = 1080, heightPx: Int = 2400) {
        val isRecord = System.getProperty("roborazzi.test.record") == "true"
        val isVerify = System.getProperty("roborazzi.test.verify") == "true"
        if (!isRecord && !isVerify) return
        val root = composeRule.activity.window.decorView.rootView
        root.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(widthPx, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(heightPx, android.view.View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, widthPx, heightPx)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        bitmap.captureRoboImage(filePath = "src/test/snapshots/images/$name")
    }
}
