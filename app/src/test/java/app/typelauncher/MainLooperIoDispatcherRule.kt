package app.typelauncher

import android.os.Handler
import android.os.Looper
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancelChildren
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment

/**
 * Runs background IO and CPU work on Robolectric's main looper instead of real
 * thread pools, for the length of one test.
 *
 * Robolectric drives Android and Compose on a single main-looper thread, and
 * `createAndroidComposeRule` resumes `LaunchedEffect` / `produceState` through
 * `UnconfinedTestDispatcher` — which runs continuations inline on whatever
 * thread completed the suspension. When an icon load, widget-host IPC,
 * wallpaper lookup, or bug-report build completes on a real `Dispatchers.IO` /
 * `Dispatchers.Default` worker thread while the main thread is in
 * `AndroidComposeView.onMeasure()`, Compose state mutates off-thread and
 * re-enters layout concurrently (`performMeasureAndLayout called during
 * measure layout`, `removeObserver must be called on the main thread`, or
 * missing nodes), and singleton-scoped work outlives the test that started it.
 *
 * A main-looper dispatcher rather than [Dispatchers.Unconfined]: it keeps the
 * asynchrony tests are written against — `launch` still returns before its body
 * runs, so a test can still stage work in flight — while running every body at
 * a point the suite already synchronizes on (`waitForIdle` / `waitUntil` drain
 * the main looper). Unconfined would run each body inline inside its caller,
 * which can itself re-enter composition.
 *
 * Place outside `composeRule` in a `RuleChain` so the override is installed
 * before any Activity or composition starts, and teardown cancels leftover
 * process-global work after the Activity is destroyed.
 */
internal class MainLooperIoDispatcherRule : TestRule {
    lateinit var dispatcher: MainLooperIoDispatcher
        private set

    override fun apply(base: Statement, description: Description): Statement =
        object : Statement() {
            override fun evaluate() {
                val previous = LauncherDispatchers.testOverride
                val previousLaunch = LauncherDispatchers.launchTestOverride
                dispatcher = MainLooperIoDispatcher()
                LauncherDispatchers.testOverride = dispatcher
                // A tapped app's start completes inline, so a test can assert
                // on the launch stats and cleared query right after.
                LauncherDispatchers.launchTestOverride = Dispatchers.Unconfined
                try {
                    base.evaluate()
                } finally {
                    try {
                        AppIconLoader.cancelInFlightForTest()
                        (RuntimeEnvironment.getApplication() as? TypeLauncherApp)
                            ?.appScope
                            ?.coroutineContext
                            ?.cancelChildren()
                    } finally {
                        LauncherDispatchers.testOverride = previous
                        LauncherDispatchers.launchTestOverride = previousLaunch
                    }
                }
            }
        }
}

/**
 * Posts to Robolectric's main looper and counts what it was handed, so a test
 * can tell a seam that is wired from one that is merely present.
 */
internal class MainLooperIoDispatcher : CoroutineDispatcher() {
    private val delegate = Handler(Looper.getMainLooper()).asCoroutineDispatcher()

    var dispatchCount = 0
        private set

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatchCount++
        delegate.dispatch(context, block)
    }
}
