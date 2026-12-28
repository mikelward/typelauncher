package app.typelauncher

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A "Show wallpaper" toggle restarts the activity, and the new one reopens
 * Settings where the user was rather than at the top of the page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class SettingsPlaceTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun scrollingThePage_recordsWhereTheUserIs() {
        val place = SettingsPlace()
        showSettings(place)

        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 900f) }
        composeRule.waitForIdle()

        assertEquals(900, place.scroll)
    }

    @Test
    fun aRestoredPlace_opensThePageThereOnce() {
        val place = SettingsPlace()
        place.restore(SettingsPlace.Snapshot(scroll = 900, query = ""))
        showSettings(place)

        assertEquals(900f, pageScroll())
        assertEquals(900, place.scroll)
        assertNull("the restore is used once", place.consumeRestore())
    }

    @Test
    fun aRestoredPlace_keepsTheSearchText() {
        val place = SettingsPlace()
        place.restore(SettingsPlace.Snapshot(scroll = 0, query = "wallpaper"))
        showSettings(place)

        assertEquals("wallpaper", place.query)
    }

    @Test
    fun withoutARestore_thePageOpensAtTheTop() {
        val place = SettingsPlace()
        place.scroll = 900
        showSettings(place)

        assertTrue(pageScroll() == 0f)
    }

    private fun pageScroll(): Float =
        composeRule.onNodeWithTag(SETTINGS_SCREEN_TAG).fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun showSettings(place: SettingsPlace) {
        composeRule.setContent {
            TypeLauncherTheme {
                SettingsScreen(
                    state = LauncherUiState(),
                    innerPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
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
                    settingsPlace = place,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
