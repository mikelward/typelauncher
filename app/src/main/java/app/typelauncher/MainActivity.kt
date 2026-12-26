package app.typelauncher

import android.Manifest
import android.app.ActivityOptions
import android.app.WallpaperManager
import android.app.role.RoleManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ActivityNotFoundException
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.net.Uri
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import androidx.core.content.getSystemService
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.mikelward.androidlog.safe
import com.mikelward.androidlog.sensitive
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Set on the restart intent `restartForWallpaperWindowMode` launches so the
// replacement instance reopens Settings, keeping the user where they were when
// they flipped the "Show wallpaper" switch. Honored only when
// `savedInstanceState` is null: a configuration change redelivers the same
// intent, and re-opening Settings on every rotation after the user closed them
// would be wrong.
internal const val EXTRA_REOPEN_SETTINGS = "app.typelauncher.REOPEN_SETTINGS"

/** The Settings scroll offset and search text a "Show wallpaper" restart reopens at. */
internal const val EXTRA_SETTINGS_SCROLL = "app.typelauncher.SETTINGS_SCROLL"
internal const val EXTRA_SETTINGS_QUERY = "app.typelauncher.SETTINGS_QUERY"

internal const val TEST_WORK_PACKAGES_EXTRA = "app.typelauncher.TEST_WORK_PACKAGES"
internal const val TEST_SEARCH_PLACEHOLDER_SUFFIX_EXTRA = "app.typelauncher.TEST_SEARCH_PLACEHOLDER_SUFFIX"
internal const val TEST_SEARCH_PLACEHOLDER_SUFFIX_PROPERTY = "app.typelauncher.TEST_SEARCH_PLACEHOLDER_SUFFIX"

// Serializes kiosk lock grant changes across activity instances (syncKioskLockGrant).
private val kioskGrantChanges = Mutex()

// APP_WIDGET_HOST_ID lives in WidgetRestore.kt — it is shared with the
// restore-broadcast receiver, which must construct/filter against the same
// host ID.
// Safe alongside ActivityResultRegistry codes, which start at 0x00010000.
private const val CONFIGURE_WIDGET_REQUEST_CODE = 43
// Persists WidgetAddFlow.pendingWidgetId across activity recreation so a
// bind/configure in flight when the user rotates / changes theme is not
// mistaken for an orphan by the startup sweep, and so the configure-result
// fallback can still recover the ID when the result intent omits the extra.
private const val KEY_PENDING_WIDGET_ID = "app.typelauncher.PENDING_WIDGET_ID"
private const val PERMISSION_ASKS_PREFERENCES = "permission_asks"
private const val KEY_PERMISSION_WAITING = "app.typelauncher.PERMISSION_WAITING"
private const val KEY_PERMISSION_WAITING_SWITCH = "app.typelauncher.PERMISSION_WAITING_SWITCH"

/** The switches [PermissionAsker] can turn on once their permission is granted. */
private enum class PermissionSwitch { AGENDA, CONTACT_SEARCH, KIOSK_DIM, CALENDAR_SEARCH, TELLYPORT }
// Carries "waiting on the lock grant screen" across recreation; see askingForKioskLock.
private const val KEY_ASKING_FOR_KIOSK_LOCK = "app.typelauncher.ASKING_FOR_KIOSK_LOCK"
// Persists the stranded widget ID a restore-placeholder tap is re-binding, so
// an in-place swap survives a configuration change during the provider's
// configure activity (mirrors KEY_PENDING_WIDGET_ID).
private const val KEY_RESTORE_TARGET_WIDGET_ID = "app.typelauncher.RESTORE_TARGET_WIDGET_ID"
// Persists whether the in-flight add targets Home's own widget set rather
// than a widget page. That target lives in the ViewModel, which a process
// death discards while the saved bundle (when the system keeps it) survives,
// so without this a Home add resumed after a kill would land on a page.
private const val KEY_PENDING_WIDGET_FOR_HOME = "app.typelauncher.PENDING_WIDGET_FOR_HOME"
// Persists the in-flight add's picked starting width in grid columns (0 =
// full row) for the same reason as KEY_PENDING_WIDGET_FOR_HOME.
private const val KEY_PENDING_WIDGET_SPAN = "app.typelauncher.PENDING_WIDGET_SPAN"

/**
 * The `SendIntentException` AndroidX redelivers through an activity result when an
 * `IntentSender` (here, Play's update-confirmation sheet) could not be launched at
 * all, or null for any ordinary result. A failed launch opens no external activity,
 * so `onResume` never runs to recover from it — unlike a cancel of a sheet that did
 * open. Returning the exception rather than a bare boolean keeps its message and
 * stack trace available for the log, which is the only diagnostic this failure
 * leaves behind in the field.
 */
internal fun intentSenderLaunchException(result: ActivityResult): IntentSender.SendIntentException? =
    result.data?.getSerializableExtra(
        ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION,
        IntentSender.SendIntentException::class.java,
    )

/**
 * True when an `AppWidgetHostView` is currently on screen, so a warm `onStart`
 * must call `AppWidgetHost.startListening` synchronously rather than deferring
 * it past Home's first frame. When false (returning to Home without Home
 * widgets, or Agenda / Settings), deferring keeps the `AppWidgetService` IPC
 * and offscreen `RemoteViews` updates (including work-profile widgets) off the
 * return-to-Home critical path.
 */
internal fun hasVisibleWidgets(state: LauncherUiState): Boolean =
    !state.isSettingsOpen && (
        state.isKioskActive ||
            state.destination is LauncherDestination.Widgets ||
            (state.destination is LauncherDestination.Home && state.isHomeWidgetsShown)
        )

class MainActivity : ComponentActivity() {
    internal lateinit var viewModel: LauncherViewModel
        private set
    private lateinit var appWidgetHost: LauncherAppWidgetHost
    private lateinit var appWidgetManager: AppWidgetManager
    private lateinit var playUpdateChecker: PlayUpdateChecker

    /**
     * Bumped on every [checkPlayUpdate] call, so a stale, slower check
     * can't overwrite state a fresher one already set — the same pattern
     * applied at [PlayUpdateChecker]'s own generation guard, one layer down.
     */
    private var latestPlayUpdateRefresh = 0

    /**
     * The refresh of the last answer actually applied. Guarding on this
     * instead of [latestPlayUpdateRefresh] itself matters when a *newer*
     * check fails: a failure contributes no answer, so it must not suppress
     * an older check's still-unapplied, genuinely usable one — only a newer
     * check that itself produced an answer may do that.
     */
    private var appliedPlayUpdateRefresh = 0

    private var hasSeenInitialWindowFocus = false

    // True from the moment `bindWidget` accepts a tap until its allocate/bind
    // IPCs finish (or fail). `WidgetAddFlow.isAddInFlight` only turns true once
    // an ID is allocated, but those IPCs now run off the main thread, so this
    // flag carries the "one add at a time" guard across the async gap before
    // pendingWidgetId is set. Main-thread confined — only touched from
    // `bindWidget` and its lifecycleScope continuation, both on the main thread.
    private var bindLaunchInFlight = false

    // An ID that `bindWidget` has allocated but not yet marked pending, held
    // only for the duration of the off-main-thread bind IPC. reconcileOrphaned-
    // Widgets excludes it so the startup sweep can't delete a just-allocated ID
    // mid-handshake during that window (pendingWidgetId isn't set until after
    // the bind). @Volatile because it's written on the bind coroutine and read
    // by the sweep coroutine; deliberately not persisted, so a coroutine the
    // system cancels mid-bind leaves the merely-allocated ID for the next
    // sweep to reclaim rather than wedging a restored-but-unresolvable pending.
    @Volatile
    private var bindingWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    // The stranded widget ID a restore-placeholder tap is currently re-binding,
    // or INVALID for an ordinary add. When the bind/configure succeeds, the
    // freshly-allocated ID replaces this one in its existing slot rather than
    // being appended. Persisted across recreation (KEY_RESTORE_TARGET_WIDGET_ID)
    // so a rotation during the provider's configure activity still lands the
    // in-place swap. Main-thread confined.
    private var restoreTargetWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    // The dispatcher the activity's Binder IPCs (widget-host orphan
    // reconciliation and removal, the wallpaper-offset report) hop onto, kept
    // off the main thread. Injectable so Robolectric tests can pass a
    // deterministic dispatcher, mirroring LauncherViewModel.ioDispatcher. The
    // default comes from LauncherDispatchers rather than Dispatchers.IO
    // directly, so a test that launches this activity can confine the work
    // before onCreate starts it — setting the field afterwards is too late.
    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = LauncherDispatchers.io

