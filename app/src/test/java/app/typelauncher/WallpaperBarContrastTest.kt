package app.typelauncher

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.WindowInsetsControllerCompat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The system bars' contrast belongs to the page on top: the launcher composed
 * beneath Settings, for the slide or a back swipe, leaves Settings' alone
 * (Codex on PR #941).
 */
@RunWith(RobolectricTestRunner::class)
class WallpaperBarContrastTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun bars() = WindowInsetsControllerCompat(composeRule.activity.window, composeRule.activity.window.decorView)

    @Test
    fun `beneath another page it leaves the bars alone, and sets them once on top`() {
        var onTop by mutableStateOf(false)
        composeRule.runOnUiThread { bars().isAppearanceLightStatusBars = false }
        composeRule.setContent {
            // The default light scheme: the launcher would want dark icons.
            MaterialTheme {
                CompositionLocalProvider(LocalPageOnTop provides onTop) {
                    WallpaperBarContrast(wallpaperVisible = false)
                }
            }
        }
        composeRule.waitForIdle()
        assertFalse(bars().isAppearanceLightStatusBars)

        onTop = true
        composeRule.waitForIdle()
        assertTrue(bars().isAppearanceLightStatusBars)
    }
}
