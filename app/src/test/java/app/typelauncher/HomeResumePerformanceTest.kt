package app.typelauncher

import android.app.Application
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.os.Looper
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowRoleManager
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HomeResumePerformanceTest {
    private lateinit var context: Context
    private val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun refreshPermissionDrivenUi_checksHomeRoleOffMainThread() {
        val io = QueuedDispatcher()
        val roleManager = context.getSystemService(RoleManager::class.java)
        val shadowRoles = shadowOf(roleManager) as ShadowRoleManager
        shadowRoles.addHeldRole(RoleManager.ROLE_HOME)

        val viewModel = LauncherViewModel(
            app = context as Application,
            workPackages = emptySet(),
            ioDispatcher = io,
            playCatalog = { emptyMap() },
        )
        drainAll(io)

        // With io paused, refreshPermissionDrivenUi must queue the RoleManager
        // IPC off the main thread rather than updating isDefaultLauncher inline.
        io.pause()
        viewModel.refreshPermissionDrivenUi()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(viewModel.uiState.value.isDefaultLauncher)
        assertTrue("RoleManager.isRoleHeld should be queued on ioDispatcher", io.pendingCount > 0)

        io.drain()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(viewModel.uiState.value.isDefaultLauncher)
    }

    @Test
    fun setAppFoldersEnabled_computesPlaySortAndGuessCheckOffMainThread() {
        seedApp("Thermo", "com.example.thermo")
        seedApp("Greenfield Bank", "com.example.greenfield")
        val io = QueuedDispatcher()
        var installerQueries = 0
        val viewModel = LauncherViewModel(
            app = context as Application,
            workPackages = emptySet(),
            ioDispatcher = io,
            aiCorePresent = { false },
            installerOf = {
                installerQueries++
                GOOGLE_PLAY_INSTALLER
            },
            playCatalog = { emptyMap() },
        )
        drainAll(io)
        // With app folders disabled, Play sort does not scan the app inventory.
        assertEquals(0, installerQueries)
        assertTrue(viewModel.uiState.value.playSort.candidates.isEmpty())
        assertTrue(viewModel.uiState.value.guessCheck.isEmpty())

        // Enabling app folders queues the classification and guess-check scan
        // on ioDispatcher rather than blocking the main thread.
        io.pause()
        viewModel.setAppFoldersEnabled(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(viewModel.uiState.value.playSort.candidates.isEmpty())
        assertTrue(viewModel.uiState.value.guessCheck.isEmpty())
        assertTrue("Play sort classification should be queued on ioDispatcher", io.pendingCount > 0)

        io.drain()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("com.example.thermo"), viewModel.uiState.value.playSort.offered.map { it.app.packageName })
        assertEquals(listOf("com.example.greenfield"), viewModel.uiState.value.guessCheck.map { it.packageName })
    }

    @Test
    fun setLauncherForeground_doesNotRescanPlaySortOnResume() {
        seedApp("Thermo", "com.example.thermo")
        val io = QueuedDispatcher()
        val viewModel = LauncherViewModel(
            app = context as Application,
            workPackages = emptySet(),
            ioDispatcher = io,
            aiCorePresent = { false },
            installerOf = { GOOGLE_PLAY_INSTALLER },
            playCatalog = { emptyMap() },
        )
        drainAll(io)
        viewModel.setAppFoldersEnabled(true)
        viewModel.setLauncherForeground(true)
        drainAll(io)

        // Leaving and returning to Home must not schedule another Play-sort
        // / guess-check scan when apps and folders did not change.
        io.pause()
        viewModel.setLauncherForeground(false)
        viewModel.setLauncherForeground(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, io.pendingCount)
    }

    @Test
    fun dismissGuessCheckDuringBackgroundScan_doesNotRepublishDismissedApp() {
        seedApp("Greenfield Bank", "com.example.greenfield")
        val io = QueuedDispatcher()
        val viewModel = LauncherViewModel(
            app = context as Application,
            workPackages = emptySet(),
            ioDispatcher = io,
            aiCorePresent = { false },
            installerOf = { GOOGLE_PLAY_INSTALLER },
            playCatalog = { emptyMap() },
        )
        drainAll(io)
        viewModel.setAppFoldersEnabled(true)
        drainAll(io)
        assertEquals(listOf("com.example.greenfield"), viewModel.uiState.value.guessCheck.map { it.packageName })

        // Start a fresh background scan, then dismiss the offer before the scan
        // finishes — the stale snapshot must not republish the retired app.
        io.pause()
        viewModel.setAppListSortOrder(AppListSortOrder.Alphabetical)
        viewModel.dismissGuessCheck()
        assertTrue(viewModel.uiState.value.guessCheck.isEmpty())

        drainAll(io)
        assertTrue(viewModel.uiState.value.guessCheck.isEmpty())
    }

    @Test
    fun unhideAppDuringAiWorkCheck_stillSortsNewlyVisibleApp() {
        seedApp("Fintastic", "com.example.fintastic")
        val io = QueuedDispatcher()
        val prompts = mutableListOf<String>()
        val model = object : AppCategoryModel {
            override suspend fun status() = AiModelStatus.Available
            override fun download() = kotlinx.coroutines.flow.emptyFlow<Long>()
            override suspend fun generate(prompt: String): String {
                prompts += prompt
                return "1: finance"
            }
        }
        val viewModel = LauncherViewModel(
            app = context as Application,
            workPackages = emptySet(),
            ioDispatcher = io,
            aiModelFactory = { model },
            aiCorePresent = { true },
            playCatalog = { emptyMap() },
        )
        drainAll(io)
        val hiddenApp = viewModel.uiState.value.filteredApps.single { it.packageName == "com.example.fintastic" }
        viewModel.hideApp(hiddenApp)
        viewModel.setAppFoldersEnabled(true)
        viewModel.setAiSortEnabled(true)
        viewModel.setLauncherForeground(true)
        drainAll(io)
        assertEquals(AiSortPhase.Done, viewModel.uiState.value.aiSort.phase)
        prompts.clear()

        // Resume triggers the Done-phase aiSortWork() check on ioDispatcher.
        // Unhide the app while that empty snapshot is in flight and verify
        // runAiSort retries instead of returning on the stale empty snapshot.
        io.pause()
        viewModel.setLauncherForeground(false)
        viewModel.setLauncherForeground(true)
        assertTrue(io.pendingCount > 0)

        viewModel.unhideApp(hiddenApp)
        drainAll(io)

        assertEquals(1, prompts.size)
        assertEquals(
            AppCategory.Finance.storageKey,
            viewModel.uiState.value.appFolderAiAssignments[hiddenApp.id],
        )
    }

    @Test
    fun hasVisibleWidgets_defersListeningWhenNoWidgetsAreOnScreen() {
        val base = LauncherUiState()
        assertFalse(hasVisibleWidgets(base.copy(destination = LauncherDestination.Home, isHomeWidgetsShown = false)))
        assertFalse(hasVisibleWidgets(base.copy(destination = LauncherDestination.Agenda)))
        assertFalse(
            hasVisibleWidgets(
                base.copy(
                    destination = LauncherDestination.Home,
                    isHomeWidgetsShown = true,
                    isSettingsOpen = true,
                ),
            ),
        )
        assertFalse(
            hasVisibleWidgets(
                base.copy(
                    destination = LauncherDestination.Widgets(0),
                    isSettingsOpen = true,
                ),
            ),
        )

        assertTrue(hasVisibleWidgets(base.copy(destination = LauncherDestination.Home, isHomeWidgetsShown = true)))
        assertTrue(hasVisibleWidgets(base.copy(destination = LauncherDestination.Widgets(0))))
        assertTrue(
            hasVisibleWidgets(
                base.copy(
                    destination = LauncherDestination.Home,
                    isHomeWidgetsShown = true,
                    isKioskMode = true,
                ),
            ),
        )
    }

    @Test
    fun warmStartOnHome_defersWidgetHostListeningPastFirstFrame() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.viewModel.onHomeReady()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("cold start starts listening once home is ready", activity.isAppWidgetHostListeningForTest)

            controller.pause().stop()
            assertFalse(activity.isAppWidgetHostListeningForTest)

            // Returning to Home without Home widgets must not start listening
            // synchronously in onStart.
            controller.restart().start()
            assertFalse(
                "warm onStart on Home should defer AppWidgetHost.startListening past first frame",
                activity.isAppWidgetHostListeningForTest,
            )

            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                "deferred AppWidgetHost.startListening should run after first pre-draw",
                activity.isAppWidgetHostListeningForTest,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun warmStartStoppedBeforePreDraw_cancelsDeferredWidgetHostListening() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.viewModel.onHomeReady()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.isAppWidgetHostListeningForTest)

            controller.pause().stop()
            controller.restart().start()
            assertFalse(activity.isAppWidgetHostListeningForTest)

            // Stopping before the deferred callback fires must cancel it so
            // startListening is never called while stopped.
            controller.stop()
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.isAppWidgetHostListeningForTest)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun batteryReceiver_isOnlyRegisteredWhileKioskModeIsEnabled() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(
                "ordinary Home starts should not register the kiosk battery receiver",
                activity.isBatteryReceiverRegisteredForTest,
            )

            activity.viewModel.setKioskMode(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.isBatteryReceiverRegisteredForTest)

            controller.pause().stop()
            assertFalse(activity.isBatteryReceiverRegisteredForTest)

            controller.restart().start()
            assertTrue(activity.isBatteryReceiverRegisteredForTest)

            activity.viewModel.setKioskMode(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.isBatteryReceiverRegisteredForTest)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onTrimMemory_skipsUiHiddenAndTrimsOnBackgroundPressure() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            val nonPriorityId = "0:com.example.nonpriority/com.example.nonpriority.Main"
            val bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
            AppIconLoader.put(nonPriorityId, 48, bitmap.asImageBitmap())
            assertTrue(AppIconLoader.cacheSnapshot().keys.any { it.id == nonPriorityId })

            // UI_HIDDEN arrives right before onStop; onTrimMemory must leave
            // trimming to onStop so persistIconSnapshot runs first and the scan
            // does not run twice.
            activity.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertTrue(
                "TRIM_MEMORY_UI_HIDDEN should not trim ahead of onStop",
                AppIconLoader.cacheSnapshot().keys.any { it.id == nonPriorityId },
            )

            // Higher background pressure levels still trim immediately.
            @Suppress("DEPRECATION")
            activity.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            assertFalse(
                "TRIM_MEMORY_BACKGROUND should trim non-priority icons",
                AppIconLoader.cacheSnapshot().keys.any { it.id == nonPriorityId },
            )
        } finally {
            AppIconLoader.evictAll()
            controller.destroy()
        }
    }

    private fun drainAll(io: QueuedDispatcher) {
        repeat(8) {
            io.drain()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun seedApp(label: String, packageName: String) {
        val resolveInfo = ResolveInfo().apply {
            nonLocalizedLabel = label
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
                name = "$packageName.LaunchActivity"
                applicationInfo = ApplicationInfo().apply {
                    this.packageName = packageName
                    this.category = ApplicationInfo.CATEGORY_UNDEFINED
                }
            }
        }
        @Suppress("DEPRECATION")
        shadowOf(context.packageManager).addResolveInfoForIntent(launcherIntent, resolveInfo)
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        private var paused = false

        val pendingCount: Int get() = queue.size

        fun pause() {
            paused = true
        }

        fun drain() {
            paused = false
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) {
                queue.addLast(block)
            } else {
                block.run()
            }
        }
    }
}