    private val requestDefaultLauncherLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
    private val requestCalendarPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestCalendarPermission result granted=%s", granted)
            viewModel.refreshAgenda()
                    }
    // Settings "Search contacts" / "Search calendar events": the toggle only
    // persists once its permission is granted, so a denial simply leaves the
    // switch off — no revert bookkeeping.
    // Once Android stops showing a permission's prompt, the switches below
    // open the app's settings instead of doing nothing.
    private val permissionAsker = PermissionAsker(
        openAppSettings = ::openPermissionSettings,
        remember = { permission ->
            // apply() writes on a background thread.
            permissionAsksPreferences?.edit()?.putBoolean(permission, true)?.apply()
        },
        turnOn = { key ->
            when (PermissionSwitch.entries.find { it.name == key }) {
                PermissionSwitch.AGENDA -> viewModel.refreshAgenda()
                PermissionSwitch.CONTACT_SEARCH -> viewModel.setContactSearchEnabled(true)
                PermissionSwitch.KIOSK_DIM -> viewModel.setKioskDimWhenIdle(true)
                PermissionSwitch.CALENDAR_SEARCH -> viewModel.setCalendarSearchEnabled(true)
                PermissionSwitch.TELLYPORT -> viewModel.setTellyportEnabled(true)
                null -> LauncherDebugLog.event("permission granted for an unknown switch")
            }
        },
    )
    // Which permissions Type Launcher has asked for, for [permissionAsker];
    // opened off the main thread in onCreate.
    private var permissionAsksPreferences: SharedPreferences? = null
    private val requestContactSearchPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestContactSearchPermission result granted=%s", granted)
            permissionAsker.onResult(PermissionSwitch.CONTACT_SEARCH.name, granted)
        }
    private val requestKioskCameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestKioskCameraPermission result granted=%s", granted)
            permissionAsker.onResult(PermissionSwitch.KIOSK_DIM.name, granted)
        }
    private val requestCalendarSearchPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestCalendarSearchPermission result granted=%s", granted)
            permissionAsker.onResult(PermissionSwitch.CALENDAR_SEARCH.name, granted)
        }
    // Settings "Open apps with Tellyport": like the toggles
    // above, it only persists once Tellyport's permission is granted.
    private val requestTellyportPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestTellyportPermission result granted=%s", granted)
            permissionAsker.onResult(PermissionSwitch.TELLYPORT.name, granted)
        }
    // The first Call on a contact's quick-action card requests CALL_PHONE; the
    // ViewModel parked the number and resumes it on the result (placing the
    // call when granted, opening the dialer when refused).
    private val requestCallPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestCallPermission result granted=%s", granted)
            viewModel.onCallPermissionResult(granted)
        }
    // The first favorite/set-default action on a contact requests WRITE_CONTACTS;
    // the ViewModel parked the write and replays it on the result.
    private val requestWriteContactsPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LauncherDebugLog.event("requestWriteContactsPermission result granted=%s", granted)
            viewModel.onWriteContactsPermissionResult(granted)
        }
    // Ordinarily does nothing with the result. `onResume` (which always runs
    // right after this, since returning from an actually-opened sheet is a
    // resume) already calls `checkPlayUpdate` unconditionally, and that
    // recheck is what flips the banner off "Updating…" and repopulates
    // `updateInfo` together atomically — a canceled sheet doesn't need this
    // callback to also flip the banner to `Idle` (Type Launcher's
    // UNKNOWN-with-Starting-fallback already reverts it) or to also trigger a
    // second, concurrent `checkPlayUpdate`. A second call here raced the
    // resume's: whichever check's response landed second could clobber a
    // progress state the other had already moved past — e.g. overwriting a
    // just-started second update attempt back to `Idle` (Codex on PR #647).
    //
    // The one case this callback does handle: the sheet's IntentSender can
    // fail to launch at all (a stale/invalid sender, Play Store transiently
    // unavailable). AndroidX catches that `SendIntentException` internally
    // and redelivers it here instead of throwing synchronously from
    // `startUpdate` — as a non-OK result carrying `EXTRA_SEND_INTENT_
    // EXCEPTION` — so no external activity ever opens and `onResume` never
    // runs to recover it (Codex on PR #647). Recover the same way a
    // synchronous launch failure already does in `startPlayUpdate`.
    //
    // Registered as a method reference rather than a forwarding lambda on
    // purpose: a lambda body would be a line of untested indirection between
    // the registry and the tested handler, and the only way to cover it would
    // be dispatching through the registry by request code, which AndroidX
    // assigns by registration order. Referencing the handler directly means
    // there is no forwarding step left to break (Codex on PR #647).
    private val playUpdateLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult(),
            ::onPlayUpdateLaunchResult,
        )
    private val bindWidgetLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val resultWidgetId = result.data?.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID,
            )
            LauncherDebugLog.event(
                "bindWidget resultCode=%s resultWidgetId=%s pendingWidgetId=%s",
                result.resultCode,
                resultWidgetId,
                widgetAddFlow.pendingWidgetId,
            )
            widgetAddFlow.onBindResult(result.resultCode == RESULT_OK, resultWidgetId)
        }

    // Owns pendingWidgetId and the bind → configure → add transitions; see
    // WidgetAddFlow's KDoc for why the pending ID must survive across the
    // whole configure launch. The callbacks read the lateinit
    // appWidgetManager / appWidgetHost / viewModel, which is safe because
    // they only run from activity-result and UI callbacks after onCreate.
    private val widgetAddFlow = WidgetAddFlow(
        launchConfigure = { appWidgetId ->
            val providerInfo = appWidgetManager.getAppWidgetInfo(appWidgetId)
            val configure = providerInfo?.configure
            if (configure != null) {
                LauncherDebugLog.event(
                    "configureOrAddWidget launching configure appWidgetId=%s configure=%s",
                    appWidgetId,
                    configure.flattenToShortString(),
                )
                try {
                    // Host-mediated launch: the system grants the start
                    // across profiles and into non-exported configure
                    // activities. The previous explicit-intent launch
                    // resolved work-profile configure activities in the
                    // personal user and threw SecurityException on
                    // non-exported ones — and it was unguarded, so that
                    // throw crashed the launcher mid-"add widget". The
                    // result lands in onActivityResult under
                    // CONFIGURE_WIDGET_REQUEST_CODE.
                    appWidgetHost.startAppWidgetConfigureActivityForResult(
                        this,
                        appWidgetId,
                        0,
                        CONFIGURE_WIDGET_REQUEST_CODE,
                        null,
                    )
                    WidgetAddFlow.ConfigureLaunch.Launched
                } catch (exception: ActivityNotFoundException) {
                    LauncherDebugLog.failure(exception, "configure launch failed appWidgetId=%s", appWidgetId)
                    Toast.makeText(this, R.string.widgets_picker_unavailable, Toast.LENGTH_SHORT).show()
                    WidgetAddFlow.ConfigureLaunch.Failed
                } catch (exception: SecurityException) {
                    LauncherDebugLog.failure(exception, "configure launch failed appWidgetId=%s", appWidgetId)
                    Toast.makeText(this, R.string.widgets_picker_unavailable, Toast.LENGTH_SHORT).show()
                    WidgetAddFlow.ConfigureLaunch.Failed
                }
            } else {
                LauncherDebugLog.event(
                    "configureOrAddWidget adding appWidgetId=%s hasProvider=%s",
                    appWidgetId,
                    providerInfo != null,
                )
                WidgetAddFlow.ConfigureLaunch.NotNeeded
            }
        },
        addWidget = { appWidgetId ->
            // A restore in flight re-binds an existing placeholder: swap the new
            // ID into the stranded widget's slot instead of appending a second
            // copy. restoreTargetWidgetId is consumed here (the flow's success
            // terminal); the cancel/fail terminal clears it in deleteWidget.
            val restoreTarget = restoreTargetWidgetId
            restoreTargetWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
            when {
                restoreTarget == AppWidgetManager.INVALID_APPWIDGET_ID -> viewModel.addWidget(appWidgetId)
                restoreTarget in viewModel.uiState.value.widgetIds -> {
                    viewModel.replaceWidget(restoreTarget, appWidgetId)
                    // A restore offered on a still-allocated binding (a work
                    // widget the platform bound to a provider that never
                    // resolves — see restoreOfferChanges) retires that binding
                    // only now, on the user's say-so: the fresh bind has taken
                    // its slot, so the old ID is an orphan the host should
                    // release. A host-freed placeholder has nothing to delete;
                    // the IPC is harmless on an unallocated ID. A failed delete
                    // is the same case as removeWidget's: the ID is already
                    // untracked, so the next start's orphan sweep releases it.
                    lifecycleScope.launch(ioDispatcher) {
                        if (restoreTarget > 0) {
                            runCatching { appWidgetHost.deleteAppWidgetId(restoreTarget) }
                                .onFailure { exception ->
                                    LauncherDebugLog.failure(exception, "restore: failed to release old id=%s", restoreTarget)
                                }
                        }
                        withContext(Dispatchers.Main) { appWidgetHost.forgetWidgetSize(restoreTarget) }
                    }
                }
                else -> {
                    // The user removed the placeholder while its bind/configure
                    // was still on screen. The in-place swap can't land (the slot
                    // is gone), so honor the removal: delete the freshly-bound ID
                    // instead of adding it — otherwise it leaks in AppWidgetService.
                    LauncherDebugLog.event(
                        "restore target %s removed mid-flight; deleting fresh id=%s",
                        restoreTarget,
                        appWidgetId,
                    )
                    lifecycleScope.launch(ioDispatcher) {
                        runCatching { appWidgetHost.deleteAppWidgetId(appWidgetId) }
                            .onFailure { exception ->
                                LauncherDebugLog.failure(
                                    exception,
                                    "failed to delete abandoned restore id=%s",
                                    appWidgetId,
                                )
                            }
                    }
                    appWidgetHost.forgetWidgetSize(appWidgetId)
                }
            }
        },
        deleteWidget = { appWidgetId ->
            // A canceled/failed bind ends any restore attempt too.
            restoreTargetWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
            LauncherDebugLog.event("deletePendingWidget appWidgetId=%s", appWidgetId)
            // The host-binding delete is a Binder IPC — keep it off the main
            // thread (same policy as removeWidget and
            // reconcileOrphanedWidgets). This lambda runs from main-thread
            // activity-result callbacks (bind/configure canceled or failed),
            // so a busy AppWidgetService would otherwise stall the exact
            // frame on which the launcher redraws after the system dialog
            // dismisses. If the process dies before the delete lands, the
            // next start's orphan sweep releases the id.
            lifecycleScope.launch(ioDispatcher) {
                runCatching { appWidgetHost.deleteAppWidgetId(appWidgetId) }
                    .onFailure { exception ->
                        LauncherDebugLog.failure(exception, "deletePendingWidget: failed to delete id=%s", appWidgetId)
                    }
            }
        },
    )

    // True until the ViewModel has reported `isHomeReady` for the first time.
    // While set, `onStart` skips `AppWidgetHost.startListening` so the cold-
    // start AppWidgetService Binder IPC doesn't contend with the apps load and
    // the IME show. Once home-ready fires we listen immediately (if started)
    // and on every subsequent `onStart` cycle — still deferring past the first
    // frame on warm returns when no widget is currently on screen.
    private var deferStartListening = true
    private var isAppWidgetHostListening = false
    @VisibleForTesting
    internal val isAppWidgetHostListeningForTest: Boolean
        get() = isAppWidgetHostListening
    private var pendingStartListeningGeneration = 0
    private var pendingStartListeningListener: OneShotPreDrawListener? = null

    // The "Show wallpaper" value the current window was built for, captured in
    // `onCreate` right after `applyWallpaperWindowMode`. The preference observer
    // compares against it so it recreates the activity only on a genuine runtime
    // change, never on the StateFlow's initial replay of the value onCreate
    // already applied (which would loop recreate forever). See
    // `observeWallpaperShownPreference`.
    private var appliedWallpaperShown = false

    // Power-connected state for kiosk mode's screen-on hold. Registered only
    // while the activity is started and kiosk mode is enabled, so ordinary
    // Home returns skip the ACTION_BATTERY_CHANGED register/unregister IPCs.
    private val isPluggedInFlow = MutableStateFlow(false)
    private var batteryReceiverRegistered = false
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            isPluggedInFlow.value = isPluggedIn(intent)
        }
    }

    // Kiosk mode: the Home the display's hold stepped out to goes back to the
    // display after a quiet minute (see observeKioskReturn) ...
    private val kioskReturn by lazy { KioskReturnTimer(lifecycleScope) { viewModel.returnToKiosk() } }

    // ... and as soon as the screen goes off, so the device always wakes to it,
    // over any app that was in front (maintainer, 2026-10-16), and locked with
    // "Lock screen automatically" on. Then unlocking while the display shows
    // steps out, however it was unlocked. Held from onCreate to onDestroy,
    // since the screen can go off with an app in front.
    private var screenOffReceiverRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    val lock = onKioskScreenOff() ?: return
                    // The lock finishes after onReceive returns, and a stopped
                    // launcher's process could be reclaimed in between: going async
                    // keeps it alive until the lock is done, or canceled with the
                    // activity before it runs.
                    val pending = goAsync()
                    lock.invokeOnCompletion { pending.finish() }
                }
                Intent.ACTION_USER_PRESENT -> onDeviceUnlocked()
            }
        }
    }

    // Kiosk mode's "Lock screen automatically": the device's own lock, put back
    // whenever the display comes back (see KioskLock and observeKioskLock).
    private val kioskLock by lazy { KioskLock(this, startWake = { runOnUiThread(::startKioskWake) }) }

    // How long until the showing display next checks the lock (keepKioskLocked).
    // Kept here, not in the check: locking again pauses the activity, which
    // restarts the check.
    private var kioskLockCheckMs = KIOSK_LOCK_CHECK_MS

    // True from opening Android's grant screen until it answers, kept across
    // recreation, so a sync meanwhile neither turns the switch off for the
    // missing grant nor removes one just granted.
    @Volatile private var askingForKioskLock = false

    // Counts presses of the lock's switch, so a check for turning it on that
    // finishes after it was turned back off does nothing.
    private var kioskLockPresses = 0
    private val requestKioskLockLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            askingForKioskLock = false
            val granted = result.resultCode == RESULT_OK
            LauncherDebugLog.event("kiosk lock: grant screen result ok=%s", granted.toString())
            // The switch turns on only once granted, and only while kiosk mode
            // still is. The sync then checks the grant itself rather than trust
            // the result, and gives it back if kiosk mode went off meanwhile.
            if (granted && viewModel.uiState.value.isKioskMode) viewModel.setKioskLock(true)
            syncKioskLockGrant()
        }

    // Set by `restartForWallpaperWindowMode` so onStop can tell that teardown
    // apart from the user actually leaving. Instance state, not persisted: it
    // only has to survive from finish() to this instance's own onStop.
    private var restartingForWallpaperWindowMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        LauncherDebugLog.activityCallback(this, "MainActivity.onCreate beforeSuper")
        LauncherDebugLog.event("onCreate savedInstanceState=%s", savedInstanceState.debugSummary())
        androidTrace("launcher.super_onCreate") { super.onCreate(savedInstanceState) }
        loadPermissionAsks()
        val waitingPermission = savedInstanceState?.getString(KEY_PERMISSION_WAITING)
        val waitingSwitch = savedInstanceState?.getString(KEY_PERMISSION_WAITING_SWITCH)
        if (waitingPermission != null && waitingSwitch != null) {
            permissionAsker.restoreWaiting(waitingPermission, waitingSwitch)
        }
        enableEdgeToEdge()
        LauncherDebugLog.event("onCreate afterSuper window=%s", window.debugSummary())
        // The chooser's own start is the one this instance may exist because of,
        // and it is delivered here — a fresh root instance — not through
        // onNewIntent. Only on a fresh start: a configuration change recreates
        // the activity against the same Intent object, and re-reading its flags
        // would report a second chooser hand-off that never happened.
        if (savedInstanceState == null) recordHomeEntryFromChooser(intent)
        // Wraps onCreate → first pre-draw so Firebase Performance shows the
        // launcher's own cold-start time alongside the SDK's auto-instrumented
        // app_start trace. The auto trace covers Application.onCreate +
        // Activity.onCreate + first draw, so this complements (rather than
        // replaces) it by isolating the launcher work specifically.
        val coldStartTrace = LauncherTelemetry.startTrace("launcher_cold_start")
        coldStartTrace.setAttribute(
            "saved_instance_state",
            if (savedInstanceState == null) "absent" else "present",
        )
        window.decorView.doOnPreDraw {
            LauncherDebugLog.event("MainActivity firstPreDraw window=%s", window.debugSummary())
            coldStartTrace.stop()
        }
        androidTrace("launcher.appwidget_init") {
            appWidgetHost = LauncherAppWidgetHost(applicationContext, APP_WIDGET_HOST_ID)
            appWidgetManager = AppWidgetManager.getInstance(this)
            // A provider that was still reinstalling when the startup sweep ran
            // can only be checked for a wrong-profile binding once it is back.
            appWidgetHost.onProvidersChangedListener = { reconcileMisboundWidgets() }
        }
        // Bridge the ViewModel's "ask for CALL_PHONE" effect to this Activity's
        // permission launcher — the ViewModel has no Activity to prompt from.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.requestCallPermission.collect {
                    requestCallPermissionLauncher.launch(Manifest.permission.CALL_PHONE)
                }
            }
        }
        // Same bridge for the WRITE_CONTACTS ask the favorite / set-default
        // actions raise.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.requestWriteContactsPermission.collect {
                    requestWriteContactsPermissionLauncher.launch(Manifest.permission.WRITE_CONTACTS)
                }
            }
        }
        // Re-seed the in-flight add ID before anything (the orphan sweep, a
        // re-delivered configure result) can act on a stale INVALID value.
        savedInstanceState?.getInt(KEY_PENDING_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?.let { widgetAddFlow.restorePendingWidgetId(it) }
        restoreTargetWidgetId = savedInstanceState
            ?.getInt(KEY_RESTORE_TARGET_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        // Before the start's sync below, which must leave a grant in progress alone.
        askingForKioskLock = savedInstanceState?.getBoolean(KEY_ASKING_FOR_KIOSK_LOCK, false) ?: false
        playUpdateChecker = PlayUpdateChecker(application)
        // Registered eagerly, not lazily on the first in-progress checkForUpdate
        // answer: a rotation between accepting the update sheet and Play's first
        // PENDING/DOWNLOADING report tears down the old checker's listener
        // (onDestroy) with the new one not yet holding any — if the very next
        // ambient check then also fails (network hiccup), nothing would ever
        // register one, stranding the banner on the busy Starting placeholder
        // (Codex on PR #648, round 11). Registering here removes the gap
        // entirely instead of patching around this one narrow timing. Deferred
        // rather than called inline: first-listener registration can do
        // platform receiver-registration IPC, and cold start / configuration
        // recreation are sacred first-frame paths this repo never blocks on
        // Play Core work. `doOnPreDraw` + `post` is what actually gets it
        // *after* the first frame — a bare `View.post` from `onCreate` runs
        // when the decor attaches, which is inside the first traversal and so
        // still ahead of the first draw (Codex on PR #648, rounds 12 and 15).
        window.decorView.doOnPreDraw { it.post { playUpdateChecker.registerInstallListener() } }
        LauncherDebugLog.event("AppWidgetHost initialized hostId=%s", APP_WIDGET_HOST_ID)
        androidTrace("launcher.viewmodel_init") {
            viewModel = ViewModelProvider(
                this,
                LauncherViewModel.factory(
                    app = application,
                    workPackages = testWorkPackages(intent),
                ),
            )[LauncherViewModel::class.java]
        }
        // Re-seed an in-flight add's placement lost with the old process — its
        // Home target and picked width; see KEY_PENDING_WIDGET_FOR_HOME and
        // KEY_PENDING_WIDGET_SPAN.
        if (savedInstanceState != null) {
            viewModel.restorePendingWidgetPlacement(
                toHome = savedInstanceState.getBoolean(KEY_PENDING_WIDGET_FOR_HOME, false),
                defaultSpan = savedInstanceState.getInt(KEY_PENDING_WIDGET_SPAN, 0).takeIf { it > 0 },
            )
        }
        // A download that fails or is canceled without the user ever
        // leaving this screen is heard only through this listener, with no
        // onResume in between to refresh the checker's cached handle —
        // startUpdate() already cleared it the moment the sheet opened.
        // Recheck now instead of waiting on a resume that may not come.
        playUpdateChecker.setInstallStatusListener { status ->
            val recoveryToken = viewModel.onPlayUpdateInstallStatus(status)
            if (recoveryToken != null) checkPlayUpdate(recoveryToken)
        }
        LauncherDebugLog.event("ViewModel ready %s", viewModel.uiState.value.debugSummary())
        viewModel.onActivityConfiguration(resources.configuration)
        // A "Show wallpaper" toggle restarts the launcher through a fresh
        // activity start (see `restartForWallpaperWindowMode`); the restart
        // intent asks the new instance to land back in Settings so the toggle
        // doesn't kick the user out to Home. Gated on a null
        // `savedInstanceState` because a configuration change redelivers the
        // same intent, and reopening Settings on every rotation after the user
        // closed them would be wrong.
        if (savedInstanceState == null &&
            intent?.getBooleanExtra(EXTRA_REOPEN_SETTINGS, false) == true
        ) {
            viewModel.settingsPlace.restore(
                SettingsPlace.Snapshot(
                    scroll = intent.getIntExtra(EXTRA_SETTINGS_SCROLL, 0),
                    query = intent.getStringExtra(EXTRA_SETTINGS_QUERY).orEmpty(),
                ),
            )
            viewModel.openSettings()
        }
        // Apply the persisted keyboard-auto-show preference before setContent
        // so the cold-start IME state matches the setting on the very first
        // frame. Compose owns the Home search focus target; the window keeps
        // the platform resize/show policy in sync with the user preference.
        // Seed the landscape tier from `resources.configuration` here too, so a
        // rotation into a cramped landscape (which recreates the activity) opens
        // with the keyboard already suppressed rather than flashing it for the
        // frame before Compose recomputes.
        val seedTier = computeHomeLandscapeTier()
        viewModel.setHomeLandscapeTier(seedTier)
        applyKeyboardAutoShownPreference(
            viewModel.uiState.value.isKeyboardAutoShown && seedTier == HomeLandscapeTier.Full &&
                !viewModel.uiState.value.isKioskDisplayShowing,
        )
        observeKeyboardAutoShownPreference()
        // Apply edge-to-edge with system-bar styling that matches the persisted
        // theme mode before setContent so the cold-start status/navigation bar
        // icon contrast lines up with the very first frame, then keep it in
        // sync as the user changes the setting at runtime.
        applyEdgeToEdgeForThemeMode(viewModel.uiState.value.themeMode)
        observeThemeModePreference()
        // Put the window's wallpaper flag + surface format under the persisted
        // "Show wallpaper" preference before setContent so the first frame is
        // already correct, then keep it in sync as the user toggles the setting.
        applyWallpaperWindowMode(viewModel.uiState.value.isWallpaperShown)
        appliedWallpaperShown = viewModel.uiState.value.isWallpaperShown
        observeWallpaperShownPreference()
        observeKioskKeepScreenOn()
        observeKioskReturn()
        observeKioskLock()
        syncKioskLockGrant()
        observeHomeReady()
        observeWorkProfileAvailability()
        observeWidgetRestore()
        checkPlayUpdate()
        LauncherDebugLog.event("setContent begin")
        androidTrace("launcher.set_content") {
            setContent {
                LauncherDebugLog.event("setContent composing TypeLauncherTheme")
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                TypeLauncherTheme(themeMode = state.themeMode) {
                    CompositionLocalProvider(LocalAppIconShape provides state.iconShape) {
                        TypeLauncherApp(
                        viewModel = viewModel,
                        appWidgetHost = appWidgetHost,
                        appWidgetManager = appWidgetManager,
                        onAddWidget = { request ->
                            viewModel.showWidgetPicker(
                                pageIndex = request.pageIndex,
                                addToNewPageAfterSelection = request.isCurrentPageScrollable,
                            )
                        },
                        onDismissWidgetPicker = viewModel::hideWidgetPicker,
                        onSelectWidget = ::bindWidget,
                        onRemoveWidget = ::removeWidget,
                        onRestoreWidget = ::onRestoreWidget,
                        onRequestCalendarPermission = {
                            askFor(Manifest.permission.READ_CALENDAR, PermissionSwitch.AGENDA, requestCalendarPermissionLauncher)
                        },
                        onContactSearchEnabledChanged = { enabled ->
                            if (enabled && !hasPermission(Manifest.permission.READ_CONTACTS)) {
                                askFor(Manifest.permission.READ_CONTACTS, PermissionSwitch.CONTACT_SEARCH, requestContactSearchPermissionLauncher)
                            } else {
                                viewModel.setContactSearchEnabled(enabled)
                            }
                        },
                        onKioskModeChanged = ::onKioskModeChanged,
                        onKioskLockChanged = ::onKioskLockChanged,
                        onKioskDimWhenIdleChanged = { enabled ->
                            if (enabled && !hasPermission(Manifest.permission.CAMERA)) {
                                askFor(Manifest.permission.CAMERA, PermissionSwitch.KIOSK_DIM, requestKioskCameraPermissionLauncher)
                            } else {
                                viewModel.setKioskDimWhenIdle(enabled)
                            }
                        },
                        onCalendarSearchEnabledChanged = { enabled ->
                            if (enabled && !hasPermission(Manifest.permission.READ_CALENDAR)) {
                                askFor(Manifest.permission.READ_CALENDAR, PermissionSwitch.CALENDAR_SEARCH, requestCalendarSearchPermissionLauncher)
                            } else {
                                viewModel.setCalendarSearchEnabled(enabled)
                            }
                        },
                        onTellyportEnabledChanged = { enabled ->
                            if (enabled && !hasPermission(Tellyport.PERMISSION)) {
                                askFor(Tellyport.PERMISSION, PermissionSwitch.TELLYPORT, requestTellyportPermissionLauncher)
                            } else {
                                viewModel.setTellyportEnabled(enabled)
                            }
                        },
                        onRequestDefaultLauncher = ::requestDefaultLauncher,
                        onSwipeDown = ::expandNotificationShade,
                        onStartPlayUpdate = ::startPlayUpdate,
                        onCompletePlayUpdate = ::completePlayUpdate,
                        searchPlaceholderSuffix = searchPlaceholderSuffix(),
                    )
                    }
                }
            }
        }
        LauncherDebugLog.event("setContent returned")
    }

    private fun searchPlaceholderSuffix(): String =
        System.getProperty(TEST_SEARCH_PLACEHOLDER_SUFFIX_PROPERTY)
            ?: testIntentExtra(TEST_SEARCH_PLACEHOLDER_SUFFIX_EXTRA)
            ?: BuildConfig.SEARCH_PLACEHOLDER_SUFFIX

    // Test-only intent extras are honored solely in debug builds. The launcher
    // activity is exported (it's the HOME entry point), so in a release build
    // any installed app could fire an Intent carrying TEST_WORK_PACKAGES and
    // make the launcher render fake work-profile state for the session. Gating
    // on BuildConfig.DEBUG keeps the instrumentation/Robolectric seams (both run
    // against the debug build) while closing that surface in production.
    private fun testWorkPackages(intent: Intent?): Set<String> =
        if (BuildConfig.DEBUG) {
            intent?.getStringArrayExtra(TEST_WORK_PACKAGES_EXTRA)?.toSet().orEmpty()
        } else {
            emptySet()
        }

    private fun testIntentExtra(name: String): String? =
        if (BuildConfig.DEBUG) intent.getStringExtra(name) else null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        LauncherDebugLog.activityCallback(this, "MainActivity.onNewIntent", intent)
        handleLauncherIntent(intent)
    }

    internal fun handleLauncherIntent(intent: Intent) {
        if (!intent.isLauncherEntryIntent()) return
        recordHomeEntryFromChooser(intent)
        LauncherDebugLog.event("handleLauncherIntent returning to launcher home")
        viewModel.onLauncherHomeIntent(intent.flags)
        viewModel.returnToLauncherHome()
    }

    override fun onRestart() {
        super.onRestart()
        LauncherDebugLog.activityCallback(this, "MainActivity.onRestart")
    }

    override fun onStart() {
        super.onStart()
        LauncherDebugLog.activityCallback(this, "MainActivity.onStart")
        // Register the sticky battery receiver only while kiosk mode is on so
        // ordinary Home returns don't pay register/unregister IPCs.
        syncBatteryReceiverRegistration(isStarted = true)
        // Cancels a background trim that was deferred while the app inventory
        // loaded: the launcher is on screen again, so the cache is back to doing
        // the job its foreground budget is sized for.
        if (::viewModel.isInitialized) {
            viewModel.onLauncherVisible()
        }
        if (deferStartListening) {
            LauncherDebugLog.event("AppWidgetHost.startListening deferred until home ready")
        } else if (::viewModel.isInitialized && hasVisibleWidgets(viewModel.uiState.value)) {
            startListeningSafely()
        } else {
            scheduleDeferredStartListening()
        }
    }

    override fun onResume() {
        super.onResume()
        LauncherDebugLog.activityCallback(this, "MainActivity.onResume")
        // Was the launcher actually on screen when it died? A launcher process
        // lives in the background all day, so plenty of its crashes are never
        // seen by anyone — this key is what separates those from the ones that
        // interrupted the user, both for triage and for judging how often the
        // post-crash prompt is asking about a crash nobody witnessed. An
        // in-memory SDK map write, so it is safe to do inline here.
        LauncherTelemetry.setCustomKey(TelemetryKey.FOREGROUND, true.toString())
        // Close any force-opened secondary bar so returning to Home starts with
        // the tray hidden. The keyboard-seen reset that prevents the tray
        // flashing in before the re-shown keyboard is handled inside
        // `TypeLauncherApp` via the activity lifecycle (synchronous, pre-frame).
        viewModel.closeSecondaryTrayOnResume()
        viewModel.setLauncherForeground(true)
        viewModel.refreshPermissionDrivenUi()
        checkReturnFromPermissionSettings()
        // The lock's grant can be removed in Android's settings, and added
        // there too; the switch stays the one source of truth, turning off
        // rather than read on while nothing locks, and a grant it doesn't want
        // given back so it can't block uninstalling (Codex on #814). One
        // device-admin check, off the main thread.
        syncKioskLockGrant()
        checkPlayUpdate()
    }

    /**
     * [recoveryToken] is `null` for an ordinary ambient check and the id
     * `LauncherViewModel.beginPlayUpdateRecovery` returned when this call
     * itself *is* the recovery — threaded through only to the failure path,
     * since only the recovery's own originating failure may resolve it
     * (`LauncherViewModel.setPlayUpdateCheckFailed` ignores anything else).
     * A success resolves unconditionally regardless of which check
     * delivered it, so it needs no token. An earlier version instead
     * compared this activity's own request-generation counter against a
     * value stored on the ViewModel, which broke across activity recreation
     * (an activity-local counter restarts at zero on rotation while the
     * ViewModel's retained comparison value doesn't) and still let a later,
     * merely-overlapping ambient failure resolve a recovery that wasn't its
     * own (Codex on PR #648, round 8).
     *
     * Every callback below also bails out if this activity [isDestroyed]:
     * `playUpdateChecker` is recreated per activity instance (`onCreate`),
     * so a callback that lands after this instance is destroyed belongs to
     * an *orphaned* checker whose `updateInfo` the recreated activity's own
     * `playUpdateChecker` field no longer refers to. Applying its result
     * would resolve the retained ViewModel's state (a recovery, a fresh
     * available/unavailable answer) as if the *current* checker had it,
     * when only the destroyed one does — the next real Update tap would
     * find nothing to launch and silently fall back to the external Play
     * listing (Codex on PR #648, round 9). The recreated activity's own
     * next check (`onResume`, which fires immediately after recreation)
     * naturally supersedes whatever the orphaned check would have reported.
     */
    private fun checkPlayUpdate(recoveryToken: Int? = null) {
        if (!::playUpdateChecker.isInitialized) return
        val refresh = ++latestPlayUpdateRefresh
        playUpdateChecker.checkForUpdate(
            onAvailable = { versionCode, installStatus ->
                if (isDestroyed) return@checkForUpdate
                if (refresh < appliedPlayUpdateRefresh) return@checkForUpdate
                appliedPlayUpdateRefresh = refresh
                viewModel.setPlayUpdateAvailable(versionCode, installStatus)
            },
            onUnavailable = {
                if (isDestroyed) return@checkForUpdate
                if (refresh < appliedPlayUpdateRefresh) return@checkForUpdate
                appliedPlayUpdateRefresh = refresh
                viewModel.setPlayUpdateUnavailable()
            },
            onCheckFailed = {
                if (isDestroyed) return@checkForUpdate
                viewModel.setPlayUpdateCheckFailed(recoveryToken)
            },
        )
    }

    private fun startPlayUpdate() {
        viewModel.setPlayUpdateProgress(UpdateProgress.Starting)
        if (!::playUpdateChecker.isInitialized || !playUpdateChecker.startUpdate(playUpdateLauncher)) {
            recoverFromFailedPlayUpdateLaunch()
        }
    }

    /**
     * The result half of [playUpdateLauncher].
     *
     * A sheet that never opened at all produces no resume to recover from —
     * that's the redelivered `SendIntentException` case — and would
     * otherwise strand the banner on "Updating…"; fall back to the store
     * listing the same way a synchronous launch failure already does.
     *
     * An ordinary decline (the sheet opened and the user backed out) is
     * known with certainty here — this is the activity result itself, not a
     * guess from Play's ambiguous `UNKNOWN` install status — but
     * `startUpdate` already consumed the cached `AppUpdateInfo` the moment
     * the sheet opened, so a decline leaves this screen with no handle
     * either way. An earlier version set the banner straight back to `Idle`
     * on a decline, which exposed a tappable Update before anything had
     * repopulated that handle: a quick retry would find nothing to launch
     * and fall back to the external Play listing (Codex on PR #648). Stay
     * busy and trigger a recovery check instead — safe to do now that a
     * decline is detected directly rather than inferred from `onResume`'s
     * `UNKNOWN`, which is what the overlapping-check race in an earlier
     * version (Codex on PR #647) was actually about: `UNKNOWN` couldn't
     * tell "declined" from "accepted, but the download hasn't registered
     * yet", so a resume recheck racing ahead of a genuine accept could snap
     * that download's banner back to "Update" too. That ambiguity is gone —
     * [progressForInstallStatus]'s `UNKNOWN` handling always preserves
     * whatever progress was already showing — and only the recovery
     * check's own failure, identified by its token, can resolve the busy
     * placeholder it parks the banner on (see [checkPlayUpdate]).
     */
    @VisibleForTesting
    internal fun onPlayUpdateLaunchResult(result: ActivityResult) {
        val launchException = intentSenderLaunchException(result)
        if (launchException != null) {
            LauncherDebugLog.failure(launchException, "Play update sheet failed to launch")
            recoverFromFailedPlayUpdateLaunch()
            return
        }
        if (result.resultCode != RESULT_OK) {
            val recoveryToken = viewModel.beginPlayUpdateRecovery()
            checkPlayUpdate(recoveryToken)
        }
    }

    // The in-app update flow could not be opened — fall back to the Play
    // Store listing and clear the in-flight state so the banner recovers
    // immediately rather than being stuck showing "Updating…" with nothing
    // to tap. Shared by both ways a launch can fail to open anything: the
    // synchronous `false` from `startUpdate` above, and the asynchronous
    // `SendIntentException` `playUpdateLauncher` can report after `startUpdate`
    // already returned `true`.
    private fun recoverFromFailedPlayUpdateLaunch() {
        viewModel.setPlayUpdateProgress(UpdateProgress.Idle)
        viewModel.openPlayStoreListing()
    }

    private fun completePlayUpdate() {
        if (!::playUpdateChecker.isInitialized) return
        val attempt = viewModel.beginPlayUpdateRestartAttempt()
        val attemptedVersionCode = (viewModel.uiState.value.playUpdate as? PlayUpdateState.Available)?.versionCode
        playUpdateChecker.completeFlexibleUpdate(
            onFailure = { viewModel.setPlayUpdateRestartFailed(attempt, attemptedVersionCode) },
        )
    }

    override fun onPostResume() {
        super.onPostResume()
        LauncherDebugLog.activityCallback(this, "MainActivity.onPostResume")
    }

    override fun onPause() {
        LauncherDebugLog.activityCallback(this, "MainActivity.onPause")
        permissionAsker.onPause()
        if (::appWidgetHost.isInitialized) appWidgetHost.onLauncherPaused()
        LauncherTelemetry.setCustomKey(TelemetryKey.FOREGROUND, false.toString())
        // AICore runs a model only for the top app, so AI sorting stops here.
        if (::viewModel.isInitialized) viewModel.setLauncherForeground(false)
        super.onPause()
    }

    override fun onStop() {
        unregisterBatteryReceiver()
        LauncherDebugLog.activityCallback(this, "MainActivity.onStop")
        stopListeningSafely()
        // Withdraw the keyboard request on the way out. Leaving in the middle
        // of the keyboard's open animation (swiping away a moment after Home
        // appears) cancels the animation but leaves the window still
        // requesting the keyboard. Coming back without a Home intent (Back or
        // recents), the keyboard could then stop partway up with a gap above
        // it, and the show request on window focus was skipped because the
        // window already counted the keyboard as shown. Clearing the request
        // makes every return a fresh open. Android only honors an IME hide
        // from the focused window, so this can't hide another app's keyboard.
        // Not across a recreate: the launcher stays on screen, and hiding
        // there would flicker the keyboard of someone mid-search.
        if (!isChangingConfigurations && !restartingForWallpaperWindowMode) {
            window.insetsController?.hide(WindowInsets.Type.ime())
        }
        if (::viewModel.isInitialized) {
            // Before anything else: a warm-up still running would put back what the
            // trim below is about to free, and would do it in the states the trim
            // exists to shrink.
            viewModel.onLauncherHidden()
            // The icon cache's counters, once, on the way out — see
            // [AppIconLoader.logCacheStats] for why the end of a run is where
            // they have to be written. One line per background trip, against the
            // several hundred a run the old per-50-lookup interval cost.
            AppIconLoader.logCacheStats()
            viewModel.persistIconSnapshot()
            // After the snapshot, never before: persistIconSnapshot harvests the
            // priority icons out of the cache, so trimming first would hand it a
            // partial set and prune icons off disk that belong there.
            //
            // Not while the activity is being recreated. This activity declares no
            // `configChanges`, so a rotation, a dark-mode toggle or a font-scale
            // change destroys and rebuilds it -- onStop runs, but the launcher is
            // still on screen and the replacement composition asks for the same
            // icons a moment later. Trimming there would drop everything outside
            // the priority set and hand the new composition a cache miss per
            // visible row, so the user would watch their own screen redraw from
            // placeholders for no memory saved: the app never reached the
            // background states the trim exists to shrink.
            // Nor during the "Show wallpaper" restart, which is the same
            // situation reached by a different door: that path calls finish()
            // and immediately starts a replacement, so `isChangingConfigurations`
            // is false even though the launcher is going straight back on screen.
            // Only an actual departure should trim.
            if (!isChangingConfigurations && !restartingForWallpaperWindowMode) {
                viewModel.trimIconCacheToPriority()
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        LauncherDebugLog.activityCallback(this, "MainActivity.onDestroy")
        if (screenOffReceiverRegistered) {
            unregisterReceiver(screenOffReceiver)
            screenOffReceiverRegistered = false
        }
        unregisterBatteryReceiver()
        // onStop normally already stopped listening, but make sure we never leak the
        // host's IPC binding if we get here without an onStop (e.g. process killed in
        // foreground and then re-attached). stopListening is idempotent.
        stopListeningSafely()
        // Each activity instance owns its own PlayUpdateChecker, so drop its
        // install-state listener here or the AppUpdateManager would retain a
        // dead listener (capturing this activity's ViewModel) on every
        // recreation. Idempotent if the listener was never registered.
        if (::playUpdateChecker.isInitialized) {
            playUpdateChecker.unregisterInstallListener()
        }
        // A recovery this instance started can no longer be resolved by its
        // own check now that this checker's callbacks are being torn down —
        // see LauncherViewModel.abandonPendingPlayUpdateRecovery (Codex on
        // PR #648, round 10).
        viewModel.abandonPendingPlayUpdateRecovery()
        super.onDestroy()
    }

    private fun cancelDeferredStartListening() {
        pendingStartListeningGeneration++
        pendingStartListeningListener?.removeListener()
        pendingStartListeningListener = null
    }

    private fun scheduleDeferredStartListening() {
        if (!::appWidgetHost.isInitialized || isAppWidgetHostListening) return
        cancelDeferredStartListening()
        val generation = pendingStartListeningGeneration
        LauncherDebugLog.event("AppWidgetHost.startListening deferred past first frame")
        // `doOnPreDraw` + `post` pushes `startListening()` (Binder IPC +
        // offscreen RemoteViews inflation, including work-profile widgets)
        // behind Home's first frame — the same post-first-draw boundary used
        // for Play Core listener registration in onCreate.
        pendingStartListeningListener = window.decorView.doOnPreDraw { decor ->
            pendingStartListeningListener = null
            decor.post {
                if (generation != pendingStartListeningGeneration) return@post
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@post
                startListeningSafely()
            }
        }
    }

    private fun stopListeningSafely() {
        cancelDeferredStartListening()
        if (!::appWidgetHost.isInitialized || !isAppWidgetHostListening) return
        try {
            appWidgetHost.stopListening()
            isAppWidgetHostListening = false
            LauncherDebugLog.event("AppWidgetHost.stopListening")
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "AppWidgetHost.stopListening failed")
        }
    }

    private fun startListeningSafely() {
        cancelDeferredStartListening()
        if (!::appWidgetHost.isInitialized) return
        if (!isAppWidgetHostListening) {
            try {
                appWidgetHost.startListening()
                isAppWidgetHostListening = true
                LauncherDebugLog.event("AppWidgetHost.startListening")
            } catch (exception: RuntimeException) {
                LauncherDebugLog.failure(exception, "AppWidgetHost.startListening failed")
            }
        }
        // A provider that reinstalled while the launcher was stopped changed
        // with nobody listening — the providers-changed callback only reaches
        // a listening host — so judge the bindings again now. Coalesced and
        // gated like every other request, so at cold start this folds into
        // the startup sweep's own run.
        reconcileMisboundWidgets()
    }

    private fun observeKeyboardAutoShownPreference() {
        lifecycleScope.launch {
            viewModel.uiState
                // The window's auto-show contract follows the *effective*
                // decision: the user's preference AND the layout actually
                // fitting the keyboard. In a cramped landscape tier we apply
                // stateAlwaysHidden so retained search focus can't resurrect the
                // IME, matching Compose's suppressed auto-show. The tier is
                // pushed into state by the Compose layer (and seeded in onCreate).
                .map {
                    it.isKeyboardAutoShown && it.homeLandscapeTier == HomeLandscapeTier.Full &&
                        // The kiosk display has no search box to type into.
                        !it.isKioskDisplayShowing
                }
                .distinctUntilChanged()
                .collect(::applyKeyboardAutoShownPreference)
        }
    }

    /**
     * Resolves the [HomeLandscapeTier] from `resources.configuration` and the
     * persisted keyboard reservation, for seeding the window soft-input mode in
     * [onCreate] before Compose has computed it. Reconstructs the reservation
     * fingerprint with the persisted nav-bar inset so a stored landscape
     * keyboard height applies when orientation / size / density match; otherwise
     * the fit falls back to the landscape estimate.
     */
    private fun computeHomeLandscapeTier(): HomeLandscapeTier {
        val config = resources.configuration
        val state = viewModel.uiState.value
        val navBottomPx = state.keyboardReservation.configFingerprint?.navBottomPx ?: 0
        val fingerprint = KeyboardReservationConfig(
            orientation = config.orientation,
            screenWidthDp = config.screenWidthDp,
            screenHeightDp = config.screenHeightDp,
            densityDpi = config.densityDpi,
            navBottomPx = navBottomPx,
        )
        val isWorkDockVisible = state.isWorkDockEnabled && state.isWorkProfileActive
        // Configuration.screenHeightDp includes the system bars on Android 15+
        // (see rememberHomeLandscapeUi); subtract them from the window's
        // current insets so the tier seeded here matches the one Compose
        // resolves a few frames later.
        val verticalSystemBarsPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val bars = windowManager.currentWindowMetrics.windowInsets.getInsets(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars(),
            )
            bars.top + bars.bottom
        } else {
            0
        }
        return resolveHomeLandscapeTier(
            homeLandscapeMetrics(
                screenWidthDp = config.screenWidthDp,
                screenHeightDp = config.screenHeightDp,
                densityDpi = config.densityDpi,
                targetDockIconSizeDp = state.dockIconSizeDp,
                isPersonalDockEnabled = state.isDockEnabled,
                personalDockOccupantIds = if (state.isDockEnabled) {
                    state.dockedApps.map { it.id } + state.dockFolders.map { it.id }
                } else {
                    emptyList()
                },
                isWorkDockVisible = isWorkDockVisible,
                workDockedAppIds = if (isWorkDockVisible) {
                    state.workDockedApps.map { it.id } + state.workDockFolders.map { it.id }
                } else {
                    emptyList()
                },
                workDockPositions = state.workDockPositions,
                keyboardReservation = state.keyboardReservation,
                reservationFingerprint = fingerprint,
                dockLayout = state.dockLayout,
                landscapeDockPosition = state.landscapeDockPosition,
                isKeyboardFloating = state.isKeyboardFloating,
                appListLayout = state.appListLayout,
                fontScale = config.fontScale,
                verticalSystemBarsPx = verticalSystemBarsPx,
            ),
        )
    }

    @VisibleForTesting
    internal val isBatteryReceiverRegisteredForTest: Boolean
        get() = batteryReceiverRegistered

    private fun syncBatteryReceiverRegistration(isStarted: Boolean) {
        val wantRegistered = isStarted && ::viewModel.isInitialized && viewModel.uiState.value.isKioskMode
        if (wantRegistered && !batteryReceiverRegistered) {
            isPluggedInFlow.value = isPluggedIn(
                ContextCompat.registerReceiver(
                    this,
                    batteryReceiver,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                ),
            )
            batteryReceiverRegistered = true
        } else if (!wantRegistered) {
            unregisterBatteryReceiver()
        }
    }

    private fun unregisterBatteryReceiver() {
        if (batteryReceiverRegistered) {
            unregisterReceiver(batteryReceiver)
            batteryReceiverRegistered = false
        }
        isPluggedInFlow.value = false
    }

    /**
     * Holds the screen on while the kiosk display, or the Home it stepped out
     * to, shows and the device is connected to power, and lets the normal
     * screen timeout back the moment either stops being true.
     */
    private fun observeKioskKeepScreenOn() {
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.isKioskMode }
                .distinctUntilChanged()
                .collect {
                    syncBatteryReceiverRegistration(
                        isStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    )
                }
        }
        lifecycleScope.launch {
            combine(viewModel.uiState.map { it.isKioskOnScreen }, isPluggedInFlow, ::kioskKeepsScreenOn)
                .distinctUntilChanged()
                .collect { keepOn ->
                    if (keepOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    LauncherDebugLog.event("kioskKeepScreenOn=%s", keepOn)
                }
        }
    }

    /**
     * Brings the kiosk display back from the Home its hold stepped out to: after
     * a quiet minute on that Home while it is in front (any touch or key here,
     * or typing into the search box, starts the minute over), and when the screen
     * goes off.
     */
    private fun observeKioskReturn() {
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        screenOffReceiverRegistered = true
        lifecycleScope.launch {
            // Resumed, not started: a translucent activity or dialog over Home
            // pauses it without stopping it, and that is another app in front too.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    // The query stands in for typing: the keyboard is its own
                    // window, so its touches never reach this activity.
                    viewModel.uiState
                        .map { if (it.isKioskSteppedOutHome) it.query else null }
                        .distinctUntilChanged()
                        .collect { query -> if (query == null) kioskReturn.stop() else kioskReturn.restart() }
                } finally {
                    // An app in front, even a translucent one, or the screen off:
                    // time away isn't quiet.
                    kioskReturn.stop()
                }
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        kioskReturn.onInteraction()
    }

    /**
     * Puts the launcher back in front as the screen goes off, so an app left
     * open, a call's screen included, wakes to the kiosk display rather than to
     * itself behind the lock screen. A HOME intent to ourselves, as the home
     * button sends; already in front, it lands in onNewIntent and changes nothing.
     */
    private fun bringKioskDisplayForward() {
        try {
            startActivity(kioskHomeIntent(packageName))
            // Sent, not done: Android can drop a blocked background start and still
            // report success, so the MainActivity.onNewIntent line after this one is
            // what says the launcher came back (Codex on #813).
            LauncherDebugLog.event("kiosk screen off: bring forward sent")
        } catch (e: ActivityNotFoundException) {
            // The launcher not resolving its own HOME intent would be a broken
            // install; the next HOME press still shows the display.
            LauncherDebugLog.event("kiosk screen off: bring forward failed: %s", e::class.simpleName)
        }
    }

    /** Returns the lock it starts, which runs on past the broadcast, or null when it doesn't lock. */
    private fun onKioskScreenOff(): Job? {
        viewModel.returnToKiosk()
        val state = viewModel.uiState.value
        // With the lock on, the screen going off in kiosk mode always locks,
        // even mid-edit, when the display itself waits for Done.
        val locks = state.isKioskMode && state.isHomeWidgetsShown && state.isKioskLock
        val lock = if (locks) lockKiosk("screen off", fromScreenOff = true) else null
        if (state.isKioskDisplayShowing) {
            // Composition pauses once the activity stops, which the screen going
            // off does, so the display's own KioskOverLockScreen may not run before
            // the lock screen is up, and the device would wake to the lock screen
            // instead. Its dispose still clears this when the display next leaves.
            setShowWhenLocked(true)
            bringKioskDisplayForward()
        }
        return lock
    }

    /**
     * The device was unlocked: with the display showing and locked by kiosk
     * mode, that means someone is here to use it, so Home shows, as the hold's
     * own unlock does, whether the unlock came from the hold, a fingerprint or
     * anything else. Only with the lock on: without a screen lock, Android
     * reports an unlock each time the screen comes on, which would step out
     * of the display every time.
     */
    private fun onDeviceUnlocked() {
        kioskLock.forgetOwnScreenOff()
        val state = viewModel.uiState.value
        if (state.isKioskDisplayShowing && state.isKioskLock) {
            LauncherDebugLog.event("kiosk: unlocked, stepping out")
            kioskLockEvents.record("unlocked, stepping out")
            viewModel.stepOutOfKiosk()
        }
    }

    /**
     * With "Lock screen automatically" on, locks the device each time the
     * kiosk display comes on screen (a quiet minute, the screen going off,
     * Settings closing onto it, a fresh start), so it never shows on an
     * unlocked device and stepping out always takes the unlock. Not on every
     * resume: the display showing again after the hold's own unlock, before it
     * steps out, must not lock straight back.
     */
    private fun observeKioskLock() {
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.isKioskDisplayShowing && it.isKioskLock }
                .distinctUntilChanged()
                .collect { lockedDisplay ->
                    if (lockedDisplay) {
                        // Allowed over the lock before it locks, not only once
                        // KioskOverLockScreen composes: on a fresh start this runs
                        // before setContent, and the device would wake to the
                        // plain lock screen instead (Codex on #814).
                        setShowWhenLocked(true)
                        lockKiosk("display showing")
                    } else if (!viewModel.uiState.value.isKioskDisplayShowing) {
                        // Undone here as well as by KioskOverLockScreen leaving, in
                        // case the display left before it ever composed: the
                        // launcher must not stay allowed over the lock.
                        setShowWhenLocked(false)
                    }
                }
        }
        lifecycleScope.launch {
            // Resumed only: with an app in front, locking would interrupt it.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.uiState
                    .map { it.isKioskDisplayShowing && it.isKioskLock }
                    .distinctUntilChanged()
                    .collectLatest { lockedDisplay -> if (lockedDisplay) keepKioskLocked() }
            }
        }
    }

    /**
     * Checks now and then that the device under the showing display is still
     * locked, and locks it again if not. The lock is otherwise asked for once,
     * as the display appears, and Android can accept that and still end up
     * unlocked, or drop the lock later without reporting an unlock; the display
     * would then sit unlocked for as long as it shows (bug report, 2026-12-26).
     */
    private suspend fun keepKioskLocked() {
        suspend fun isLocked() = withContext(ioDispatcher) { kioskLock.isLocked() }
        while (true) {
            delay(kioskLockCheckMs)
            if (!isLocked()) {
                delay(KIOSK_UNLOCK_SETTLE_MS)
                if (!isLocked()) {
                    kioskLockCheckMs = (kioskLockCheckMs * 2).coerceAtMost(KIOSK_LOCK_CHECK_MAX_MS)
                    lockKiosk("found unlocked")
                    continue
                }
            }
            kioskLockCheckMs = KIOSK_LOCK_CHECK_MS
        }
    }

    /**
     * [fromScreenOff] is for the screen-off broadcast. Locking turns the screen
     * off too, so the display's own relock sends one, often after it has
     * already woken the screen back up; locking again on that one would turn
     * the display off with nothing to wake it. Every other screen-off locks.
     */
    private fun lockKiosk(reason: String, fromScreenOff: Boolean = false): Job =
        lifecycleScope.launch(ioDispatcher) {
            // A call doesn't stop it, as it doesn't stop the display coming forward:
            // a lock skipped for a call would have nothing to retry it when the call ends.
            if (fromScreenOff && kioskLock.takeOwnScreenOff()) {
                LauncherDebugLog.event("kiosk lock (%s): its own lock's screen-off, not locked again", reason)
                kioskLockEvents.record("$reason: its own lock's screen-off")
                return@launch
            }
            val result = kioskLock.lock().name
            LauncherDebugLog.event("kiosk lock (%s): %s", reason, result)
            kioskLockEvents.record("$reason: $result")
        }

    // Turns the screen back on over the display after its own relock.
    private fun startKioskWake() {
        startActivity(Intent(this, KioskWakeActivity::class.java))
    }

    /**
     * Kiosk mode's switch. Turning it off turns "Lock screen automatically"
     * off with it (the view model) and gives the grant back here, so the grant
     * never outlives the mode, and the app can be uninstalled without first
     * finding it in the device admin settings.
     */
    @VisibleForTesting
    internal fun onKioskModeChanged(enabled: Boolean) {
        viewModel.setKioskMode(enabled)
        if (!enabled) syncKioskLockGrant()
    }

    /**
     * "Lock screen automatically". Turning it on asks to let the launcher lock
     * the device, on Android's own screen, and the switch turns on only once
     * that's granted (requestKioskLockLauncher); declining leaves it off. With
     * no PIN, pattern or password there's nothing to lock with, so it says to
     * set one rather than ask. Turning it off gives the grant back.
     */
    @VisibleForTesting
    internal fun onKioskLockChanged(enabled: Boolean) {
        val press = ++kioskLockPresses
        if (!enabled) {
            viewModel.setKioskLock(false)
            syncKioskLockGrant()
            return
        }
        lifecycleScope.launch(ioDispatcher) {
            kioskGrantChanges.withLock {
                val hasScreenLock = kioskLock.hasScreenLock()
                val granted = hasScreenLock && kioskLock.isGranted()
                withContext(Dispatchers.Main) {
                    when {
                        press != kioskLockPresses || !viewModel.uiState.value.isKioskMode -> Unit
                        !hasScreenLock -> {
                            LauncherDebugLog.event("kiosk lock: no screen lock set, not asking")
                            Toast.makeText(this@MainActivity, R.string.kiosk_lock_needs_screen_lock, Toast.LENGTH_LONG).show()
                        }
                        granted -> viewModel.setKioskLock(true)
                        else -> try {
                            askingForKioskLock = true
                            requestKioskLockLauncher.launch(kioskLock.grantIntent())
                        } catch (e: ActivityNotFoundException) {
                            // A device whose settings don't offer device admins.
                            askingForKioskLock = false
                            LauncherDebugLog.failure(e, "kiosk lock: no grant screen")
                        }
                    }
                }
            }
        }
    }

    /**
     * Brings the lock grant in line with the switches as they are when this
     * runs, not as they were when asked: a quick off and on then never removes
     * the grant after the on has found it there. One at a time, process-wide,
     * so no two can interleave.
     * - With kiosk mode or its lock off, gives the grant back. Run at each
     *   start and resume too, which gives back a grant whose removal never ran
     *   (the activity destroyed, or the process killed, between switching off
     *   and the removal), or one added in Android's own settings.
     * - With the lock on but the grant or the screen lock gone, removed in
     *   Android's settings, turns the switch off, so it never reads on while
     *   nothing locks.
     * Left alone while Android's grant screen is up; its answer runs this again.
     */
    private fun syncKioskLockGrant(): Job =
        lifecycleScope.launch(ioDispatcher) {
            kioskGrantChanges.withLock {
                if (askingForKioskLock) return@withLock
                val state = viewModel.uiState.value
                var wanted = state.isKioskMode && state.isKioskLock
                if (wanted && !(kioskLock.isGranted() && kioskLock.hasScreenLock())) {
                    LauncherDebugLog.event("kiosk lock: grant or screen lock gone, turning the lock off")
                    withContext(Dispatchers.Main) { viewModel.setKioskLock(false) }
                    wanted = false
                }
                // Waits for Android to finish removing it, so the next sync sees it gone.
                if (!wanted) kioskLock.release()
            }
        }

    private fun observeThemeModePreference() {
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.themeMode }
                .distinctUntilChanged()
                .collect(::applyEdgeToEdgeForThemeMode)
        }
    }

    private fun observeWallpaperShownPreference() {
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.isWallpaperShown }
                .distinctUntilChanged()
                .collect { wallpaperShown ->
                    // Skip the StateFlow's initial replay: `onCreate` already
                    // applied this value and recorded it, so only a genuine
                    // runtime toggle reaches the restart below.
                    if (wallpaperShown == appliedWallpaperShown) return@collect
                    // The setting changed while the activity is running.
                    // Flipping `FLAG_SHOW_WALLPAPER` and the surface format
                    // (opaque <-> translucent) needs a window rebuilt from
                    // scratch, and `recreate()` is not enough: on-device, the
                    // window that comes back from an in-place relaunch still
                    // composites as opaque, so Home's transparent wallpaper
                    // slot keeps showing whatever was drawn before (the
                    // "Settings still visible under Home after enabling Show
                    // wallpaper" smear survived the recreate() approach). Only
                    // a genuinely fresh activity start — the same path as a
                    // cold launch, which is verified clean — reliably builds
                    // the window with the new format from its first frame. The
                    // toggle is a rare, deliberate action, so the one-off
                    // restart (and the state reload it implies) is acceptable.
                    appliedWallpaperShown = wallpaperShown
                    restartForWallpaperWindowMode()
                }
        }
    }

    /**
     * Tears this instance down and starts a fresh one, carrying
     * [EXTRA_REOPEN_SETTINGS] so the replacement reopens Settings where the
     * user flipped the switch. Used instead of [recreate] for "Show wallpaper"
     * toggles: an in-place relaunch reuses activity/window state, and on-device
     * the rebuilt window kept compositing as opaque — leaving the previous
     * screen's pixels stranded in Home's transparent wallpaper slot — while a
     * true fresh start builds the window through the same path as a cold
     * launch, which shows the wallpaper correctly. The transition is animated
     * away so the swap reads as an in-place refresh, matching what recreate()
     * looked like.
     */
    /**
     * Visible for tests: the trim exclusion this sets is only observable by driving
     * the real restart and then the real onStop.
     */
    internal fun restartForWallpaperWindowMode() {
        // Tells onStop this teardown is a hand-off, not a departure. The icon
        // cache is process-wide and the process survives, so the replacement
        // instance inherits every warmed bitmap -- unless the trim runs first.
        restartingForWallpaperWindowMode = true
        val restart = Intent(this, MainActivity::class.java)
            .putExtra(EXTRA_REOPEN_SETTINGS, true)
            // Land back where the user was on the page, not at its top.
            .putExtra(EXTRA_SETTINGS_SCROLL, viewModel.settingsPlace.scroll)
            .putExtra(EXTRA_SETTINGS_QUERY, viewModel.settingsPlace.query)
            // Hardening for the singleTask launch mode: intent delivery already
            // skips a finishing instance (finish() below runs before
            // startActivity, and only non-finishing activities are eligible for
            // onNewIntent reuse), but CLEAR_TASK makes the fresh-root guarantee
            // explicit — the home task is cleared down to a brand-new root
            // instance instead of relying on that exclusion, so the restart can
            // never be routed to this dying instance.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        finish()
        startActivity(restart, ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle())
        LauncherDebugLog.event("restartForWallpaperWindowMode")
    }

    /**
     * Puts the window's wallpaper machinery entirely under the persisted `Show
     * wallpaper` preference: with it on, request `FLAG_SHOW_WALLPAPER` (so the
     * system composites the live wallpaper behind the window — the only path
     * that works on API 34+, since `WallpaperManager.getDrawable()` needs
     * permissions a launcher can't hold) and a translucent surface format; with
     * it off, clear the flag and go back to an opaque surface.
     *
     * Gating *everything* on the setting — not just the window background flip
     * Home already does — is what keeps the default launcher clean: with the
     * setting off there is no wallpaper flag, so nothing composites a wallpaper
     * behind the window and nothing forwards the window's touch events to a live
     * wallpaper, and the opaque surface lets the activity behind the launcher
     * stay occluded and stopped (no extra background compositing on the launch
     * path).
     *
     * The translucent format is required whenever the wallpaper can show:
     * revealing it means Home punches its own window background transparent, and
     * HWUI only clears the surface to transparent every frame when the surface
     * is translucent-format. An opaque-format surface skips that clear over the
     * punched-through regions and leaves stale pixels behind (a typed query
     * drawn over its own placeholder, a dock frozen at its previous card
     * opacity, the pull chevron ghosted into an app cell).
     *
     * Keyed on the setting rather than the live wallpaper-visible state so the
     * flag/format flip only on the rare, deliberate toggle — never on a Home
     * entry/exit or a carousel swipe (which is what left the earlier "Home
     * didn't repaint after Settings" smear when the flag was toggled per
     * navigation against an opaque surface). Home still flips only its *window
     * background* transparent/opaque as the wallpaper becomes visible/hidden.
     *
     * Applied only from `onCreate`, before `setContent`, so the window is built
     * with the correct flag/format from its first frame. A runtime toggle does
     * NOT patch the live window — patching a live surface between opaque and
     * translucent left stale pixels stranded in Home's wallpaper slot (Settings
     * still showing under Home after enabling the setting from Settings), and
     * `recreate()` was not enough either: on-device the relaunched window still
     * composited as opaque, so the smear survived. Instead
     * `observeWallpaperShownPreference` finishes the activity and starts a
     * fresh instance on a genuine change (`restartForWallpaperWindowMode`), so
     * this runs against a window built through the same path as a cold launch —
     * the one path verified to composite the wallpaper correctly.
     */
    private fun applyWallpaperWindowMode(wallpaperShown: Boolean) {
        if (wallpaperShown) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            window.setFormat(PixelFormat.TRANSLUCENT)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            window.setFormat(PixelFormat.OPAQUE)
        }
        LauncherDebugLog.event("applyWallpaperWindowMode wallpaperShown=%s", wallpaperShown)
    }

    /**
     * Reports a fixed, centered wallpaper offset for this window. The system
     * pans a wallpaper crop that is larger than the display by the offsets the
     * wallpaper-target window reports, and a window that never reports any is
     * defaulted to the wallpaper's left edge (right edge in RTL) — not its
     * center — so a wallpaper the user centered in the system picker rendered
     * shifted sideways behind Home. The launcher never scrolls the wallpaper
     * with the carousel, so a single centered report per window attach keeps
     * it exactly where the picker previewed it (the zero step sizes tell live
     * wallpapers there are no pages to parallax between). Skipped when the
     * window was built without `FLAG_SHOW_WALLPAPER`: nothing composites a
     * wallpaper there, and the "Show wallpaper" restart builds a fresh window
     * whose own attach reports the offsets. `setWallpaperOffsets` is a window
     * manager Binder call and the attach runs just before the first frame, so
     * the IPC hops onto [ioDispatcher] to stay off the cold-start main thread.
     */
    @VisibleForTesting
    internal fun reportCenteredWallpaperOffsets(windowToken: IBinder) {
        if (!appliedWallpaperShown) return
        lifecycleScope.launch(ioDispatcher) {
            val wallpaperManager = WallpaperManager.getInstance(this@MainActivity)
            wallpaperManager.setWallpaperOffsetSteps(0f, 0f)
            wallpaperManager.setWallpaperOffsets(windowToken, 0.5f, 0.5f)
            LauncherDebugLog.event("reportCenteredWallpaperOffsets")
        }
    }

    /**
     * (Re-)applies `enableEdgeToEdge` with explicit `SystemBarStyle`s derived
     * from [mode], so the status / navigation bar icon contrast tracks the
     * launcher-selected theme rather than only the device's night-mode flag.
     * Without this the activity's bar styling is decided once in `onCreate` by
     * `enableEdgeToEdge`'s default detector (which reads
     * `Configuration.UI_MODE_NIGHT_MASK`); switching `Theme` to `Light` or
     * `Dark` at runtime would otherwise leave bar icons mismatched against the
     * new surface colors until the activity is recreated.
     */
    private fun applyEdgeToEdgeForThemeMode(mode: ThemeMode) {
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (mode) {
            ThemeMode.System -> systemDark
            ThemeMode.Light -> false
            ThemeMode.Dark -> true
        }
        // Mirror the resolved plate/glyph palette into the icon loader so
        // monochrome themed plates follow the launcher's effective theme AND
        // the current dynamic system colors. This is also the path that
        // re-seeds after a configuration change recreates the activity — a
        // system night-mode flip while `Theme` is `System`, and a wallpaper /
        // dynamic-color change, which recreates with the SAME resolved isDark
        // but new accent colors (the loader compares the resolved pair, so it
        // evicts stale monochrome tiles in exactly that case). The ViewModel
        // survives recreation, so its init-time seed alone would go stale.
        AppIconLoader.setThemedIconPalette(this, isDark)
        val style = if (isDark) {
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        LauncherDebugLog.event("applyEdgeToEdgeForThemeMode mode=%s isDark=%s", mode, isDark)
    }

    // SOFT_INPUT_ADJUST_RESIZE is deprecated in favor of a WindowInsets/IME
    // migration, but that reworks the keyboard-reservation state machine and
    // can't be device-verified here, so it stays suppressed for now. The
    // STATE_ALWAYS_* flags it's combined with are not deprecated.
    @Suppress("DEPRECATION")
    private fun applyKeyboardAutoShownPreference(autoShown: Boolean) {
        // Keep the window resize/show contract aligned with the Home keyboard
        // preference while Compose controls which field owns focus. When the
        // user opts out of Home auto-show, stateAlwaysHidden prevents retained
        // search focus from resurrecting the keyboard on launcher resume. Plain
        // stateHidden only applies on forward navigation.
        val mode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            if (autoShown) {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            }
        window.setSoftInputMode(mode)
        LauncherDebugLog.event("applyKeyboardAutoShownPreference autoShown=%s mode=0x%s", autoShown, mode.toString(16))
    }

    /**
     * A work profile coming back (unpaused, or unlocked after boot) is what
     * lets the misbound sweep judge a work widget whose binding resolved to
     * nothing while the profile was away — the ViewModel's managed-profile
     * receiver bumps the refresh token on exactly those events, so a sweep is
     * requested on each bump (the initial value is not an event). The host
     * also starts watching for dead taps on the rebuilt work widgets (see
     * [WorkWidgetTapCheck]).
     */
    private fun observeWorkProfileAvailability() {
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.workProfileWidgetRefreshToken }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    appWidgetHost.onWorkProfileAvailable()
                    reconcileMisboundWidgets()
                }
        }
    }

    /**
     * Re-runs widget reconciliation when [WidgetRestoredReceiver] rewrites
     * [WidgetStore] while this process is already alive, so `strandedWidgetIds`
     * and the misbound sweep reflect the newly remapped IDs immediately.
     */
    private fun observeWidgetRestore() {
        lifecycleScope.launch {
            viewModel.uiState
                .map { it.widgetRestoreToken }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    reconcileOrphanedWidgets(force = true)
                }
        }
    }

    private fun observeHomeReady() {
        lifecycleScope.launch {
            viewModel.uiState.map { it.isHomeReady }.first { ready -> ready }
            deferStartListening = false
            // If we're already started, we previously skipped startListening in
            // onStart — kick it off now. If we're not started, the next onStart
            // will pick it up.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                LauncherDebugLog.event("home ready: starting deferred AppWidgetHost listener")
                startListeningSafely()
            } else {
                LauncherDebugLog.event(
                    "home ready before STARTED; AppWidgetHost listener will start on next onStart",
                )
            }
            reconcileOrphanedWidgets()
        }
    }

    // True once the one-shot orphaned-widget sweep has run this process, so it
    // can't repeat if home-ready re-emits.
    private var hasReconciledWidgets = false

    /**
     * Startup sweep (and post-restore re-sweep when [force] is true) of widget
     * IDs the host has allocated vs. what the launcher tracks.
     *
     * Runs off the main thread (the host ID query and deletes are Binder IPCs)
     * and after home-ready so it never competes with the cold-start app load.
     *
     * Deliberately one-directional: it never prunes an ID the launcher tracks
     * but the host hasn't allocated, publishing those IDs via
     * `setStrandedWidgetIds` so they render as re-bindable restore
     * placeholders. And while any tracked ID is stranded (the exact state when
     * the launcher starts after a backup restore before
     * `ACTION_APPWIDGET_HOST_RESTORED` arrives), orphan deletion is deferred
     * (see [reconcileHostWidgets]) so platform-restored widget IDs are never
     * deleted out from under a pending restore broadcast.
     */
    private fun reconcileOrphanedWidgets(force: Boolean = false) {
        if ((!force && hasReconciledWidgets) || !::appWidgetHost.isInitialized) return
        hasReconciledWidgets = true
        lifecycleScope.launch(ioDispatcher) {
            val allocatedIds = runCatching { appWidgetHost.appWidgetIds }.getOrElse { exception ->
                LauncherDebugLog.failure(exception, "widget reconciliation: failed to read allocated ids")
                // Nothing to publish, but the misbound sweep waits on this
                // sweep having had its say — let it through, and ask for its
                // first run just as the success path does.
                withContext(Dispatchers.Main) {
                    reconcileMisboundWidgets()
                    openMisboundSweepGate()
                }
                return@launch
            }
            val knownWidgetIds = viewModel.uiState.value.widgetIds
            val reconciliation = reconcileHostWidgets(
                allocatedIds = allocatedIds,
                knownWidgetIds = knownWidgetIds,
                pendingWidgetId = widgetAddFlow.pendingWidgetId,
                // An add that allocated its ID but hasn't finished the bind IPC
                // is tracked here, not yet in pendingWidgetId — spare it too.
                bindingWidgetId = bindingWidgetId,
            )
            val orphans = reconciliation.orphansToDelete
            val stranded = reconciliation.strandedIds
            if (orphans.isNotEmpty()) {
                LauncherDebugLog.event("widget reconciliation deleting %s orphaned ids=%s", orphans.size, orphans)
                orphans.forEach { id ->
                    // The host-binding delete is a Binder IPC — keep it off the
                    // main thread.
                    runCatching { appWidgetHost.deleteAppWidgetId(id) }
                        .onFailure { exception ->
                            LauncherDebugLog.failure(
                                exception,
                                "widget reconciliation: failed to delete orphaned id=%s",
                                id,
                            )
                        }
                }
            } else if (stranded.isNotEmpty()) {
                val deferredOrphans = orphanedAllocatedWidgetIds(
                    allocatedIds = allocatedIds,
                    knownWidgetIds = knownWidgetIds,
                    pendingWidgetId = widgetAddFlow.pendingWidgetId,
                    bindingWidgetId = bindingWidgetId,
                )
                if (deferredOrphans.isNotEmpty()) {
                    LauncherDebugLog.event(
                        "widget reconciliation deferring %s orphan delete(s) while %s widget(s) are stranded",
                        deferredOrphans.size,
                        stranded.size,
                    )
                }
            }
            // forgetWidgetSize and the stranded publish touch main-thread-confined
            // state (the host's cachedSizes map that HostedWidgetCard's size-hint
            // path reads/writes every layout pass and which carries no lock, and
            // the ViewModel's state), so hop back to the main thread.
            withContext(Dispatchers.Main) {
                orphans.forEach { id -> appWidgetHost.forgetWidgetSize(id) }
                viewModel.setStrandedWidgetIds(stranded)
                // Request first, then open: the request queues behind the
                // closed gate and opening it starts exactly one run, however
                // many requests (this one, onStart's) queued meanwhile.
                reconcileMisboundWidgets()
                openMisboundSweepGate()
            }
        }
    }

    // Serializes misbound sweeps behind the startup sweep and behind each
    // other, keeping any request that arrives meanwhile for the next run.
    private val misboundSweepGate = CoalescingSweepGate()

    private fun openMisboundSweepGate() {
        if (misboundSweepGate.open()) runMisboundSweep()
    }

    /**
     * The one binding the launcher does release on its own: a restored widget
     * the platform re-bound into the wrong profile — a work-profile widget that
     * came back as the personal copy of its provider (see
     * [misboundRestoredWidgetIds]). The remembered record is the only evidence,
     * and the user's widget is the work one, so the wrong binding is dropped
     * and the ID joins the stranded set to render as the re-bindable
     * placeholder — the same state a restore that brought no binding at all
     * would have left it in.
     *
     * Runs after the startup sweep, and again whenever the host reports its
     * providers changed: a provider still reinstalling at startup resolves to
     * nothing and can only be judged once it is back — and the unavailable
     * card would by then have resolved and shown the wrong widget. Every call
     * is a Binder IPC per tracked widget, so it runs off the main thread; only
     * an ID whose binding was actually released is stranded (a failed delete
     * leaves the widget as it is, logged, for the next run). Only a record
     * that says outright which kind of profile the widget lived in — work,
     * personal, or some other profile such as a private space — can convict
     * a binding, and only across the personal line (see
     * `WidgetProfileKind.conflictsWith`): a record written before the kind existed carries a serial from
     * whichever device wrote it, which can't be told from this device's own
     * after a cross-device restore, so it is never released on inference —
     * removing and re-adding such a widget writes a record with the flag.
     *
     * Requests are coalesced through [misboundSweepGate]: one runs at a time,
     * only after the startup sweep has published, and one that arrives
     * meanwhile runs next rather than being dropped.
     */
    private fun reconcileMisboundWidgets() {
        if (!::appWidgetHost.isInitialized) return
        if (misboundSweepGate.request()) runMisboundSweep()
    }

    private fun runMisboundSweep() {
        lifecycleScope.launch(ioDispatcher) {
            try {
                val state = viewModel.uiState.value
                val personalUser = Process.myUserHandle()
                val launcherApps = getSystemService<LauncherApps>()
                val userManager = getSystemService<UserManager>()
                val candidates = state.widgetIds.filter { id ->
                    id != AppWidgetManager.INVALID_APPWIDGET_ID &&
                        id != widgetAddFlow.pendingWidgetId &&
                        id != bindingWidgetId
                }
                val restoreRenumberingPending = try {
                    isRestoreRenumberingPending(
                        allocatedIds = appWidgetHost.appWidgetIds,
                        knownWidgetIds = state.widgetIds,
                        pendingWidgetId = widgetAddFlow.pendingWidgetId,
                        bindingWidgetId = bindingWidgetId,
                    )
                } catch (exception: RuntimeException) {
                    // Can't tell, so release nothing this run.
                    LauncherDebugLog.failure(exception, "misbound sweep: failed to read allocated ids")
                    true
                }
                if (restoreRenumberingPending) {
                    LauncherDebugLog.event("misbound sweep releasing nothing until restored widget ids are renumbered")
                }
                // Explicit kind only — null for a legacy record, which is then
                // skipped (see the KDocs).
                val recordProfileKind: (Int) -> WidgetProfileKind? = { id -> viewModel.widgetProviderRecord(id)?.profileKind }
                // Snapshot each candidate's AppWidgetProviderInfo once so both
                // profile-kind comparison and legacy-record backfill see the
                // same binding without repeating the Binder IPC.
                val boundInfos = HashMap<Int, AppWidgetProviderInfo?>(candidates.size)
                val boundProfileKind: (Int) -> WidgetProfileKind? = { id ->
                    val info = try {
                        appWidgetManager.getAppWidgetInfo(id)
                    } catch (exception: RuntimeException) {
                        // A Binder or profile transition mid-query; unknown for
                        // this run, re-checked on the next.
                        LauncherDebugLog.failure(exception, "misbound sweep: getAppWidgetInfo failed id=%s", id)
                        null
                    }
                    boundInfos[id] = info
                    info?.profile?.let { profile -> launcherApps.widgetProfileKind(profile, personalUser) }
                }
                // The non-destructive half (restoreOfferChanges) offers a
                // personal or work record whose binding resolves to nothing
                // restore while its provider is installed in an available
                // matching profile, and withdraws the offer once the binding
                // resolves. Personal providers are always unlocked; work
                // providers count only while *every* managed profile is
                // unlocked and unpaused. Both sets are queried lazily, once
                // per sweep, only when an unresolved widget of that kind exists.
                val personalProviders: Set<ComponentName> by lazy(LazyThreadSafetyMode.NONE) {
                    try {
                        appWidgetManager.getInstalledProvidersForProfile(personalUser)
                            .map { info -> info.provider }
                            .toHashSet()
                    } catch (exception: RuntimeException) {
                        LauncherDebugLog.failure(exception, "misbound sweep: personal providers unavailable")
                        emptySet()
                    }
                }
                val workProviders: Set<ComponentName> by lazy(LazyThreadSafetyMode.NONE) {
                    val profiles = try {
                        launcherApps?.profiles.orEmpty()
                    } catch (exception: RuntimeException) {
                        LauncherDebugLog.failure(exception, "misbound sweep: profiles unavailable")
                        emptyList()
                    }.filter { profile -> profile != personalUser && launcherApps.isManagedProfile(profile) == true }
                    val allAvailable = profiles.all { profile ->
                        try {
                            userManager != null && userManager.isUserUnlocked(profile) && !userManager.isQuietModeEnabled(profile)
                        } catch (exception: RuntimeException) {
                            LauncherDebugLog.failure(exception, "misbound sweep: profile state unavailable for profile=%s", profile.hashCode())
                            false
                        }
                    }
                    if (!allAvailable) return@lazy emptySet()
                    profiles
                        .flatMap { profile ->
                            try {
                                appWidgetManager.getInstalledProvidersForProfile(profile).map { info -> info.provider }
                            } catch (exception: RuntimeException) {
                                LauncherDebugLog.failure(exception, "misbound sweep: providers unavailable for profile=%s", profile.hashCode())
                                emptyList()
                            }
                        }
                        .toHashSet()
                }
                // Both halves judge one snapshot of each binding (see
                // sweepDecisions): the destructive one — a binding that
                // resolves in the wrong profile is certain, and released — and
                // the offers.
                val decisions = sweepDecisions(
                    candidates = candidates,
                    strandedWidgetIds = state.strandedWidgetIds,
                    recordProfileKind = recordProfileKind,
                    boundProfileKind = boundProfileKind,
                    workProviderHasReturned = { id ->
                        viewModel.widgetProviderRecord(id)?.component?.let { component -> component in workProviders } ?: false
                    },
                    personalProviderHasReturned = { id ->
                        viewModel.widgetProviderRecord(id)?.component?.let { component -> component in personalProviders } ?: false
                    },
                    restoreRenumberingPending = restoreRenumberingPending,
                )
                val released = decisions.release.filterTo(mutableSetOf()) { id ->
                    runCatching { appWidgetHost.deleteAppWidgetId(id) }
                        .onFailure { exception ->
                            LauncherDebugLog.failure(exception, "misbound sweep: failed to release id=%s", id)
                        }
                        .isSuccess
                }
                // Backfill missing or same-device legacy (profileKind == null)
                // provider records on live, non-misbound widgets so future
                // backup restores have complete provider and profile-kind data.
                val remainingStranded = (state.strandedWidgetIds + released + decisions.offer) - decisions.reclaim.toSet()
                val backfills = mutableListOf<Pair<Int, WidgetProviderRecord>>()
                // Not while renumbering is pending: the binding may be another widget's.
                for (id in if (restoreRenumberingPending) emptyList() else candidates) {
                    if (id in decisions.release || id in remainingStranded) continue
                    val info = boundInfos[id] ?: continue
                    val existing = viewModel.widgetProviderRecord(id)
                    if (existing != null && existing.profileKind != null) continue
                    val profile = info.profile ?: personalUser
                    val serial = try {
                        userManager?.getSerialNumberForUser(profile) ?: 0L
                    } catch (exception: RuntimeException) {
                        LauncherDebugLog.failure(exception, "misbound sweep: serial unavailable for profile=%s", profile.hashCode())
                        continue
                    }
                    val kind = launcherApps.widgetProfileKind(profile, personalUser)
                    if (existing != null && (kind == null || existing.component != info.provider || existing.profileSerial != serial)) {
                        continue
                    }
                    val label = info.loadLabel(packageManager)?.takeIf { it.isNotBlank() } ?: info.provider.packageName
                    backfills += id to WidgetProviderRecord(info.provider, serial, label, profileKind = kind)
                }
                if (decisions.release.isNotEmpty()) {
                    LauncherDebugLog.event("misbound sweep released %s of %s ids=%s", released.size, decisions.release.size, decisions.release)
                }
                if (decisions.offer.isNotEmpty()) {
                    LauncherDebugLog.event("misbound sweep offering restore ids=%s", decisions.offer)
                }
                if (decisions.reclaim.isNotEmpty()) {
                    LauncherDebugLog.event("misbound sweep reclaiming ids=%s", decisions.reclaim)
                }
                if (released.isEmpty() && decisions.offer.isEmpty() && decisions.reclaim.isEmpty() && backfills.isEmpty()) return@launch
                withContext(Dispatchers.Main) {
                    released.forEach { id -> appWidgetHost.forgetWidgetSize(id) }
                    viewModel.addStrandedWidgetIds(released + decisions.offer)
                    viewModel.removeStrandedWidgetIds(decisions.reclaim.toSet())
                    backfills.forEach { (id, record) -> viewModel.backfillWidgetProvider(id, record) }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (misboundSweepGate.finish()) runMisboundSweep()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        LauncherDebugLog.event("MainActivity.onSaveInstanceState beforeSuper outState=%s", outState.debugSummary())
        // Carry the in-flight add ID across recreation; see KEY_PENDING_WIDGET_ID.
        outState.putInt(KEY_PENDING_WIDGET_ID, widgetAddFlow.pendingWidgetId)
        outState.putInt(KEY_RESTORE_TARGET_WIDGET_ID, restoreTargetWidgetId)
        outState.putBoolean(KEY_PENDING_WIDGET_FOR_HOME, viewModel.isPendingWidgetForHome)
        outState.putInt(KEY_PENDING_WIDGET_SPAN, viewModel.pendingWidgetDefaultSpan ?: 0)
        outState.putBoolean(KEY_ASKING_FOR_KIOSK_LOCK, askingForKioskLock)
        // A switch waiting on a grant in Android's settings, which can outlast
        // this activity (a rotation, or the process reclaimed meanwhile).
        permissionAsker.waitingState?.let { (permission, switch) ->
            outState.putString(KEY_PERMISSION_WAITING, permission)
            outState.putString(KEY_PERMISSION_WAITING_SWITCH, switch)
        }
        super.onSaveInstanceState(outState)
        LauncherDebugLog.event("MainActivity.onSaveInstanceState afterSuper outState=%s", outState.debugSummary())
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        LauncherDebugLog.event(
            "MainActivity.onRestoreInstanceState beforeSuper savedInstanceState=%s",
            savedInstanceState.debugSummary(),
        )
        super.onRestoreInstanceState(savedInstanceState)
        LauncherDebugLog.event(
            "MainActivity.onRestoreInstanceState afterSuper savedInstanceState=%s",
            savedInstanceState.debugSummary(),
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        LauncherDebugLog.event("MainActivity.onAttachedToWindow window=%s", window.debugSummary())
        window.decorView.windowToken?.let(::reportCenteredWallpaperOffsets)
    }

    override fun onDetachedFromWindow() {
        LauncherDebugLog.event("MainActivity.onDetachedFromWindow window=%s", window.debugSummary())
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        LauncherDebugLog.event(
            "MainActivity.onWindowFocusChanged hasFocus=%s window=%s",
            hasFocus,
            window.debugSummary(),
        )
        if (hasFocus && ::viewModel.isInitialized) {
            if (hasSeenInitialWindowFocus) {
                viewModel.requestShowKeyboardOnHomeResume()
            } else {
                hasSeenInitialWindowFocus = true
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        LauncherDebugLog.event(
            "MainActivity.onConfigurationChanged orientation=%s keyboard=%s keyboardHidden=%s uiMode=0x%s screenLayout=0x%s",
            newConfig.orientation,
            newConfig.keyboard,
            newConfig.keyboardHidden,
            newConfig.uiMode.toString(16),
            newConfig.screenLayout.toString(16),
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        LauncherDebugLog.event(
            "MainActivity.onTrimMemory level=%s description=%s",
            level,
            level.trimMemoryDescription(),
        )
        // Only trim on background memory-pressure levels above UI_HIDDEN.
        // Foreground levels (RUNNING_MODERATE and friends) arrive while the
        // launcher is on screen; TRIM_MEMORY_UI_HIDDEN arrives right before
        // onStop on every departure, where onStop already runs
        // persistIconSnapshot() followed by trimIconCacheToPriority() (and
        // skips trimming across activity recreations). Trimming here at
        // UI_HIDDEN ran the 500-app priority scan twice per departure and
        // trimmed before the snapshot.
        if (level > ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && ::viewModel.isInitialized) {
            viewModel.trimIconCacheToPriority()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        LauncherDebugLog.warning("MainActivity.onLowMemory")
    }

    override fun onUserLeaveHint() {
        LauncherDebugLog.activityCallback(this, "MainActivity.onUserLeaveHint")
        super.onUserLeaveHint()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // `keyCode` is withheld from the mirror here as well as inside the
        // summary: this argument is an Int, so the type rule would carry it
        // and the redaction in `debugSummary()` would be defeated by the
        // duplicate. On a type-to-search launcher a run of key codes is the
        // user's query.
        LauncherDebugLog.event(
            "MainActivity.onKeyDown keyCode=%s event=%s",
            sensitive(keyCode),
            event.debugSummary(),
        )
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // `keyCode` is withheld from the mirror here as well as inside the
        // summary: this argument is an Int, so the type rule would carry it
        // and the redaction in `debugSummary()` would be defeated by the
        // duplicate. On a type-to-search launcher a run of key codes is the
        // user's query.
        LauncherDebugLog.event(
            "MainActivity.onKeyUp keyCode=%s event=%s",
            sensitive(keyCode),
            event.debugSummary(),
        )
        return super.onKeyUp(keyCode, event)
    }

    // The widget configure activity is launched host-mediated
    // (AppWidgetHost.startAppWidgetConfigureActivityForResult), which only
    // reports back through the classic onActivityResult path — the
    // ActivityResultRegistry never sees the request.
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CONFIGURE_WIDGET_REQUEST_CODE) {
            val resultWidgetId = data?.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID,
            )
            LauncherDebugLog.event(
                "configureWidget resultCode=%s resultWidgetId=%s pendingWidgetId=%s",
                resultCode,
                resultWidgetId,
                widgetAddFlow.pendingWidgetId,
            )
            widgetAddFlow.onConfigureResult(resultCode == RESULT_OK, resultWidgetId)
        }
    }

    private fun bindWidget(provider: WidgetProvider) {
        startWidgetBind(provider.componentName, provider.profile, targetCellWidth = provider.targetCellWidth)
    }

    /**
     * Re-binds a stranded restore placeholder ([widgetId]) to the provider it
     * was remembered with, swapping the fresh ID into its slot on success (see
     * the [widgetAddFlow] `addWidget` callback and [LauncherViewModel.replaceWidget]).
     * The target profile comes from [resolveRestoreProfile]: the personal user
     * for a personal record, and for a work record whichever profile now has
     * the provider — a cross-device restore recreates the work profile with a
     * new serial, and only at the end of setup, so the record's serial is a
     * preference rather than a lookup key. Best effort: a missing record, or a
     * work record with no work profile to bind into yet, surfaces a toast and
     * leaves the placeholder in place for a later tap.
     */
    private fun onRestoreWidget(widgetId: Int) {
        val record = viewModel.widgetProviderRecord(widgetId)
        if (record == null) {
            LauncherDebugLog.warning("onRestoreWidget: no provider record for id=%s", widgetId)
            return
        }
        lifecycleScope.launch {
            // Profile enumeration, serial lookups and the per-profile provider
            // list are all Binder IPCs — resolve off the main thread.
            val (profile, isWork) = withContext(ioDispatcher) {
                val personalUser = Process.myUserHandle()
                val userManager = getSystemService<UserManager>()
                val profiles = try {
                    getSystemService<LauncherApps>()?.profiles?.takeIf { it.isNotEmpty() }
                } catch (exception: RuntimeException) {
                    // LauncherApps can reject the call mid profile transition
                    // (same guard as loadInstalledApps); with no profile list a
                    // work record resolves to nothing and the toast says so.
                    LauncherDebugLog.failure(exception, "onRestoreWidget: profiles unavailable id=%s", widgetId)
                    null
                } ?: listOf(personalUser)
                val serialOf: (UserHandle) -> Long? = { profile ->
                    try {
                        userManager?.getSerialNumberForUser(profile)
                    } catch (exception: RuntimeException) {
                        // A profile removed between enumeration and lookup;
                        // unknown serial, so it can't be a serial match.
                        LauncherDebugLog.failure(exception, "onRestoreWidget: serial unavailable for profile=%s", profile.hashCode())
                        null
                    }
                }
                val isWork = record.profileKind == WidgetProfileKind.WORK || record.profileKind == WidgetProfileKind.NON_PERSONAL
                val profile = resolveRestoreProfile(
                    record = record,
                    personalUser = personalUser,
                    profiles = profiles,
                    serialOf = serialOf,
                    profileKindOf = { profile -> getSystemService<LauncherApps>().widgetProfileKind(profile, personalUser) },
                    hasProvider = { profile ->
                        runCatching {
                            appWidgetManager.getInstalledProvidersForProfile(profile)
                                .any { info -> info.provider == record.component }
                        }.getOrElse { exception ->
                            // A profile mid-removal can drop out of the caller's
                            // profile group between the enumeration and this
                            // call; treat it as having nothing to offer.
                            LauncherDebugLog.failure(exception, "onRestoreWidget: providers unavailable for profile=%s", profile.hashCode())
                            false
                        }
                    },
                )
                profile to isWork
            }
            if (profile == null) {
                LauncherDebugLog.warning(
                    "onRestoreWidget: no profile for id=%s work=%s serial=%s",
                    widgetId,
                    isWork,
                    record.profileSerial,
                )
                val message = if (isWork) {
                    R.string.widgets_restore_work_profile_unavailable
                } else {
                    R.string.widgets_picker_unavailable
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                return@launch
            }
            LauncherDebugLog.event(
                "onRestoreWidget id=%s component=%s work=%s",
                widgetId,
                record.component.flattenToShortString(),
                isWork,
            )
            startWidgetBind(record.component, profile, restoreTargetId = widgetId)
        }
    }

    /**
     * Allocates a host widget ID that doesn't collide with one the launcher
     * already tracks. Restore keeps stranded placeholder IDs in the store even
     * though the host has freed them, so `allocateAppWidgetId` can hand back one
     * of those IDs — and adding a widget under an ID already in the store is a
     * no-op ([WidgetStore.add]) / mis-slot ([WidgetStore.replaceId]). Re-rolls
     * past any collision, releasing the discarded IDs. Runs on [ioDispatcher]
     * (host IPCs); reads the tracked set from the ViewModel's state snapshot.
     * `allocateAppWidgetId` returns a distinct fresh ID each call, so at most
     * `tracked.size` of them can collide before one is untracked — the loop is
     * bounded by that, not an arbitrary constant, so even a restore with a long
     * run of stranded IDs (say 1..N) can't exhaust the retries and leak a
     * collision. (A contract-violating host that repeats IDs would still exit
     * after `tracked.size` tries; that's logged rather than looping forever.)
     */
    private fun allocateFreshWidgetId(): Int {
        val tracked = viewModel.uiState.value.widgetIds.toHashSet()
        val discarded = mutableListOf<Int>()
        var id = appWidgetHost.allocateAppWidgetId()
        while (id in tracked && discarded.size < tracked.size) {
            discarded += id
            id = appWidgetHost.allocateAppWidgetId()
        }
        if (discarded.isNotEmpty()) {
            LauncherDebugLog.event("allocateFreshWidgetId re-rolled past %s tracked ids=%s", discarded.size, discarded)
            discarded.forEach { discardedId -> runCatching { appWidgetHost.deleteAppWidgetId(discardedId) } }
        }
        if (id in tracked) {
            LauncherDebugLog.warning("allocateFreshWidgetId exhausted retries, id=%s still tracked", id)
        }
        return id
    }

    private fun startWidgetBind(
        component: ComponentName,
        profile: UserHandle,
        restoreTargetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID,
        // The picked provider's target width in cells, for a fresh add's
        // starting width (see LauncherViewModel.rememberSelectedWidgetWidth).
        targetCellWidth: Int = 0,
    ) {
        // One add at a time: WidgetAddFlow tracks a single pendingWidgetId, so
        // a second Add tap while a bind/configure launch is still in flight
        // (the window before its dialog covers the picker) must be ignored.
        // The allocate/bind IPCs below run off the main thread, so between the
        // tap and the ID allocation `isAddInFlight` is still false; the
        // synchronous `bindLaunchInFlight` latch closes that window so the
        // refused second tap doesn't allocate — and leak — a second ID.
        if (widgetAddFlow.isAddInFlight || bindLaunchInFlight) {
            LauncherDebugLog.event(
                "bindWidget ignored: add in flight pendingWidgetId=%s",
                widgetAddFlow.pendingWidgetId,
            )
            return
        }
        // Set only past the guard so a refused tap doesn't clobber an in-flight
        // restore target. INVALID for an ordinary add clears any stale target.
        restoreTargetWidgetId = restoreTargetId
        // Past the guard too, so a refused tap can't change the width of the
        // add already in flight. A restore keeps its widget's stored width.
        if (restoreTargetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            viewModel.rememberSelectedWidgetWidth(targetCellWidth)
        }
        bindLaunchInFlight = true
        // allocateAppWidgetId and bindAppWidgetIdIfAllowed are AppWidgetService
        // Binder IPCs — keep them off the main thread (same policy as
        // removeWidget / reconcileOrphanedWidgets) so a busy AppWidgetService
        // can't stall the frame on which the picker dismisses. Everything that
        // mutates WidgetAddFlow state, launches the system dialog, or shows a
        // Toast stays on the main thread, where lifecycleScope.launch resumes.
        lifecycleScope.launch {
            val appWidgetId = withContext(ioDispatcher) {
                allocateFreshWidgetId().also { id ->
                    // Guard the fresh ID against the startup orphan sweep before
                    // yielding for the bind IPC — set on the same thread as the
                    // allocation so no sweep can observe it allocated-but-
                    // unprotected across the hop back to the main thread.
                    bindingWidgetId = id
                }
            }
            LauncherDebugLog.event(
                "bindWidget provider=%s appWidgetId=%s restoreTargetId=%s",
                component.flattenToShortString(),
                appWidgetId,
                restoreTargetId,
            )
            val allowed = try {
                withContext(ioDispatcher) {
                    appWidgetManager.bindAppWidgetIdIfAllowed(appWidgetId, profile, component, null)
                }
            } catch (exception: RuntimeException) {
                // A restore tap binds a *remembered* provider, which may no
                // longer exist — its app hasn't reinstalled yet, was removed, or
                // changed the provider class. AppWidgetService throws
                // (IllegalArgumentException "unknown provider", or SecurityException)
                // rather than returning false, and this runs off the main thread
                // in lifecycleScope, so an uncaught throw crashes the launcher.
                // Release the allocated ID and reset the latches (onBindStarted
                // hasn't run yet, so no pendingWidgetId is wedged), then surface
                // the same unavailable toast as a failed picker launch.
                LauncherDebugLog.failure(
                    exception,
                    "bindWidget failed: provider %s not bindable",
                    component.flattenToShortString(),
                )
                withContext(ioDispatcher) { runCatching { appWidgetHost.deleteAppWidgetId(appWidgetId) } }
                bindingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
                bindLaunchInFlight = false
                restoreTargetWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
                Toast.makeText(this@MainActivity, R.string.widgets_picker_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            // Commit the pending ID only now — past both cancellable IPCs and
            // with no suspension point between here and the resolving call
            // below. If a configuration change or process death cancels this
            // coroutine mid-IPC, pendingWidgetId was never set (so it isn't
            // persisted into a wedged isAddInFlight) and the merely-allocated
            // ID is reclaimed by the next sweep (bindingWidgetId, being
            // transient, is gone on recreation so it no longer shields it).
            // Setting pending before the bind — as the old synchronous path
            // could — would instead leave a restored-but-unresolvable pending.
            widgetAddFlow.onBindStarted(appWidgetId)
            // pendingWidgetId now carries the sweep exclusion and the re-entrancy
            // guard, so hand both off: drop the pre-pending shield and latch.
            bindingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
            bindLaunchInFlight = false
            if (allowed) {
                LauncherDebugLog.event("bindWidget allowed appWidgetId=%s", appWidgetId)
                widgetAddFlow.onBindAllowed(appWidgetId)
                return@launch
            }

            val bindIntent: Intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, component)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, profile)
            try {
                LauncherDebugLog.event("bindWidget launching system bind intent appWidgetId=%s", appWidgetId)
                bindWidgetLauncher.launch(bindIntent)
            } catch (exception: ActivityNotFoundException) {
                LauncherDebugLog.failure(exception, "bindWidget failed: picker unavailable")
                widgetAddFlow.onBindLaunchFailed()
                Toast.makeText(this@MainActivity, R.string.widgets_picker_unavailable, Toast.LENGTH_SHORT).show()
            } catch (exception: SecurityException) {
                LauncherDebugLog.failure(exception, "bindWidget failed: security exception")
                widgetAddFlow.onBindLaunchFailed()
                Toast.makeText(this@MainActivity, R.string.widgets_picker_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun removeWidget(appWidgetId: Int) {
        LauncherDebugLog.event("removeWidget appWidgetId=%s", appWidgetId)
        viewModel.removeWidget(appWidgetId)
        // The host-binding delete is a Binder IPC — keep it off the main
        // thread (same policy as reconcileOrphanedWidgets) so a busy
        // AppWidgetService can't stall the menu-dismiss frame. If the process
        // dies before the delete lands, the next start's orphan sweep
        // releases the id.
        lifecycleScope.launch(ioDispatcher) {
            runCatching { appWidgetHost.deleteAppWidgetId(appWidgetId) }
                .onFailure { exception ->
                    LauncherDebugLog.failure(exception, "removeWidget: failed to delete id=%s", appWidgetId)
                }
        }
        // Drop the persisted size cache entry so the widget_size_cache
        // SharedPreferences file doesn't accumulate dead widget IDs over
        // the device's lifetime as users add and remove widgets. Stays on
        // the main thread: the host's size cache map is main-thread confined.
        appWidgetHost.forgetWidgetSize(appWidgetId)
    }

    /**
     * Notes a Home entry that arrived by way of the system's "which Home app"
     * chooser, and samples how Home resolves now that it has.
     *
     * The chooser leaves no trace of its own: a report showed only that the
     * activity was finished and immediately recreated, and the sheet was
     * recoverable solely by decoding the new intent's flags by hand. So say it
     * outright, and pin it, since the question is asked long after the fact.
     *
     * `FLAG_ACTIVITY_FORWARD_RESULT` is the marker. The framework's
     * `ResolverActivity` sets it on the target it forwards to; nothing the
     * launcher starts itself sets it, and an ordinary Home press does not carry
     * it — the same report's other Home presses came through with plain
     * `NEW_TASK | EXCLUDE_FROM_RECENTS | BROUGHT_TO_FRONT`. The Settings "Home
     * app" picker forwards the same way, which is a user deliberately choosing
     * a launcher and is equally worth recording.
     *
     * The resolution sample that follows reads state the user's own choice has
     * just settled, so `self` does not clear anything — but `chooser` or `none`
     * here means resolution was *still* ambiguous afterwards, which is a live
     * finding rather than an inference.
     *
     * One case it cannot tell apart: an activity restarted from history after
     * the process died keeps the intent it was created with, flags and all, and
     * `onCreate`'s own guard against re-reading them does not catch that one
     * because the bundle is null there too. It reports the task's origin rather
     * than a fresh hand-off — true of the task, a repeat as an event — and
     * needing both a chooser start and a later death makes it rare enough to
     * accept over inventing a marker to carry across the death.
     */
    private fun recordHomeEntryFromChooser(intent: Intent) {
        if (!intent.isLauncherEntryIntent() || !intent.isForwardedFromChooser()) return
        LauncherDebugLog.pinnedEvent("homeStart via=%s", safe("chooser"))
        // PackageManager and RoleManager IPC, and this runs on onCreate — the
        // cold-start path this repo never blocks. Off the main thread, and
        // nothing waits on the answer: a report captured before it lands simply
        // does not carry the reading, and the log's heading says how many lines
        // it holds rather than claiming to be complete.
        lifecycleScope.launch(ioDispatcher) {
            HomeResolution.record(applicationContext, moment = "homeChooser")
        }
    }

    private fun requestDefaultLauncher() {
        LauncherDebugLog.event("requestDefaultLauncher")
        val intent = getSystemService<RoleManager>()?.createRequestRoleIntent(RoleManager.ROLE_HOME)
            ?: Intent(Settings.ACTION_HOME_SETTINGS)
        try {
            requestDefaultLauncherLauncher.launch(intent)
        } catch (exception: ActivityNotFoundException) {
            // Some OEM builds ship no activity for ROLE_HOME's request intent
            // or for ACTION_HOME_SETTINGS — launching it unguarded crashed the
            // launcher. Swallow the miss so the prompt just no-ops instead.
            LauncherDebugLog.failure(exception, "requestDefaultLauncher no activity for home settings")
        }
    }

    private fun expandNotificationShade() {
        NotificationShade.expand(this)
    }

    private fun askFor(permission: String, switch: PermissionSwitch, launcher: ActivityResultLauncher<String>) {
        lifecycleScope.launch {
            // Both are Binder calls to the permission service.
            val (granted, rationale) = withContext(ioDispatcher) {
                hasPermission(permission) to shouldShowRequestPermissionRationale(permission)
            }
            permissionAsker.ask(permission, switch.name, granted, rationale) { launcher.launch(permission) }
        }
    }

    private fun checkReturnFromPermissionSettings() {
        val (permission, switch) = permissionAsker.takeReturnFromSettings() ?: return
        lifecycleScope.launch {
            val granted = withContext(ioDispatcher) { hasPermission(permission) }
            LauncherDebugLog.event("back from app settings granted=%s", granted)
            permissionAsker.onResult(switch, granted)
        }
    }

    private fun loadPermissionAsks() {
        lifecycleScope.launch {
            val (preferences, asked) = withContext(ioDispatcher) {
                val preferences = getSharedPreferences(PERMISSION_ASKS_PREFERENCES, MODE_PRIVATE)
                preferences to preferences.all.keys.toSet()
            }
            permissionAsksPreferences = preferences
            permissionAsker.load(asked)
        }
    }

    /** Type Launcher's page in Android's settings, where a denied permission can still be allowed. */
    private fun openPermissionSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        try {
            startActivity(intent)
            Toast.makeText(this, R.string.permission_allow_in_settings, Toast.LENGTH_LONG).show()
        } catch (exception: ActivityNotFoundException) {
            // Some builds have no app info page; the switch stays off, as before.
            LauncherDebugLog.failure(exception, "app settings page missing")
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}

/** See [MainActivity.recordHomeEntryFromChooser] for why this flag is the marker. */
private fun Intent.isForwardedFromChooser(): Boolean =
    (flags and Intent.FLAG_ACTIVITY_FORWARD_RESULT) != 0

private fun Intent.isLauncherEntryIntent(): Boolean =
    action == Intent.ACTION_MAIN &&
        (hasCategory(Intent.CATEGORY_HOME) || hasCategory(Intent.CATEGORY_LAUNCHER))

// The RUNNING_* / MODERATE / COMPLETE levels are deprecated as of API 35, but
// onTrimMemory still delivers them on the pre-35 devices we support (minSdk 34),
// so they stay in the description map for log fidelity.
@Suppress("DEPRECATION")
private fun Int.trimMemoryDescription(): String =
    when (this) {
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        else -> "UNKNOWN"
    }
