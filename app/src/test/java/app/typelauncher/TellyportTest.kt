package app.typelauncher

import android.content.ComponentName
import android.content.Intent
import android.database.ContentObserver
import android.os.Process
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

/** Which taps go to Tellyport, and how the list of apps it has a profile for is kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TellyportTest {
    private val mapped = setOf("com.example.stream")

    @Test
    fun mappedPersonalAppOpensThroughTellyportWhenEnabled() {
        assertTrue(Tellyport.opensThrough(app("com.example.stream"), isEnabled = true, mappedPackages = mapped))
    }

    @Test
    fun nothingOpensThroughTellyportWhenDisabled() {
        assertFalse(Tellyport.opensThrough(app("com.example.stream"), isEnabled = false, mappedPackages = mapped))
    }

    @Test
    fun appWithoutAProfileOpensDirectly() {
        assertFalse(Tellyport.opensThrough(app("com.example.mail"), isEnabled = true, mappedPackages = mapped))
    }

    @Test
    fun pinnedShortcutOpensDirectly() {
        val shortcut = app("com.example.stream").copy(shortcutId = "episode")
        assertFalse(Tellyport.opensThrough(shortcut, isEnabled = true, mappedPackages = mapped))
    }

    @Test
    fun workAppOpensDirectly() {
        val work = app("com.example.stream").copy(isWorkApp = true)
        assertFalse(Tellyport.opensThrough(work, isEnabled = true, mappedPackages = mapped))
    }

    @Test
    fun openAppIntentNamesTheAppForTellyport() {
        val intent = Tellyport.openAppIntent("com.example.stream")
        assertEquals("tv.tellyport.action.OPEN_APP_IN_REGION", intent.action)
        assertEquals("tv.tellyport", intent.`package`)
        assertEquals("com.example.stream", intent.getStringExtra(Intent.EXTRA_PACKAGE_NAME))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun refreshLoadsTheListAndWatchesForChanges() {
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, source)

        apps.refresh("test")

        assertEquals(setOf("com.example.stream"), apps.packages)
        val observer = source.observers.single()

        source.mappedPackages = setOf("com.example.stream", "com.example.news")
        observer.onChange(false)

        assertEquals(setOf("com.example.stream", "com.example.news"), apps.packages)
    }

    @Test
    fun refreshingAgainDoesNotWatchTwice() {
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, source)

        apps.refresh("first")
        apps.refresh("second")

        assertEquals(1, source.observers.size)
    }

    @Test
    fun refreshRetriesWatchingWhenTellyportWasMissing() {
        val source = FakeTellyportSource(mappedPackages = emptySet(), canRegister = false)
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, source)

        apps.refresh("first")
        assertTrue(source.observers.isEmpty())

        source.canRegister = true
        source.mappedPackages = setOf("com.example.stream")
        apps.refresh("second")

        assertEquals(1, source.observers.size)
        assertEquals(setOf("com.example.stream"), apps.packages)
    }

    @Test
    fun stopForgetsTheListAndStopsWatching() {
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, source)
        apps.refresh("test")
        val observer = source.observers.single()

        apps.stop()

        assertTrue(apps.packages.isEmpty())
        assertTrue(source.observers.isEmpty())
        // A change notice already on its way when the setting turned off loads nothing.
        observer.onChange(false)
        assertTrue(apps.packages.isEmpty())
    }

    @Test
    fun overlappingRefreshesKeepWatching() {
        // Both refreshes are out before either finishes, as at start and resume.
        val io = StandardTestDispatcher()
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), io, source)

        apps.refresh("start")
        apps.refresh("resume")
        io.scheduler.advanceUntilIdle()

        assertEquals(1, source.observers.size)
        // And a later refresh doesn't take it for unregistered and watch twice.
        apps.refresh("again")
        io.scheduler.advanceUntilIdle()
        assertEquals(1, source.observers.size)
    }

    @Test
    fun stopWhileRegisteringStopsWatching() {
        val io = StandardTestDispatcher()
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), io, source)

        apps.refresh("enabled")
        apps.stop()
        io.scheduler.advanceUntilIdle()

        assertTrue(source.observers.isEmpty())
        assertTrue(apps.packages.isEmpty())
    }

    @Test
    fun closeStopsWatchingOffTheCallingThread() {
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val cleanup = StandardTestDispatcher()
        val apps = TellyportMappedApps(
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, source, CoroutineScope(cleanup),
        )
        apps.refresh("test")
        cleanup.scheduler.advanceUntilIdle()

        apps.close()
        assertEquals("not unregistered inline on the main thread", 1, source.observers.size)
        cleanup.scheduler.advanceUntilIdle()
        assertTrue(source.observers.isEmpty())
    }

    @Test
    fun turningOffAndOnQuicklyKeepsWatching() {
        // IO work can finish in any order; run the newest first, the worst case.
        val io = NewestFirstDispatcher()
        val source = FakeTellyportSource(mappedPackages = setOf("com.example.stream"))
        val apps = TellyportMappedApps(CoroutineScope(Dispatchers.Unconfined), io, source)
        apps.refresh("enabled")
        io.runAll()

        apps.stop()
        apps.refresh("enabled again")
        io.runAll()

        assertEquals(1, source.observers.size)
    }

    private fun app(packageName: String) = InstalledApp(
        name = packageName,
        packageName = packageName,
        launchIntent = Intent.makeMainActivity(ComponentName(packageName, "$packageName.Main")),
        user = Process.myUserHandle(),
        isWorkApp = false,
        launchWithLauncherApps = true,
    )
}

internal class FakeTellyportSource(
    var mappedPackages: Set<String> = emptySet(),
    var installed: Boolean = true,
    var canRegister: Boolean = true,
    var openFailure: RuntimeException? = null,
) : TellyportSource {
    val observers = mutableListOf<ContentObserver>()
    val opened = mutableListOf<String>()

    override fun isInstalled(): Boolean = installed

    override fun mappedPackages(): Set<String> = mappedPackages

    override fun registerObserver(observer: ContentObserver): Boolean {
        if (!canRegister) return false
        observers += observer
        return true
    }

    override fun unregisterObserver(observer: ContentObserver) {
        // As ContentResolver does: one call drops every registration of it.
        observers.removeAll { it === observer }
    }

    override fun openApp(packageName: String) {
        openFailure?.let { throw it }
        opened += packageName
    }
}

/** Runs what was dispatched newest first, as concurrent IO threads may finish. */
private class NewestFirstDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    fun runAll() {
        while (queue.isNotEmpty()) queue.removeLast().run()
    }
}
