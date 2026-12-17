package app.typelauncher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Guards [PersistSettledKeyboardGeometry] against persisting stale or
 * mid-animation IME insets after the launcher loses focus or goes to the
 * background.
 *
 * When the user launches an app right as the keyboard is opening, Android
 * stops delivering inset updates to the stopped window, leaving `imeVisible`
 * frozen at `true` with `imeBottomPx = 0` or a mid-animation height (e.g.
 * 147px). Without a focused-and-resumed gate, the 600ms debounce fires in the
 * background and persists `isKeyboardFloating = true` or shrinks the cached
 * keyboard reservation, forcing the next Home return to paint without its
 * reserved keyboard space and jump once the keyboard arrives.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class KeyboardBackgroundObservationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val config = KeyboardReservationConfig(
        orientation = 1,
        screenWidthDp = 411,
        screenHeightDp = 914,
        densityDpi = 420,
        navBottomPx = 63,
    )

    private val existingReservation = KeyboardReservation(
        bottomPx = 835,
        configFingerprint = config,
        source = KeyboardReservationSource.VisibleIme,
    )

    @Test
    fun unfocusedVisibleImeWithZeroInset_doesNotPersistFloatingKeyboard() {
        val floatingUpdates = mutableListOf<Boolean>()
        composeRule.setContent {
            PersistSettledKeyboardGeometry(
                imeVisible = true,
                imeBottomPx = 0,
                imeTargetBottomPx = 0,
                currentConfigFingerprint = config,
                currentReservation = existingReservation,
                isWindowFocused = false,
                lifecycleState = Lifecycle.State.CREATED,
                onKeyboardReservationChanged = {},
                onKeyboardFloatingChanged = { floatingUpdates += it },
            )
        }

        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()

        assertTrue(
            "An unfocused/stopped window must never mark the keyboard as floating",
            floatingUpdates.isEmpty(),
        )
    }

    @Test
    fun stoppedMidAnimationImeInset_doesNotShrinkPersistedReservation() {
        val reservationUpdates = mutableListOf<KeyboardReservation>()
        composeRule.setContent {
            PersistSettledKeyboardGeometry(
                imeVisible = true,
                imeBottomPx = 147,
                imeTargetBottomPx = 147,
                currentConfigFingerprint = config,
                currentReservation = existingReservation,
                isWindowFocused = false,
                lifecycleState = Lifecycle.State.CREATED,
                onKeyboardReservationChanged = { reservationUpdates += it },
                onKeyboardFloatingChanged = {},
            )
        }

        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()

        assertTrue(
            "A stopped window's frozen mid-animation inset must not overwrite the reservation",
            reservationUpdates.isEmpty(),
        )
    }

    @Test
    fun losingFocusMidDebounce_cancelsPendingReservationAndFloatingUpdates() {
        var focused by mutableStateOf(true)
        var lifecycleState by mutableStateOf(Lifecycle.State.RESUMED)
        var imeBottomPx by mutableIntStateOf(147)
        val reservationUpdates = mutableListOf<KeyboardReservation>()
        val floatingUpdates = mutableListOf<Boolean>()

        composeRule.setContent {
            PersistSettledKeyboardGeometry(
                imeVisible = true,
                imeBottomPx = imeBottomPx,
                imeTargetBottomPx = imeBottomPx,
                currentConfigFingerprint = config,
                currentReservation = existingReservation,
                isWindowFocused = focused,
                lifecycleState = lifecycleState,
                onKeyboardReservationChanged = { reservationUpdates += it },
                onKeyboardFloatingChanged = { floatingUpdates += it },
            )
        }

        // Advance partway through the 600ms shrink debounce while focused, then
        // leave the launcher (lose focus and pause/stop).
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.waitForIdle()
        focused = false
        lifecycleState = Lifecycle.State.STARTED
        composeRule.waitForIdle()

        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()

        assertTrue("Leaving mid-debounce must cancel reservation shrink", reservationUpdates.isEmpty())
        assertTrue("Leaving mid-debounce must cancel floating detection", floatingUpdates.isEmpty())
    }

    @Test
    fun focusedAndResumedWindow_stillPersistsSettledReservationAndFloating() {
        var imeBottomPx by mutableIntStateOf(900)
        var imeTargetBottomPx by mutableIntStateOf(900)
        val reservationUpdates = mutableListOf<KeyboardReservation>()
        val floatingUpdates = mutableListOf<Boolean>()

        composeRule.setContent {
            PersistSettledKeyboardGeometry(
                imeVisible = true,
                imeBottomPx = imeBottomPx,
                imeTargetBottomPx = imeTargetBottomPx,
                currentConfigFingerprint = config,
                currentReservation = existingReservation,
                isWindowFocused = true,
                lifecycleState = Lifecycle.State.RESUMED,
                onKeyboardReservationChanged = { reservationUpdates += it },
                onKeyboardFloatingChanged = { floatingUpdates += it },
            )
        }

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()

        assertEquals(
            listOf(KeyboardReservation(900, config, KeyboardReservationSource.VisibleIme)),
            reservationUpdates,
        )

        // Switch to a genuine floating keyboard while still focused and resumed.
        imeBottomPx = 0
        imeTargetBottomPx = 0
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(700L)
        composeRule.waitForIdle()

        assertEquals(listOf(true), floatingUpdates)
    }
}
