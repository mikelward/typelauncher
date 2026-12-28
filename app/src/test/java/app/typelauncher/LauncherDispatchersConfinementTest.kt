package app.typelauncher

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.mikelward.androidlog.android.DebugReport
import com.mikelward.androidlog.android.ShareOutcome
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies that every background work path reachable from a Robolectric Compose
 * test honors [LauncherDispatchers.testOverride] instead of escaping onto real
 * `Dispatchers.IO`, `Dispatchers.Default`, or raw threads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LauncherDispatchersConfinementTest {
    private val ioDispatcherRule = MainLooperIoDispatcherRule()
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ioDispatcherRule)
        .around(composeRule)

    @Test
    fun appIconLoader_runsOnOverriddenDispatcher() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkg = "app.typelauncher.confinement.icon"
        val component = ComponentName(pkg, "$pkg.LaunchActivity")
        shadowOf(context.packageManager).addActivityIcon(component, ColorDrawable(Color.BLUE))
        val app = InstalledApp(
            name = "Confined",
            packageName = pkg,
            launchIntent = Intent.makeMainActivity(component),
            user = Process.myUserHandle(),
            isWorkApp = false,
            launchWithLauncherApps = false,
            iconCacheToken = "confinement-test",
        )
        AppIconLoader.evictAll()

        val completed = AtomicBoolean(false)
        val before = ioDispatcherRule.dispatcher.dispatchCount
        CoroutineScope(Dispatchers.Unconfined).launch {
            AppIconLoader.load(context, app, sizePx = 48)
            completed.set(true)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "AppIconLoader.load must dispatch through LauncherDispatchers, not real worker threads",
            ioDispatcherRule.dispatcher.dispatchCount > before,
        )
        assertTrue("AppIconLoader.load should settle once the main looper drains", completed.get())
    }

    @Test
    fun launcherAppWidgetHost_runsCacheLoadOnOverriddenDispatcher() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = ioDispatcherRule.dispatcher.dispatchCount

        LauncherAppWidgetHost(context, hostId = 9001)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "LauncherAppWidgetHost default cacheLoadExecutor must route through LauncherDispatchers",
            ioDispatcherRule.dispatcher.dispatchCount > before,
        )
    }

    @Test
    fun typeLauncherAppScope_runsOnOverriddenDispatcher() {
        val app = ApplicationProvider.getApplicationContext<TypeLauncherApp>()
        val ranOnMain = AtomicBoolean(false)
        val before = ioDispatcherRule.dispatcher.dispatchCount

        app.appScope.launch {
            ranOnMain.set(Looper.myLooper() == Looper.getMainLooper())
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "TypeLauncherApp.appScope must resolve LauncherDispatchers dynamically after Application creation",
            ioDispatcherRule.dispatcher.dispatchCount > before,
        )
        assertTrue("appScope body must execute on the main looper under testOverride", ranOnMain.get())
    }

    @Test
    fun contactPhotoLoader_runsOnOverriddenDispatcher() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val contact = ContactResult(
            contactId = 1L,
            lookupKey = "k1",
            displayName = "Test Contact",
            photoThumbnailUri = "content://com.example.contacts/photo/1",
        )
        val completed = AtomicBoolean(false)
        val before = ioDispatcherRule.dispatcher.dispatchCount

        CoroutineScope(Dispatchers.Unconfined).launch {
            ContactPhotoLoader.load(context, contact, sizePx = 48)
            completed.set(true)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "ContactPhotoLoader.load must dispatch through LauncherDispatchers.io",
            ioDispatcherRule.dispatcher.dispatchCount > before,
        )
        assertTrue("ContactPhotoLoader.load should settle once the main looper drains", completed.get())
    }

    @Test
    fun bugReportShare_runsPayloadCollectionOnOverriddenDispatcher() {
        val ranOnMain = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        val before = ioDispatcherRule.dispatcher.dispatchCount

        CoroutineScope(Dispatchers.Unconfined).launch {
            BugReport.share(
                activity = composeRule.activity,
                includeScreenshot = false,
                mainDispatcher = Dispatchers.Unconfined,
                payloadCollect = { _, _ ->
                    ranOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                    DebugReport.collect(LauncherDebugLog, sink = null) { "test" }
                },
                deliverReport = { _, _, _ ->
                    delivered.set(true)
                    ShareOutcome.SHARED
                },
            )
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "BugReport.share must collect payload on LauncherDispatchers.io",
            ioDispatcherRule.dispatcher.dispatchCount > before,
        )
        assertTrue("payloadCollect must run on the main looper under testOverride", ranOnMain.get())
        assertTrue("deliverReport should run once the main looper drains", delivered.get())
    }

    @Test
    fun hostedWidgetCard_runsProviderLookupOnOverriddenDispatcher() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val beforeWidget = ioDispatcherRule.dispatcher.dispatchCount
        composeRule.setContent {
            TypeLauncherTheme {
                HostedWidgetCard(
                    widgetId = 42,
                    appWidgetHost = null,
                    appWidgetManager = AppWidgetManager.getInstance(context),
                    customHeightDp = null,
                    canMoveUp = false,
                    canMoveDown = false,
                    onRemoveWidget = {},
                    onResizeWidget = {},
                    onMoveWidget = { _, _ -> },
                )
            }
        }
        composeRule.waitForIdle()
        assertTrue(
            "HostedWidgetCard provider lookup must dispatch through LauncherDispatchers.io",
            ioDispatcherRule.dispatcher.dispatchCount > beforeWidget,
        )
    }

    @Test
    fun wallpaperBarContrast_runsOnOverriddenDispatcher() {
        val beforeWallpaper = ioDispatcherRule.dispatcher.dispatchCount
        composeRule.setContent {
            TypeLauncherTheme {
                WallpaperBarContrast(wallpaperVisible = true)
            }
        }
        composeRule.waitForIdle()
        assertTrue(
            "WallpaperBarContrast must dispatch wallpaper lookups through LauncherDispatchers.io",
            ioDispatcherRule.dispatcher.dispatchCount > beforeWallpaper,
        )
    }

    @Test
    fun appIconLoader_cancelInFlightForTest_preventsQueuedLoadFromRunningLater() {
        val key = AppIconLoader.CacheKey("0:app.typelauncher.confinement.cancel/Main", 48)
        val producerRan = AtomicBoolean(false)

        CoroutineScope(Dispatchers.Unconfined).launch {
            runCatching {
                AppIconLoader.coalesce(key) {
                    producerRan.set(true)
                    null
                }
            }
        }
        AppIconLoader.cancelInFlightForTest()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            "cancelled in-flight icon load must not run when the looper later drains",
            !producerRan.get(),
        )
    }

    @Test
    fun contactActionsCard_runsChannelIconLoadOnOverriddenDispatcher() {
        val actions = ContactActions(
            contact = ContactResult(contactId = 1L, lookupKey = "k1", displayName = "Alex"),
            channels = listOf(
                ContactChannel(
                    id = "call",
                    label = "Call",
                    iconPackageName = "com.example.dialer",
                    glyph = ContactChannelGlyph.Call,
                    actions = listOf(
                        ContactAction(
                            label = "Mobile",
                            detail = "+1 555-0100",
                            isDefault = true,
                            kind = ContactActionKind.Call("+1 555-0100"),
                        ),
                    ),
                ),
            ),
        )
        val before = ioDispatcherRule.dispatcher.dispatchCount
        composeRule.setContent {
            TypeLauncherTheme {
                ContactActionsCard(
                    actions = actions,
                    selectedChannelId = null,
                    query = "",
                    onRowSelected = {},
                    onSetNumberDefault = { _, _ -> },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        assertTrue(
            "ContactActionsCard channel app-icon load must dispatch through LauncherDispatchers.io",
            ioDispatcherRule.dispatcher.dispatchCount > before,
        )
    }
}
