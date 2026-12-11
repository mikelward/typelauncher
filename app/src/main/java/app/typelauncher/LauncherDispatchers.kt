package app.typelauncher

import androidx.annotation.VisibleForTesting
import java.util.concurrent.Executor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asExecutor

/**
 * The dispatchers the launcher hops its background IO and CPU work onto — the
 * fresh `LauncherApps` query, icon loads, widget-host IPC, wallpaper lookups,
 * contact photos, and bug-report collection.
 *
 * `MainActivity` and `LauncherViewModel` already take a dispatcher as a field
 * or constructor parameter, which is enough for tests that construct them
 * directly. It is not enough for Robolectric Compose tests that launch the
 * real activity or compose production surfaces (`AppIcon`, `HostedWidgetCard`,
 * `WallpaperBarContrast`, etc.), where singleton loaders and `LaunchedEffect`s
 * start work immediately.
 *
 * Left at [Dispatchers.IO], [Dispatchers.Default], and the background widget
 * cache thread in production. A Robolectric test sets [testOverride] to a
 * main-looper dispatcher and clears it afterwards; otherwise real worker
 * threads complete while `createAndroidComposeRule`'s `UnconfinedTestDispatcher`
 * resumes `LaunchedEffect` / `produceState` inline on the completing thread,
 * mutating Compose state concurrently with `AndroidComposeView.onMeasure`
 * (`performMeasureAndLayout called during measure layout`) and outliving the
 * test that started them.
 */
internal object LauncherDispatchers {
    @VisibleForTesting
    @Volatile
    internal var testOverride: CoroutineDispatcher? = null

    val io: CoroutineDispatcher get() = testOverride ?: Dispatchers.IO

    val default: CoroutineDispatcher get() = testOverride ?: Dispatchers.Default

    /**
     * Resolves [default] on every dispatch, for process-lifetime scopes
     * ([AppIconLoader], [TypeLauncherApp.appScope]) created once before a test
     * rule installs [testOverride].
     */
    val defaultScopeDispatcher: CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean =
            default.isDispatchNeeded(context)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            default.dispatch(context, block)
        }
    }

    /**
     * Default executor for [LauncherAppWidgetHost]'s one-time persisted
     * size-cache read: its own daemon-style thread in production, or
     * [testOverride] when a test confines background work to the main looper.
     */
    fun widgetCacheLoadExecutor(): Executor =
        testOverride?.asExecutor()
            ?: Executor { task -> Thread(task, "widget-size-cache-load").start() }

    /**
     * Where an app or shortcut launch's binder call runs. Separate from [io]
     * so a test can make launches complete inline (and assert on what follows
     * them) without also making the startup app load synchronous.
     */
    @VisibleForTesting
    @Volatile
    internal var launchTestOverride: CoroutineDispatcher? = null

    val launch: CoroutineDispatcher get() = launchTestOverride ?: Dispatchers.IO
}
