package app.typelauncher

import android.content.res.Configuration
import android.view.WindowInsets
import android.view.WindowInsetsController
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The keyboard stuck partway up after a quick swipe away and back.
 *
 * Leaving while the keyboard is still animating open leaves the window
 * requesting it, so the show request on the next return is skipped. Leaving
 * the launcher must withdraw the request so the next show is a real one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class MainActivityKeyboardStopTest {

    // Hidden API on the platform's InsetsController; public on the class,
    // so reflection reaches it without the stub jar exposing it.
    private fun WindowInsetsController.requestsKeyboard(): Boolean {
        val types = javaClass.getMethod("getRequestedVisibleTypes").invoke(this) as Int
        return types and WindowInsets.Type.ime() != 0
    }

    @Test
    fun leavingWithdrawsTheKeyboardRequestSoTheNextShowIsReal() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val insets = controller.get().window.insetsController!!
            insets.show(WindowInsets.Type.ime())
            assertTrue("precondition: the keyboard is requested", insets.requestsKeyboard())

            controller.pause().stop()

            assertFalse(
                "a stopped launcher must not keep requesting the keyboard",
                insets.requestsKeyboard(),
            )

            controller.restart().start().resume()
            insets.show(WindowInsets.Type.ime())
            assertTrue("the show on return must take effect", insets.requestsKeyboard())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun aConfigurationChangeKeepsTheKeyboardRequested() {
        // Rotating mid-search recreates the activity while it stays on
        // screen; hiding there would flicker the keyboard.
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val insets = controller.get().window.insetsController!!
            insets.show(WindowInsets.Type.ime())

            controller.configurationChange(
                Configuration(controller.get().resources.configuration).apply {
                    orientation = Configuration.ORIENTATION_LANDSCAPE
                },
            )

            assertTrue(
                "a recreate must not withdraw the keyboard request",
                insets.requestsKeyboard(),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun warmResumeDoesNotPreArmKeyboardWhenEarlyOpenIsOff() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val insets = activity.window.insetsController!!
            activity.onWindowFocusChanged(true)
            insets.show(WindowInsets.Type.ime())
            controller.pause().stop()
            assertFalse(insets.requestsKeyboard())

            controller.restart().start().resume()

            assertFalse(
                "default off setting must not pre-arm the keyboard in onResume",
                insets.requestsKeyboard(),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun warmResumePreArmsKeyboardWhenEarlyOpenIsEnabled() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val insets = activity.window.insetsController!!
            activity.onWindowFocusChanged(true)
            activity.viewModel.setEarlyKeyboardOpenEnabled(true)
            insets.show(WindowInsets.Type.ime())
            controller.pause().stop()
            assertFalse(insets.requestsKeyboard())

            controller.restart().start().resume()

            assertTrue(
                "enabled setting should pre-arm the keyboard during warm Home onResume",
                insets.requestsKeyboard(),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun warmResumeSkipsPreArmWhenAutoShowOffOrInSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val insets = activity.window.insetsController!!
            activity.onWindowFocusChanged(true)
            activity.viewModel.setEarlyKeyboardOpenEnabled(true)
            activity.viewModel.setKeyboardAutoShown(false)
            controller.pause().stop()

            controller.restart().start().resume()
            assertFalse(
                "must not pre-arm when Show keyboard automatically is off",
                insets.requestsKeyboard(),
            )

            activity.viewModel.setKeyboardAutoShown(true)
            activity.viewModel.openSettings()
            controller.pause().stop()
            controller.restart().start().resume()
            assertFalse(
                "must not pre-arm when returning to Settings",
                insets.requestsKeyboard(),
            )
        } finally {
            controller.destroy()
        }
    }
}
