package app.typelauncher

import android.Manifest
import android.app.Application
import android.app.role.RoleManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.format.DateUtils
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.google.android.play.core.install.model.InstallStatus
import com.mikelward.androidlog.android.DebugFileSink
import com.mikelward.androidlog.safe
import com.mikelward.androidlog.sensitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class LauncherViewModel(
    private val app: Application,
    private val workPackages: Set<String>,
    // Read by MainActivityRobolectricScreenshotTest, the one suite that cannot
    // pass this in: it launches the real activity, which builds the view model.
    @get:VisibleForTesting
    internal val ioDispatcher: CoroutineDispatcher = LauncherDispatchers.io,
    // Runs the binder call that starts a tapped app or shortcut, so a slow
    // launcher-apps service can't stall Home's main thread.
    private val launchDispatcher: CoroutineDispatcher = LauncherDispatchers.launch,
    // The on-device debug-log sink, resolved from the Application by default.
    // Injectable so a test can drive the post-crash banner with its own sink —
    // the Application skips wiring the real one under Robolectric (a per-test
    // Application would grow the global crash-handler chain), so without this
    // seam the banner glue would be untestable.
    private val debugFileSinkProvider: () -> DebugFileSink? = {
        (app as? TypeLauncherApp)?.debugFileSink
    },
    // The `LauncherApps` enumeration itself. Injectable because the two
    // failure shapes that matter here are shapes Robolectric cannot produce:
    // a binder transaction that fails mid-parcel, and a second enumeration
    // starting while the first is still on the wire.
    private val enumerateLauncherActivities: (LauncherApps, UserHandle) -> List<LauncherActivityInfo> =
        { launcherApps, user -> launcherApps.getActivityList(null, user) },
    // The pinned-shortcut read beside it. Injectable because Robolectric's
    // `ShadowLauncherApps` has no notion of a pinned shortcut.
    // Throws on failure, like the system call it wraps.
    private val queryShortcuts: (LauncherApps, UserHandle) -> List<ShortcutInfo> = ::readPinnedShortcuts,
    // Apps' own shortcuts for the long-press menus (null package: every app in
    // the profile). Injectable for the same reason as [queryShortcuts].
    private val queryAppShortcuts: (LauncherApps, UserHandle, String?) -> List<ShortcutInfo> = ::readAppShortcuts,
    // "Sort with on-device AI". Injectable so tests stand in for AICore, which
    // Robolectric doesn't have, and for the waits between retries.
    private val aiModelFactory: () -> AppCategoryModel = ::GeminiNanoCategoryModel,
    private val aiCorePresent: (Context) -> Boolean = ::isAiCorePresent,
    private val aiRetryDelay: suspend (Long) -> Unit = { millis -> delay(millis) },
    // "Sort using Google Play". Injectable so tests stand in for Google Play,
    // for the installer Android records, and for the waits between lookups.
    private val playCategoryFetcher: PlayCategoryFetcher = HttpPlayCategoryFetcher(
        country = { phoneCountry(app) },
        dispatcher = LauncherDispatchers.io,
    ),
    private val installerOf: (String) -> String? = { packageName -> installerPackage(app, packageName) },
    private val playSortDelay: suspend (Long) -> Unit = { millis -> delay(millis) },
    // The shipped catalog of Play categories. Injectable so tests supply their
    // own; read on the IO dispatcher once, at start.
    private val playCatalog: suspend () -> Map<String, String> = { readPlayCatalog(app) },
    // Tellyport: which apps it has a profile for, and the hand-off. Injectable
    // because Robolectric has no Tellyport to read from or start.
    private val tellyportSource: TellyportSource = AndroidTellyportSource(app),
) : ViewModel() {
    private val dockedAppStore = DockedAppStore(app)
    private val workDockedAppStore = DockedAppStore(app, DockedAppStore.WORK_PREFERENCES_NAME)
    private val hiddenAppStore = HiddenAppStore(app)
    // Choices the AI made under older instructions (before a folder was added,
    // say) are dropped here, before anything reads them, so it sorts again.
    private val playSortStore = PlaySortStore(app)

    // "Sort using Google Play" state. Declared up here, ahead of the init
    // blocks, because the first app-list refresh during init already uses it.
    private var playSortJob: Job? = null
    private var playCandidatesJob: Job? = null

    // The shipped catalog, once read; empty until then. Nothing is offered or
    // looked up on Google Play until it has been read (or failed to be), so an
    // app it knows is never sent (Codex on PR #890).
    private var playCatalogCategories: Map<String, String> = emptyMap()
    private var isPlayCatalogRead = false

    // The installer Android records for each package, looked up once per
    // session: a binder call per app, made on the IO dispatcher. Concurrent:
    // a refresh can start before the last one's lookups have finished.
    // Null values aren't allowed, so "no installer" is stored as "".
    private val installers = java.util.concurrent.ConcurrentHashMap<String, String>()

    // True while the only lookups running are new apps that "Sort new apps
    // using Google Play" picked up, which finish silently.
    private var playSortSilent = false

    // True after "Sort again using Google Play" until the offer is answered.
    private var playSortReoffer = false
    private val appFolderStore = AppFolderStore(app).also { store ->
        if (store.forgetAiChoicesUnlessMadeBy(AiSortFolders(store.folders).version)) {
            LauncherDebugLog.event("aiSort instructions changed; sorting again")
        }
    }
    private val renamedAppStore = RenamedAppStore(app)
    private val customBadgeStore = CustomBadgeStore(app)
    private val iconOverrideStore = IconOverrideStore(app)
    private val widgetStore = WidgetStore(app)
    private val dockSettingsStore = DockSettingsStore(app)
    private val appLaunchStatsStore = AppLaunchStatsStore(app)
    private val appMetadataStore = AppMetadataStore(app)
    private val iconSnapshotStore = IconSnapshotStore(app)
    private val playUpdateStore = PlayUpdateStore(app)
    // In-flight progress for the currently-known available version. Lets the
    // banner reflect Play's flexible-update download state (Starting →
    // Downloading → Downloaded) instead of just vanishing on first tap.
    private var currentPlayUpdateProgress: UpdateProgress = UpdateProgress.Idle
    /**
     * Set while the banner is parked on the busy `Starting` placeholder
     * purely to await an answer that can resolve it — a decline or a
     * failed/canceled download, never a genuine accept in progress (nothing
     * offers Update to tap while the banner is busy, so nothing can race
     * this). A *success* resolves it unconditionally, whichever check
     * delivered it, flagged as "the" recovery or not: a success always
     * repopulates the checker's `updateInfo`, so exposing the retryable
     * `Idle` action is safe no matter which overlapping check happened to
     * land first (Codex on PR #648, round 6 — an earlier version tied
     * resolution to a specific *call* being flagged as the recovery, which
     * let an unflagged ambient success strand the placeholder).
     *
     * A *failure* is different: it carries no information about whether the
     * checker's `updateInfo` is populated, so only the recovery's own
     * originating check's failure may resolve it (see [recoveryToken]) — an
     * unrelated ambient check's failure must leave the banner exactly as it
     * is, per `SPEC.md`'s update-banner paragraph, so it can't prematurely
     * expose a tappable Update while the actual recovery — which might
     * still succeed a moment later — is still in flight (Codex on PR #648,
     * round 8; an earlier version generation-gated both success *and*
     * failure the same way, which fixed a stale-failure case but still let
     * a *later*, merely-overlapping ambient failure resolve a recovery that
     * wasn't its own).
     */
    private var isAwaitingPlayUpdateRecovery = false

    /**
     * Identifies the check [beginPlayUpdateRecovery] is currently waiting
     * on, for [setPlayUpdateCheckFailed] to match against — see
     * [isAwaitingPlayUpdateRecovery]. Owned and incremented entirely here,
     * never sourced from `MainActivity`'s own request-generation counter:
     * that counter is activity-local and resets to zero on configuration
     * change, while this field lives on this retained `ViewModel` — an
     * activity-local source would let a rotation permanently strand a
     * recovery that began before it, since no post-rotation check could
     * ever produce a number exceeding a value set by the pre-rotation
     * activity (Codex on PR #648, round 8; the exact bug class already
     * fixed once for [latestRestartAttempt]).
     */
    private var recoveryToken = 0
    /** See [abandonPendingPlayUpdateRecovery]. */
    private var isRecoveryAbandoned = false
    private var installedApps: List<InstalledApp> = emptyList()

    // Set when a background trim was asked for but the app inventory was not known
    // yet, and cleared the moment the launcher is on screen again. Without it a
    // launcher left during its own startup keeps a full foreground-sized cache
    // resident for the whole background residency: the trim's guard returns, and
    // neither onStop nor the UI-hidden trim callback comes round a second time.
    private var pendingBackgroundTrim = false

    // Declared with the other fields rather than beside [FilterTiming], because
    // `refreshFilteredApps` is reachable from `init` -- the permission coercion
    // calls it before the constructor finishes -- and Kotlin initializes properties
    // in declaration order, so a declaration further down the class body is still
    // null when that first call records into it.
    private val typedFilterTiming = FilterTiming()
    private val blankFilterTiming = FilterTiming()

    // The pixel sizes each surface actually renders at, reported by the UI. Not
    // derived here: the dock size is clamped to fit the row and the list size
    // depends on the layout setting, so a value recomputed in the view model could
    // name a size nothing draws -- and retiring a size nothing rendered would evict
    // entries that are still on screen.
    // Volatile because the retirement job re-reads it from `ioDispatcher` immediately
    // before evicting, while every write happens on Main. Without it that read can see a
    // stale tuple and evict a size that is current again.
    @Volatile
    private var renderedIconSizes: RenderedIconSizes? = null

    // Whether the launcher is on screen. The trim is a background-only measure --
    // running it while the launcher is visible would drop icons the user is looking
    // at -- and not every trigger implies visibility: a reload can land after the
    // user has already left.
    private var launcherVisible = false
    private val launchBounceDetector = LaunchBounceDetector()
    // Set when the icon-picker callback fires before the cold-start
    // `loadInstalledApps()` coroutine has populated [installedApps] — the
    // launcher can be rebuilt from saved-instance after a full process
    // death while the document picker is foreground, and the rebuilt
    // session has no cached metadata to look the picked app up against.
    // Held until a load has read the *whole* inventory, and drained there —
    // so the override is applied as soon as a list that can be vouched for
    // lands, instead of being silently dropped against a partial one.
    //
    // A map rather than one slot, keyed by app id: a degraded read leaves the
    // queue open until some later event brings a complete one, which is long
    // enough for a second pick to arrive, and a single slot would drop the
    // first one the user already confirmed. Latest wins per app — picking
    // twice for the same app means the second choice — and insertion order is
    // kept so the drain applies them as they were made.
    private val pendingIconOverrideRequests = linkedMapOf<String, Uri>()
    private var agendaVersion = 0
    // Set the first time the UI signals that Home is fully drawn and the soft
    // keyboard is up (or a fallback timeout has elapsed). Gates the deferred
    // initial agenda load so the calendar query can't compete with the cold-
    // start app list load on Dispatchers.IO.
    private var initialAgendaTriggered = false
    // In-memory indices behind the typed-search content sections. Loaded off
    // the main thread (home-ready, source enable, permission grant, resume)
    // and filtered synchronously per keystroke alongside `filteredApps`, so
    // the keystroke path never touches a content resolver. Main-thread
    // confined; empty whenever the matching source is disabled.
    private var contactIndex: List<ContactResult> = emptyList()
    private var searchEventIndex: List<AgendaEvent> = emptyList()
    // Deconflicts concurrent index loads the same way `agendaVersion` does for
    // agenda loads: only the most recent request may publish. @Volatile because
    // the IO stage re-reads it before touching a provider (see
    // refreshContentSearchIndices) while every write happens on Main.
    @Volatile
    private var contentSearchVersion = 0
    // Flips `true` when the deferred icon-snapshot restore coroutine finishes
    // populating `AppIconLoader`. Until then, `persistIconSnapshot` must skip
    // saving — `AppIconLoader.cacheSnapshot()` cannot represent the on-disk
    // state yet, so calling `IconSnapshotStore.save` would prune previously
    // persisted icons and regress the next cold-start first frame. Read and
    // written from the Main dispatcher only.
    private var iconSnapshotRestoreComplete = false
    // Flips `true` once the initial `loadInstalledApps()` coroutine publishes
    // on Main, so the parallel `loadWorkApps()` cache restore cannot overwrite
    // the live list if `LauncherApps` happens to finish first.
    private var initialLoadPublished = false
    private val cachedMetadata: List<InstalledApp> = appMetadataStore.load()
    // Cached so register/unregister go through the same `LauncherApps`
    // instance and we never silently miss the unregister because the service
    // is null on a future `getSystemService` call.
    private val launcherAppsService: LauncherApps? = app.getSystemService<LauncherApps>()
    private val appShortcutCache = AppShortcutCache(viewModelScope, ioDispatcher) { user, packageName ->
        launcherAppsService?.let { service -> queryAppShortcuts(service, user, packageName) }.orEmpty()
    }
    // Settings → "Open apps with Tellyport": the apps it has a
    // profile for, loaded off the main thread so a tap decides from memory.
    private val tellyportApps = TellyportMappedApps(viewModelScope, ioDispatcher, tellyportSource)
    private val appShortcutIconLoader = AppShortcutIconLoader(ioDispatcher) { shortcut ->
        launcherAppsService?.getShortcutIconDrawable(shortcut, app.resources.displayMetrics.densityDpi)
    }

    /** The apps' own shortcuts the long-press menus offer. See [AppShortcutMenuSource]. */
    val appShortcutMenu = AppShortcutMenuSource(
        shortcuts = appShortcutCache.shortcuts,
        onLaunch = ::launchAppShortcut,
        loadIcon = appShortcutIconLoader::load,
    )
    // The reload of the installed-app list that is currently running, if any.
    // Held so a burst of package events (e.g. an upgrade firing
    // PACKAGE_REMOVED then PACKAGE_ADDED) doesn't pile up redundant IO.
    //
    // Canceling is not enough on its own and never was: the enumeration is a
    // blocking `getActivityList` binder call, and cancellation is cooperative,
    // so a canceled reload keeps its transaction in flight to completion. A
    // carrier-update storm fired six package events inside a second and put
    // six ~490-activity enumerations on the wire at once, which exhausted the
    // process's binder buffer and killed the launcher with a
    // BadParcelableException ("only received 332 of 490"). So a reload that
    // arrives while one is running is *coalesced* into
    // [coalescedReloadRequest] rather than started beside it: at most one
    // enumeration is ever outstanding, and a burst of any size costs two
    // reloads — the one already running and one more against the settled
    // state afterwards.
    private var runningReloadJob: Job? = null
    // The one reload waiting for [runningReloadJob] to finish, latest wins.
    // Read and written from the Main dispatcher only, like every other field
    // here.
    private var coalescedReloadRequest: ReloadRequest? = null

    // Attempts spent recovering the package event currently being served.
    // The budget belongs to the event, not to a stretch of wall clock: a
    // request from a real event starts the count over however many a
    // previous event's sequence spent, so an event landing mid-recovery
    // still gets its own attempts. One running counter shared across events
    // would leave the last event of a storm — the one with nothing behind
    // it to try again — with a single attempt and no retry.
    private var degradedReloadAttempts = 0

    // What this event's earlier attempts read, per profile, while recovery
    // is in flight. Cleared the moment a read comes back complete, so it
    // never carries a stale profile into an unrelated event's reload.
    private var degradedReloadInventories: Map<UserHandle, ProfileInventory> = emptyMap()

    // The most recently published app list, and the lock that keeps two
    // snapshot writes from interleaving. See [persistAppMetadata].
    private val metadataWriteMutex = Mutex()

    @Volatile
    private var latestMetadataSnapshot: List<InstalledApp> = emptyList()
    // True once a load has read the full inventory — every profile, no
    // failed read. Distinct from `isFreshAppLoadComplete`, which only says
    // cold start has published: a degraded cold start publishes (it must, or
    // every package event would defer forever) while still not knowing what
    // is installed, and the icon snapshot and trim treat "known" as license
    // to drop everything absent from the list. Read and written from the
    // Main dispatcher only.
    private var isAppInventoryComplete = false
    // True when the latest load could not read a work profile's paused state,
    // so every app on the list carries a *guessed* `isQuietMode = false`. The
    // work dock's seed is the one decision that turns on it, and that seed
    // latches — see [maybePrefillWorkDock]. Read and written from the Main
    // dispatcher only.
    private var isQuietModeUnknown = false
    private val launcherAppsCallback = object : LauncherApps.Callback() {
        // Each of these puts the package name into the reload's reason string,
        // which is logged immediately — an *added* package is not in
        override fun onPackageAdded(packageName: String, user: UserHandle) {
            appListEvents.record("installed $packageName user=${user.hashCode()}")
            AppIconLoader.evict(packageName, user)
            scheduleReload("packageAdded", packageName)
        }
        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            appListEvents.record("removed $packageName user=${user.hashCode()}")
            AppIconLoader.evict(packageName, user)
            scheduleReload("packageRemoved", packageName)
        }
        override fun onPackageChanged(packageName: String, user: UserHandle) {
            AppIconLoader.evict(packageName, user)
            scheduleReload("packageChanged", packageName)
        }
        override fun onPackagesAvailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean,
        ) {
            appListEvents.record("available ${describePackageBatch(packageNames.asList())} user=${user.hashCode()}")
            packageNames.forEach { AppIconLoader.evict(it, user) }
            scheduleReload("packagesAvailable", packageNames.size)
        }
        override fun onPackagesUnavailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean,
        ) {
            appListEvents.record("unavailable ${describePackageBatch(packageNames.asList())} user=${user.hashCode()}")
            packageNames.forEach { AppIconLoader.evict(it, user) }
            scheduleReload("packagesUnavailable", packageNames.size)
        }
        override fun onShortcutsChanged(
            packageName: String,
            shortcuts: MutableList<ShortcutInfo>,
            user: UserHandle,
        ) {
            // The menu's copy of this app's own shortcuts is reread on every
            // change; it is one app's, off the main thread.
            appShortcutCache.refreshPackage(packageName, user)
            // Fires for every republish of an app's dynamic shortcuts too, so
            // only reload the app list when what it shows actually moved.
            if (!pinnedShortcutsChanged(installedApps, packageName, user, shortcuts)) return
            AppIconLoader.evict(packageName, user)
            scheduleReload("shortcutsChanged")
        }
    }
    private var launcherAppsCallbackRegistered = false
    // Receiver for the system broadcasts the OS sends when the user toggles
    // "Pause work apps" (quiet mode). Reuses the package-event reload path so
    // the next `loadInstalledApps` repaints work icons in the dimmed/normal
    // treatment without a process restart.
    private val managedProfileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            // Immediately reflect the profile's new paused/active state on the
            // already-loaded work apps so the work dock appears or hides on the
            // very next frame instead of waiting ~1 s for the full reload.
            val newQuietMode = when (action) {
                Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE -> true
                Intent.ACTION_MANAGED_PROFILE_AVAILABLE,
                Intent.ACTION_MANAGED_PROFILE_UNLOCKED,
                -> false
                else -> null
            }
            if (newQuietMode != null && installedApps.any { it.isWorkApp }) {
                val targetUser = intent.getParcelableExtra(Intent.EXTRA_USER, UserHandle::class.java)
                var changed = false
                val updated = installedApps.map { app ->
                    val matches = app.isWorkApp && (targetUser == null || app.user == targetUser)
                    if (matches && app.isQuietMode != newQuietMode) {
                        changed = true
                        app.copy(isQuietMode = newQuietMode)
                    } else {
                        app
                    }
                }
                if (changed) {
                    installedApps = updated
                    refreshLists()
                }
            }
            scheduleReload("managedProfile", safe(action))
            // When the profile becomes available again — resumed from quiet mode
            // (AVAILABLE) or unlocked with its credential (UNLOCKED) — the
            // platform stops painting its "Couldn't add widget" placeholder
            // inside work-profile host views, but the already-rendered
            // placeholder isn't refreshed until the host view re-attaches. Nudge
            // the work-profile widget cards to recreate their host views so they
            // re-fetch RemoteViews now. Both transitions are covered because a
            // locked profile resumes via UNLOCKED, not AVAILABLE.
            if (action == Intent.ACTION_MANAGED_PROFILE_AVAILABLE ||
                action == Intent.ACTION_MANAGED_PROFILE_UNLOCKED
            ) {
                refreshWorkProfileWidgets()
            }
        }
    }
    private var managedProfileReceiverRegistered = false
    // Receiver for the date/time/timezone rollover broadcasts. Apps such as
    // Google Calendar redraw their launcher icon to show the current date
    // without bumping the package's `lastUpdateTime`, so the token-based cache
    // key never changes on its own and a long-lived launcher process would keep
    // painting yesterday's icon. At the midnight rollover (or a manual date /
    // time / timezone change that shifts the local date) we reload the app
    // list, which re-stamps the dynamic-calendar cache tokens for the new day
    // (see `applyDynamicCalendarToken`) so the on-screen icon refreshes within a
    // frame or two. The killed-overnight case is handled separately by the
    // per-day cache key surviving into `IconSnapshotStore`.
    // The zone the log's timestamps were last being rendered in. Every line
    // carries its own offset, so a zone change is already *visible* as a step in
    // the stamps — but an offset alone doesn't say whether the device moved or
    // DST turned over, and a move between two zones sharing an offset doesn't
    // step at all. Naming both sides once, where the broadcast lands, makes the
    // rest of the log readable.
    private var lastKnownZoneId: String = ZoneId.systemDefault().id

    private val dateChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_TIMEZONE_CHANGED) {
                val current = ZoneId.systemDefault().id
                if (current != lastKnownZoneId) {
                    // Both ids go through as arguments, never interpolated into
                    // the format string: a String argument is withheld from the
                    // Crashlytics mirror by default (LogValue.kt), and a zone id
                    // is coarse location. It stays in full in the on-device log,
                    // which is what the user reviews before sharing a report.
                    // Never wrap either in safe() — the test there is "a
                    // different user would produce the same value", and a zone
                    // is precisely what differs between users.
                    LauncherDebugLog.event("time zone %s -> %s", lastKnownZoneId, current)
                    lastKnownZoneId = current
                }
            }
            scheduleReload("dateChanged", safe(action))
            // Refresh the typed-search event *set* on a day/clock/zone change so
            // a foreground launcher rolls the 14-day window forward and drops
            // events that ended overnight, rather than waiting for the next
            // resume (the now-relative labels themselves are formatted per query
            // in eventResultsFor, so they never go stale on their own).
            refreshContentSearchIndices("dateChanged")
        }
    }
    private var dateChangedReceiverRegistered = false
    // Set when a `LauncherApps.Callback` event fires before the cold-start
    // fresh load has published its result. We don't run a reload concurrently
    // with cold-start (it could race the cold-start state update and lose),
    // but we can't drop the event either — the cold-start `getActivityList`
    // may have already returned pre-event data. The cold-start coroutine
    // checks this flag after publishing and triggers a reload if set.
    private var reloadPendingDuringColdStart = false
    private var pendingWidgetPlacement: PendingWidgetPlacement? = null
    private val _uiState = MutableStateFlow(
        LauncherUiState(
            widgetIds = widgetStore.widgetIds,
            homeWidgetIds = widgetStore.homeWidgetIds,
            widgetPages = widgetStore.widgetPages,
            widgetHeights = widgetStore.customHeights,
            widgetSpans = widgetStore.customSpans,
            widgetProviderLabels = widgetStore.providerLabels,
            isDockEnabled = dockSettingsStore.isDockEnabled,
            appListLayout = dockSettingsStore.appListLayout,
            dockLayout = dockSettingsStore.dockLayout,
            dockPlacement = dockSettingsStore.dockPlacement,
            landscapeDockPosition = dockSettingsStore.landscapeDockPosition,
            dockIconSizeDp = dockSettingsStore.dockIconSizeDp,
            isWorkDockEnabled = dockSettingsStore.isWorkDockEnabled,
            appListSortOrder = dockSettingsStore.appListSortOrder,
            isLetterStripEnabled = dockSettingsStore.isLetterStripEnabled,
            isAppFoldersEnabled = appFolderStore.isEnabled,
            appFolders = appFolderStore.folders,
            hasDeletedAppFolders = appFolderStore.hasDeletedBuiltIns,
            appFolderAssignments = appFolderStore.assignments,
            isAppFoldersOfferPending = !appFolderStore.isOfferAnswered && !appFolderStore.isEnabled,
            isGridOfferPending = !dockSettingsStore.isGridOfferAnswered &&
                dockSettingsStore.appListLayout == AppListLayout.NameBeside,
            appFolderAiAssignments = appFolderStore.aiAssignments,
            playCategories = playCategories(),
            playSort = PlaySortState(isAutoEnabled = playSortStore.isAutoEnabled, hasUsed = playSortStore.hasUsed),
            isAiSortEnabled = appFolderStore.isAiSortEnabled,
            isAiSortOfferPending = !appFolderStore.isAiOfferAnswered && !appFolderStore.isAiSortEnabled,
            isKeyboardAutoShown = dockSettingsStore.isKeyboardAutoShown,
            searchBarPosition = dockSettingsStore.searchBarPosition,
            isKeyboardFloating = dockSettingsStore.isKeyboardFloating,
            isWallpaperShown = dockSettingsStore.isWallpaperShown,
            isHomeWidgetsShown = dockSettingsStore.isHomeWidgetsShown,
            isKioskMode = dockSettingsStore.isKioskMode,
            isKioskLock = dockSettingsStore.isKioskLock,
            isKioskDimWhenIdle = dockSettingsStore.isKioskDimWhenIdle,
            isKioskBlankAtNight = dockSettingsStore.isKioskBlankAtNight,
            isKioskBlankWhenIdle = dockSettingsStore.isKioskBlankWhenIdle,
            kioskBlankStartMinutes = dockSettingsStore.kioskBlankStartMinutes,
            kioskBlankEndMinutes = dockSettingsStore.kioskBlankEndMinutes,
            isKioskWakeOnLight = dockSettingsStore.isKioskWakeOnLight,
            kioskLightWakeLux = dockSettingsStore.kioskLightWakeLux,
            keyboardReservation = dockSettingsStore.keyboardReservation,
            isAgendaEnabled = dockSettingsStore.isAgendaEnabled,
            isContactSearchEnabled = dockSettingsStore.isContactSearchEnabled,
            // The *effective* answer, not the raw preference. The stored value
            // defaults to enabled, so showing it directly would put a switch
            // reading "on" on the same screen as a card saying nothing is being
            // sent — and the user's first tap on it could only turn it further
            // off. What the switch reports is whether collection is actually
            // happening, which while the question stands is: no.
            isTelemetryEnabled = StoredTelemetryPreferences(dockSettingsStore).isEnabled() ?: false,
            isTelemetryConsentPending = TELEMETRY_REQUIRES_CONSENT &&
                !dockSettingsStore.isTelemetryChoiceAnswered,
            isCalendarSearchEnabled = dockSettingsStore.isCalendarSearchEnabled,
            isTellyportEnabled = dockSettingsStore.isTellyportEnabled,
            isTellyportCardDismissed = dockSettingsStore.isTellyportCardDismissed,
            // Unsettled from the start whenever a content source is enabled: the
            // index load doesn't begin until home-ready (which can wait ~1.5s for
            // the IME), so the no-match store action must stay hidden until that
            // load runs and clears this — not just from when it starts. The
            // home-ready load clears it, and the "no source enabled" early-return
            // in refreshContentSearchIndices clears it if a source is then off.
            isLoadingSearchContent = dockSettingsStore.isContactSearchEnabled ||
                dockSettingsStore.isCalendarSearchEnabled,
            themeMode = dockSettingsStore.themeMode,
            iconShape = dockSettingsStore.iconShape,
            callMethod = dockSettingsStore.callMethod,
            iconTheme = dockSettingsStore.iconTheme,
            isLoadingApps = cachedMetadata.isEmpty(),
            playUpdate = PlayUpdateState.NotAvailable,
        ),
    )
    val uiState: StateFlow<LauncherUiState> = _uiState.asStateFlow()

    /** Where the user is on the Settings page, carried across a "Show wallpaper" restart. */
    val settingsPlace = SettingsPlace()

    // One-shot signal the launcher uses to ask the search field to grab focus
    // and re-raise the soft keyboard. Emitted when the user pull-up gesture
    // reaches its second stage (recents bar already open), and when the activity
    // regains window focus on Home after the initial cold start. The IME show
    // itself happens in `SearchCard` because the Android IME only appears when
    // an editable view holds focus, and the `FocusRequester` lives there.
    private val _keyboardShowRequests = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val keyboardShowRequests: SharedFlow<Unit> = _keyboardShowRequests.asSharedFlow()

    // Emitted on every `returnToLauncherHome()` call (HOME press / launcher
    // entry intent). Transient Home UI (open app-list folder, open dock folder)
    // collects this flow to close itself without mutating LauncherUiState and
    // forcing a root recomposition when Home is already clean.
    private val _homeReturnEvents = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val homeReturnEvents: SharedFlow<Unit> = _homeReturnEvents.asSharedFlow()

    // A one-shot ask to the Activity to request CALL_PHONE for a contact's Call
    // action (the ViewModel has no Activity to prompt from). The number waiting
    // on the grant is parked here; the result comes back via
    // onCallPermissionResult. Same effect-flow shape as keyboardShowRequests.
    private val _requestCallPermission = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val requestCallPermission: SharedFlow<Unit> = _requestCallPermission.asSharedFlow()
    private var pendingCallAction: ContactActionKind? = null

    // The phone's default dialer package, refreshed off the main thread every
    // time a contact's actions resolve — the only gate to a Call tap — so the
    // tap-time dialer hand-off can target it without putting a Telecom IPC on
    // the main-thread click path. Null when unknown (no telephony, lookup
    // failure); the hand-off then goes untargeted.
    @Volatile
    private var cachedDefaultDialerPackage: String? = null

    // The same effect-flow shape for WRITE_CONTACTS, which the favorite toggle
    // and the set-default-number action both need to modify a contact. The write
    // waiting on the grant is parked as a thunk here and replayed once the result
    // comes back via onWriteContactsPermissionResult.
    private val _requestWriteContactsPermission = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val requestWriteContactsPermission: SharedFlow<Unit> = _requestWriteContactsPermission.asSharedFlow()
    private var pendingWriteContactsAction: (() -> Unit)? = null
    // Serializes the favorite (STARRED) provider writes so rapid toggles on a row
    // can't complete out of order and leave Contacts on a stale choice.
    private val favoriteWriteMutex = Mutex()
    private val numberDefaultWriteMutex = Mutex()
    // Optimistic favorite states whose provider write a contact-index reload may
    // not observe yet, keyed by contact id. Overlaid onto every reloaded index so
    // a resume-driven reload can't clobber the star. Each carries the epoch its
    // write committed at (null while still in flight); a reload whose read
    // happened at or after that epoch is authoritative — the provider now reflects
    // the write (or a later external edit) — so the override is dropped rather
    // than overlaid, which is what keeps an external favorite change from being
    // masked. Main-thread only.
    private val pendingStars = mutableMapOf<Long, PendingStar>()
    // Monotonic counter bumped on each committed favorite write; a reload captures
    // it at read time to tell a pre-commit read (stale, overlay) from a post-commit
    // one (authoritative, drop the override). Written on the main thread only;
    // volatile so the reload's IO read sees the latest value.
    @Volatile
    private var favoriteCommitEpoch = 0L

    /** An optimistic favorite override: the intended [starred] value and the epoch its write committed at (null while in flight). */
    private data class PendingStar(val starred: Boolean, val commitEpoch: Long?)
    // Monotonic token identifying the latest quick-actions-sheet open request.
    // A contact resolve publishes only while its token is still the latest, so a
    // stale resolve (superseded tap, dismiss, or fired action) is discarded.
    // Only touched on the main thread.
    private var contactResolveToken = 0L

    // True while a Telecom placement is in flight, gating repeat Call taps, and
    // — the narrower flag — true only when that placement was started by the
    // CALL_PHONE grant rather than by an ordinary tap, which is what
    // closeSecondaryTrayOnResume needs to tell a permission-dialog resume from
    // the user genuinely leaving. Set and cleared on the main thread only, like
    // contactResolveToken above.
    private var isPlacingCall = false
    private var isPlacingPermissionGrantedCall = false

    /**
     * The sink's crash-state observer, held so it can be removed in [onCleared].
     *
     * The library derives this value on its own worker and pushes changes, which
     * replaced a blocking `hasUnacknowledgedCrash()` poll this view model used to
     * run on [ioDispatcher]. Registering delivers the current value once, so the
     * banner never has to assume one, and the derivation stays where the files
     * are rather than being re-implemented per screen.
     *
     * Fires **on the sink's worker**, so it must not block: it only hops to the
     * view model's scope and updates state.
     *
     * **Declared above [init] deliberately.** Kotlin initializes properties and
     * init blocks in source order, and `init` calls [seedCrashBanner] — so
     * declaring this below it passed a null listener to `addCrashListener` and
     * threw on every construction.
     */
    private val crashListener = DebugFileSink.CrashListener { unacknowledged ->
        viewModelScope.launch { _uiState.update { it.copy(isCrashBannerVisible = unacknowledged) } }
    }

    init {
        viewModelScope.launch {
            WidgetRestoreEvents.generation.drop(1).collect { reloadWidgetsFromStore() }
        }
        // Whether to offer AI sorting at all: a package lookup, off the main
        // thread, that never touches ML Kit (see isAiCorePresent).
        viewModelScope.launch {
            val supported = withContext(ioDispatcher) { aiCorePresent(app) }
            _uiState.update { it.copy(isAiSortSupported = supported) }
            maybeStartAiSort()
        }
        loadPlayCatalog()
        // Finish any Google Play lookups the user agreed to before a restart.
        if (playSortStore.pending.isNotEmpty()) {
            _uiState.update { state ->
                state.copy(playSort = state.playSort.copy(phase = PlaySortPhase.Sorting, total = playSortStore.pending.size))
            }
            resumePlaySort()
        }
        viewModelScope.launch {
            PinnedShortcutReveals.requests.collect { entryId ->
                revealPinnedShortcut(entryId)
                PinnedShortcutReveals.consumed()
            }
        }
        LauncherDebugLog.event("LauncherViewModel initialized %s", _uiState.value.debugSummary())
        // A backup restore or permission auto-reset can leave a content-search
        // toggle persisted on without its permission; coerce before anything
        // can render or load from the stale flag.
        coerceContentSearchSettingsToPermissions()
        refreshTellyport("start")
        // Seed the loader's mirror of the icon theme setting before any load
        // can run (loads start from composition, after this constructor), so
        // the very first rasterize pass already honors the persisted setting.
        AppIconLoader.iconTheme = dockSettingsStore.iconTheme
        // Seed the loader's resolved palette mirror alongside, so the very
        // first themed rasterize pass picks the palette matching what the
        // launcher's own Theme setting renders, not whatever the system night
        // mask happens to say.
        AppIconLoader.setThemedIconPalette(app, isLauncherThemeDark(dockSettingsStore.themeMode))
        // Restore previously-rasterised icons off the main thread: the file read +
        // Bitmap allocation + copyPixelsFromBuffer per snapshot adds up to enough work
        // to delay setContent → first frame → the LaunchedEffect in SearchCard that
        // calls keyboard.show(). The first compose pass may miss on the cache for the
        // very first frame (rows render with the placeholder surface), but
        // rememberAppIconBitmap's LaunchedEffect re-checks the cache as soon as the
        // restore lands, so the icons snap in within a frame or two.
        //
        // Launching on the default Main dispatcher and switching to ioDispatcher via
        // withContext (rather than launch(ioDispatcher) { ... }) matches the fresh-
        // load coroutine below, so Robolectric's `composeRule.waitForIdle()` drains
        // it deterministically through the main looper.
        viewModelScope.launch {
            withContext(ioDispatcher) {
                androidTrace("launcher.icon_snapshot_restore") {
                    traceBlock("icon_snapshot_restore") { trace ->
                        // The expected renderer state reads the AppIconLoader
                        // mirrors seeded synchronously in init above, so a
                        // snapshot saved under a different icon theme / palette
                        // (e.g. the theme changed but the process died before
                        // the post-eviction re-save) is purged, not restored.
                        val snapshots = iconSnapshotStore.load(currentIconRendererState())
                        for (snapshot in snapshots) {
                            // Dynamic calendar icons are date-specific, so a snapshot
                            // bitmap is stale the moment the day changes (or whenever a
                            // prior build cached the wrong day). Skip them on restore so
                            // the icon re-resolves fresh instead of painting a stale date.
                            if (isDynamicCalendarIconId(snapshot.id)) continue
                            AppIconLoader.put(snapshot.id, snapshot.sizePx, snapshot.bitmap)
                        }
                        trace.incrementMetric("snapshot_count", snapshots.size.toLong())
                        if (snapshots.isNotEmpty()) {
                            LauncherDebugLog.event("LauncherViewModel restored icon snapshot count=%s", snapshots.size)
                        }
                    }
                }
            }
            iconSnapshotRestoreComplete = true
            runDeferredBackgroundTrim()
        }
        if (cachedMetadata.isNotEmpty()) {
            androidTrace("launcher.metadata_prefill") {
                installedApps = cachedMetadata
                    .applyRenameOverrides()
                    .applyIconOverrides()
                    .applyDynamicCalendarToken()
                _uiState.update { state ->
                    val dockedIds = dockedAppIdsForState(state)
                    val workDockedIds = workDockedAppIdsForState(state)
                    val visibleApps = visibleInstalledApps()
                    val newRecentApps = visibleApps.filterRecent(appLaunchStatsStore.recentAppIds).markVisibility()
                    val search = folderSearchFor(
                        state,
                        state.query,
                        visibleApps,
                        visibleApps.filterByName(
                            query = state.query,
                            appLaunchStatsStore = appLaunchStatsStore,
                            excludedAppIds = excludedFromAppList(state, dockedIds),
                            dockedAppIds = floatingDockedIdsForState(state, dockedIds, workDockedIds),
                            sortOrder = state.renderedAppListSortOrder(),
                        ).markVisibility(),
                        dockedIds,
                        workDockedIds,
                    )
                    state.copy(
                        filteredApps = search.apps,
                        searchFolders = search.folders,
                        dockedApps = visibleApps
                            .filterDocked(dockedIds)
                            .markVisibility(),
                        dockPositions = dockedAppStore.dockedAppPositions,
                        dockFolders = resolvedDockFolders(visibleApps, dockedAppStore),
                        shouldShowDockAddHint = dockedAppStore.shouldShowAddButtonHint,
                        workDockedApps = visibleApps
                            .filterDocked(workDockedIds)
                            .markVisibility(),
                        workDockPositions = workDockedAppStore.dockedAppPositions,
                        workDockFolders = resolvedDockFolders(visibleApps, workDockedAppStore),
                        shouldShowWorkDockAddHint = workDockedAppStore.shouldShowAddButtonHint,
                        isWorkProfileConfigured = installedApps.any { it.isWorkApp },
                        isWorkProfileActive = installedApps.any { it.isWorkApp && !it.isQuietMode },
                        recentApps = newRecentApps,
                        hiddenApps = installedApps.filterHidden(hiddenAppStore.hiddenAppIds).markVisibility(),
                    )
                }
            }
            LauncherDebugLog.event("LauncherViewModel rendered cached metadata count=%s", cachedMetadata.size)
        }
        if (appMetadataStore.hasCachedWorkApps) {
            viewModelScope.launch {
                val cachedWorkApps = withContext(ioDispatcher) {
                    androidTrace("launcher.work_metadata_restore") {
                        appMetadataStore.loadWorkApps()
                    }
                }
                if (!initialLoadPublished && cachedWorkApps.isNotEmpty()) {
                    val existingIds = installedApps.mapTo(HashSet(installedApps.size)) { it.id }
                    val newWorkApps = cachedWorkApps
                        .filter { it.id !in existingIds }
                        .applyRenameOverrides()
                        .applyIconOverrides()
                        .applyDynamicCalendarToken()
                    if (newWorkApps.isNotEmpty()) {
                        installedApps = installedApps + newWorkApps
                        refreshLists()
                        LauncherDebugLog.event(
                            "LauncherViewModel rendered cached work metadata count=%s",
                            newWorkApps.size,
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            val initialLoadTrace = LauncherTelemetry.startTrace("launcher_initial_load")
            val loadResult = withContext(ioDispatcher) {
                androidTrace("launcher.apps_load") {
                    traceBlock("installed_apps_load") { trace ->
                        loadInstalledApps()
                            .also { trace.incrementMetric("app_count", it.apps.size.toLong()) }
                    }
                }
            }
            // A degraded read that produced nothing must not be published:
            // the cached metadata is already on screen and is the only list
            // this launcher has, so replacing it would empty the app list
            // *and* — through the snapshot write below — the next launch's
            // too, precisely while the binder failure that caused it is
            // still going on. Cold start cannot decline to publish outright
            // (everything defers until it does), so it publishes the list it
            // already had instead.
            //
            // Publishing a *partial* read is different and still happens: it
            // is a real reading of the profiles that answered, and nothing
            // here can tell how much a truncated one left out. What such a
            // read may not do is anything irreversible — see below.
            val loadedApps = if (loadResult.isDegraded && loadResult.apps.isEmpty()) {
                LauncherDebugLog.event(
                    "initial load degraded and empty, keeping cached=%s",
                    installedApps.size,
                )
                // Minus the cached pinned shortcuts: they are readable only
                // while this launcher holds the home role, which may have
                // moved since the snapshot was written, and nothing here
                // vouches for them. The retry reload restores them if they
                // are still there; apps get no such filter because they
                // don't depend on the role.
                installedApps.filterNot { app -> app.isShortcut }
            } else {
                if (loadResult.isDegraded) {
                    LauncherDebugLog.event(
                        "initial load degraded, publishing apps=%s",
                        loadResult.apps.size,
                    )
                }
                loadResult.apps
            }
            initialLoadTrace.incrementMetric("app_count", loadedApps.size.toLong())
            initialLoadTrace.stop()
            initialLoadPublished = true
            installedApps = loadedApps
            refreshAppShortcuts()
            // Set with the list it came from, and before anything reads it:
            // `maybePrefillWorkDock` consults this flag, so leaving the
            // assignment further down would let the seed run against the
            // previous load's answer — `false` on a cold start, which is
            // exactly the guess the flag exists to refuse.
            //
            // A degraded read counts as unknown whatever the quiet-mode call
            // returned: it vouches for nothing, and the flag's one job is to
            // say whether the latest read vouches for the paused state.
            isQuietModeUnknown = loadResult.isQuietModeUnknown || loadResult.isDegraded
            // Not from a degraded read, and not while a package event that
            // landed during the load is still to be replayed: seeding a dock
            // is a once-ever decision no later reload can revisit, so it
            // waits for a list that is both complete and settled. The
            // deferred reload below does it instead.
            if (!loadResult.isDegraded && !reloadPendingDuringColdStart) {
                maybePrefillDock(loadedApps)
                maybePrefillWorkDock(loadedApps)
            }
            _uiState.update { state ->
                val dockedIds = dockedAppIdsForState(state)
                val workDockedIds = workDockedAppIdsForState(state)
                val visibleApps = visibleInstalledApps()
                val newRecentApps = visibleApps.filterRecent(appLaunchStatsStore.recentAppIds).markVisibility()
                // Trimmed to match every steady-state refresh (refreshLists /
                // refreshFilteredApps): this publish can land mid-typing, and
                // filtering the raw string would silently change the visible
                // results for a whitespace-padded query — a lone " " stops
                // meaning "show all", and "maps " stops matching Maps.
                val freshQuery = state.query.trim()
                val filtered = visibleApps.filterByName(
                    query = freshQuery,
                    appLaunchStatsStore = appLaunchStatsStore,
                    excludedAppIds = excludedFromAppList(state, dockedIds),
                    dockedAppIds = floatingDockedIdsForState(state, dockedIds, workDockedIds),
                    sortOrder = state.renderedAppListSortOrder(),
                ).markVisibility()
                val search = folderSearchFor(state, freshQuery, visibleApps, filtered, dockedIds, workDockedIds)
                state.copy(
                    filteredApps = search.apps,
                    searchFolders = search.folders,
                    // This publish flips isFreshAppLoadComplete true, so the
                    // store-search gate starts trusting the match — recompute it
                    // against the freshly-loaded full inventory here too.
                    queryMatchesInstalledApp = search.apps.isNotEmpty() || queryMatchesAnyInstalledApp(freshQuery),
                    dockedApps = visibleApps
                        .filterDocked(dockedIds)
                        .markVisibility(),
                    dockPositions = dockedAppStore.dockedAppPositions,
                    dockFolders = resolvedDockFolders(visibleApps, dockedAppStore),
                    shouldShowDockAddHint = dockedAppStore.shouldShowAddButtonHint,
                    workDockedApps = visibleApps
                        .filterDocked(workDockedIds)
                        .markVisibility(),
                    workDockPositions = workDockedAppStore.dockedAppPositions,
                    workDockFolders = resolvedDockFolders(visibleApps, workDockedAppStore),
                    shouldShowWorkDockAddHint = workDockedAppStore.shouldShowAddButtonHint,
                    isWorkProfileConfigured = installedApps.any { it.isWorkApp },
                    isWorkProfileActive = installedApps.any { it.isWorkApp && !it.isQuietMode },
                    recentApps = newRecentApps,
                    hiddenApps = installedApps.filterHidden(hiddenAppStore.hiddenAppIds).markVisibility(),
                    isLoadingApps = false,
                    isFreshAppLoadComplete = true,
                )
            }
            // Only a read that saw every profile makes the inventory known;
            // a degraded one publishes without licensing the icon trim.
            if (!loadResult.isDegraded) {
                isAppInventoryComplete = true
            }
            // Never written from a degraded read: a read that lost a profile
            // would rewrite the metadata snapshot without it and carry this
            // failure into the next launch — the one place the launcher could
            // still recover from.
            if (!loadResult.isDegraded) {
                persistAppMetadata(loadedApps)
            }
            runDeferredBackgroundTrim()
            // The first full inventory: sort whatever AI sorting hasn't yet.
            maybeStartAiSort()
            // Replay any icon-pick that arrived during the cold-start window
            // (e.g. picker callback fired after a process-death recreation
            // before this load finished). Has to happen *after*
            // `installedApps = loadedApps` so the lookup runs against the
            // freshly-loaded list rather than the empty / cached-metadata one.
            //
            // Skip the drain when a package event landed during cold start:
            // the snapshot we just loaded predates the event, so the queued
            // id might still resolve to an `InstalledApp` the upcoming
            // reload will drop. The deferred `scheduleReload` below kicks
            // off a fresh load and drains there instead.
            if (!reloadPendingDuringColdStart) {
                drainPendingIconOverrideRequest()
            }
            LauncherDebugLog.event("LauncherViewModel initial load complete %s", _uiState.value.debugSummary())
            // A degraded read published the cached list or part of one; saying
            // "loaded" would vouch for a count nothing enumerated.
            appListEvents.record(
                when {
                    !loadResult.isDegraded -> "loaded at startup: ${installedApps.size} apps"
                    loadResult.apps.isEmpty() -> "startup load failed, kept ${installedApps.size} cached apps"
                    else -> "startup load was partial: ${installedApps.size} apps"
                },
            )
            if (reloadPendingDuringColdStart) {
                reloadPendingDuringColdStart = false
                scheduleReload("coldStartCompletedWithPendingEvent")
            } else if (isQuietModeUnknown) {
                // `isQuietModeUnknown` rather than `isDegraded`: a read can
                // come back with every app and still have guessed the work
                // profile's paused state, and that guess holds back the work
                // dock's once-ever seed just as firmly as a missing profile
                // holds back everything else. Both are "this read could not
                // vouch for something", and both want the same recovery.
                // Recovery is a reload rather than a loop inside the cold
                // start, and that is the whole point: cold start publishes
                // its first read immediately, exactly as it did before any
                // of this, so nothing is added to the time before the first
                // usable app list. On a first launch there is no metadata
                // snapshot to paint from, so the user is watching a loading
                // state — holding it back through a backoff to hand them a
                // better list would be the wrong trade even once, and this
                // way it is not a trade at all.
                //
                // Going through `scheduleReload` also means one recovery
                // mechanism instead of two: it is serialized against every
                // other reload, so a retry can never run beside a package
                // event's enumeration — which is the concurrency that
                // crashed the launcher in the first place — and a real
                // event arriving mid-recovery simply wins the slot.
                //
                // The partial read above is deliberately not carried into
                // it. The reload re-reads everything and merges across its
                // own attempts, so carrying it would buy one attempt's worth
                // of coverage in exchange for a "is this read still current"
                // question at every entry point.
                scheduleReload("coldStartCouldNotVouch")
            }
        }
        registerLauncherAppsCallback()
        registerManagedProfileReceiver()
        registerDateChangedReceiver()
        seedCrashBanner()
        publishTelemetryKeys()
    }

    /** The on-device debug-log sink, or null before the Application wires it (previews, tests, no-Firebase builds). */
    private val debugFileSink: DebugFileSink?
        get() = debugFileSinkProvider()

    /**
     * Keeps Crashlytics' custom keys in step with the launcher's state, so a
     * crash report arrives already carrying the settings and counts that would
     * otherwise only reach us if the user noticed the post-crash prompt and
     * shared a bug report. This is the "lean on Crashlytics" half of the
     * diagnostic story: breadcrumbs say what happened, the keys say what the
     * launcher looked like when it did.
     *
     * Runs on [ioDispatcher], never the main thread, and only pushes when the
     * rendered key map actually changes — [LauncherUiState] updates on every
     * keystroke, and none of the fields here move with the query, so
     * `distinctUntilChanged` collapses a burst of typing into no work at all.
     * See [launcherTelemetryKeys] for the privacy floor the values keep.
     */
    /**
     * A plain function, not a `by lazy` property: [publishTelemetryKeys] is
     * started from `init`, and a property declared after it is still null when
     * the collector's first emission reads it. Reads `BuildConfig`, so it is
     * cheap enough to call per publish.
     */
    private fun telemetryIsLocalBuild(): Boolean = buildSourceInfoFromConfig()?.isLocalBuild ?: false

    private fun publishTelemetryKeys() {
        viewModelScope.launch(ioDispatcher) {
            uiState
                .map { state -> launcherTelemetryKeys(state, telemetryIsLocalBuild()) }
                .distinctUntilChanged()
                .collect { keys -> LauncherTelemetry.setCustomKeys(keys) }
        }
    }


    /**
     * Settings → "Analytics". Persists the choice, reflects it in the
     * UI at once (the switch must feel instant), and applies it to the Firebase
     * SDKs off the main thread — [LauncherTelemetry.applyCollectionPreference] both
     * flips the wrapper's own gate, so nothing further is even assembled, and
     * writes the SDKs' persisted flags so the choice survives the next start.
     */
    fun setTelemetryEnabled(isEnabled: Boolean) {
        // Both answers are written to disk *here*, synchronously, before the
        // asynchronous half below can act on either. Both directions need that,
        // for different reasons:
        //
        // - **Yes** is written first, and if it does not land nothing else
        //   happens. The transition below turns Firebase's own persisted flags
        //   on, and those outlive the process independently of ours, so
        //   enabling on the strength of a failed write would leave the next
        //   launch believing the question was unanswered while the SDKs
        //   auto-started enabled — precisely the state the consent gate exists
        //   to prevent. Returning early leaves everything as it was: question
        //   open, collection off, and the user free to tap again.
        // - **No** is written by `setCollectionGate` below, in one transaction
        //   with the discard it owes, because a rapid off→on plus a process
        //   death otherwise leaves the next launch reading "enabled, nothing
        //   owed".
        //
        // Neither can be deferred to the coroutine. Doing so lets a write land
        // *after* a later answer and overwrite it — `allowing then declining
        // leaves the pending report owed a discard` fails on exactly that.
        // These are the only blocking writes on this path and it is a Settings
        // tap, not a cold start or a scroll.
        if (isEnabled && !dockSettingsStore.recordTelemetryOptIn()) {
            LauncherDebugLog.warning("analytics consent not persisted; leaving the question open")
            return
        }
        // Gate synchronously, before the state update or logState's breadcrumb:
        // everything below can itself produce telemetry, so deferring the gate
        // left a window in which the switch already read "off" while
        // breadcrumbs, custom keys, or a crash could still be recorded.
        LauncherTelemetry.setCollectionGate(isEnabled, StoredTelemetryPreferences(dockSettingsStore))
        // Either answer retires the question, so the card and the gear dot go
        // away — using the switch is answering it just as much as the card is.
        _uiState.update {
            it.copy(isTelemetryEnabled = isEnabled, isTelemetryConsentPending = false)
        }
        logState("setTelemetryEnabled=%s", isEnabled)
        // The SDK half is deferred and serialized inside [LauncherTelemetry],
        // which is where the lock has to live: `TypeLauncherApp`'s startup
        // re-assert is the other caller and isn't on this ViewModel. It re-reads
        // the stored preference inside that lock, so a burst of taps converges
        // on the last one rather than letting a stale value win.
        // On the *application* scope, not `viewModelScope`. Turning Analytics
        // off and immediately changing a setting that restarts the activity —
        // "Show wallpaper" does — clears this ViewModel and would cancel the
        // job mid-flight, leaving the preference and the switch off while
        // Firebase's own persisted flags stayed on. The replacement activity
        // runs in the same process, so `TypeLauncherApp`'s startup re-assert
        // does not run again to repair it. An opt-out has to outlive the screen
        // that requested it.
        val scope = (app as? TypeLauncherApp)?.appScope ?: viewModelScope
        scope.launch {
            withContext(ioDispatcher) {
                LauncherTelemetry.applyCollectionPreference(StoredTelemetryPreferences(dockSettingsStore))
                // Opting back in needs the key set pushed again: the collector
                // dropped every map published while the gate was closed, and
                // `isTelemetryEnabled` is deliberately not one of the keys, so
                // `distinctUntilChanged` would suppress the identical map and
                // leave a crash right after opt-in with no context at all.
                if (dockSettingsStore.isTelemetryEnabled) {
                    LauncherTelemetry.setCustomKeys(
                        launcherTelemetryKeys(_uiState.value, telemetryIsLocalBuild()),
                    )
                }
            }
        }
    }

    /**
     * Starts observing the post-crash banner's state and asks for it to be
     * derived from what is actually on disk.
     *
     * The recompute is the part that matters at startup: the sink's value begins
     * false and a failed directory listing leaves it alone, so without asking, a
     * read that could not look would render as "no crash" for the life of the
     * process. Both calls return at once — the listing happens on the sink's
     * worker — so the first frame is never waiting on it.
     */
    private fun seedCrashBanner() {
        val sink = debugFileSink ?: return
        sink.addCrashListener(crashListener)
        sink.requestCrashRecompute()
    }

    /**
     * Dismiss: hide the banner now (optimistic, so the tap feels instant) and
     * rename the crash log off the crash suffix off the main thread so a later
     * cold start doesn't re-raise it. A future crash raises it again.
     *
     * The optimistic update is not redundant now that the listener drives the
     * flag: the sink's own change lands a moment later, from its worker, and the
     * tap has to feel instant.
     */
    fun dismissCrashBanner() {
        if (!_uiState.value.isCrashBannerVisible) return
        _uiState.update { it.copy(isCrashBannerVisible = false) }
        val sink = debugFileSink ?: return
        viewModelScope.launch { withContext(ioDispatcher) { sink.acknowledgeCrashBanner() } }
    }

    /**
     * Re-evaluates the banner after a share attempt. A share whose clipboard
     * copy landed lowers the banner ([BugReport.share], through androidlog's
     * `DebugReport.deliver`); it deletes nothing, so the crash log stays on disk
     * and still shareable. If both hand-offs failed the banner stays up for a
     * retry.
     */
    fun refreshCrashBanner() {
        val sink = debugFileSink ?: run {
            _uiState.update { it.copy(isCrashBannerVisible = false) }
            return
        }
        // Just ask; the listener registered in [seedCrashBanner] delivers the
        // answer. Nothing to await here, and nothing to hop threads for.
        sink.requestCrashRecompute()
    }

    /**
     * Registers the `LauncherApps.Callback` so package install/uninstall/change
     * events across any available profile trigger a reload. Called once at the
     * end of `init`, so it's already armed by the time the cold-start IO runs;
     * an event landing during cold-start is captured by
     * `reloadPendingDuringColdStart` and replayed when cold-start publishes,
     * preventing the race between the cold-start state update and a
     * concurrent reload's update. Idempotent so a future double-call (or a
     * test) can't double-register.
     */
    private fun registerLauncherAppsCallback() {
        if (launcherAppsCallbackRegistered) return
        val service = launcherAppsService ?: return
        try {
            service.registerCallback(launcherAppsCallback)
            launcherAppsCallbackRegistered = true
            LauncherDebugLog.event("LauncherApps.registerCallback")
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "LauncherApps.registerCallback failed")
        }
    }

    /**
     * Registers a runtime receiver for `ACTION_MANAGED_PROFILE_AVAILABLE` /
     * `ACTION_MANAGED_PROFILE_UNAVAILABLE` so toggling "Pause work apps" in
     * system settings reactively repaints work-profile icons in their
     * dimmed/normal state, plus `ACTION_MANAGED_PROFILE_UNLOCKED` so a profile
     * resumed by entering its credential refreshes its widgets too (a locked
     * profile resumes via UNLOCKED, not AVAILABLE). Reuses `scheduleReload` so
     * quiet-mode flips share the same coalescing + cold-start deferral as
     * package events. `RECEIVER_NOT_EXPORTED` is required on API 34+ for runtime
     * receivers; all three actions are protected system broadcasts only the OS
     * can send, so not-exported is the correct flag. Idempotent.
     */
    private fun registerManagedProfileReceiver() {
        if (managedProfileReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNLOCKED)
        }
        try {
            app.registerReceiver(managedProfileReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            managedProfileReceiverRegistered = true
            LauncherDebugLog.event("managedProfileReceiver registered")
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "managedProfileReceiver register failed")
        }
    }

    /**
     * Registers a runtime receiver for `ACTION_DATE_CHANGED` (fired at the
     * midnight rollover and on a manual date set) plus `ACTION_TIME_CHANGED` /
     * `ACTION_TIMEZONE_CHANGED` (clock and zone changes that can also shift the
     * local date), so the launcher refreshes dynamic-calendar app icons such as
     * Google Calendar when the day changes. Routes through `scheduleReload` so a
     * reload re-stamps the calendar cache tokens (see `applyDynamicCalendarToken`)
     * and shares the same coalescing + cold-start deferral as package events.
     * All three are protected system broadcasts only the OS can send, so
     * `RECEIVER_NOT_EXPORTED` is the correct flag (same as the managed-profile
     * receiver). Idempotent.
     */
    private fun registerDateChangedReceiver() {
        if (dateChangedReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        try {
            app.registerReceiver(dateChangedReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            dateChangedReceiverRegistered = true
            LauncherDebugLog.event("dateChangedReceiver registered")
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "dateChangedReceiver register failed")
        }
    }

    /**
     * Re-reads the installed-app list from `LauncherApps` and republishes the
     * derived UI state. Called from the `LauncherApps.Callback` when a package
     * is installed, uninstalled, replaced, or otherwise changed across any
     * available profile. A request arriving while a reload is running is
     * *queued*, not started beside it, and never cancels it: the enumeration
     * is a blocking binder call that canceling the coroutine cannot recall,
     * so cancellation would leave both transactions on the wire — which is
     * how a burst of package events exhausted the process's binder buffer and
     * crashed the launcher. At most one enumeration is outstanding at a time,
     * and a burst collapses to the reload already running plus one more
     * against the settled state. While the cold-start fresh load is still in
     * flight, the request is deferred instead (via
     * `reloadPendingDuringColdStart`) and replayed once cold-start publishes,
     * so the reload's state update can't lose a race with cold-start's.
     */
    private fun scheduleReload(reason: String, detail: Any? = null) {
        // `reason` is a literal at every call site — fixed vocabulary naming
        // which broadcast triggered the reload, which is the whole diagnostic
        // value of these lines. Anything that *varies* is passed as [detail]
        // and carried or withheld on its own: a package name is a String and
        // is withheld, a count is a number and is not.
        if (!_uiState.value.isFreshAppLoadComplete) {
            reloadPendingDuringColdStart = true
            LauncherDebugLog.event(
                "scheduleReload deferred until cold-start completes reason=%s detail=%s",
                safe(reason),
                detail,
            )
            return
        }
        LauncherDebugLog.event("scheduleReload reason=%s detail=%s", safe(reason), detail)
        if (runningReloadJob?.isActive == true) {
            // Latest wins: whatever the newest event is, it will be read
            // against the system state after every event in this burst has
            // landed, so an older queued request would only re-read the same
            // thing under a staler name.
            coalescedReloadRequest = ReloadRequest(reason, detail)
            LauncherDebugLog.event("scheduleReload coalesced reason=%s detail=%s", safe(reason), detail)
            return
        }
        runningReloadJob = viewModelScope.launch {
            try {
                // The queue is drained here rather than by re-entering
                // `scheduleReload`: this job is still active until it returns,
                // so a re-entrant call would coalesce right back into the slot
                // it just read and the request would never run.
                var request: ReloadRequest? = ReloadRequest(reason, detail)
                while (request != null) {
                    runReload(request)
                    request = coalescedReloadRequest
                    coalescedReloadRequest = null
                }
            } finally {
                // A canceled or failed reload must not strand a request in
                // the slot: the next package event starts a fresh job, and it
                // would otherwise run someone else's queued reload before its
                // own — or, if nothing else ever arrives, never run it at all.
                coalescedReloadRequest = null
            }
        }
    }

    /**
     * Seeds the dock on a first run, once — and only from a list the launcher
     * actually read.
     *
     * The latch is what makes the source matter: a degraded load that read
     * nothing publishes the cached list, and on a first run there is no
     * cache, so seeding from it would dock nothing and then record the dock
     * as seeded forever. The user would be left with a permanently empty
     * dock and no way back to the onboarding state. So a load with no
     * inventory behind it skips this entirely and the first healthy reload
     * does it instead — which is why this is called from the reload path
     * too, alongside [maybePrefillWorkDock].
     */
    private fun maybePrefillDock(apps: List<InstalledApp>) {
        if (dockedAppStore.hasBeenPrefilled) return
        if (apps.isEmpty()) return
        if (dockedAppStore.dockedAppIds.isEmpty()) {
            // Prefill against what this device can actually render (see
            // `deviceRenderableDockIconCount`) so a narrow phone that
            // clamps the rendered row keeps an empty cell for the "+".
            val deviceDockIconCount = deviceRenderableDockIconCount()
            // Reserve one slot for the "+" add-button hint.
            prefillDock(apps, dockedAppStore, (deviceDockIconCount - 1).coerceAtLeast(0))
            // Order matters: `prefillDock` calls `dockedAppStore.dock`,
            // which clears the hint flag. Setting the flag here — after
            // prefill returns — means the flag survives any number of
            // prefill seeds and stays true until the first user dock.
            // Skipped on upgrade installs where `prefillDock` did not
            // run, so existing dock users never see the onboarding hint.
            dockedAppStore.setShowAddButtonHint(
                dockedAppStore.dockedAppIds.size < deviceDockIconCount,
            )
        }
        dockedAppStore.markPrefilled()
    }

    /**
     * Writes [apps] to the metadata snapshot, off the main thread, in a way
     * that cannot leave an older list on disk.
     *
     * Two writes can be in flight at once — cold start's and the first
     * reload's, or two reloads' — and nothing orders their dispatch, so a
     * stale one landing last would make the next launch paint apps that are
     * gone or miss apps that are there. Each write takes the newest snapshot
     * rather than the one its caller held, so which one lands last stops
     * mattering: the disk ends up holding what was published last either
     * way. The lock keeps two writes from interleaving inside the store.
     */
    private fun persistAppMetadata(apps: List<InstalledApp>) {
        latestMetadataSnapshot = apps
        viewModelScope.launch(ioDispatcher) {
            metadataWriteMutex.withLock { appMetadataStore.save(latestMetadataSnapshot) }
        }
    }

    /** One reload's identity, held while it waits for the running reload to finish. */
    private data class ReloadRequest(
        val reason: String,
        val detail: Any?,
        /**
         * True only for a request [runReload] queued for itself after a
         * degraded read. It is what separates continuing one event's
         * recovery from starting a fresh one's — see [degradedReloadAttempts].
         */
        val isRecoveryRetry: Boolean = false,
    )

    /**
     * True while a reload is running or queued behind one. A test seam: a
     * reload spans a worker and the main looper, so a test that hands the
     * load a real dispatcher has no other way to know it has drained — and
     * one that returns mid-reload leaks its worker into whatever runs next.
     */
    @get:VisibleForTesting
    internal val isReloadInFlight: Boolean
        get() = runningReloadJob?.isActive == true || coalescedReloadRequest != null

    /**
     * The body of one reload: re-read `LauncherApps`, republish, persist.
     * Split out of [scheduleReload] so the coalescing above reads as the
     * queue it is.
     *
     * A degraded read (see [loadInstalledApps]) publishes nothing: the
     * previous list is the last one we know to be complete, and a stale list
     * is a far smaller failure than a dock and app list that lose the apps a
     * failed binder transaction couldn't enumerate. The next package event
     * reloads, and the launcher converges then.
     */
    private suspend fun runReload(request: ReloadRequest) {
        val reason = request.reason
        val detail = request.detail
        if (!request.isRecoveryRetry) {
            // A real package event: start this event's recovery over rather
            // than inheriting a previous one's spent budget or its partial
            // reads, which describe a system state one or more events old.
            degradedReloadAttempts = 0
            degradedReloadInventories = emptyMap()
        }
        // Read what this event's earlier attempts established *before*
        // handing off, so the merge below can run on the IO dispatcher
        // without touching the field from another thread.
        val carriedInventories = degradedReloadInventories
        // The merge and the assembly happen inside this block, not after it.
        // `assembleApps` sorts the whole list and runs the disambiguator,
        // rename, badge, icon-override and calendar passes over it; doing
        // that once `withContext` has returned would put all of it on the
        // main thread, so a recovery retry on a device with a large app
        // inventory would cost dropped frames.
        val loadResult = withContext(ioDispatcher) {
            traceBlock("installed_apps_reload") { trace ->
                val readResult = loadInstalledApps()
                    .also { trace.incrementMetric("app_count", it.apps.size.toLong()) }
                if (carriedInventories.isEmpty()) {
                    // Nothing accumulated, so this read is already the whole
                    // answer — the ordinary case, which assembles once inside
                    // `loadInstalledApps` and not again here.
                    return@traceBlock readResult
                }
                // Fold this attempt onto whatever earlier attempts for the
                // same package event established. A reload that failed on
                // the work profile and then failed on the personal one has,
                // between the two, read both — and a complete inventory is a
                // complete inventory however many transactions it took to
                // assemble.
                val mergedInventories = carriedInventories.mergedUnder(
                    listedProfiles = readResult.listedProfiles,
                    attemptInventories = readResult.inventories,
                )
                readResult.copy(
                    // Merged raw and re-assembled, never stitched from
                    // finished lists — see [assembleApps].
                    apps = assembleApps(mergedInventories, readResult.fallbackApps),
                    inventories = mergedInventories,
                    isDegraded = isDegradedAfterMerge(
                        degradedBeyondProfiles = readResult.degradedBeyondProfiles,
                        unreadProfiles = readResult.unreadProfiles,
                        merged = mergedInventories,
                    ),
                    isQuietModeUnknown = mergedInventories.values.any { inventory -> !inventory.isQuietModeKnown },
                )
            }
        }
        // Ahead of the degraded return below, not after it: a degraded read
        // vouches for the paused state no more than it vouches for the app
        // list, and leaving the previous load's answer standing would let a
        // later `setWorkDockEnabled` seed and latch the work dock on a
        // reading this reload could not confirm.
        isQuietModeUnknown = loadResult.isQuietModeUnknown || loadResult.isDegraded
        if (loadResult.isDegraded) {
            degradedReloadInventories = loadResult.inventories
            degradedReloadAttempts++
            // Keep the list already on screen: it is the last one known to
            // be complete, and a truncated read is indistinguishable from
            // every app it could not return having been uninstalled. Not
            // silent — the list is stale until a later attempt or the next
            // package event fixes it, and this line is the only record of why.
            LauncherDebugLog.event(
                "scheduleReload degraded: keeping previous list reason=%s detail=%s apps=%s attempt=%s",
                safe(reason),
                detail,
                installedApps.size,
                degradedReloadAttempts,
            )
            appListEvents.record(
                "reload for ${listOfNotNull(reason, detail).joinToString(" ")} failed, kept ${installedApps.size} apps",
            )
            if (degradedReloadAttempts >= MAX_DEGRADED_RELOAD_ATTEMPTS) {
                // Bounded, because the reloads are serial now: without a
                // bound this would spin a failing enumeration for as long as
                // the failure lasts, one transaction at a time, against the
                // buffer it is failing on.
                LauncherDebugLog.event(
                    "scheduleReload degraded: giving up after %s attempts, list is stale",
                    degradedReloadAttempts,
                )
                return
            }
            if (coalescedReloadRequest != null) {
                // A real package event is already queued and re-reads exactly
                // the state this retry would. Let it, and let it start its own
                // budget — but keep what this event's attempts read, since a
                // profile that answered two attempts ago is still the freshest
                // answer anyone has for it.
                return
            }
            coalescedReloadRequest = ReloadRequest(
                reason = "degradedReloadRetry",
                detail = detail,
                isRecoveryRetry = true,
            )
            // Before the drain loop picks that up, and longer each time:
            // retrying the instant a transaction failed spends another one on
            // the same exhausted buffer.
            delay(DEGRADED_LOAD_RETRY_MILLIS * degradedReloadAttempts)
            return
        }
        // Complete, whether this attempt read it all or a merge did — but
        // only reset the budget when the *paused state* is known too. The
        // tail of this function keeps recovering for a guessed paused state
        // alone, and resetting here would hand it a fresh budget on every
        // pass: the bound would never be reached and a work profile whose
        // quiet-mode read keeps failing would schedule a full app-list read
        // every 300 ms forever, adding to the binder pressure this path
        // exists to contain.
        if (!isQuietModeUnknown) {
            degradedReloadAttempts = 0
            degradedReloadInventories = emptyMap()
        }
        if (coalescedReloadRequest != null) {
            // Another package event landed while this read was on the wire, so
            // this list is a snapshot of the middle of a burst — an upgrade's
            // removal without the add that follows it. Publishing it would be
            // harmless if the queued read always answered, but a degraded one
            // keeps whatever is on screen, which would strand the interim list
            // until some unrelated event. Discard it and let the queued
            // request read the settled state; that is what canceling the
            // predecessor used to buy, before serializing made every reload
            // run to completion.
            LauncherDebugLog.event(
                "scheduleReload superseded: discarding interim read reason=%s detail=%s apps=%s",
                safe(reason),
                detail,
                loadResult.apps.size,
            )
            return
        }
        val loadedApps = loadResult.apps
        installedApps = loadedApps
        refreshAppShortcuts()
        if (!isAppInventoryComplete) {
            // The first healthy read after a degraded cold start. Same
            // "latched rather than dropped" promise the cold-start path
            // makes: whatever the trim deferred while the inventory was
            // unknown runs now.
            isAppInventoryComplete = true
            runDeferredBackgroundTrim()
        }
        // The work-dock prefill skips (without latching) while the work
        // profile is paused, promising a retry "on the next fresh load
        // after the profile is resumed" — and resuming lands here via
        // ACTION_MANAGED_PROFILE_AVAILABLE → scheduleReload, not via
        // another cold start. Latched and guarded internally, so this is
        // a no-op on every reload after the seed (or when the work dock
        // is disabled).
        maybePrefillDock(loadedApps)
        maybePrefillWorkDock(loadedApps)
        refreshLists()
        // Replay any icon-pick queued because cold start hadn't finished. It
        // lands on this list rather than the stale cold-start snapshot, so it
        // cannot write an override file for a component this read dropped.
        drainPendingIconOverrideRequest()
        persistAppMetadata(loadedApps)
        LauncherDebugLog.event(
            "scheduleReload complete reason=%s detail=%s apps=%s",
            safe(reason),
            detail,
            loadedApps.size,
        )
        appListEvents.record("reloaded for ${listOfNotNull(reason, detail).joinToString(" ")}: ${loadedApps.size} apps")
        // Published — and still not finished, when the paused state was
        // guessed. The apps are all here, which is why this ran at all, but
        // the work dock's once-ever seed is gated on a *readable* paused
        // state, so stopping at "the inventory is complete" leaves that seed
        // waiting on some unrelated later event: exactly the staleness this
        // change exists to end, arrived at from the other direction.
        //
        // Queued after the publish rather than before it, so nothing about
        // the list waits on this, and so the superseded check above still
        // sees the slot as this read left it — setting it earlier would make
        // the read discard itself as its own successor.
        //
        // The merged inventories go back into the accumulator because
        // replacing that profile is what fixes the flag: the guess is baked
        // into its apps as well as into the flag, so only a later read of
        // that same profile clears it.
        if (!isQuietModeUnknown) return
        // Incremented before the comparison, exactly as the degraded branch
        // above does it, so `MAX_DEGRADED_RELOAD_ATTEMPTS` counts the same
        // thing on both paths — reads spent on this event, the first one
        // included. Comparing before incrementing would quietly buy one more
        // read here than there.
        degradedReloadAttempts++
        if (degradedReloadAttempts < MAX_DEGRADED_RELOAD_ATTEMPTS && coalescedReloadRequest == null) {
            degradedReloadInventories = loadResult.inventories
            LauncherDebugLog.event(
                "scheduleReload quiet mode guessed: published, retrying attempt=%s",
                degradedReloadAttempts,
            )
            coalescedReloadRequest = ReloadRequest(
                reason = "quietModeRetry",
                detail = detail,
                isRecoveryRetry = true,
            )
            delay(DEGRADED_LOAD_RETRY_MILLIS * degradedReloadAttempts)
        } else {
            // Out of budget, or a real event is already queued and re-reads
            // this anyway. Either way this event's recovery is over, so the
            // budget goes back — and the seed stays deferred rather than
            // being taken on a guess, which is the conservative direction: a
            // work dock seeded from a profile the user cannot open latches
            // for good.
            LauncherDebugLog.event(
                "scheduleReload quiet mode still guessed after %s attempts, seed stays deferred",
                degradedReloadAttempts,
            )
            degradedReloadAttempts = 0
            degradedReloadInventories = emptyMap()
        }
    }

    override fun onCleared() {
        if (launcherAppsCallbackRegistered) {
            try {
                launcherAppsService?.unregisterCallback(launcherAppsCallback)
                LauncherDebugLog.event("LauncherApps.unregisterCallback")
            } catch (exception: RuntimeException) {
                LauncherDebugLog.failure(exception, "LauncherApps.unregisterCallback failed")
            }
            launcherAppsCallbackRegistered = false
        }
        if (managedProfileReceiverRegistered) {
            try {
                app.unregisterReceiver(managedProfileReceiver)
                LauncherDebugLog.event("managedProfileReceiver unregistered")
            } catch (exception: RuntimeException) {
                LauncherDebugLog.failure(exception, "managedProfileReceiver unregister failed")
            }
            managedProfileReceiverRegistered = false
        }
        if (dateChangedReceiverRegistered) {
            try {
                app.unregisterReceiver(dateChangedReceiver)
                LauncherDebugLog.event("dateChangedReceiver unregistered")
            } catch (exception: RuntimeException) {
                LauncherDebugLog.failure(exception, "dateChangedReceiver unregister failed")
            }
            dateChangedReceiverRegistered = false
        }
        // The sink outlives this view model (it is the Application's), so an
        // unremoved listener would keep a torn-down view model reachable and
        // keep updating state nothing renders. One delivery may already be in
        // flight when this returns, by the library's design; the listener only
        // launches on a scope that is already canceled by then, so it is a
        // no-op rather than a leak.
        debugFileSink?.removeCrashListener(crashListener)
        tellyportApps.close()
        super.onCleared()
    }

    internal fun reloadInstalledAppsForTest() {
        scheduleReload("test")
    }

    /**
     * Test seam for the paused-work-profile filter. Robolectric's
     * `ShadowLauncherApps` does not surface a foreign profile that
     * `ShadowUserManager.setQuietModeEnabled` can target, so the only way to
     * exercise the `isWorkApp && isQuietMode` filter that hides paused
     * work apps from every surface is to flip the two fields directly on
     * an existing personal-profile entry and re-derive the public lists.
     * Production code goes through the broadcast receiver -> `scheduleReload`
     * -> `loadInstalledApps` path instead.
     */
    internal fun markAsPausedWorkAppForTest(packageName: String) {
        installedApps = installedApps.map { app ->
            if (app.packageName == packageName) {
                app.copy(isWorkApp = true, isQuietMode = true)
            } else {
                app
            }
        }
        refreshLists()
    }

    /**
     * Test seam mirroring [markAsPausedWorkAppForTest] but for the
     * profile-active branch: marks the matching personal-profile entry as
     * `isWorkApp = true, isQuietMode = false` and re-derives the dependent
     * lists. Used by the work-dock screenshot tests to flip
     * `isWorkProfileActive` true without going through `LauncherApps` (which
     * Robolectric's shadow cannot model for a real managed profile).
     */
    internal fun markAsActiveWorkAppForTest(packageName: String) {
        installedApps = installedApps.map { app ->
            if (app.packageName == packageName) {
                app.copy(isWorkApp = true, isQuietMode = false)
            } else {
                app
            }
        }
        refreshLists()
    }

    /**
     * Test seam that adds a work-profile *clone* of the existing personal
     * entry for [packageName], rather than flipping the personal entry's
     * profile flag. Mirrors the on-device shape where popular apps (Gmail,
     * Calendar, etc.) are installed in both profiles: the personal copy
     * stays in the main app list, and the cloned work copy carries
     * `isWorkApp = true` plus the supplied [workUser] handle so its
     * [InstalledApp.id] is distinct from the personal copy's id (the id
     * folds in `user.hashCode()`). No-op when no personal entry for the
     * given package exists yet.
     */
    internal fun addWorkProfileCopyForTest(packageName: String, workUser: UserHandle) {
        val personal = installedApps.firstOrNull { app ->
            app.packageName == packageName && !app.isWorkApp
        } ?: return
        if (installedApps.any { app -> app.packageName == packageName && app.isWorkApp }) return
        val clone = personal.copy(
            user = workUser,
            isWorkApp = true,
            isQuietMode = false,
        )
        installedApps = installedApps + clone
        refreshLists()
    }

    /**
     * Called by the UI once the Home screen has fully drawn its app list and
     * the soft keyboard is in place (or a fallback timeout has elapsed).
     * Publishes `isHomeReady` for downstream consumers (e.g. MainActivity's
     * deferred `AppWidgetHost.startListening`) and triggers the deferred first
     * agenda load on the IO dispatcher when the Agenda page is enabled.
     * Idempotent.
     */
    fun onHomeReady() {
        if (_uiState.value.isHomeReady) return
        _uiState.update { it.copy(isHomeReady = true) }
        LauncherDebugLog.event("onHomeReady published")
        triggerInitialAgendaLoadIfEnabled(reason = "homeReady")
        // Same deferral rationale as the agenda load: the content-search
        // indices are cold-start-adjacent IO, so they wait for home-ready
        // rather than competing with the app list on Dispatchers.IO.
        refreshContentSearchIndices(reason = "homeReady")
    }

    private fun triggerInitialAgendaLoadIfEnabled(reason: String) {
        val state = _uiState.value
        if (initialAgendaTriggered || !state.isHomeReady || !state.isAgendaEnabled) return
        initialAgendaTriggered = true
        LauncherDebugLog.event("%s starting deferred agenda load", safe(reason))
        loadAgendaAsync(reason = reason, traceName = "agenda_initial_load")
    }

    fun setQuery(query: String) {
        // Query-only refresh: dock / recents / hidden lists don't
        // depend on the query, and rebuilding them on every keystroke produces
        // fresh list references that recompose unrelated UI for nothing. The
        // worst case is backspace, which grows the result set back toward the
        // full app list and made the lag user-visible.
        _uiState.update { state -> state.copy(query = query) }
        refreshFilteredApps()
    }

    fun showAgenda() {
        if (!_uiState.value.isAgendaEnabled) {
            LauncherDebugLog.event("showAgenda ignored; agenda disabled")
            return
        }
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Agenda,
                isRecentsOpen = false,
            )
        }
        logState("showAgenda")
        loadAgendaAsync(reason = "showAgenda", traceName = "agenda_load")
    }

    fun showWidgets() {
        showWidgets(_uiState.value.lastWidgetPage)
    }

    fun showWidgets(pageIndex: Int) {
        _uiState.update { state ->
            val clamped = pageIndex.coerceInWidgetPages(state.widgetPages)
            state.copy(
                destination = LauncherDestination.Widgets(clamped),
                lastWidgetPage = clamped,
                isRecentsOpen = false,
            )
        }
        logState("showWidgets")
    }

    fun setRecentsOpen(isOpen: Boolean) {
        if (_uiState.value.isRecentsOpen == isOpen) return
        _uiState.update { it.copy(isRecentsOpen = isOpen) }
        logState("setRecentsOpen=%s", isOpen)
    }

    fun requestShowKeyboard() {
        // The soft keyboard owns the reserved slot, so an explicit request to
        // show it closes the user-opened recents tray right away — otherwise
        // the force-shown bar lingers over the keyboard's grow for the frame or
        // two before its insets register. Covers a pull-up that requests the
        // keyboard straight from an open tray.
        _uiState.update { it.copy(isRecentsOpen = false) }
        val emitted = _keyboardShowRequests.tryEmit(Unit)
        LauncherDebugLog.event("requestShowKeyboard emitted=%s", emitted)
    }

    fun setHomeLandscapeTier(tier: HomeLandscapeTier) {
        if (_uiState.value.homeLandscapeTier == tier) return
        _uiState.update { it.copy(homeLandscapeTier = tier) }
        // The filtered list depends on the tier in two ways, so it has to be
        // recomputed when the tier flips — e.g. rotating a phone into or out of
        // cramped landscape. (1) The dock-dedupe in `excludedFromAppList`: the
        // Compact state hides the docks, so their apps must reappear in the
        // list. (2) `effectiveAppListSortOrder`: the Compact state always sorts
        // by usage regardless of the persisted "Sort apps by" choice, so the
        // data ordering changes when entering/leaving Compact under a non-usage
        // sort.
        refreshFilteredApps()
        LauncherDebugLog.event("setHomeLandscapeTier tier=%s", tier)
    }

    /**
     * Pushed from the Compose layer: true while the keyboard is up in the
     * landscape `DockNoKeyboard` tier, where raising the keyboard hides the
     * dock. The filtered list has to be recomputed when it flips so the
     * dock-dedupe in [excludedFromAppList] follows the dock — docked apps
     * reappear in the list while the dock is suppressed, then re-dedupe once
     * the keyboard is dismissed and the dock returns.
     */
    fun setDockSuppressedByKeyboard(suppressed: Boolean) {
        if (_uiState.value.dockSuppressedByKeyboard == suppressed) return
        _uiState.update { it.copy(dockSuppressedByKeyboard = suppressed) }
        refreshFilteredApps()
        LauncherDebugLog.event("setDockSuppressedByKeyboard=%s", suppressed)
    }

    fun setKeyboardReservation(reservation: KeyboardReservation) {
        val coerced = reservation.copy(bottomPx = reservation.bottomPx.coerceAtLeast(0))
        if (_uiState.value.keyboardReservation == coerced) return
        dockSettingsStore.keyboardReservation = coerced
        _uiState.update { it.copy(keyboardReservation = coerced) }
        refreshFilteredApps()
        LauncherDebugLog.event(
            "setKeyboardReservation bottomPx=%s source=%s config=%s",
            coerced.bottomPx,
            coerced.source,
            coerced.configFingerprint,
        )
    }

    fun setKeyboardFloating(isFloating: Boolean) {
        if (_uiState.value.isKeyboardFloating == isFloating) return
        dockSettingsStore.isKeyboardFloating = isFloating
        _uiState.update { it.copy(isKeyboardFloating = isFloating) }
        logState("setKeyboardFloating=%s", isFloating)
    }

    fun requestShowKeyboardOnHomeResume() {
        val state = _uiState.value
        if (
            state.destination is LauncherDestination.Home &&
            !state.isSettingsOpen &&
            !state.isAddingWidget &&
            state.isKeyboardAutoShown &&
            state.homeLandscapeTier == HomeLandscapeTier.Full
        ) {
            requestShowKeyboard()
        } else {
            LauncherDebugLog.event(
                "requestShowKeyboardOnHomeResume skipped destination=%s settings=%s addingWidget=%s autoShown=%s tier=%s",
                state.destination,
                state.isSettingsOpen,
                state.isAddingWidget,
                state.isKeyboardAutoShown,
                state.homeLandscapeTier,
            )
        }
    }

    /**
     * Drops the transient Home surfaces — the open bottom bar (recents) and the
     * in-list contact-actions mode — when the launcher is resumed to Home, so
     * returning from another app starts on a clean Home rather than carrying a
     * stale open bar or a half-finished contact's action list back.
     */
    fun closeSecondaryTrayOnResume() {
        val state = _uiState.value
        if (state.destination !is LauncherDestination.Home || state.isSettingsOpen || state.isAddingWidget) return
        // A contact permission prompt (CALL_PHONE / WRITE_CONTACTS) resumes the
        // launcher through this same path, but the user hasn't left the contact
        // flow — the parked action still owns the open contact and its re-resolve
        // (e.g. a first-use default-number write that keeps the picker open with
        // the new default on top). Leave the mode and any in-flight resolve alone;
        // only close a stale open tray, as this method always did.
        //
        // The third flag covers the gap the parked-number checks leave on the
        // granted path: the permission result is dispatched before onResume, and
        // it clears pendingCallAction before starting the placement, so by the
        // time this runs the only trace of the still-unfinished Call tap is the
        // placement itself. Superseding its token here would discard its result
        // — and with it the dialer fallback owed when Telecom won't take the
        // call. It is deliberately not "any placement in flight": all three of
        // these mean "the user never actually left", and a resume from Overview
        // or a notification while an ordinary tap's placement is pending is the
        // user leaving, which should supersede it like any other navigation.
        if (pendingWriteContactsAction != null || pendingCallAction != null || isPlacingPermissionGrantedCall) {
            if (state.isRecentsOpen) {
                _uiState.update { it.copy(isRecentsOpen = false) }
                LauncherDebugLog.event("closeSecondaryTrayOnResume tray-only (permission pending)")
            }
            return
        }
        // Genuine resume to Home: cancel any in-flight contact resolve — even one
        // that hasn't published its mode yet — so a slow resolve returning after
        // this reset can't pop stale contact actions onto the clean Home. Harmless
        // when nothing is resolving.
        contactResolveToken++
        // Drop the mode if it's showing, clearing the channel-filter text it left
        // in `query` (typing in the mode filters the channels via `query`) so resume
        // lands on a clean empty search rather than the app list filtered to stale
        // channel text. A plain search query with no mode open is left untouched.
        val hadMode = state.contactActionsMode != null
        val clearFilter = hadMode && state.query.isNotEmpty()
        _uiState.update {
            it.copy(
                isRecentsOpen = false,
                contactActionsMode = null,
                query = if (hadMode) "" else it.query,
            )
        }
        if (clearFilter) refreshFilteredApps()
        LauncherDebugLog.event("closeSecondaryTrayOnResume hadMode=%s", hadMode)
    }

    fun showWidgetPicker(
        pageIndex: Int = _uiState.value.lastWidgetPage,
        addToNewPageAfterSelection: Boolean = false,
    ) {
        pendingWidgetPlacement = PendingWidgetPlacement(
            pageIndex = pageIndex.coerceInWidgetPages(_uiState.value.widgetPages),
            addToNewPageAfterSelection = addToNewPageAfterSelection,
        )
        _uiState.update {
            val clamped = pageIndex.coerceInWidgetPages(it.widgetPages)
            it.copy(
                destination = LauncherDestination.Widgets(clamped),
                lastWidgetPage = clamped,
                isAddingWidget = true,
                isLoadingAvailableWidgets = true,
                availableWidgets = emptyList(),
            )
        }
        logState("showWidgetPicker loading")
        loadWidgetPickerProviders()
    }

    /**
     * Opens the add-widget picker inside Home's widget slot, in edit mode, so
     * the selected widget joins Home's own set (see [addWidget]) rather than a
     * carousel widget page.
     */
    fun showHomeWidgetPicker() {
        pendingWidgetPlacement = PendingWidgetPlacement(
            pageIndex = _uiState.value.lastWidgetPage,
            addToNewPageAfterSelection = false,
            toHome = true,
        )
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Home,
                isSettingsOpen = false,
                isEditingHomeWidgets = true,
                isAddingWidget = true,
                isLoadingAvailableWidgets = true,
                availableWidgets = emptyList(),
            )
        }
        logState("showHomeWidgetPicker loading")
        loadWidgetPickerProviders()
    }

    private fun loadWidgetPickerProviders() {
        viewModelScope.launch {
            val providers = withContext(ioDispatcher) { loadAvailableWidgets() }
            _uiState.update { state ->
                if (!state.isAddingWidget) {
                    state
                } else {
                    state.copy(
                        availableWidgets = providers,
                        isLoadingAvailableWidgets = false,
                    )
                }
            }
            logState("showWidgetPicker loaded")
        }
    }

    fun setHomeWidgetsShown(isShown: Boolean) {
        dockSettingsStore.isHomeWidgetsShown = isShown
        if (!isShown && pendingWidgetPlacement?.toHome == true) pendingWidgetPlacement = null
        _uiState.update {
            it.copy(
                isHomeWidgetsShown = isShown,
                isEditingHomeWidgets = it.isEditingHomeWidgets && isShown,
                isAddingWidget = it.isAddingWidget && (isShown || it.destination !is LauncherDestination.Home),
            )
        }
        logState("setHomeWidgetsShown=%s", isShown)
    }

    /**
     * Turns kiosk mode on or off. Turning it on drops any typed query, open
     * contact and open recents bar, so leaving kiosk mode later lands on a
     * clean Home rather than on whatever was mid-way when it was enabled.
     */
    fun setKioskMode(enabled: Boolean) {
        dockSettingsStore.isKioskMode = enabled
        val hadQuery = _uiState.value.query.isNotEmpty()
        if (enabled && _uiState.value.contactActionsMode != null) contactResolveToken++
        _uiState.update {
            if (enabled) {
                it.copy(
                    isKioskMode = true,
                    isKioskSteppedOut = false,
                    query = "",
                    contactActionsMode = null,
                    isRecentsOpen = false,
                )
            } else {
                it.copy(isKioskMode = false, isKioskSteppedOut = false)
            }
        }
        // "Lock screen automatically" goes with it, so turning kiosk mode back
        // on never asks for the grant; MainActivity gives that back.
        if (!enabled && _uiState.value.isKioskLock) setKioskLock(false)
        if (enabled && hadQuery) refreshFilteredApps()
        logState("setKioskMode=%s", enabled)
    }

    /**
     * Turns kiosk mode's "Lock screen automatically" on or off. MainActivity
     * asks for the device admin grant first and only calls this with true once
     * it is held; a grant removed in Android's settings turns it back off.
     */
    fun setKioskLock(enabled: Boolean) {
        dockSettingsStore.isKioskLock = enabled
        _uiState.update { it.copy(isKioskLock = enabled) }
        logState("setKioskLock=%s", enabled)
    }

    /**
     * The kiosk display's hold: shows the normal Home for a while, kiosk mode
     * staying on, so using the device needs no trip to Settings and back.
     * [returnToKiosk] brings the display back.
     */
    fun stepOutOfKiosk() {
        if (!_uiState.value.isKioskMode) return
        _uiState.update { it.copy(isKioskSteppedOut = true) }
        logState("stepOutOfKiosk")
    }

    /**
     * Brings the kiosk display back after [stepOutOfKiosk] or over Settings,
     * on a fresh Home underneath, as a HOME press would leave it. Never in the
     * middle of editing Home's widgets, which is left to finish with Done.
     */
    fun returnToKiosk() {
        val state = _uiState.value
        if (!state.isKioskMode || state.isEditingHomeWidgets) return
        if (!state.isKioskSteppedOut && !state.isSettingsOpen) return
        _uiState.update { it.copy(isKioskSteppedOut = false) }
        returnToLauncherHome()
        logState("returnToKiosk")
    }

    /**
     * Turns kiosk mode's "Wake up using camera" on or off. MainActivity
     * requests the camera permission first and only calls this with true once
     * it is granted; a revoked permission turns it back off on resume.
     */
    fun setKioskDimWhenIdle(enabled: Boolean) {
        dockSettingsStore.isKioskDimWhenIdle = enabled
        _uiState.update { it.copy(isKioskDimWhenIdle = enabled) }
        logState("setKioskDimWhenIdle=%s", enabled)
    }

    /** Turns kiosk mode's "Blank at night" on or off. */
    fun setKioskBlankAtNight(enabled: Boolean) {
        dockSettingsStore.isKioskBlankAtNight = enabled
        _uiState.update { it.copy(isKioskBlankAtNight = enabled) }
        logState("setKioskBlankAtNight=%s", enabled)
    }

    /** Turns kiosk mode's "Blank when idle" on or off. */
    fun setKioskBlankWhenIdle(enabled: Boolean) {
        dockSettingsStore.isKioskBlankWhenIdle = enabled
        _uiState.update { it.copy(isKioskBlankWhenIdle = enabled) }
        logState("setKioskBlankWhenIdle=%s", enabled)
    }

    /** Turns kiosk mode's "Wake up using light level" on or off. */
    fun setKioskWakeOnLight(enabled: Boolean) {
        dockSettingsStore.isKioskWakeOnLight = enabled
        _uiState.update { it.copy(isKioskWakeOnLight = enabled) }
        logState("setKioskWakeOnLight=%s", enabled)
    }

    /** Sets the light level, in lux, that "Wake up using light level" counts as lit; kept in range, in whole lux. */
    fun setKioskLightWakeLux(lux: Float) {
        val level = kioskLightWakeLux(lux)
        dockSettingsStore.kioskLightWakeLux = level
        _uiState.update { it.copy(kioskLightWakeLux = level) }
        logState("setKioskLightWakeLux=%s", level)
    }

    /** Sets when "Blank at night" starts and ends, in minutes after local midnight. */
    fun setKioskBlankWindow(startMinutes: Int, endMinutes: Int) {
        val start = startMinutes.coerceIn(0, KIOSK_MINUTES_PER_DAY - 1)
        val end = endMinutes.coerceIn(0, KIOSK_MINUTES_PER_DAY - 1)
        dockSettingsStore.kioskBlankStartMinutes = start
        dockSettingsStore.kioskBlankEndMinutes = end
        _uiState.update { it.copy(kioskBlankStartMinutes = start, kioskBlankEndMinutes = end) }
        // The times stay in the log (maintainer's call): they are what explains
        // a display that went dark when someone didn't expect it to.
        logState("setKioskBlankWindow=%s-%s", start, end)
    }

    /**
     * Closes Settings (if open) and puts Home's widget slot into edit mode.
     * A typed query or an open contact would keep the app list (or the
     * contact's actions) over the widget slot, so both are cleared — Settings
     * preserves them, so arriving from there is the case that hits this.
     */
    fun startEditingHomeWidgets() {
        val state = _uiState.value
        val hadQuery = state.query.isNotEmpty()
        if (state.isHomeWidgetsShown && state.contactActionsMode != null) contactResolveToken++
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Home,
                isSettingsOpen = false,
                isEditingHomeWidgets = it.isHomeWidgetsShown,
                query = if (it.isHomeWidgetsShown) "" else it.query,
                contactActionsMode = if (it.isHomeWidgetsShown) null else it.contactActionsMode,
            )
        }
        if (hadQuery && state.isHomeWidgetsShown) refreshFilteredApps()
        logState("startEditingHomeWidgets")
    }

    /** Leaves Home widget edit mode, closing a Home add-widget picker with it. */
    fun stopEditingHomeWidgets() {
        if (!_uiState.value.isEditingHomeWidgets) return
        val closesPicker = pendingWidgetPlacement?.toHome == true
        if (closesPicker) pendingWidgetPlacement = null
        _uiState.update {
            it.copy(
                isEditingHomeWidgets = false,
                isAddingWidget = it.isAddingWidget && !closesPicker,
                isLoadingAvailableWidgets = it.isLoadingAvailableWidgets && !closesPicker,
            )
        }
        logState("stopEditingHomeWidgets")
    }

    /** Whether the add in flight targets Home's own widget set (saved across process death). */
    val isPendingWidgetForHome: Boolean
        get() = pendingWidgetPlacement?.toHome == true

    /**
     * Re-seeds a Home add's target after the activity restored its saved
     * state: a process death discards [pendingWidgetPlacement] while the
     * bind / configure result can still arrive. Edit mode, where every Home
     * add starts, is restored with it. A placement this ViewModel still holds
     * (a plain configuration change) is left alone.
     */
    fun restoreHomeWidgetPlacement() = restorePendingWidgetPlacement(toHome = true, defaultSpan = null)

    /**
     * The general form of [restoreHomeWidgetPlacement]: re-seeds whatever of
     * the in-flight add's placement the activity saved — its Home target and
     * the picked provider's starting width ([rememberSelectedWidgetWidth]) —
     * after a process death discarded [pendingWidgetPlacement]. A placement
     * this ViewModel still holds is left alone, and nothing is seeded when
     * there is nothing to restore.
     */
    fun restorePendingWidgetPlacement(toHome: Boolean, defaultSpan: Int?) {
        if (pendingWidgetPlacement != null || (!toHome && defaultSpan == null)) return
        pendingWidgetPlacement = PendingWidgetPlacement(
            pageIndex = _uiState.value.lastWidgetPage,
            addToNewPageAfterSelection = false,
            toHome = toHome,
            defaultSpan = defaultSpan?.takeIf { it in 1 until WIDGET_GRID_COLUMNS },
        )
        // A Home add was started from Home's edit mode, so resume there.
        if (toHome) _uiState.update { it.copy(isEditingHomeWidgets = it.isHomeWidgetsShown) }
        LauncherDebugLog.event("restorePendingWidgetPlacement home=%s span=%s", toHome, defaultSpan)
    }

    /** The in-flight add's picked starting width, saved across process death. */
    val pendingWidgetDefaultSpan: Int?
        get() = pendingWidgetPlacement?.defaultSpan

    /**
     * Records the width the widget the user just picked asks for, so the add
     * that follows its bind places it at that width from its first frame. The
     * picker already holds the provider's metadata, so nothing has to be
     * looked up after the bind (where a late-resolving binding could leave it
     * unknown, and where the widget would first flash at full width). The
     * platform's cells map one-to-one onto the four grid columns; a provider
     * asking for no target width, or a full row or more, stays full width.
     */
    fun rememberSelectedWidgetWidth(targetCellWidth: Int) {
        val placement = pendingWidgetPlacement ?: return
        pendingWidgetPlacement = placement.copy(
            defaultSpan = targetCellWidth.takeIf { it in 1 until WIDGET_GRID_COLUMNS },
        )
    }

    fun hideWidgetPicker() {
        pendingWidgetPlacement = null
        _uiState.update { it.copy(isAddingWidget = false, isLoadingAvailableWidgets = false) }
        logState("hideWidgetPicker")
    }

    fun showHome() {
        _uiState.update { it.copy(destination = LauncherDestination.Home) }
        logState("showHome")
    }

    fun returnToLauncherHome() {
        pendingWidgetPlacement = null
        // A HOME press / relaunch is a fresh start, so drop the in-list
        // contact-actions mode too (it lives in Home state): otherwise the
        // app-list slot would still show that contact's actions after the reset,
        // and Back could restore the pre-contact query this clears. Invalidate any
        // in-flight resolve so it can't re-open the mode after the reset.
        contactResolveToken++
        val hadQuery = _uiState.value.query.isNotEmpty()
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Home,
                isSettingsOpen = false,
                isAddingWidget = false,
                isLoadingAvailableWidgets = false,
                isEditingHomeWidgets = false,
                isRecentsOpen = false,
                query = "",
                contactActionsMode = null,
            )
        }
        _homeReturnEvents.tryEmit(Unit)
        // Clearing the query has to rebuild the filtered list so the app list
        // matches the now-empty search field. Skip the rebuild when nothing was
        // typed so a plain home press on an already-empty Home doesn't churn
        // filteredApps (and recompose the list) for nothing.
        if (hadQuery) refreshFilteredApps()
        logState("returnToLauncherHome")
    }

    fun refreshPermissionDrivenUi() {
        LauncherDebugLog.event("refreshPermissionDrivenUi destination=%s", _uiState.value.destination)
        // RoleManager.isRoleHeld is a synchronous Binder IPC; run it on
        // ioDispatcher so returning to Home never blocks onResume.
        homeRoleCheckJob?.cancel()
        homeRoleCheckJob = viewModelScope.launch {
            val isDefaultLauncher = withContext(ioDispatcher) {
                app.getSystemService<RoleManager>()?.isRoleHeld(RoleManager.ROLE_HOME) ?: false
            }
            // Logged, not just published to the UI. When the launcher is reported
            // missing from Home, the first thing to establish is whether the home
            // role was actually lost or whether the launcher simply was not brought
            // up while still holding it — two different failures that look identical
            // to the user. The value was already being read here for the Settings
            // button; without a log line, a bug report could not answer the
            // question, and the answer is not recoverable after the fact. A boolean,
            // so it carries to the Crashlytics mirror.
            LauncherDebugLog.event("homeRoleHeld=%s", isDefaultLauncher)
            _uiState.update { it.copy(isDefaultLauncher = isDefaultLauncher) }
            // Pinned shortcuts are readable only while this launcher holds the
            // home role, and no package or shortcut event marks gaining or losing
            // it, so a change seen here reloads the list to add or drop them. The
            // first reading only records the baseline: the cold-start load
            // already read under it.
            val previousHomeRoleHeld = lastHomeRoleHeld
            lastHomeRoleHeld = isDefaultLauncher
            if (previousHomeRoleHeld != null && previousHomeRoleHeld != isDefaultLauncher) {
                scheduleReload("homeRoleChanged")
            }
        }
        if (_uiState.value.destination is LauncherDestination.Agenda) {
            refreshAgenda()
        }
        // Auto-reset (or a settings restore) may have revoked a source's
        // permission while its toggle is persisted on — coerce the toggles
        // first so the refresh below never queries a permission-less source.
        coerceContentSearchSettingsToPermissions()
        // Re-read contacts / calendar on every resume so edits made in the
        // Contacts or Calendar app while the launcher was backgrounded show up
        // in the next typed search. No-op unless a source is enabled.
        refreshContentSearchIndices(reason = "resume")
        // Tellyport may have been installed or removed, or its profiles
        // changed, while the launcher was away.
        refreshTellyport("resume")
    }

    /**
     * Persists currently-cached icon bitmaps for the dock and the top-N most-launched
     * apps so the next cold start can restore them ahead of the first frame. Called from
     * `MainActivity.onStop` because by then the user has typically scrolled the app list
     * and dock enough that the priority icons are warm in `AppIconLoader`'s cache, and
     * the launcher is about to be backgrounded so the IO is not on a user-visible path.
     */
    fun persistIconSnapshot() {
        if (!isAppInventoryComplete) {
            // Not just "is the list empty": the synchronous metadata prefill
            // populates `installedApps` with personal-profile apps first while
            // cached work apps and the fresh `LauncherApps` load run on IO. So a
            // non-empty list here can still be missing work apps (or newly
            // installed apps), and the priority set derived from it would omit
            // them -- pruning their restored icons off disk on the way past. An
            // incomplete load means "we don't know what's installed", not
            // "nothing is worth keeping". A degraded load counts as incomplete
            // for the same reason: it publishes a list that is missing whatever
            // profile failed to enumerate, so pruning against it would drop
            // that profile's icons on a failure the launcher is still
            // recovering from.
            LauncherDebugLog.event("persistIconSnapshot skipped: fresh load incomplete")
            return
        }
        if (installedApps.isEmpty()) {
            LauncherDebugLog.event("persistIconSnapshot skipped: no installed apps")
            return
        }
        if (!iconSnapshotRestoreComplete) {
            // The deferred restore hasn't populated AppIconLoader yet, so
            // cacheSnapshot() can't represent any previously persisted icons:
            // calling IconSnapshotStore.save with that partial set would prune
            // them. Skip this save and let the next onStop after the restore
            // refresh the on-disk snapshot.
            LauncherDebugLog.event("persistIconSnapshot skipped: snapshot restore in flight")
            return
        }
        val priorityIds = priorityIconCacheIds(includeDynamicCalendar = false)
        val snapshots = AppIconLoader.cacheSnapshot()
            // Pinned shortcuts' icons stay in memory only: the snapshot
            // directory is backed up with the rest of filesDir, and a page's
            // icon (a favicon) can identify the page. They re-resolve on a
            // cold start like any icon outside the priority set.
            .filterKeys { key -> key.id in priorityIds && !isPinnedShortcutCacheId(key.id) }
            .map { (key, bitmap) ->
                IconSnapshotStore.Snapshot(id = key.id, sizePx = key.sizePx, bitmap = bitmap)
            }
        LauncherDebugLog.event("persistIconSnapshot priority=%s snapshots=%s", priorityIds.size, snapshots.size)
        // An empty snapshots list still goes through to IconSnapshotStore.save so its
        // prune contract runs and orphan files left behind by undocking + resetting
        // launch counts get cleaned up. The renderer state is captured here, alongside
        // the cacheSnapshot() harvest it describes, not inside the IO coroutine.
        val rendererState = currentIconRendererState()
        viewModelScope.launch(ioDispatcher) { iconSnapshotStore.save(snapshots, rendererState) }
    }

    /**
     * Drops every cached icon outside the priority set -- the same dock + most
     * launched apps [persistIconSnapshot] writes to disk.
     *
     * `AppIconLoader`'s budget is 24 MB, sized so scrolling a long app list
     * never re-rasterizes. That is the right size while the launcher is on
     * screen and the wrong one once it is not: the bitmaps stay resident in
     * the background and cached states, where nothing can paint them. Play
     * measures bitmap memory usage in exactly those states from February 2027.
     *
     * Called after [persistIconSnapshot] rather than before it. That harvests
     * the priority set out of the cache, so trimming first would hand it a
     * partial set and prune icons off disk that belong there.
     *
     * The priority set is the same one used for the snapshot deliberately:
     * what is worth keeping warm in memory and what is worth persisting are
     * the same question, and two lists would drift apart.
     */
    fun trimIconCacheToPriority() {
        if (!isAppInventoryComplete ||
            installedApps.isEmpty() ||
            !iconSnapshotRestoreComplete
        ) {
            // Same guards as persistIconSnapshot: without a completed load the
            // priority set is "we do not know yet", not "nothing matters", and
            // trimming to it would drop everything.
            //
            // `isAppInventoryComplete` is the load-shaped one and it is not
            // redundant with the emptiness check. The synchronous metadata
            // prefill fills `installedApps` with personal-profile apps first
            // while cached work apps and the fresh load run on IO, so in the
            // window before the fresh load lands the list is non-empty yet may
            // still be missing work apps -- and `priorityIconCacheIds` filters
            // through that list, so even a work-docked app's id drops out.
            // Trimming there would evict exactly the restored work icons the
            // snapshot existed to keep warm. A degraded load leaves the same
            // gap -- it publishes without the profile it could not read -- so
            // it does not make the inventory known either.
            // Latched rather than dropped: whichever of the two initialization jobs
            // is outstanding retries this once it lands, so the saving is deferred
            // rather than lost. Leaving the launcher during its own startup is
            // exactly when the process then sits in the states Play measures.
            pendingBackgroundTrim = true
            LauncherDebugLog.event("trimIconCacheToPriority deferred: state incomplete")
            return
        }
        pendingBackgroundTrim = false
        // Unlike the snapshot, this keeps dynamic calendar icons -- see
        // [priorityIconCacheIdsFor] for why memory and disk differ on exactly this.
        val priorityIds = priorityIconCacheIds(includeDynamicCalendar = true)
        val before = AppIconLoader.cacheSnapshot().size
        val beforeBytes = AppIconLoader.cacheBytes()
        AppIconLoader.retainOnly(priorityIds)
        val after = AppIconLoader.cacheSnapshot().size
        val afterBytes = AppIconLoader.cacheBytes()
        // The byte figures are the point of this line: `afterBytes` is what the
        // process carries into the background and cached states, which is the
        // number Play actually measures. Entry counts alone can't say that --
        // an icon's cost varies by density and by rendered size.
        LauncherDebugLog.event(
            "trimIconCacheToPriority priority=%s entries %s -> %s bytes %s -> %s (freed %s)",
            priorityIds.size,
            before,
            after,
            beforeBytes,
            afterBytes,
            beforeBytes - afterBytes,
        )
    }

    /**
     * Runs a trim that was deferred because the app inventory was not known yet.
     *
     * Called from the tail of each initialization job rather than from a timer: the
     * two of them are precisely what the guard was waiting on, so the second one to
     * finish is the earliest moment the retry can succeed.
     *
     * Safe against trimming a visible launcher because the latch is cleared by
     * [onLauncherVisible] -- a user who comes back while the load is still in flight
     * cancels the deferred trim rather than racing it.
     */
    private fun runDeferredBackgroundTrim() {
        if (!pendingBackgroundTrim) return
        LauncherDebugLog.event("runDeferredBackgroundTrim retrying")
        trimIconCacheToPriority()
    }

    /**
     * The launcher is on screen again, so any deferred background trim is moot: the
     * cache is back to doing the job its foreground budget is sized for.
     */
    fun onLauncherVisible() {
        launcherVisible = true
        pendingBackgroundTrim = false
    }

    /**
     * The UI reporting the pixel sizes it renders each surface at, so a size change can
     * retire the keys it orphaned.
     *
     * A layout or icon-size setting change is what that looks like from here: the old
     * sizes are dead keys nothing will read again, and the surfaces now on screen
     * reload at the new ones on demand.
     */
    fun onRenderedIconSizes(listPx: Int, dockPx: Int, folderPx: Int) {
        val sizes = RenderedIconSizes(listPx = listPx, dockPx = dockPx, folderPx = folderPx)
        if (sizes == renderedIconSizes) return
        val previous = renderedIconSizes
        renderedIconSizes = sizes
        // Retire the sizes this change orphaned. They are dead keys -- nothing will
        // read them again -- but they still occupy the cache's byte budget, so leaving
        // them lets a cache filled at the old size evict icons that are on screen at
        // the new one. Only sizes this tuple used are dropped: other surfaces (a menu
        // icon, a folder merge preview) render sizes of their own that this has no
        // business evicting.
        LauncherDebugLog.event(
            "onRenderedIconSizes list=%s dock=%s folder=%s",
            listPx,
            dockPx,
            folderPx,
        )
        val retired = if (previous == null) {
            emptySet()
        } else {
            setOf(previous.listPx, previous.dockPx, previous.folderPx) -
                setOf(sizes.listPx, sizes.dockPx, sizes.folderPx)
        }
        if (retired.isEmpty()) return
        // Retirement happens off the main thread. This runs from a composition effect
        // on Main, and dragging the icon-size slider reports a new tuple per notch --
        // each one scanning a cache that may hold hundreds of entries under a lock,
        // right beside the preview the drag is animating.
        viewModelScope.launch {
            // `retired` was computed at call time, and the sizes can cycle back while
            // this job waits for the dispatcher. Dragging the slider off a notch and
            // back (A -> B -> A) leaves a queued job holding A's sizes as retired, by
            // which point A is current again and its icons have reloaded -- evicting
            // them then drops what is on screen, and a stop landing in that window
            // writes a snapshot missing them, so the placeholders survive into the next
            // cold start. So the live tuple is re-read here, inside the hop and as late
            // as possible, rather than at the call site: a check made before the hop is
            // exactly the stale one this is guarding against.
            //
            // A re-check rather than canceling the previous job: A -> B -> C retires
            // A's sizes and then B's, and canceling the first would leak A's for the
            // life of the process.
            val evicted = withContext(ioDispatcher) {
                val live = renderedIconSizes
                val stillRetired = if (live == null) {
                    retired
                } else {
                    retired - setOf(live.listPx, live.dockPx, live.folderPx)
                }
                stillRetired.also { sizes -> if (sizes.isNotEmpty()) AppIconLoader.evictSizes(sizes) }
            }
            if (evicted.isEmpty()) {
                LauncherDebugLog.event("onRenderedIconSizes retirement skipped: sizes back in use")
                return@launch
            }
            LauncherDebugLog.event("onRenderedIconSizes retired sizes=%s", evicted.size)
        }
    }

    fun onLauncherHidden() {
        launcherVisible = false
        launchBounceDetector.onLauncherHidden(SystemClock.elapsedRealtime())
    }

    /**
     * The app list in the order Home renders it, which is what decides the icons the
     * user sees before they type anything.
     *
     * Read off the rendered state rather than rebuilt from the dock stores. The stores
     * keep their occupants when a dock is switched off, and they know nothing about
     * which surfaces are drawn -- so a set built from them can name icons no visible
     * surface will ever read. The state is what the UI actually paints, so an order
     * built from it cannot drift from what is on screen.
     *
     * Ordered by the list's *own* comparator rather than a second one written beside
     * it. Ranking by launch count matches the screen only under a Usage sort; under an
     * alphabetical one the first visible rows are precisely the ones such a ranking
     * puts last. The reversed variants share their forward counterpart's data ordering
     * (the flip is `reverseLayout` in the UI) and index 0 renders at the visual bottom
     * under it, so the head of this list is on screen either way.
     *
     * Pinned apps float to the head of the list in every state, so they head this order
     * too -- in *grid-rank* order, via the same two helpers the rendered list uses,
     * because the stores' raw `dockedAppIds` is insertion order and the two disagree the
     * moment a user rearranges their dock.
     */
    internal fun renderedAppListOrder(): List<InstalledApp> {
        // The same availability filter the list pass uses. A hidden app is on no
        // surface, and a paused profile's app cannot be resolved at all -- so neither
        // can be what the user is looking at.
        val hidden = hiddenAppStore.hiddenAppIds
        val available = installedApps
            .filter { installed -> installed.id !in hidden && !installed.isQuietMode }
        val state = _uiState.value
        // The union of both docks, unconditionally, rather than
        // `floatingDockedIdsForState`'s answer: personal pins float in every state
        // anyway, and whether the *work* pins do is a visibility question (a live
        // query, the Compact landscape tier, an IME suppressing the dock) that this
        // order does not ask. A superset is right in every state; asking was wrong five
        // times over.
        //
        // `expandFolderOccupants` because a foldered app floats at its folder's own
        // rank, and `distinct()` keeps the personal position of an app pinned to both
        // docks -- `filterByName` builds its rank map with `withIndex().associate`,
        // where a later duplicate silently overwrites the earlier one.
        val floatingDockedIds = (
            dockedAppStore.expandFolderOccupants(dockedAppIdsForState(state)) +
                workDockedAppStore.expandFolderOccupants(workDockedAppIdsForState(state))
            ).distinct()
// `excludedAppIds` stays empty, so this returns the list as the dock-hidden
        // states render it: every app, pins floated to the front. That is a superset of
        // the dock-visible list, which differs only by dropping the dock's own members
        // -- and `priorityAppIdsFor` skips those anyway when it takes the head, so
        // neither caller has to ask which state is current. The launch counts arrive as
        // one snapshot rather than a store lookup per comparison.
        return available.filterByName(
            query = "",
            appLaunchStatsStore = appLaunchStatsStore,
            excludedAppIds = emptyList(),
            dockedAppIds = floatingDockedIds,
            sortOrder = state.renderedAppListSortOrder(),
        )
    }

    /**
     * The renderer-state fingerprint for [IconSnapshotStore]: the icon theme plus the
     * resolved themed palette, read from the `AppIconLoader` mirrors (which this view
     * model seeds in init, before the snapshot restore launches, and keeps current on
     * every theme / palette change).
     */
    private fun currentIconRendererState(): String =
        IconSnapshotStore.rendererState(AppIconLoader.iconTheme, AppIconLoader.themedIconColors)

    /**
     * The icons worth keeping resident when the launcher leaves the foreground, and
     * worth persisting for the next cold start: everything docked or in a folder, plus
     * the head of the app list in the order Home renders it.
     *
     * Between them those are what Home paints before the user types anything, which is
     * what makes this the set that decides whether a return to Home shows real icons or
     * placeholders. Nothing warms the cache ahead of demand any more, so this set is
     * the whole guarantee -- what it leaves out is what re-rasterizes on the way back
     * in.
     *
     * The head is taken in *rendered* order rather than by launch count, which is what
     * this did before. Ranking by launches matches the screen only under a Usage sort;
     * under an alphabetical one it kept the most-launched apps while dropping the rows
     * actually on screen, so the first screenful was exactly the part that went cold.
     * [renderedAppListOrder] is the list's own comparator, so the two cannot drift.
     */
    private fun priorityIconCacheIds(includeDynamicCalendar: Boolean): Set<String> {
        // `dockedOrFolderedAppIds` already unions loose docked apps with folder
        // members, so a folder of rarely-launched apps keeps its members' icon
        // snapshots and the dock paints real mini-icons on the next cold start.
        //
        // Read straight from the stores, with no dock-enabled or dock-visible test:
        // docked icons are kept whatever the dock setting currently says, because the
        // setting can be turned back on at any time and these are the icons a cold
        // start paints first. `priorityAppIdsFor` keeps this whole set unconditionally.
        val docked = dockedAppStore.dockedOrFolderedAppIds + workDockedAppStore.dockedOrFolderedAppIds
        val priorityAppIds = priorityAppIdsFor(docked, renderedAppListOrder())
        return priorityIconCacheIdsFor(installedApps, priorityAppIds, includeDynamicCalendar)
    }

    fun refreshAgenda() {
        loadAgendaAsync(reason = "refreshAgenda", traceName = "agenda_load")
    }

    private fun loadAgendaAsync(reason: String, traceName: String) {
        // Any explicit load short-circuits the deferred home-ready load: if the
        // user already asked for the agenda (or a test seeded it), we don't
        // also want the timeout to fire a second load that overwrites the
        // result.
        initialAgendaTriggered = true
        val requestVersion = ++agendaVersion
        viewModelScope.launch {
            val newAgenda = withContext(ioDispatcher) {
                traceBlock(traceName) { trace ->
                    loadAgendaState().also {
                        trace.setAttribute("state", it::class.simpleName ?: "unknown")
                    }
                }
            }
            if (agendaVersion == requestVersion) {
                _uiState.update { it.copy(agenda = newAgenda) }
            }
            logState("%s agenda load complete", safe(reason))
        }
    }

    /**
     * Returns whether the calendar app actually launched, so callers that
     * chain side effects onto a successful handoff (the search path clearing
     * the query in [openEventResult]) can skip them when no calendar app
     * handles the intent. The Agenda screen ignores the result — its tap has
     * no follow-up state to guard.
     */
    fun openAgendaEvent(event: AgendaEvent): Boolean {
        LauncherDebugLog.event("openAgendaEvent eventId=%s begin=%s", sensitive(event.eventId), sensitive(event.beginMillis))
        val eventUri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.eventId)
        val intent = Intent(Intent.ACTION_VIEW, eventUri)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.beginMillis)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.endMillis)
        return try {
            startActivity(intent)
            true
        } catch (exception: ActivityNotFoundException) {
            LauncherDebugLog.failure(exception, "openAgendaEvent no activity for event uri")
            false
        }
    }

    fun launchActiveApp() {
        val state = _uiState.value
        // In the in-list contact-actions mode, Enter fires the first visible row
        // (the closest label match, or the top channel/action when the query is
        // blank) — the same "Enter launches the top match" contract the app list
        // has, applied to the contact's channels.
        if (state.contactActionsMode != null) {
            currentContactRows(state).firstOrNull()?.let(::onContactRowSelected)
            return
        }
        val query = state.query
        LauncherDebugLog.event(
            "launchActiveApp queryLength=%s filtered=%s",
            query.length,
            _uiState.value.filteredApps.size,
        )
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            LauncherDebugLog.event("launchActiveApp opening launcher settings")
            openSettings()
            return
        }
        if (trimmedQuery.equals(SETTINGS_QUERY, ignoreCase = true)) {
            LauncherDebugLog.event("launchActiveApp opening system settings")
            startActivity(Intent(Settings.ACTION_SETTINGS).asLauncherTaskIntent())
            setQuery("")
            return
        }
        // Typing hides both docks and surfaces their apps in `filteredApps`
        // (floated to the top), so a docked match is normally the first
        // filtered result and resolves through `filteredApps.firstOrNull()`
        // below. The dock lookups remain as defense-in-depth for the edge
        // where no filtered match exists; they re-run the matcher rather than
        // reading the rows' displayed order so the query, not row position,
        // picks the target. The work dock is checked after the personal dock
        // so the personal copy of a shared app (e.g. Gmail) wins when both
        // profiles have it.
        val target = state.filteredApps.firstOrNull()
            ?: state.dockedApps.firstOrNull { app -> app.displayName.launcherMatchTier(trimmedQuery) != null }
                ?.takeIf { state.isDockEnabled }
            ?: state.workDockedApps.firstOrNull { app -> app.displayName.launcherMatchTier(trimmedQuery) != null }
                ?.takeIf { state.isWorkDockEnabled && state.isWorkProfileActive }
        if (target != null) {
            launchApp(target)
            return
        }
        // Only when *zero* apps match does the first content result become the
        // Enter target — apps always own Enter when they match at any tier. The
        // order mirrors the rendered sections: contacts before events.
        val contact = state.contactResults.firstOrNull()
        if (contact != null) {
            openContactResult(contact)
            return
        }
        state.eventResults.firstOrNull()?.let(::openEventResult)
    }

    /**
     * Opens the compact quick-actions sheet for a tapped (or Enter-targeted)
     * contact: resolves the contact's channels off the main thread (Phone,
     * Message, whatever apps have registered contact actions, Email) and shows
     * the sheet when they land. The query is left intact while the sheet is up
     * so dismissing it returns to the search; it is cleared only when an action
     * actually fires (see [onContactActionSelected]). No launch count is
     * recorded — ranking inside the section is match-tier + alphabetical.
     */
    fun openContactResult(contact: ContactResult) {
        val token = ++contactResolveToken
        LauncherDebugLog.event("openContactResult contactId=%s token=%s", sensitive(contact.contactId), token)
        viewModelScope.launch {
            val channels = withContext(ioDispatcher) {
                // Refresh the default-dialer cache on the same off-main-thread
                // hop as the channel resolution, so it's current for any Call
                // tap this mode produces.
                cachedDefaultDialerPackage = runCatching {
                    app.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
                }.getOrNull()
                resolveContactChannels(app, contact)
            }
            // Drop a resolve the user has already moved past: a slow provider /
            // PackageManager can return after another contact was tapped, or the
            // sheet was dismissed, or an action fired. Publishing then would show
            // the wrong contact's actions or pop a sheet after the user moved on.
            // The token is only touched on the main thread, so this check races
            // nothing.
            if (token != contactResolveToken) {
                LauncherDebugLog.event("openContactResult superseded token=%s latest=%s", token, contactResolveToken)
                return@launch
            }
            LauncherDebugLog.event("openContactResult resolved channels=%s", channels.size)
            val reResolving = _uiState.value.contactActionsMode?.actions?.contact?.contactId == contact.contactId
            _uiState.update {
                val resolved = ContactActions(contact, channels)
                if (reResolving) {
                    // In-place re-resolve of the already-open contact (e.g. after a
                    // default write, via reResolveOpenContact): keep the user where
                    // they are — same step, same filter query, same saved return
                    // query — and only swap in the freshly resolved channels.
                    it.copy(contactActionsMode = it.contactActionsMode?.copy(actions = resolved))
                } else {
                    // Fresh open: swap into the in-list mode atomically when the
                    // channels land — save the current search text to restore on the
                    // way out, then clear the query so the channel list isn't
                    // pre-filtered by the contact name the user typed to find this
                    // contact. Swapping only on resolve avoids a flash of the
                    // (cleared-query) app list first.
                    it.copy(
                        contactActionsMode = ContactActionsMode(actions = resolved, returnQuery = it.query),
                        query = "",
                    )
                }
            }
            refreshFilteredApps()
            if (!reResolving) {
                // Entering the mode from the keyboard's Enter (Search action)
                // clears the text-field focus, collapsing the IME just as the user
                // arrives at the filterable channel list. Re-show the keyboard so
                // the mode stays type-to-filter without a tap. (A tap open re-shows
                // an already-visible keyboard — harmless.)
                requestShowKeyboard()
            }
        }
    }

    /**
     * The rows the in-list contact-actions mode currently shows: the channel list
     * (plus "Open contact") at step one, or a drilled-into channel's actions at
     * step two, filtered by the live query. Empty when the mode isn't open.
     */
    private fun currentContactRows(state: LauncherUiState): List<ContactActionRow> {
        val mode = state.contactActionsMode ?: return emptyList()
        return mode.actions.visibleRows(
            selectedChannelId = mode.selectedChannelId,
            query = state.query,
            openContactLabel = app.getString(R.string.contact_actions_open_contact),
        )
    }

    /**
     * Acts on a row picked in the in-list contact-actions mode (by tap or Enter).
     * A single-action channel fires immediately; a multi-action one drills into
     * step two (clearing the query so its actions aren't pre-filtered). An action
     * row dispatches its action; the "Open contact" row opens the full card.
     */
    fun onContactRowSelected(row: ContactActionRow) {
        when (row) {
            is ContactActionRow.Channel -> {
                val single = row.channel.actions.singleOrNull()
                if (single != null) {
                    onContactActionSelected(single)
                } else {
                    _uiState.update {
                        it.copy(
                            contactActionsMode = it.contactActionsMode?.copy(selectedChannelId = row.channel.id),
                            query = "",
                        )
                    }
                    refreshFilteredApps()
                    // Drilling in from Enter clears the field focus (see
                    // openContactResult); re-show the keyboard so step two stays
                    // type-to-filter.
                    requestShowKeyboard()
                }
            }
            is ContactActionRow.Action -> onContactActionSelected(row.action)
            is ContactActionRow.OpenContact -> {
                val contact = _uiState.value.contactActionsMode?.actions?.contact ?: return
                openContactCard(contact)
            }
        }
    }

    /**
     * Handles system Back / the up affordance while the in-list contact-actions
     * mode is open: pops step two → step one, then step one → out of the mode
     * (restoring the saved search query). Returns whether it consumed the Back.
     */
    fun onContactActionsBack(): Boolean {
        val mode = _uiState.value.contactActionsMode ?: return false
        if (mode.selectedChannelId != null) {
            _uiState.update {
                it.copy(
                    contactActionsMode = it.contactActionsMode?.copy(selectedChannelId = null),
                    query = "",
                )
            }
            refreshFilteredApps()
            return true
        }
        exitContactActions()
        return true
    }

    /** Leaves the in-list contact-actions mode back to search, restoring the saved query. */
    private fun exitContactActions() {
        // Invalidate any in-flight resolve so it can't re-open the mode after exit.
        contactResolveToken++
        _uiState.update {
            it.copy(
                query = it.contactActionsMode?.returnQuery ?: it.query,
                contactActionsMode = null,
            )
        }
        refreshFilteredApps()
    }

    /**
     * Leaves the contact-actions mode entirely, restoring the saved search query.
     * A no-op (beyond canceling any in-flight resolve) when the mode isn't open —
     * a contact-result long-press routes here to cancel a pending resolve while it
     * opens the favorite menu, and must not clear the search the user has typed.
     */
    fun dismissContactActions() {
        if (_uiState.value.contactActionsMode == null) {
            contactResolveToken++
            return
        }
        exitContactActions()
    }

    /**
     * Sets (or clears) a contact number as the default to call and text it by,
     * writing `IS_SUPER_PRIMARY` / `IS_PRIMARY` on its `Data` row from the
     * long-press menu on a number in the quick-actions picker. Needs
     * `WRITE_CONTACTS`, requested on first use like the favorite toggle. On
     * success the open sheet is re-resolved so the new default sorts to the top.
     */
    fun setNumberDefault(dataId: Long, makeDefault: Boolean) {
        LauncherDebugLog.event("setNumberDefault dataId=%s makeDefault=%s", sensitive(dataId), makeDefault)
        runWithWriteContacts { writeNumberDefault(dataId, makeDefault) }
    }

    private fun writeNumberDefault(dataId: Long, makeDefault: Boolean) {
        // The other phone Data rows of the open contact, so a new default can
        // demote a previous one that sits on a different raw contact: the
        // provider only clears IS_SUPER_PRIMARY within the *target's own* raw
        // contact, so for an aggregated contact a stale default on another raw
        // contact would otherwise stay marked default (both super-primary). The
        // stock Contacts app clears these siblings itself for the same reason.
        // Read from the phone channels' full `dataIds` (every backing row,
        // pre-dedup) rather than the deduped actions, so a hidden duplicate of
        // the same number synced under another raw contact is demoted too — taken
        // from the already-resolved sheet, so no extra query on the write path.
        val siblingDataIds = _uiState.value.contactActionsMode?.actions
            ?.channels.orEmpty()
            .flatMap { channel -> channel.dataIds }
            .filter { it != dataId }
            .distinct()
        viewModelScope.launch {
            // Serialize the provider writes so two rapid default changes can't
            // land out of order and leave Contacts on the earlier choice: the
            // coroutines acquire the lock in launch order, so the last change is
            // the last write and therefore wins — the same guard the favorite
            // toggle uses.
            val ok = numberDefaultWriteMutex.withLock {
                withContext(ioDispatcher) {
                    runCatching {
                        // Apply the sibling demotions and the target update as one
                        // ContactsProvider batch so it's atomic: if the target write
                        // fails, the demotions roll back too rather than leaving the
                        // contact with no default. Siblings are demoted before the
                        // target is set so exactly one number ends up super-primary.
                        // This runs on both paths: making a number default clears the
                        // old default's rows, and undefaulting clears any hidden
                        // duplicate of the same number (another super-primary row
                        // synced under a different raw contact, collapsed out of the
                        // picker) so the number doesn't stay resolving as the default.
                        // A row that isn't super-primary just no-ops.
                        val ops = ArrayList<ContentProviderOperation>()
                        siblingDataIds.forEach { siblingId ->
                            ops.add(
                                ContentProviderOperation
                                    .newUpdate(ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, siblingId))
                                    .withValue(ContactsContract.Data.IS_SUPER_PRIMARY, 0)
                                    .build(),
                            )
                        }
                        ops.add(
                            ContentProviderOperation
                                .newUpdate(ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, dataId))
                                .withValue(ContactsContract.Data.IS_SUPER_PRIMARY, if (makeDefault) 1 else 0)
                                .withValue(ContactsContract.Data.IS_PRIMARY, if (makeDefault) 1 else 0)
                                // A zero-row target write (the row was deleted or
                                // rejected) throws, rolling the whole batch back so
                                // the demotions above don't leave the contact with
                                // no default. Siblings carry no such expectation — a
                                // sibling that's since gone is simply nothing to
                                // demote, not a failure.
                                .withExpectedCount(1)
                                .build(),
                        )
                        val results = app.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                        (results.lastOrNull()?.count ?: 0) > 0
                    }.getOrElse { exception ->
                        LauncherDebugLog.failure(exception, "writeNumberDefault failed dataId=%s", sensitive(dataId))
                        false
                    }
                }
            }
            if (ok) reResolveOpenContact()
        }
    }

    /** Re-reads the open contact's channels so a just-changed default number re-sorts to the top. */
    private fun reResolveOpenContact() {
        val contact = _uiState.value.contactActionsMode?.actions?.contact ?: return
        openContactResult(contact)
    }

    /**
     * Toggles the contact's platform favorite (`ContactsContract.Contacts.STARRED`)
     * from the long-press menu on a contacts-section row. Needs `WRITE_CONTACTS`:
     * when it is already granted the flip runs now, otherwise it is parked and the
     * Activity is asked to request the permission (see [onWriteContactsPermissionResult]).
     */
    fun toggleContactStarred(contact: ContactResult) {
        LauncherDebugLog.event("toggleContactStarred contactId=%s to=%s", sensitive(contact.contactId), !contact.starred)
        runWithWriteContacts { writeStarred(contact, !contact.starred) }
    }

    /**
     * Runs [action] when `WRITE_CONTACTS` is held; otherwise parks it and asks the
     * Activity for the permission, replaying it on grant. A single parked slot is
     * enough — the user only drives one contact write at a time.
     */
    private fun runWithWriteContacts(action: () -> Unit) {
        if (hasWriteContactsPermission()) {
            action()
        } else {
            LauncherDebugLog.event("runWithWriteContacts requesting WRITE_CONTACTS")
            pendingWriteContactsAction = action
            _requestWriteContactsPermission.tryEmit(Unit)
        }
    }

    /** Resumes a parked contact write once the `WRITE_CONTACTS` prompt resolves; a denial simply drops it. */
    fun onWriteContactsPermissionResult(granted: Boolean) {
        val action = pendingWriteContactsAction ?: return
        pendingWriteContactsAction = null
        LauncherDebugLog.event("onWriteContactsPermissionResult granted=%s", granted)
        if (granted) action()
    }

    private fun writeStarred(contact: ContactResult, starred: Boolean) {
        // Record the intended state as pending and flip in place first, so the
        // star and its long-press menu update on the spot — a slow or blocked
        // provider must not hold the UI on the old state, and the immediate flip
        // is what lets a second long-press offer the inverse (undo). The pending
        // override also survives a contact-index reload that races the write (a
        // resume re-reads the not-yet-committed old value), and is cleared once a
        // fresh read agrees with it (see [withPendingStars]).
        pendingStars[contact.contactId] = PendingStar(starred, commitEpoch = null)
        applyStarredLocally(contact.contactId, starred)
        viewModelScope.launch {
            // Serialize the provider writes so a rapid favorite→unfavorite on the
            // same row can't land out of order and leave Contacts on the earlier
            // choice: the coroutines acquire the lock in launch order, so the last
            // toggle is the last write and therefore wins.
            val ok = favoriteWriteMutex.withLock {
                writeStarredToProvider(contact.contactId, starred)
            }
            // Only touch the override if it still reflects *this* write — a newer
            // toggle may have replaced it, and that toggle's own write owns it now.
            val current = pendingStars[contact.contactId]
            if (current == null || current.starred != starred || current.commitEpoch != null) return@launch
            if (ok) {
                // Stamp the commit epoch so a later authoritative read drops it.
                favoriteCommitEpoch += 1
                pendingStars[contact.contactId] = current.copy(commitEpoch = favoriteCommitEpoch)
            } else {
                // The write failed. Drop the override and re-read so the row lands
                // on the real provider value rather than the inverse of the failed
                // request — inverting is wrong for a rapid favorite→unfavorite
                // where both writes fail (the second failure would flip the row
                // back to starred though nothing committed).
                pendingStars.remove(contact.contactId)
                refreshContentSearchIndices(reason = "favoriteWriteFailed")
            }
        }
    }

    /**
     * Overlays any in-flight [pendingStars] onto a freshly loaded contact list so
     * an index reload that races a favorite write can't clobber the optimistic
     * star. [readEpoch] is [favoriteCommitEpoch] captured when this reload read the
     * provider: an override whose write committed at or before that epoch is
     * already reflected by the read (the provider is authoritative, including a
     * later external edit), so it is dropped; the rest — still in flight, or
     * committed after the read — are overlaid. Main-thread only.
     */
    private fun List<ContactResult>.withPendingStars(readEpoch: Long): List<ContactResult> {
        if (pendingStars.isEmpty()) return this
        pendingStars.entries.removeAll { (_, pending) ->
            pending.commitEpoch != null && readEpoch >= pending.commitEpoch
        }
        if (pendingStars.isEmpty()) return this
        return map { contact -> pendingStars[contact.contactId]?.let { contact.copy(starred = it.starred) } ?: contact }
    }

    private suspend fun writeStarredToProvider(contactId: Long, starred: Boolean): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                val values = ContentValues().apply {
                    put(ContactsContract.Contacts.STARRED, if (starred) 1 else 0)
                }
                app.contentResolver.update(
                    ContactsContract.Contacts.CONTENT_URI,
                    values,
                    "${ContactsContract.Contacts._ID} = ?",
                    arrayOf(contactId.toString()),
                ) > 0
            }.getOrElse { exception ->
                LauncherDebugLog.failure(exception, "writeStarred failed contactId=%s", sensitive(contactId))
                false
            }
        }

    /**
     * Optimistically flips the starred flag in the in-memory index and the visible
     * results so the star updates immediately, without waiting for the next full
     * index reload (resume / source enable) to re-read it from the provider. The
     * row keeps its position — the starred-first re-sort only applies on that next
     * reload, so the list doesn't jump under the finger that just toggled it.
     */
    private fun applyStarredLocally(contactId: Long, starred: Boolean) {
        contactIndex = contactIndex.map { if (it.contactId == contactId) it.copy(starred = starred) else it }
        _uiState.update { state -> state.copy(contactResults = contactResultsFor(state, state.query.trim())) }
    }

    private fun hasWriteContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /**
     * Dispatches a chosen quick action. A [ContactActionKind.Launch] (SMS,
     * email, or a third-party contact row) starts straight away, unless its app
     * demands `CALL_PHONE` of the caller, as WhatsApp does for a call. A
     * [ContactActionKind.Call] places the call itself, which needs
     * `CALL_PHONE`: when it is already granted the call is placed now,
     * otherwise the action is parked and the Activity is asked to request the
     * permission (see [onCallPermissionResult]) — nothing is dispatched yet
     * in that case, so the sheet stays up behind the prompt.
     */
    fun onContactActionSelected(action: ContactAction) {
        when (val kind = action.kind) {
            is ContactActionKind.Launch -> {
                LauncherDebugLog.event(
                    "onContactActionSelected launch=%s requires=%s",
                    kind.intent.debugSummary(),
                    kind.permission,
                )
                if (kind.permission == Manifest.permission.CALL_PHONE && !hasCallPhonePermission()) {
                    requestCallPermissionFor(kind)
                } else {
                    startContactApp(kind.intent)
                }
            }
            is ContactActionKind.Call -> {
                if (hasCallPhonePermission()) {
                    placeCall(kind.number)
                } else {
                    requestCallPermissionFor(kind)
                }
            }
        }
    }

    private fun requestCallPermissionFor(kind: ContactActionKind) {
        LauncherDebugLog.event("onContactActionSelected requesting CALL_PHONE")
        pendingCallAction = kind
        _requestCallPermission.tryEmit(Unit)
    }

    /** Starts a contact action in its own app, saying so when it can't be. */
    private fun startContactApp(intent: Intent) {
        if (tryStartContactAction(intent)) {
            finishContactAction()
        } else {
            Toast.makeText(app, R.string.contact_action_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Continues a call that was waiting on the `CALL_PHONE` prompt: places it
     * with [placeCall] when granted, or falls back to opening the dialer with
     * the number pre-filled when refused, so a Call tap is never a dead end.
     * A call through another app has no such fallback, so a refusal says what
     * it needs; Android stops prompting after repeated refusals, and without
     * the message the tap would then do nothing visible.
     */
    fun onCallPermissionResult(granted: Boolean) {
        val action = pendingCallAction ?: return
        pendingCallAction = null
        LauncherDebugLog.event("onCallPermissionResult granted=%s", granted)
        when (action) {
            is ContactActionKind.Call -> if (granted) {
                placeCall(action.number, fromPermissionGrant = true)
            } else {
                if (!handOffToDialer(action.number)) return
                finishContactAction()
            }
            is ContactActionKind.Launch -> if (granted) {
                startContactApp(action.intent)
            } else {
                Toast.makeText(app, R.string.contact_action_needs_phone_permission, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Places [number] by the route Settings → "Call using" selects, falling
     * back to the dialer hand-off when that route doesn't take the call —
     * `CALL_PHONE` revoked between the check and the start, no call-capable
     * activity on this device profile, no Telecom service — so neither route
     * is ever a dead end.
     *
     * [CallMethod.PhoneApp] hands the number to `TelecomManager.placeCall`,
     * which is not an activity launch at all: Telecom routes it to the phone's
     * own calling app, so the call starts on the tap with no disambiguation
     * step in between. [CallMethod.AskWhichApp] starts `ACTION_CALL`
     * untargeted instead, which resolves against every app declaring a `tel:`
     * call filter — Android then raises its "which app do you want to use"
     * sheet whenever more than one qualifies (and goes straight through when
     * only one does). Both are subject to the same Telecom routing beyond that
     * point: the default outgoing SIM, Telecom's SIM picker, or an installed
     * call-redirection app.
     */
    private fun placeCall(number: String, fromPermissionGrant: Boolean = false) {
        when (uiState.value.callMethod) {
            // `placeCall` is a synchronous Binder round-trip into the system
            // Telecom service, so it runs on ioDispatcher rather than on the
            // frame the tap landed on — a contended or wedged Telecom service
            // must not be able to stall the launcher. The fallback and the
            // state update resume on Main, the same shape every other IO hop
            // in this class uses.
            CallMethod.PhoneApp -> {
                // Dropping the placement off the tap's frame leaves the rows
                // interactive across the Binder round-trip, so a wedged Telecom
                // service would let a double tap become two calls — two
                // *different* calls when the second tap lands on another
                // number. One placement at a time; the second tap is dropped
                // rather than queued, since by the time it resolves the first
                // call is already up. Read and written on Main only (the
                // coroutine resumes there), so the flag races nothing.
                if (isPlacingCall) {
                    LauncherDebugLog.event("placeCall ignored, placement already in flight")
                    return
                }
                isPlacingCall = true
                isPlacingPermissionGrantedCall = fromPermissionGrant
                // Everything that leaves the contact-actions mode bumps this
                // token, so it is also the test for "did the user move on while
                // Telecom was thinking" — the same guard openContactResult uses
                // against a slow resolve.
                val token = contactResolveToken
                viewModelScope.launch {
                    val placed = try {
                        withContext(ioDispatcher) { placeCallThroughTelecom(number) }
                    } finally {
                        isPlacingCall = false
                        isPlacingPermissionGrantedCall = false
                    }
                    if (token != contactResolveToken) {
                        // The user backed out, went Home, or acted again while
                        // this was in flight. Telecom already has the call if it
                        // took one — that can't be recalled — but the mode and
                        // query they have since moved on to are not ours to
                        // reset, and a dialer fallback would yank a fresh app
                        // into the foreground under them.
                        LauncherDebugLog.event("placeCall superseded token=%s latest=%s", token, contactResolveToken)
                        return@launch
                    }
                    finishPlacedCall(placed, number)
                }
            }
            // The chooser route stays on the caller's thread: it is the same
            // startActivity hop an app launch and every other quick action
            // already make straight from the click handler.
            CallMethod.AskWhichApp -> finishPlacedCall(
                tryStartContactAction(Intent(Intent.ACTION_CALL, telUri(number))),
                number,
            )
        }
    }

    /**
     * Closes out a Call tap: a [placed] call clears the mode like any acted-on
     * action, and one that didn't take falls back to the dialer hand-off
     * first — leaving the mode and query untouched only when nothing at all
     * could be dispatched.
     */
    private fun finishPlacedCall(placed: Boolean, number: String) {
        if (!placed && !handOffToDialer(number)) return
        finishContactAction()
    }

    /**
     * Asks Telecom to place [number], returning whether it took the call. Call
     * from [ioDispatcher] — the underlying Binder transaction is synchronous.
     * Every
     * failure mode lands on false so the caller can fall back to the dialer: no
     * Telecom service (a device profile without one — detected up front, since
     * `placeCall` fails that case silently), `CALL_PHONE` revoked
     * between the check and this call (`SecurityException`), a number Telecom
     * won't dial such as an emergency number from a non-privileged app
     * (`IllegalArgumentException` / `UnsupportedOperationException`), and the
     * `IllegalStateException` a Telecom service in a bad state raises.
     */
    private fun placeCallThroughTelecom(number: String): Boolean {
        val telecomManager = app.getSystemService(TelecomManager::class.java)
        if (telecomManager == null) {
            LauncherDebugLog.warning("placeCall no TelecomManager")
            return false
        }
        // `placeCall` returns void and swallows its own failures: with no
        // `ITelecomService` bound it logs and returns, and a `RemoteException`
        // reaching it is caught rather than thrown. A normal return is
        // therefore not evidence that a call was placed, and treating it as
        // such would skip the dialer fallback and clear the mode on a tap that
        // did nothing. The evidence we do have is the cached default dialer:
        // it came back from this same Telecom service when the contact's
        // actions resolved, so a non-null value means the binder was reachable
        // — and a device with no dialer for Telecom to route to has nothing to
        // place the call with anyway. Null hands off instead of guessing.
        if (cachedDefaultDialerPackage == null) {
            LauncherDebugLog.warning("placeCall no Telecom dialer, handing off")
            return false
        }
        return try {
            telecomManager.placeCall(telUri(number), null)
            true
        } catch (exception: SecurityException) {
            LauncherDebugLog.failure(exception, "placeCall denied")
            false
        } catch (exception: IllegalArgumentException) {
            LauncherDebugLog.failure(exception, "placeCall rejected")
            false
        } catch (exception: IllegalStateException) {
            LauncherDebugLog.failure(exception, "placeCall failed")
            false
        } catch (exception: UnsupportedOperationException) {
            LauncherDebugLog.failure(exception, "placeCall unsupported")
            false
        }
    }

    /**
     * Opens the dialer with [number] pre-filled, returning whether it
     * launched. The `ACTION_DIAL` intent is targeted at the phone's default
     * dialer package: left untargeted, Android resolves it against *every*
     * dial-capable app and raises its "which app do you want to use" sheet
     * whenever more than one is installed with no pinned default — the
     * hand-off must land in the dialer, not in a picker. The package comes
     * from [cachedDefaultDialerPackage] (refreshed off the main thread when
     * the contact's actions resolved) rather than a tap-time Telecom lookup,
     * keeping the click path free of IPC. With no default dialer to name (no
     * telephony), or when the targeted start fails, the untargeted intent is
     * the fallback so the tap still goes somewhere the system can resolve.
     */
    private fun handOffToDialer(number: String): Boolean {
        val defaultDialer = cachedDefaultDialerPackage
        if (defaultDialer != null) {
            val targeted = Intent(Intent.ACTION_DIAL, telUri(number)).setPackage(defaultDialer)
            if (tryStartContactAction(targeted)) return true
        }
        return tryStartContactAction(Intent(Intent.ACTION_DIAL, telUri(number)))
    }

    // Uri.fromParts keeps the whole number as the scheme-specific part rather
    // than re-parsing it: a "tel:$number" string would treat a `#` in a
    // service / extension / USSD number as a URI fragment and truncate the dial
    // string.
    private fun telUri(number: String): Uri = Uri.fromParts("tel", number, null)

    /**
     * Starts a quick-action intent, returning whether it launched. A missing
     * handler (or a revoked `CALL_PHONE` racing the check) leaves the sheet and
     * query untouched rather than clearing what the user typed, mirroring
     * [openEventResult]'s no-handler contract.
     */
    private fun tryStartContactAction(intent: Intent): Boolean =
        try {
            startActivity(intent)
            true
        } catch (exception: ActivityNotFoundException) {
            LauncherDebugLog.failure(exception, "contact action no handler")
            false
        } catch (exception: SecurityException) {
            LauncherDebugLog.failure(exception, "contact action denied")
            false
        }

    private fun finishContactAction() {
        // Invalidate any in-flight resolve so it can't re-open the mode after the
        // user has already acted and left.
        contactResolveToken++
        _uiState.update {
            it.copy(
                contactActionsMode = null,
                isRecentsOpen = false,
            )
        }
        setQuery("")
    }

    private fun hasCallPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

    /**
     * Opens the full contact card — the sheet's "Open contact" escape hatch —
     * as Android's QuickContact screen for everything the compact sheet doesn't
     * surface. Launched as its own document task (the flags the framework's own
     * `showQuickContact` helper uses for a non-Activity context) so Back returns
     * to the launcher, not a Contacts task left in recents.
     */
    fun openContactCard(contact: ContactResult) {
        LauncherDebugLog.event("openContactCard contactId=%s", sensitive(contact.contactId))
        val lookupUri = ContactsContract.Contacts.getLookupUri(contact.contactId, contact.lookupKey)
        val intent = Intent(ContactsContract.QuickContact.ACTION_QUICK_CONTACT).apply {
            data = lookupUri
            putExtra(ContactsContract.QuickContact.EXTRA_MODE, ContactsContract.QuickContact.MODE_LARGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (!tryStartContactAction(intent)) return
        finishContactAction()
    }

    /**
     * Opens an events-section result in the user's calendar app (same intent
     * path as tapping an Agenda row) and clears the search, mirroring
     * [openContactResult]. Like that path, the query is only cleared when the
     * handoff actually launched — on a device with no calendar app the tap
     * stays a no-op instead of silently erasing what the user typed.
     */
    fun openEventResult(event: AgendaEvent) {
        if (!openAgendaEvent(event)) return
        _uiState.update { it.copy(isRecentsOpen = false) }
        setQuery("")
    }

    fun launchApp(app: InstalledApp) {
        val component = app.launchIntent.component
        // A pinned shortcut's publisher stays out of the log: which pages the
        // user keeps, and from which browser, is theirs.
        val loggedPackage = if (app.isShortcut) "(shortcut)" else app.packageName
        // Decided from the list in memory: asking Tellyport here would be IPC
        // on the main thread.
        val viaTellyport = Tellyport.opensThrough(app, _uiState.value.isTellyportEnabled, tellyportApps.packages)
        LauncherDebugLog.event(
            "launchApp package=%s component=%s work=%s launcherApps=%s tellyport=%s",
            loggedPackage,
            component?.flattenToShortString().takeUnless { app.isShortcut },
            app.isWorkApp,
            app.launchWithLauncherApps,
            viaTellyport,
        )
        val shortcutId = app.shortcutId
        val launcherApps = launcherAppsService
        // Written on the launch dispatcher, read in onResult once it has hopped back.
        var workProfile: WorkProfileState? = null
        startLaunch(
            // Armed only once the start is really going out: the in-flight
            // guard drops a second tap, which must not stand in for the first.
            beforeStart = {
                launchBounceDetector.onLaunchStarted(
                    app.displayName,
                    loggedPackage,
                    app.isWorkApp,
                    SystemClock.elapsedRealtime(),
                )
            },
            start = {
                if (app.isWorkApp) {
                    workProfile = readWorkProfileState(app.user).also { state ->
                        LauncherDebugLog.event("launchApp workProfile=%s", state.logValue)
                    }
                }
                if (viaTellyport && openThroughTellyport(app.packageName)) {
                    // Tellyport opens the app once it has switched.
                } else if (shortcutId != null) {
                    launcherApps?.startShortcut(app.packageName, shortcutId, null, null, app.user)
                } else if (app.launchWithLauncherApps && component != null) {
                    launcherApps?.startMainActivity(component, app.user, null, null)
                } else {
                    startActivity(app.launchIntent.asLauncherTaskIntent())
                }
            },
        ) { failure ->
            if (failure != null) launchBounceDetector.onLaunchFailed() else launchBounceDetector.onLaunchSucceeded(workProfile)
            when (failure) {
                null -> onAppLaunched(app)
                is ActivityNotFoundException ->
                    LauncherDebugLog.failure(failure, "launchApp activity not found package=%s", loggedPackage)
                is SecurityException ->
                    LauncherDebugLog.failure(failure, "launchApp security exception package=%s", loggedPackage)
                // LauncherApps' refusal while the profile is locked or paused —
                // for a shortcut, also while this launcher is not the default
                // home app.
                else -> LauncherDebugLog.failure(failure, "launchApp unavailable shortcut=%s", app.isShortcut)
            }
            // A shortcut its publisher removed or disabled after the list
            // loaded, or one this launcher lost the home role or profile
            // access for. The shortcut copy only fits a shortcut; an app's
            // own activity going missing is a reload away, so it stays silent.
            if (failure != null && app.isShortcut) {
                Toast.makeText(this.app, R.string.app_menu_shortcut_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * A Home intent arrived. If it came straight after a launch that left
     * Home, log it with what might tell a real bounce from a quick Home press
     * next time. Only a launch into a paused work profile says so on screen.
     */
    fun onLauncherHomeIntent(homeIntentFlags: Int = 0) {
        val bounce = launchBounceDetector.onHomeIntent(SystemClock.elapsedRealtime()) ?: return
        LauncherDebugLog.event(
            "launch bounced package=%s work=%s workProfile=%s afterMs=%s hiddenAfterMs=%s homeFlags=0x%s",
            bounce.loggedPackage,
            bounce.isWorkApp,
            bounce.workProfile?.logValue,
            bounce.afterMillis,
            bounce.hiddenAfterMillis,
            Integer.toHexString(homeIntentFlags),
        )
        if (bounce.wasIntoPausedProfile) {
            Toast.makeText(app, R.string.settings_work_dock_disabled_toast, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Whether [user]'s work profile is running, paused or locked. Two binder
     * calls, so only off the main thread. Either can be refused for a profile
     * being removed; that reads as unknown rather than failing the launch.
     */
    @WorkerThread
    private fun readWorkProfileState(user: UserHandle): WorkProfileState {
        val userManager = app.getSystemService<UserManager>()
        fun read(what: String, call: (UserManager) -> Boolean): Boolean? = try {
            userManager?.let(call)
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "launchApp workProfile %s unavailable", what)
            null
        }
        return WorkProfileState.of(
            quietMode = read("quietMode") { it.isQuietModeEnabled(user) },
            unlocked = read("unlocked") { it.isUserUnlocked(user) },
        )
    }

    /**
     * Opens one of [app]'s own shortcuts from its long-press menu. Counts as
     * using [app], like launching it.
     */
    fun launchAppShortcut(app: InstalledApp, shortcut: AppShortcut) {
        // No package or shortcut in the line: which shortcuts the user opens
        // (a messenger's are often named after contacts) is theirs.
        LauncherDebugLog.event("launchAppShortcut work=%s", app.isWorkApp)
        val launcherApps = launcherAppsService ?: return
        startLaunch(
            start = { launcherApps.startShortcut(shortcut.packageName, shortcut.id, null, null, shortcut.user) },
        ) { failure ->
            if (failure == null) {
                onAppLaunched(app)
                return@startLaunch
            }
            // The app withdrew or disabled the shortcut since the menu's copy
            // was read; this launcher lost the home role or access to the
            // profile; or the profile is locked or paused.
            LauncherDebugLog.failure(failure, "launchAppShortcut failed type=%s", failure.javaClass.simpleName)
            Toast.makeText(this.app, R.string.app_menu_shortcut_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    // The start currently on the wire, if any; see [startLaunch]. Main thread only.
    private var launchInFlight: Job? = null

    /**
     * Runs [start] — the binder call that opens an app or shortcut — on
     * [launchDispatcher], then hands [onResult] its outcome back on the main
     * thread: null on success, or the failure `LauncherApps` / the activity
     * manager reports for a target that is gone, refused, or in a locked or
     * paused profile. Anything else propagates as before. The caller's
     * success path (launch stats, list refresh, clearing the query) runs only
     * once the system has accepted the start, as it did when the call ran on
     * the main thread.
     */
    private fun startLaunch(
        start: () -> Unit,
        beforeStart: () -> Unit = {},
        onResult: (RuntimeException?) -> Unit,
    ) {
        // One start at a time. Home stays interactive while a slow call is on
        // the wire, so a double tap (or a second icon tapped before the first
        // app appears) would otherwise open both, and record their launches
        // in completion order. The first tap wins; the rest are dropped.
        if (launchInFlight?.isActive == true) {
            LauncherDebugLog.event("launch ignored: another start is in flight")
            return
        }
        beforeStart()
        launchInFlight = viewModelScope.launch {
            val failure = withContext(launchDispatcher) {
                try {
                    start()
                    null
                } catch (exception: ActivityNotFoundException) {
                    exception
                } catch (exception: SecurityException) {
                    exception
                } catch (exception: IllegalStateException) {
                    exception
                }
            }
            onResult(failure)
        }
    }

    private fun onAppLaunched(app: InstalledApp) {
        appLaunchStatsStore.recordLaunch(app.id)
        // recordLaunch mutates the recents store, so the recentApps surface
        // and the launch-count tier in the main list both need to be
        // recomputed. setQuery's keystroke-fast-path skips that, so trigger
        // the full refresh here directly.
        refreshLists()
        // Close the recents panel as we leave Home — when the user comes back
        // it should be tucked away again, not still expanded from before.
        _uiState.update { it.copy(isRecentsOpen = false) }
        setQuery("")
    }

    // The configuration the activity last started under. Main dispatcher only.
    private var activityConfiguration: Configuration? = null

    /**
     * Called by the activity with each configuration it starts under. This
     * view model outlives the activity a configuration change recreates, and
     * the menu shortcuts were resolved against the old one: any change
     * redraws their icons (which can vary on any resource qualifier), and a
     * new language rereads them, since static labels come from the app's
     * resources.
     */
    fun onActivityConfiguration(configuration: Configuration) {
        val previous = activityConfiguration
        activityConfiguration = Configuration(configuration)
        if (previous == null || previous.diff(configuration) == 0) return
        appShortcutIconLoader.clear()
        if (previous.locales != configuration.locales && installedApps.isNotEmpty()) refreshAppShortcuts()
    }

    /**
     * Rereads every app's menu shortcuts for the profiles the list just
     * loaded. Off the main thread, after the list is published, so it never
     * competes with the first frame.
     */
    private fun refreshAppShortcuts() {
        val profiles = installedApps
            .filterNot { app -> app.isShortcut }
            .groupBy { app -> app.user }
            .mapValues { (_, apps) -> apps.any { app -> app.isQuietMode } }
        appShortcutCache.refreshAll(profiles)
    }

    fun openAppInfo(app: InstalledApp) {
        LauncherDebugLog.event(
            "openAppInfo package=%s work=%s launcherApps=%s",
            if (app.isShortcut) "(shortcut)" else app.packageName,
            app.isWorkApp,
            app.launchWithLauncherApps,
        )
        // ACTION_APPLICATION_DETAILS_SETTINGS resolves the package against the
        // current user only, so a work-profile app routed through it lands on the
        // personal-profile copy (or 404s if there isn't one). LauncherApps is the
        // only cross-profile API: it dispatches the same Settings screen against
        // the supplied UserHandle so the work-profile copy actually opens.
        val component = app.launchIntent.component
        val launcherApps = launcherAppsService
        if (app.isShortcut && component == null && launcherApps != null) {
            // A pinned shortcut whose publisher recorded no activity: look one
            // up in the shortcut's own profile (an IPC, so off the main
            // thread) so the profile-aware route below applies.
            viewModelScope.launch {
                val resolved = withContext(ioDispatcher) {
                    try {
                        launcherApps.getActivityList(app.packageName, app.user).firstOrNull()?.componentName
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: RuntimeException) {
                        LauncherDebugLog.failure(exception, "openAppInfo publisher unresolved")
                        null
                    }
                }
                // No launcher activity in that profile either: the details
                // screen only needs the package (startAppDetailsActivity
                // "shows the application details for a package"), so a
                // package-only component still takes the profile-aware route
                // rather than the personal-profile package URI.
                val component = resolved ?: ComponentName(app.packageName, app.packageName)
                openAppInfo(app.copy(launchIntent = Intent.makeMainActivity(component)))
            }
            return
        }
        if (app.launchWithLauncherApps && component != null && launcherApps != null) {
            try {
                launcherApps.startAppDetailsActivity(component, app.user, null, null)
                return
            } catch (exception: ActivityNotFoundException) {
                LauncherDebugLog.failure(exception, "openAppInfo activity not found package=%s", if (app.isShortcut) "(shortcut)" else app.packageName)
            } catch (exception: SecurityException) {
                LauncherDebugLog.failure(exception, "openAppInfo security exception package=%s", if (app.isShortcut) "(shortcut)" else app.packageName)
            }
        }
        startActivity(app.appInfoIntent)
    }

    /**
     * Hands the app off to the system uninstaller. The platform puts up its own
     * "Do you want to uninstall this app?" confirmation and does the removal, so
     * the launcher adds no dialog of its own — this only starts the flow.
     *
     * Nothing is removed from the dock or the launch counts here either: the
     * user can still back out at the system prompt, and if they do go through
     * with it the package-removed broadcast reloads the list, which is what
     * drops the app from every surface.
     *
     * Guarded because both ways of missing the uninstaller throw rather than
     * no-opping — a build with no package installer to handle ACTION_DELETE
     * (`ActivityNotFoundException`), and a managed profile whose policy blocks
     * uninstalls (`SecurityException`) — the same pair [openAppInfo] and the
     * wallpaper picker already catch. Either way the user gets a toast saying
     * it didn't start, rather than a tap that goes nowhere.
     */
    fun uninstallApp(app: InstalledApp) {
        LauncherDebugLog.event(
            "uninstallApp package=%s work=%s uninstallable=%s shortcut=%s",
            if (app.isShortcut) "(shortcut)" else app.packageName,
            app.isWorkApp,
            app.isUninstallable,
            app.isShortcut,
        )
        if (app.isShortcut) {
            removePinnedShortcut(app)
            return
        }
        try {
            startActivity(app.uninstallIntent)
        } catch (exception: ActivityNotFoundException) {
            reportUninstallUnavailable("no activity for ACTION_DELETE", exception)
        } catch (exception: SecurityException) {
            reportUninstallUnavailable("not permitted to start ACTION_DELETE", exception)
        }
    }

    /**
     * The shortcut counterpart of uninstalling: unpins it, which is the only
     * way a launcher can let go of a pinned shortcut. The publisher's other
     * pins stay — `pinShortcuts` replaces the launcher's whole pinned set for
     * the package, so it is given every pinned id but this one (see
     * [remainingPinnedIds]). The
     * `onShortcutsChanged` callback that follows reloads the list, which is
     * what drops the entry from every surface; the read and the unpin are both
     * IPC, so they run off the main thread.
     */

    // The home-role reading [refreshPermissionDrivenUi] last saw; null until
    // the first one. Main dispatcher only.
    private var lastHomeRoleHeld: Boolean? = null
    private var homeRoleCheckJob: Job? = null

    /** See [PinnedShortcutReveals]. */
    private fun revealPinnedShortcut(entryId: String) {
        if (!hiddenAppStore.contains(entryId)) return
        LauncherDebugLog.event("revealPinnedShortcut")
        hiddenAppStore.unhide(entryId)
        refreshLists()
    }

    private fun removePinnedShortcut(app: InstalledApp) {
        val shortcutId = app.shortcutId ?: return
        val launcherApps = launcherAppsService ?: return
        viewModelScope.launch {
            val removed = withContext(ioDispatcher) {
                // Serialized with other Removes and with accepted pins (see
                // pinnedShortcutSetLock): pinShortcuts replaces the package's
                // whole set, so a change landing between this read and this
                // write would be overwritten.
                pinnedShortcutSetLock.withLock {
                    try {
                        // A failed read throws out of here rather than reading as
                        // empty, and a read missing the shortcut writes nothing:
                        // either way, writing back would unpin every page this
                        // publisher has.
                        val remaining = remainingPinnedIds(queryShortcuts(launcherApps, app.user), app.packageName, shortcutId)
                        if (remaining == null) {
                            LauncherDebugLog.event("removePinnedShortcut not in pinned set")
                            false
                        } else {
                            launcherApps.pinShortcuts(app.packageName, remaining, app.user)
                            true
                        }
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: RuntimeException) {
                        // Locked or paused profile, not the default home app, or a
                        // binder failure: nothing was unpinned, so say so.
                        LauncherDebugLog.failure(exception, "removePinnedShortcut failed")
                        false
                    }
                }
            }
            if (removed) {
                scheduleReload("shortcutRemoved")
            } else {
                Toast.makeText(this@LauncherViewModel.app, R.string.app_menu_remove_shortcut_failed, Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    // Logs the miss and tells the user, deliberately without handing the
    // throwable to LauncherDebugLog.warning — a SecurityException from
    // startActivity carries the resolved component in its message, and
    // PRIVACY.md keeps app names out of anything leaving the device. Same
    // reasoning as reportWallpaperPickerUnavailable below.
    private fun reportUninstallUnavailable(reason: String, exception: Exception) {
        LauncherDebugLog.warning("uninstallApp %s (%s)", safe(reason), safe(exception.javaClass.simpleName))
        Toast.makeText(app, R.string.app_menu_uninstall_unavailable, Toast.LENGTH_SHORT).show()
    }

    /**
     * Opens Android's app-info screen for Type Launcher itself, used by the settings
     * overflow "App info" action. From there the user can tap "Storage & cache" →
     * "Clear storage" to wipe launch counts, the metadata snapshot, persisted icon
     * snapshots, and any other on-disk state — the system clear-data flow drops the
     * process too, so the next launch is a true cold start.
     */
    fun openLauncherAppInfo() {
        LauncherDebugLog.event("openLauncherAppInfo package=%s", app.packageName)
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${app.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)
    }

    /**
     * Opens the system wallpaper picker, behind Settings -> Wallpaper -> Change.
     * The launcher can only ever *reveal* the wallpaper, never read or draw it
     * (its bitmap is off-limits on API 34+, which is why "Show wallpaper" is a
     * window flag rather than an image), so changing it means handing off to
     * whichever app owns `ACTION_SET_WALLPAPER` — the system's own wallpaper
     * screen on most devices, an OEM picker on some.
     *
     * Guarded because reaching that activity is not guaranteed, and both ways
     * of missing it throw rather than no-opping: stripped and OEM builds ship
     * without a handler at all (`ActivityNotFoundException`), and an OEM
     * picker can resolve but sit behind a permission this launcher does not
     * hold (`SecurityException`). Either way the user gets the same toast, so
     * a tap that goes nowhere still says why instead of crashing — the same
     * pair `openAppInfo` and the widget bind already catch.
     */
    fun openWallpaperPicker() {
        LauncherDebugLog.event("openWallpaperPicker")
        try {
            startActivity(Intent(Intent.ACTION_SET_WALLPAPER))
        } catch (exception: ActivityNotFoundException) {
            reportWallpaperPickerUnavailable("no activity for ACTION_SET_WALLPAPER", exception)
        } catch (exception: SecurityException) {
            reportWallpaperPickerUnavailable("not permitted to start ACTION_SET_WALLPAPER", exception)
        }
    }

    /**
     * Logs a missed picker launch and tells the user, deliberately *without*
     * handing the throwable to [LauncherDebugLog.warning].
     *
     * That overload forwards the throwable to Crashlytics via
     * `recordException`, and a `SecurityException` raised by `startActivity`
     * carries the resolved component in its message ("Permission Denial:
     * starting Intent { … cmp=… }"), which would put a package name in a
     * report that leaves the device — `PRIVACY.md` says the breadcrumbs carry
     * no app names. The exception's type is the whole diagnostic here anyway:
     * the reason string already says which call failed and how, and there is
     * exactly one line it can throw from. Neither miss is a defect either —
     * both are expected outcomes on some builds, handled with a toast — so
     * neither belongs in the crash reporter as a non-fatal.
     */
    private fun reportWallpaperPickerUnavailable(reason: String, exception: Exception) {
        LauncherDebugLog.warning("openWallpaperPicker %s (%s)", safe(reason), safe(exception.javaClass.simpleName))
        Toast.makeText(app, R.string.settings_wallpaper_picker_unavailable, Toast.LENGTH_SHORT).show()
    }

    /**
     * Unified "Dock" / "Undock" toggle for the long-press menu. Routes based
     * on the app's current membership so it always does the inverse of what
     * the menu label says:
     *  - already in the personal dock → undock from personal (regardless of
     *    `isWorkApp`, since the user pinned it there before the work dock
     *    existed and the menu shows "Undock");
     *  - already in the work dock → undock from work;
     *  - work app + work dock enabled + in neither dock → dock to work;
     *  - otherwise → dock to personal.
     */
    fun toggleDock(app: InstalledApp, maxDockedApps: Int) {
        val state = _uiState.value
        LauncherDebugLog.event(
            "toggleDock package=%s docked=%s workDocked=%s workDockEnabled=%s max=%s",
            app.packageName,
            app.isDocked,
            app.isWorkDocked,
            state.isWorkDockEnabled,
            maxDockedApps,
        )
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        when {
            app.isDocked -> dockedAppStore.undock(app.id)
            app.isWorkDocked -> workDockedAppStore.undock(app.id)
            app.isWorkApp && state.isWorkDockEnabled ->
                workDockedAppStore.dock(app.id, columnCount = columns)
            else ->
                dockedAppStore.dock(app.id, columnCount = columns)
        }
        refreshLists()
        logState("toggleDock")
    }

    /** The ids of the apps and folders on screen in [store]'s dock. */
    private fun LauncherUiState.shownOccupantIds(store: DockedAppStore): Set<String> {
        val (apps, folders) = if (store === workDockedAppStore) {
            workDockedApps to workDockFolders
        } else {
            dockedApps to dockFolders
        }
        return apps.mapTo(HashSet()) { it.id }.apply { folders.mapTo(this) { it.id } }
    }

    /**
     * Resolve a shown-grid [row] target against [store] (before any preceding
     * dock/remove mutation changes which rows are visible) and apply it once
     * [appId] is a top-level occupant in [store]. [DOCK_NEW_TOP_ROW] inserts a
     * new row above the first shown row; any row past the last shown row appends
     * a new row below the last kept row.
     */
    private fun resolveShownRowAction(
        store: DockedAppStore,
        shownIds: Set<String>,
        row: Int,
        columns: Int,
    ): Pair<Boolean, Int> =
        if (row == DOCK_NEW_TOP_ROW) {
            true to store.keptRow(0, shownIds, columns)
        } else {
            false to store.keptRow(row, shownIds, columns)
        }

    private fun applyShownRowMove(
        store: DockedAppStore,
        appId: String,
        insertAbove: Boolean,
        keptRow: Int,
        column: Int,
        columns: Int,
        sortOrder: AppListSortOrder,
    ) {
        if (insertAbove) {
            store.insertRowAbove(appId, keptRow, column, columns, sortOrder)
        } else {
            store.move(appId, keptRow, column, columns, sortOrder)
        }
    }

    fun reorderDockedApps(appId: String, row: Int, column: Int) {
        val state = _uiState.value
        LauncherDebugLog.event("reorderDockedApps appId=%s row=%s column=%s", appId, row, column)
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        val (insertAbove, keptRow) = resolveShownRowAction(
            dockedAppStore,
            state.shownOccupantIds(dockedAppStore),
            row,
            columns,
        )
        applyShownRowMove(dockedAppStore, appId, insertAbove, keptRow, column, columns, state.appListSortOrder)
        refreshLists()
        logState("reorderDockedApps")
    }

    /**
     * Dock an app from the app list onto the personal dock at ([row], [column])
     * (the drag-from-list-to-dock gesture). Docks it, then moves it where it was
     * dropped — `move` swaps any occupant aside, exactly like a dock drag.
     */
    fun dockAppAtPosition(appId: String, row: Int, column: Int) =
        dockAppAtPosition(appId, row, column, dockedAppStore, "dockAppAtPosition")

    /**
     * Work-dock variant of [dockAppAtPosition]. The caller only routes a drop
     * here when the dragged app is a work app released over the work dock, so the
     * work dock stays work-apps-only.
     */
    fun dockAppAtWorkDockPosition(appId: String, row: Int, column: Int) =
        dockAppAtPosition(appId, row, column, workDockedAppStore, "dockAppAtWorkDockPosition")

    private fun dockAppAtPosition(
        appId: String,
        row: Int,
        column: Int,
        store: DockedAppStore,
        tag: String,
    ) {
        val state = _uiState.value
        LauncherDebugLog.event("%s appId=%s row=%s column=%s", tag, appId, row, column)
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        // Before docking, which can bring a row back into sight.
        val (insertAbove, keptRow) = resolveShownRowAction(store, state.shownOccupantIds(store), row, columns)
        store.dock(appId, columns)
        applyShownRowMove(store, appId, insertAbove, keptRow, column, columns, state.appListSortOrder)
        refreshLists()
        logState(tag)
    }

    /**
     * Dock an app from the app list and merge it onto an existing personal-dock
     * occupant [targetId], grouping them into a folder (the dock's center-drop
     * gesture). Guarded like [mergeDockFolderMemberInto]: a no-op if the target
     * folder is already at the member cap, so the app stays in the list.
     */
    fun dockAppIntoDockOccupant(appId: String, targetId: String) =
        dockAppIntoDockOccupant(appId, targetId, dockedAppStore, "dockAppIntoDockOccupant")

    /**
     * Work-dock variant of [dockAppIntoDockOccupant]. Routed only for a work app
     * released onto a work-dock occupant, so a work folder never gains a personal
     * member.
     */
    fun dockAppIntoWorkDockOccupant(appId: String, targetId: String) =
        dockAppIntoDockOccupant(appId, targetId, workDockedAppStore, "dockAppIntoWorkDockOccupant")

    private fun dockAppIntoDockOccupant(
        appId: String,
        targetId: String,
        store: DockedAppStore,
        tag: String,
    ) {
        val state = _uiState.value
        LauncherDebugLog.event("%s appId=%s target=%s", tag, appId, targetId)
        val targetFolder = store.dockFolders.firstOrNull { it.id == targetId }
        if (targetFolder != null && targetFolder.memberAppIds.size >= MAX_DOCK_FOLDER_MEMBERS) {
            return
        }
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        store.dock(appId, columns)
        store.mergeIntoFolder(appId, targetId, columns)
        refreshLists()
        logState(tag)
    }

    /**
     * Explicit work-dock toggle invoked from the long-press menu on a
     * [WorkDockCard] entry. Operates only on the work-dock store, so the
     * dual-pin edge case (a work app prefilled into the work dock while still
     * being in the personal dock) un-docks from the work dock specifically —
     * leaving the personal entry untouched. The general [toggleDock] picks
     * the dock by app state, which is what the app-list menu wants but not
     * what a work-dock-card menu wants when both flags are true.
     */
    fun toggleWorkDock(app: InstalledApp, maxDockedApps: Int) {
        val state = _uiState.value
        LauncherDebugLog.event(
            "toggleWorkDock package=%s workDocked=%s max=%s",
            app.packageName,
            app.isWorkDocked,
            maxDockedApps,
        )
        if (app.isWorkDocked) {
            workDockedAppStore.undock(app.id)
        } else {
            workDockedAppStore.dock(app.id, columnCount = deviceRenderableDockIconCount(state.dockIconSizeDp))
        }
        refreshLists()
        logState("toggleWorkDock")
    }

    fun reorderWorkDockedApps(appId: String, row: Int, column: Int) {
        val state = _uiState.value
        LauncherDebugLog.event("reorderWorkDockedApps appId=%s row=%s column=%s", appId, row, column)
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        val (insertAbove, keptRow) = resolveShownRowAction(
            workDockedAppStore,
            state.shownOccupantIds(workDockedAppStore),
            row,
            columns,
        )
        applyShownRowMove(workDockedAppStore, appId, insertAbove, keptRow, column, columns, state.appListSortOrder)
        refreshLists()
        logState("reorderWorkDockedApps")
    }

    // region Dock folders

    /**
     * Merge two personal-dock occupants into a folder (the drag-onto-icon
     * gesture). [targetId] may already be a folder, in which case [sourceId] is
     * added to it.
     */
    fun mergeDockItems(sourceId: String, targetId: String) =
        mergeDockItems(sourceId, targetId, dockedAppStore, "mergeDockItems")

    fun mergeWorkDockItems(sourceId: String, targetId: String) =
        mergeDockItems(sourceId, targetId, workDockedAppStore, "mergeWorkDockItems")

    private fun mergeDockItems(sourceId: String, targetId: String, store: DockedAppStore, tag: String) {
        LauncherDebugLog.event("%s source=%s target=%s", tag, sourceId, targetId)
        store.mergeIntoFolder(sourceId, targetId, deviceRenderableDockIconCount(_uiState.value.dockIconSizeDp))
        refreshLists()
        logState(tag)
    }

    fun addAppToDockFolder(folderId: String, appId: String) =
        addAppToFolder(folderId, appId, dockedAppStore, "addAppToDockFolder")

    fun addAppToWorkDockFolder(folderId: String, appId: String) =
        addAppToFolder(folderId, appId, workDockedAppStore, "addAppToWorkDockFolder")

    private fun addAppToFolder(folderId: String, appId: String, store: DockedAppStore, tag: String) {
        LauncherDebugLog.event("%s folder=%s app=%s", tag, folderId, appId)
        store.addToFolder(folderId, appId, deviceRenderableDockIconCount(_uiState.value.dockIconSizeDp))
        refreshLists()
        logState(tag)
    }

    fun removeAppFromDockFolder(folderId: String, appId: String) =
        removeAppFromFolder(folderId, appId, dockedAppStore, "removeAppFromDockFolder")

    fun removeAppFromWorkDockFolder(folderId: String, appId: String) =
        removeAppFromFolder(folderId, appId, workDockedAppStore, "removeAppFromWorkDockFolder")

    private fun removeAppFromFolder(folderId: String, appId: String, store: DockedAppStore, tag: String) {
        LauncherDebugLog.event("%s folder=%s app=%s", tag, folderId, appId)
        store.removeFromFolder(folderId, appId, deviceRenderableDockIconCount(_uiState.value.dockIconSizeDp))
        refreshLists()
        logState(tag)
    }

    fun undockAppFromDockFolder(folderId: String, appId: String) =
        undockAppFromFolder(folderId, appId, dockedAppStore, "undockAppFromDockFolder")

    fun undockAppFromWorkDockFolder(folderId: String, appId: String) =
        undockAppFromFolder(folderId, appId, workDockedAppStore, "undockAppFromWorkDockFolder")

    /**
     * "Undock" a folder member: take it out of the folder and off the dock
     * entirely (vs "Move out", which pops it back to a loose dock icon). The
     * member is removed from the folder, which would normally re-dock it loose,
     * then immediately undocked so it leaves the dock altogether.
     */
    private fun undockAppFromFolder(folderId: String, appId: String, store: DockedAppStore, tag: String) {
        LauncherDebugLog.event("%s folder=%s app=%s", tag, folderId, appId)
        val columns = deviceRenderableDockIconCount(_uiState.value.dockIconSizeDp)
        store.removeFromFolder(folderId, appId, columns)
        store.undock(appId)
        refreshLists()
        logState(tag)
    }

    fun renameDockFolder(folderId: String, name: String?) {
        LauncherDebugLog.event("renameDockFolder folder=%s", folderId)
        (folderStoreFor(folderId)).renameFolder(folderId, name)
        refreshLists()
        logState("renameDockFolder")
    }

    fun explodeDockFolder(folderId: String) {
        LauncherDebugLog.event("explodeDockFolder folder=%s", folderId)
        folderStoreFor(folderId).explodeFolder(folderId, deviceRenderableDockIconCount(_uiState.value.dockIconSizeDp))
        refreshLists()
        logState("explodeDockFolder")
    }

    // Reorder a member within its folder (Overlay-style drag). Folder ids are
    // unique across both stores, so route to whichever dock owns it.
    fun reorderDockFolderMember(folderId: String, appId: String, targetMemberId: String) {
        LauncherDebugLog.event("reorderDockFolderMember folder=%s app=%s target=%s", folderId, appId, targetMemberId)
        folderStoreFor(folderId).reorderFolderMember(folderId, appId, targetMemberId)
        refreshLists()
        logState("reorderDockFolderMember")
    }

    /**
     * Drag a member out of [folderId] and drop it onto the dock at ([row],
     * [column]) as a loose icon. Removing it from the folder re-docks it loose
     * (auto-collapsing a now-single-member folder); the follow-up move places it
     * where it was dropped, swapping any occupant aside exactly like a dock drag.
     */
    fun moveDockFolderMemberToDock(folderId: String, appId: String, row: Int, column: Int) {
        LauncherDebugLog.event(
            "moveDockFolderMemberToDock folder=%s app=%s row=%s column=%s",
            folderId,
            appId,
            row,
            column,
        )
        val state = _uiState.value
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        val store = folderStoreFor(folderId)
        val (insertAbove, keptRow) = resolveShownRowAction(store, state.shownOccupantIds(store), row, columns)
        store.removeFromFolder(folderId, appId, columns)
        applyShownRowMove(store, appId, insertAbove, keptRow, column, columns, state.appListSortOrder)
        refreshLists()
        logState("moveDockFolderMemberToDock")
    }

    /**
     * Drag a member out of [folderId] and drop it onto another dock occupant
     * [targetId], merging the two into a folder (the dock's center-drop gesture).
     * The member is first removed from its folder (re-docked loose) so the merge
     * sees it as a top-level occupant.
     */
    fun mergeDockFolderMemberInto(folderId: String, appId: String, targetId: String) {
        LauncherDebugLog.event("mergeDockFolderMemberInto folder=%s app=%s target=%s", folderId, appId, targetId)
        val state = _uiState.value
        val columns = deviceRenderableDockIconCount(state.dockIconSizeDp)
        val store = folderStoreFor(folderId)
        // Bail before touching the source folder if the merge can't land: dropping
        // onto a target folder already at the member cap would otherwise strip the
        // member from its folder (and possibly collapse it) for a merge that then
        // no-ops — unlike a normal dock merge, which is an atomic no-op. Merging
        // onto a loose app always lands (it forms a new 2-member folder).
        val targetFolder = store.dockFolders.firstOrNull { it.id == targetId }
        if (targetFolder != null && targetFolder.memberAppIds.size >= MAX_DOCK_FOLDER_MEMBERS) {
            return
        }
        store.removeFromFolder(folderId, appId, columns)
        store.mergeIntoFolder(appId, targetId, columns)
        refreshLists()
        logState("mergeDockFolderMemberInto")
    }

    // A folder id is unique across both stores, so route a rename/explode to
    // whichever dock actually owns it.
    private fun folderStoreFor(folderId: String): DockedAppStore =
        if (workDockedAppStore.dockFolders.any { it.id == folderId }) workDockedAppStore else dockedAppStore

    private fun resolvedDockFolders(
        visibleApps: List<InstalledApp>,
        store: DockedAppStore,
    ): List<ResolvedDockFolder> {
        val byId = visibleApps.associateBy { it.id }
        return store.dockFolders.mapNotNull { folder ->
            val members = folder.memberAppIds.mapNotNull { byId[it] }
            if (members.isEmpty()) {
                null
            } else {
                ResolvedDockFolder(
                    id = folder.id,
                    members = members,
                    name = folder.name,
                    // The store's own count (hidden/uninstalled members
                    // included), so UI capacity checks match the store's.
                    persistedMemberCount = folder.memberAppIds.size,
                )
            }
        }
    }

    // endregion

    fun resetRank(app: InstalledApp) {
        LauncherDebugLog.event("resetRank package=%s", app.packageName)
        appLaunchStatsStore.resetLaunchCount(app.id)
        refreshLists()
        logState("resetRank")
    }

    /**
     * Removes [app] from the recents bar without touching its launch count —
     * "Dismiss" on the recents bar takes that one entry off the bar, not
     * resetting the app's rank in the main list.
     */
    fun removeRecent(app: InstalledApp) {
        LauncherDebugLog.event("removeRecent package=%s", app.packageName)
        appLaunchStatsStore.removeRecent(app.id)
        refreshLists()
        logState("removeRecent")
    }

    fun hideApp(app: InstalledApp) {
        LauncherDebugLog.event("hideApp package=%s docked=%s", app.packageName, app.isDocked)
        hiddenAppStore.hide(app.id)
        refreshLists()
        logState("hideApp")
    }

    fun unhideApp(app: InstalledApp) {
        LauncherDebugLog.event("unhideApp package=%s", app.packageName)
        hiddenAppStore.unhide(app.id)
        refreshLists()
        logState("unhideApp")
    }

    /**
     * Sets a user-supplied display label for [app] that overrides the system-
     * provided launcher name everywhere in the UI and in typed search. Passing
     * a blank string, or one that matches the **currently rendered** default
     * label ([InstalledApp.displayBase], which is the raw system name for
     * personal apps and the work-prefixed form for work-profile apps), clears
     * any existing override (so the app reverts to whatever the launcher
     * would otherwise display). Comparing against `displayBase` rather than
     * the raw `name` matters for work-profile apps: a user who explicitly
     * renames "Work Calendar" to "Calendar" is choosing to drop the prefix,
     * and we must keep that override rather than treating it as a clear
     * because the trimmed text happens to match the raw system label. The
     * override is keyed by [InstalledApp.id], so it survives package
     * upgrades but a fresh install (which produces a new component) starts
     * from the system label again.
     */
    fun renameApp(app: InstalledApp, newName: String) {
        val trimmed = newName.trim()
        val effective: String? = if (trimmed.isEmpty() || trimmed == app.displayBase) {
            LauncherDebugLog.event("renameApp clear package=%s", app.packageName)
            renamedAppStore.clear(app.id)
            null
        } else {
            LauncherDebugLog.event("renameApp package=%s length=%s", app.packageName, trimmed.length)
            renamedAppStore.rename(app.id, trimmed)
            trimmed
        }
        // Mirror the override onto the master installed-app list so the next
        // `filterByName` (which sorts and matches against `displayName`) sees
        // the new label. `markVisibility` later re-applies the same value when
        // it copies isDocked / isHidden / customName onto each derived list,
        // but it runs *after* `filterByName` — without this in-place patch,
        // typing the override into the search field returns no matches until
        // the next reload re-derives `displayName`.
        installedApps = installedApps.map { existing ->
            if (existing.id == app.id && existing.customName != effective) {
                existing.copy(customName = effective)
            } else {
                existing
            }
        }
        refreshLists()
        logState("renameApp")
    }

    /**
     * Sets a user-chosen corner-badge glyph for [app] that overrides the
     * auto-derived country/regional badge. Pass an empty / blank string to
     * clear the override (the app reverts to whatever the disambiguator pass
     * computed, or no badge at all). The override is keyed by [InstalledApp.
     * id] and persists across package upgrades but not fresh installs, the
     * same way [renameApp] is keyed.
     */
    fun setAppBadge(app: InstalledApp, glyph: String?) {
        val trimmed = glyph?.trim().orEmpty()
        val effective: String? = if (trimmed.isEmpty()) {
            LauncherDebugLog.event("setAppBadge clear package=%s", app.packageName)
            customBadgeStore.clear(app.id)
            null
        } else {
            LauncherDebugLog.event("setAppBadge package=%s length=%s", app.packageName, trimmed.length)
            customBadgeStore.setBadge(app.id, trimmed)
            trimmed
        }
        // Mirror the override onto the master installed-app list so the next
        // render of any list derived from `installedApps` sees the new badge
        // before `markVisibility` next runs (parallels the in-place patch in
        // `renameApp` so the dialog can stay open and reflect the change).
        installedApps = installedApps.map { existing ->
            if (existing.id == app.id && existing.customBadge != effective) {
                existing.copy(customBadge = effective)
            } else {
                existing
            }
        }
        refreshLists()
        logState("setAppBadge")
    }

    /**
     * Replaces the launcher icon for [app] with the user-supplied image at
     * [sourceUri] (PNG, JPEG, WEBP, or SVG). The bytes are copied into
     * `filesDir/icon_overrides/` so the override survives package upgrades
     * and process restarts but is wiped if the launcher itself is
     * uninstalled — overrides are scoped to the launcher, not stored on
     * the picked file's original location (which may be a transient
     * `content://` Uri whose grant disappears when the picker activity
     * goes away).
     *
     * Runs the IO + decode work on [ioDispatcher] so the UI stays
     * responsive while a large image is being copied. Returns immediately;
     * the StateFlow update happens off the main thread once the file is on
     * disk.
     */
    fun setAppIconOverride(app: InstalledApp, sourceUri: Uri) {
        setAppIconOverrideInternal(app, sourceUri)
    }

    /**
     * Id-based overload used by the icon-picker callback in
     * `TypeLauncherApp`. The picker activity runs out-of-process and may
     * survive a launcher recreation or full process death; the picker
     * callback only carries an `InstalledApp.id` (round-tripped through
     * `rememberSaveable`), so the ViewModel does the lookup against the
     * authoritative installed-app list. Drops the request silently if the
     * id no longer resolves — for example if the package was uninstalled
     * while the picker was foreground — rather than racing the user with
     * an icon override against a since-vanished package.
     */
    fun setAppIconOverride(appId: String, sourceUri: Uri) {
        // Queue *every* cold-start pick — even when the cached-metadata
        // prefill already has [appId] — until the authoritative
        // `loadInstalledApps()` result lands. The cache can disagree with
        // the fresh load: a package uninstalled during the picker's
        // foreground window still appears in cached metadata, and an
        // override applied here would persist to disk even though the
        // fresh load drops the app. Deferring keeps the override file
        // from being written for a now-defunct InstalledApp; the drain
        // resolves against the post-load list and either applies cleanly
        // or logs a "dropped" event.
        // Keyed on whether the inventory is *known*, not on whether cold
        // start has published. Those were the same question until a degraded
        // read could publish a partial list: after one, `isFreshAppLoadComplete`
        // is true while the list is missing whatever profile failed, and a
        // pick arriving then — the picker returning after a process-death
        // recreation — would resolve against that partial list and be dropped
        // as uninstalled. Same predicate the drain uses, so both entry points
        // ask the one question.
        if (!isAppInventoryComplete) {
            LauncherDebugLog.event("setAppIconOverride deferred: id=%s inventory incomplete", appId)
            pendingIconOverrideRequests[appId] = sourceUri
            return
        }
        val app = installedApps.firstOrNull { it.id == appId }
        if (app == null) {
            LauncherDebugLog.event("setAppIconOverride dropped: id=%s not found", appId)
            return
        }
        setAppIconOverrideInternal(app, sourceUri)
    }

    private fun drainPendingIconOverrideRequest() {
        if (pendingIconOverrideRequests.isEmpty()) return
        if (!isAppInventoryComplete) {
            // Dropping the request below turns "absent from the list" into
            // "uninstalled", and that is only true of a read that saw every
            // profile. A degraded one is missing whatever profile failed, so
            // a pick for an app in it would be discarded for good — the
            // user's choice, gone, with the picker already closed. Keep it
            // queued instead; the first healthy load drains it, the same way
            // the icon trim waits.
            LauncherDebugLog.event("setAppIconOverride drain deferred: inventory incomplete")
            return
        }
        val requests = pendingIconOverrideRequests.toList()
        pendingIconOverrideRequests.clear()
        requests.forEach { (appId, uri) ->
            val app = installedApps.firstOrNull { it.id == appId }
            if (app == null) {
                // Now a real answer rather than a guess: this list saw every
                // profile, so an id it does not hold is genuinely gone.
                LauncherDebugLog.event("setAppIconOverride drained dropped: id=%s not found in fresh load", appId)
            } else {
                setAppIconOverrideInternal(app, uri)
            }
        }
    }

    private fun setAppIconOverrideInternal(app: InstalledApp, sourceUri: Uri) {
        LauncherDebugLog.event("setAppIconOverride package=%s scheme=%s", app.packageName, sourceUri.scheme)
        viewModelScope.launch {
            val savedFile = withContext(ioDispatcher) {
                runCatching {
                    val resolver = this@LauncherViewModel.app.contentResolver
                    val mimeType = resolver.getType(sourceUri)
                    val extension = inferIconExtension(mimeType, sourceUri)
                        ?: throw IllegalArgumentException("Unsupported icon mime=$mimeType uri=$sourceUri")
                    val input = resolver.openInputStream(sourceUri)
                        ?: throw IllegalStateException("openInputStream returned null for $sourceUri")
                    input.use { stream -> iconOverrideStore.setIcon(app.id, stream, extension) }
                }.onFailure { error ->
                    LauncherDebugLog.event(
                        "setAppIconOverride failed package=%s err=%s",
                        app.packageName,
                        error.javaClass.simpleName,
                    )
                }.getOrNull()
            } ?: return@launch
            // Drop any cached bitmaps still pinned under the previous override
            // version so the very next render rasterises the new file. Without
            // this, the pre-upload entry would linger in the LRU until aged
            // out — harmless for correctness (the new `iconCacheId` misses and
            // triggers a fresh load) but a waste of memory.
            AppIconLoader.evict(app.packageName, app.user)
            val path = savedFile.absolutePath
            // Read the version the store captured at commit rather than
            // re-stat'ing: markVisibility later compares against exactly this
            // cached value, so reading the same source keeps the two in step.
            val version = iconOverrideStore.iconVersionFor(app.id)
            installedApps = installedApps.map { existing ->
                if (existing.id == app.id) {
                    existing.copy(customIconPath = path, customIconVersion = version)
                } else {
                    existing
                }
            }
            refreshLists()
            logState("setAppIconOverride")
        }
    }

    /**
     * Drops [app]'s user-supplied icon override (no-op if none was set) and
     * reverts every surface to whatever Android ships for the package. Counter
     * to [setAppIconOverride], the file IO is small (one or two `delete`s) so
     * this runs synchronously on the main thread alongside the in-memory
     * patch and `refreshLists` call.
     */
    fun clearAppIconOverride(app: InstalledApp) {
        LauncherDebugLog.event("clearAppIconOverride package=%s", app.packageName)
        iconOverrideStore.clear(app.id)
        AppIconLoader.evict(app.packageName, app.user)
        installedApps = installedApps.map { existing ->
            if (existing.id == app.id && existing.customIconPath != null) {
                existing.copy(customIconPath = null, customIconVersion = 0L)
            } else {
                existing
            }
        }
        refreshLists()
        logState("clearAppIconOverride")
    }

    private fun inferIconExtension(mimeType: String?, uri: Uri): String? {
        when (mimeType?.lowercase()) {
            "image/svg+xml" -> return "svg"
            "image/png" -> return "png"
            "image/jpeg", "image/jpg" -> return "jpg"
            "image/webp" -> return "webp"
        }
        // Fall back to the path extension for `file://` Uris and for `content://`
        // providers that don't supply a MIME type. A handful of pickers (notably
        // some file-manager apps) hand back `application/octet-stream` and we
        // only have the path to go on.
        val pathExt = uri.lastPathSegment?.substringAfterLast('.', missingDelimiterValue = "")?.lowercase()
        return when (pathExt) {
            "svg", "png", "jpg", "jpeg", "webp" -> if (pathExt == "jpeg") "jpg" else pathExt
            else -> null
        }
    }

    fun addWidget(appWidgetId: Int) {
        val placement = pendingWidgetPlacement ?: PendingWidgetPlacement(
            pageIndex = _uiState.value.lastWidgetPage,
            addToNewPageAfterSelection = false,
        )
        if (placement.toHome) {
            addHomeWidget(appWidgetId)
            return
        }
        val targetPage = if (placement.addToNewPageAfterSelection) {
            (placement.pageIndex + 1).coerceAtMost(widgetStore.widgetPages.size)
        } else {
            placement.pageIndex.coerceInWidgetPages(widgetStore.widgetPages)
        }
        LauncherDebugLog.event(
            "addWidget appWidgetId=%s page=%s newPage=%s",
            appWidgetId,
            placement.pageIndex,
            placement.addToNewPageAfterSelection,
        )
        widgetStore.add(
            appWidgetId = appWidgetId,
            pageIndex = placement.pageIndex,
            addToNewPageAfter = placement.addToNewPageAfterSelection,
        )
        placement.defaultSpan?.let { span -> widgetStore.setCustomSpan(appWidgetId, span) }
        rememberWidgetProvider(appWidgetId)
        pendingWidgetPlacement = null
        _uiState.update {
            val widgetPages = widgetStore.widgetPages
            val clamped = targetPage.coerceInWidgetPages(widgetPages)
            it.copy(
                destination = LauncherDestination.Widgets(clamped),
                lastWidgetPage = clamped,
                isAddingWidget = false,
                isLoadingAvailableWidgets = false,
                widgetIds = widgetStore.widgetIds,
                homeWidgetIds = widgetStore.homeWidgetIds,
                widgetPages = widgetPages,
                widgetHeights = widgetStore.customHeights,
                widgetSpans = widgetStore.customSpans,
                widgetProviderLabels = widgetStore.providerLabels,
            )
        }
        logState("addWidget")
    }

    private fun addHomeWidget(appWidgetId: Int) {
        LauncherDebugLog.event("addWidget appWidgetId=%s home", appWidgetId)
        widgetStore.addToHome(appWidgetId)
        pendingWidgetPlacement?.defaultSpan?.let { span -> widgetStore.setCustomSpan(appWidgetId, span) }
        rememberWidgetProvider(appWidgetId)
        pendingWidgetPlacement = null
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Home,
                isAddingWidget = false,
                isLoadingAvailableWidgets = false,
                widgetIds = widgetStore.widgetIds,
                homeWidgetIds = widgetStore.homeWidgetIds,
                widgetHeights = widgetStore.customHeights,
                widgetSpans = widgetStore.customSpans,
                widgetProviderLabels = widgetStore.providerLabels,
            )
        }
        logState("addWidget home")
    }

    /**
     * Records the provider behind a just-added widget so a future backup
     * restore can offer to re-bind it (see [WidgetProviderRecord]). The widget
     * is bound by the time [addWidget] runs, so [AppWidgetManager.getAppWidgetInfo]
     * resolves here even though it won't after a restore strands the ID. Best
     * effort: a null lookup (a bind that resolves late) just skips the record,
     * and the widget falls back to the plain "unavailable" card.
     */
    private fun rememberWidgetProvider(appWidgetId: Int) {
        // getAppWidgetInfo crosses AppWidgetService and loadLabel goes through
        // PackageManager, so resolve off the main thread — this runs from the
        // add/replace success callback, on the frame that dismisses the picker
        // or configure screen. Only the resolve is on IO; the store write and
        // state update hop back to the main thread, where every other widget
        // mutation lives, so the store's in-memory pages are never touched
        // across threads.
        viewModelScope.launch {
            val record = withContext(ioDispatcher) {
                val info = runCatching { AppWidgetManager.getInstance(app).getAppWidgetInfo(appWidgetId) }.getOrNull()
                val component = info?.provider ?: return@withContext null
                val personalUser = Process.myUserHandle()
                val profile = info.profile ?: personalUser
                val serial = app.getSystemService<UserManager>()?.getSerialNumberForUser(profile) ?: 0L
                val label = info.loadLabel(app.packageManager)?.takeIf { it.isNotBlank() } ?: component.packageName
                // The same classification the sweep reads a live binding
                // back as (widgetProfileKind), so the two always agree. A
                // kind that can't be read now is recorded as unknown, like a
                // legacy record: nothing is ever inferred from it, which
                // beats persisting a wrong kind the sweep would later act on.
                val kind = launcherAppsService.widgetProfileKind(profile, personalUser)
                if (kind == null) {
                    LauncherDebugLog.warning("rememberWidgetProvider: profile kind unknown id=%s", appWidgetId)
                }
                WidgetProviderRecord(component, serial, label, profileKind = kind)
            } ?: return@launch
            // The widget may have been removed while the lookup ran; don't
            // resurrect a provider entry for an ID that's no longer tracked.
            if (appWidgetId !in widgetStore.widgetIds) return@launch
            val existing = widgetStore.providerRecord(appWidgetId)
            val resolvedRecord = if (record.profileKind == null && existing != null && existing.component == record.component) {
                record.copy(profileKind = existing.profileKind)
            } else {
                record
            }
            widgetStore.setProvider(appWidgetId, resolvedRecord)
            _uiState.update { it.copy(widgetProviderLabels = widgetStore.providerLabels) }
            LauncherDebugLog.event(
                "rememberWidgetProvider id=%s component=%s",
                appWidgetId,
                resolvedRecord.component.flattenToShortString(),
            )
        }
    }

    fun moveWidget(appWidgetId: Int, direction: WidgetMoveDirection) {
        LauncherDebugLog.event("moveWidget appWidgetId=%s direction=%s", appWidgetId, direction)
        val isHomeWidget = appWidgetId in widgetStore.homeWidgetIds
        widgetStore.move(appWidgetId, direction)
        _uiState.update {
            val widgetPages = widgetStore.widgetPages
            val current = (it.destination as? LauncherDestination.Widgets)?.pageIndex ?: it.lastWidgetPage
            val clamped = current.coerceInWidgetPages(widgetPages)
            it.copy(
                destination = if (isHomeWidget) it.destination else LauncherDestination.Widgets(clamped),
                lastWidgetPage = clamped,
                widgetIds = widgetStore.widgetIds,
                homeWidgetIds = widgetStore.homeWidgetIds,
                widgetPages = widgetPages,
                widgetHeights = widgetStore.customHeights,
                widgetSpans = widgetStore.customSpans,
                widgetProviderLabels = widgetStore.providerLabels,
            )
        }
        logState("moveWidget")
    }

    fun resizeWidgetWidth(appWidgetId: Int, span: Int) {
        LauncherDebugLog.event("resizeWidgetWidth appWidgetId=%s span=%s", appWidgetId, span)
        widgetStore.setCustomSpan(appWidgetId, span)
        _uiState.update { it.copy(widgetSpans = widgetStore.customSpans) }
        logState("resizeWidgetWidth")
    }

    fun resizeWidget(appWidgetId: Int, heightDp: Int) {
        LauncherDebugLog.event("resizeWidget appWidgetId=%s heightDp=%s", appWidgetId, heightDp)
        widgetStore.setCustomHeight(appWidgetId, heightDp)
        _uiState.update { it.copy(widgetHeights = widgetStore.customHeights) }
        logState("resizeWidget")
    }

    /**
     * Bumps [LauncherUiState.workProfileWidgetRefreshToken] so work-profile
     * widget cards recreate their host view and re-fetch RemoteViews now that
     * the managed profile is available again. See the token's doc in
     * `LauncherUiState`; driven by `ACTION_MANAGED_PROFILE_AVAILABLE`.
     */
    private fun refreshWorkProfileWidgets() {
        _uiState.update {
            it.copy(workProfileWidgetRefreshToken = it.workProfileWidgetRefreshToken + 1)
        }
        LauncherDebugLog.event("refreshWorkProfileWidgets token=%s", _uiState.value.workProfileWidgetRefreshToken)
    }

    internal fun refreshWorkProfileWidgetsForTest() = refreshWorkProfileWidgets()

    internal fun refreshAvailableWidgetsForTest() {
        _uiState.update { it.copy(availableWidgets = loadAvailableWidgets()) }
    }

    internal fun showAgendaEventsForTest(events: List<AgendaEvent>) {
        // Block the deferred home-ready load so the timeout can't overwrite the
        // seeded events with a real CalendarContract result.
        initialAgendaTriggered = true
        agendaVersion++
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Agenda,
                agenda = if (events.isEmpty()) AgendaUiState.Empty else AgendaUiState.Events(events),
            )
        }
        logState("showAgendaEventsForTest")
    }

    internal fun showWidgetPickerForTest(availableWidgets: List<WidgetProvider>) {
        showWidgetPicker(availableWidgets)
    }

    fun removeWidget(appWidgetId: Int) {
        LauncherDebugLog.event("removeWidget appWidgetId=%s", appWidgetId)
        val isHomeWidget = appWidgetId in widgetStore.homeWidgetIds
        widgetStore.remove(appWidgetId)
        _uiState.update {
            val widgetPages = widgetStore.widgetPages
            val current = (it.destination as? LauncherDestination.Widgets)?.pageIndex ?: it.lastWidgetPage
            val clamped = current.coerceInWidgetPages(widgetPages)
            it.copy(
                destination = if (isHomeWidget) it.destination else LauncherDestination.Widgets(clamped),
                lastWidgetPage = clamped,
                widgetIds = widgetStore.widgetIds,
                homeWidgetIds = widgetStore.homeWidgetIds,
                widgetPages = widgetPages,
                widgetHeights = widgetStore.customHeights,
                widgetSpans = widgetStore.customSpans,
                widgetProviderLabels = widgetStore.providerLabels,
                strandedWidgetIds = it.strandedWidgetIds - appWidgetId,
            )
        }
        logState("removeWidget")
    }

    /** The provider remembered for [appWidgetId], for re-binding a restore placeholder. */
    fun widgetProviderRecord(appWidgetId: Int): WidgetProviderRecord? =
        widgetStore.providerRecord(appWidgetId)

    /**
     * Swaps a restore placeholder's stranded [oldWidgetId] for the freshly-bound
     * [newWidgetId] in its existing slot (see [WidgetStore.replaceId]), then
     * refreshes the provider record from the now-live binding. The widget stops
     * being stranded and renders normally.
     */
    fun replaceWidget(oldWidgetId: Int, newWidgetId: Int) {
        LauncherDebugLog.event("replaceWidget old=%s new=%s", oldWidgetId, newWidgetId)
        widgetStore.replaceId(oldWidgetId, newWidgetId)
        rememberWidgetProvider(newWidgetId)
        _uiState.update {
            it.copy(
                widgetIds = widgetStore.widgetIds,
                homeWidgetIds = widgetStore.homeWidgetIds,
                widgetPages = widgetStore.widgetPages,
                widgetHeights = widgetStore.customHeights,
                widgetSpans = widgetStore.customSpans,
                widgetProviderLabels = widgetStore.providerLabels,
                strandedWidgetIds = it.strandedWidgetIds - oldWidgetId,
            )
        }
        logState("replaceWidget")
    }

    /**
     * Publishes the set of widget IDs the host hasn't allocated on this device,
     * computed by the startup reconciliation sweep. Those with a remembered
     * provider render as tappable restore placeholders. Purely informational —
     * nothing is deleted on this signal.
     */
    fun setStrandedWidgetIds(ids: Set<Int>) {
        LauncherDebugLog.event("setStrandedWidgetIds %s ids=%s", ids.size, ids)
        _uiState.update { it.copy(strandedWidgetIds = ids) }
    }

    /**
     * Adds [ids] to the stranded set: widgets whose binding the misbound sweep
     * just released (see `misboundRestoredWidgetIds`), which from here on
     * render as restore placeholders like any other stranded widget.
     */
    fun addStrandedWidgetIds(ids: Set<Int>) {
        if (ids.isEmpty()) return
        LauncherDebugLog.event("addStrandedWidgetIds %s ids=%s", ids.size, ids)
        _uiState.update { it.copy(strandedWidgetIds = it.strandedWidgetIds + ids) }
    }

    /**
     * Withdraws a restore offer: [ids] were stranded by `restoreOfferChanges`
     * for a binding that resolved to nothing, and it has since resolved after
     * all (its work profile came back), so their cards return to the live
     * widget.
     */
    fun removeStrandedWidgetIds(ids: Set<Int>) {
        if (ids.isEmpty()) return
        LauncherDebugLog.event("removeStrandedWidgetIds %s ids=%s", ids.size, ids)
        _uiState.update { it.copy(strandedWidgetIds = it.strandedWidgetIds - ids) }
    }

    /**
     * Reloads [widgetStore] after [WidgetRestoredReceiver] rewrites it on disk
     * while this process is already running, publishing the remapped IDs and
     * bumping [LauncherUiState.widgetRestoreToken] so [MainActivity] re-runs
     * widget reconciliation against the fresh IDs.
     */
    private fun reloadWidgetsFromStore() {
        widgetStore.reload()
        LauncherDebugLog.event("reloadWidgetsFromStore ids=%s", widgetStore.widgetIds)
        _uiState.update {
            val widgetPages = widgetStore.widgetPages
            val clamped = it.lastWidgetPage.coerceInWidgetPages(widgetPages)
            val destination = if (it.destination is LauncherDestination.Widgets) {
                LauncherDestination.Widgets(it.destination.pageIndex.coerceInWidgetPages(widgetPages))
            } else {
                it.destination
            }
            it.copy(
                destination = destination,
                lastWidgetPage = clamped,
                widgetIds = widgetStore.widgetIds,
                homeWidgetIds = widgetStore.homeWidgetIds,
                widgetPages = widgetPages,
                widgetHeights = widgetStore.customHeights,
                widgetSpans = widgetStore.customSpans,
                widgetProviderLabels = widgetStore.providerLabels,
                strandedWidgetIds = it.strandedWidgetIds.intersect(widgetStore.widgetIds.toSet()),
                widgetRestoreToken = it.widgetRestoreToken + 1,
            )
        }
        logState("reloadWidgetsFromStore")
    }

    /**
     * Backfills a provider record onto a live bound widget that either predates
     * provider capture (`existing == null`) or carries a pre-kind legacy record
     * on the same device (`existing.profileKind == null` with a matching
     * component and user serial), so its next backup restore has full provider
     * and profile-kind metadata. Never overwrites a record that already carries
     * a [WidgetProfileKind].
     */
    fun backfillWidgetProvider(appWidgetId: Int, record: WidgetProviderRecord) {
        if (appWidgetId !in widgetStore.widgetIds) return
        val existing = widgetStore.providerRecord(appWidgetId)
        val shouldWrite = when {
            existing == null -> true
            existing.profileKind == null &&
                record.profileKind != null &&
                existing.component == record.component &&
                existing.profileSerial == record.profileSerial -> true
            else -> false
        }
        if (!shouldWrite) return
        widgetStore.setProvider(appWidgetId, record)
        _uiState.update { it.copy(widgetProviderLabels = widgetStore.providerLabels) }
        LauncherDebugLog.event(
            "backfillWidgetProvider id=%s component=%s kind=%s",
            appWidgetId,
            record.component.flattenToShortString(),
            record.profileKind,
        )
    }

    fun openSettings() {
        // Settings replaces Home wholesale, which counts as leaving Home: end
        // widget edit mode (and its picker) so closing Settings lands on the
        // plain Home rather than a still-open editor.
        stopEditingHomeWidgets()
        _uiState.update { it.copy(isSettingsOpen = true, isRecentsOpen = false) }
        logState("openSettings")
    }

    fun closeSettings() {
        _uiState.update { it.copy(isSettingsOpen = false) }
        logState("closeSettings")
    }

    /**
     * If Play's answer is `UNKNOWN` — "available, but nothing in progress" —
     * [progressForInstallStatus] would otherwise preserve whatever the
     * banner was already showing, to protect a genuine accept in progress.
     * While [isAwaitingPlayUpdateRecovery], there is no such accept to
     * protect, so this falls back to `Idle` instead — exposing the
     * retryable Update action the fresh handle actually supports rather
     * than leaving the spinner stuck with no escape (Codex on PR #648).
     */
    fun setPlayUpdateAvailable(
        availableVersionCode: Int?,
        installStatus: Int = InstallStatus.UNKNOWN,
    ) {
        val previous = _uiState.value.playUpdate as? PlayUpdateState.Available
        val versionChanged = previous != null && previous.versionCode != availableVersionCode
        if (versionChanged) {
            // A different version is being offered (rare — typically a server-side
            // rollout swap). Reset any in-flight progress so the new version is
            // presented from a clean Idle state.
            currentPlayUpdateProgress = UpdateProgress.Idle
        }
        // Both sides of this comparison must run the same null-version-code
        // fallback (playUpdateDismissalKey), or a dismissal recorded against an
        // unreported version code (BuildConfig.VERSION_CODE + 1) could never
        // match this read, which also sees a null versionCode when Play
        // doesn't report one — the dismissal would silently never stick.
        val isPersistDismissed = playUpdateDismissalKey(availableVersionCode, BuildConfig.VERSION_CODE) ==
            playUpdateStore.dismissedVersionCode
        val fallback = if (isAwaitingPlayUpdateRecovery) UpdateProgress.Idle else currentPlayUpdateProgress
        isAwaitingPlayUpdateRecovery = false
        val progress = progressForInstallStatus(installStatus, fallback = fallback)
        currentPlayUpdateProgress = progress
        if (versionChanged || progress != UpdateProgress.Downloaded) invalidatePendingRestartAttempt()
        _uiState.update { state ->
            state.copy(
                playUpdate = PlayUpdateState.Available(
                    versionCode = availableVersionCode,
                    isDismissed = isPersistDismissed,
                    progress = progress,
                ),
                // A version swap that lands as DOWNLOADED on the very first
                // report (a staged rollout replacing an already-downloaded
                // build) must not inherit the old build's failure just
                // because the resulting progress also happens to be
                // Downloaded — the version check has to be independent of
                // the resulting progress, not folded into it (Codex on PR
                // #648).
                playUpdateRestartFailed = !versionChanged && state.playUpdateRestartFailed && progress == UpdateProgress.Downloaded,
            )
        }
        logState("setPlayUpdateAvailable=%s progress=%s", availableVersionCode, progress)
    }

    fun setPlayUpdateUnavailable() {
        isAwaitingPlayUpdateRecovery = false
        currentPlayUpdateProgress = UpdateProgress.Idle
        invalidatePendingRestartAttempt()
        _uiState.update { it.copy(playUpdate = PlayUpdateState.NotAvailable, playUpdateRestartFailed = false) }
        logState("setPlayUpdateUnavailable")
    }

    /**
     * Called when a Play update *check* fails (flaky network, Play transiently
     * unavailable) — distinct from a check that succeeds and reports no update
     * ([setPlayUpdateUnavailable]). An *ambient* check (`onResume`, cold start)
     * that fails carries no information, so it must leave the banner exactly
     * as it is, in every progress state including `Starting` — resetting
     * `Starting` here unconditionally would race `PlayUpdateChecker.startUpdate`'s
     * own install listener (registered *before* the sheet opens) and could
     * snap a real, in-progress download's banner back to "Update", exposing
     * a button whose cached handle was already consumed.
     *
     * The one exception: while [isAwaitingPlayUpdateRecovery], a failure
     * from the recovery's *own* originating check IS itself an answer that
     * resolves the busy placeholder — leaving it parked would strand the
     * banner on the spinner indefinitely, with no retry action until some
     * later success happens to land. [token] must be the exact value
     * [beginPlayUpdateRecovery] returned for the still-pending recovery — or
     * the recovery must have been marked [abandonPendingPlayUpdateRecovery];
     * an ambient check otherwise passes no token at all (the default
     * `null`), so it can't resolve a recovery through this path — see
     * [recoveryToken] for why only the originating check's failure may.
     */
    fun setPlayUpdateCheckFailed(token: Int? = null) {
        if (isAwaitingPlayUpdateRecovery && (isRecoveryAbandoned || (token != null && token == recoveryToken))) {
            isAwaitingPlayUpdateRecovery = false
            isRecoveryAbandoned = false
            setPlayUpdateProgress(UpdateProgress.Idle)
        }
        logState("setPlayUpdateCheckFailed preserving=%s", _uiState.value.playUpdate)
    }

    /**
     * Called from `MainActivity.onDestroy()`. If a recovery is still
     * pending, its own originating check can never resolve it now — the
     * `PlayUpdateChecker` instance carrying out that check belongs to this
     * now-destroyed activity, and `MainActivity`'s `isDestroyed` guards
     * reject its callbacks (see the recovery-fix comments in
     * `MainActivity.checkPlayUpdate`). Without this, the recreated
     * activity's own ambient checks carry no token and can resolve the
     * recovery only on success, stranding the banner on the busy spinner
     * until a *later* successful check happens to land if the immediate
     * next one merely fails (Codex on PR #648, round 10). Relaxing to "the
     * next answer from any check resolves it" is exactly what an ordinary
     * ambient *success* already does safely — a failure from the abandoned
     * state degrades the same way the recovery's own failure always has
     * (exposing a retryable `Idle` even without a confirmed handle).
     */
    fun abandonPendingPlayUpdateRecovery() {
        if (isAwaitingPlayUpdateRecovery) isRecoveryAbandoned = true
    }

    fun dismissPlayUpdate() {
        val update = _uiState.value.playUpdate as? PlayUpdateState.Available ?: return
        playUpdateStore.dismissedVersionCode = playUpdateDismissalKey(update.versionCode, BuildConfig.VERSION_CODE)
        _uiState.update { it.copy(playUpdate = update.copy(isDismissed = true)) }
        logState("dismissPlayUpdate=%s", update.versionCode)
    }

    /**
     * Drives the banner's in-flight status. Called when the user taps Update
     * (Starting). When [progress] is `Idle` the banner falls back to the
     * original "Update" CTA — used to recover from a canceled Play sheet or
     * a download failure.
     */
    fun setPlayUpdateProgress(progress: UpdateProgress) {
        currentPlayUpdateProgress = progress
        val update = _uiState.value.playUpdate as? PlayUpdateState.Available ?: return
        if (update.progress == progress) return
        if (progress != UpdateProgress.Downloaded) invalidatePendingRestartAttempt()
        _uiState.update {
            it.copy(
                playUpdate = update.copy(progress = progress),
                playUpdateRestartFailed = it.playUpdateRestartFailed && progress == UpdateProgress.Downloaded,
            )
        }
        logState("setPlayUpdateProgress=%s", progress)
    }

    /**
     * Bridge for `PlayUpdateChecker`'s `InstallStateUpdatedListener` —
     * translates Play's raw [InstallStatus] code into our [UpdateProgress]
     * state machine and applies it to the banner. Returns whether the caller
     * should trigger a fresh `PlayUpdateChecker.checkForUpdate`: the only way
     * [progressForInstallStatus] lands on `Idle` from something that wasn't
     * already `Idle` is a genuine `CANCELED`/`FAILED` (its `UNKNOWN` preserves
     * the fallback, and every other status maps to its own non-Idle
     * progress) — heard directly, with no resume in between, if the user
     * never left this screen while the download was live.
     * `PlayUpdateChecker.startUpdate` already cleared its cached handle the
     * moment the sheet opened, and nothing else refreshes it, so exposing
     * `Idle`'s tappable Update action here — before that recheck has run —
     * would let a repeat tap find no handle and fall back to the external
     * Play listing instead of retrying the in-app flow (Codex on PR #648).
     * Show the busy state instead and let the recheck's own
     * `setPlayUpdateAvailable`/`setPlayUpdateUnavailable` land on the real
     * `Idle` once the handle (or its absence) is confirmed.
     */
    /**
     * Returns the [recoveryToken] to pass into the recovery check this
     * transition triggers, or `null` if no recheck is needed — see
     * [beginPlayUpdateRecovery] and [isAwaitingPlayUpdateRecovery].
     */
    fun onPlayUpdateInstallStatus(installStatus: Int): Int? {
        val previousProgress = currentPlayUpdateProgress
        val mapped = progressForInstallStatus(installStatus, fallback = previousProgress)
        val refreshNeeded = mapped == UpdateProgress.Idle && previousProgress != UpdateProgress.Idle
        return if (refreshNeeded) {
            beginPlayUpdateRecovery()
        } else {
            setPlayUpdateProgress(mapped)
            null
        }
    }

    /**
     * Parks the banner on the busy `Starting` placeholder while a recovery
     * check is launched to resolve it — see [isAwaitingPlayUpdateRecovery].
     * Returns the [recoveryToken] identifying this specific recovery; the
     * caller must thread it into the `checkForUpdate` call that performs
     * the actual recovery and pass it to [setPlayUpdateCheckFailed] on that
     * call's failure. Used by `MainActivity.onPlayUpdateLaunchResult`'s
     * decline handling; [onPlayUpdateInstallStatus]'s failed/canceled path
     * calls this directly since it already computes the transition itself.
     */
    fun beginPlayUpdateRecovery(): Int {
        isAwaitingPlayUpdateRecovery = true
        isRecoveryAbandoned = false
        setPlayUpdateProgress(UpdateProgress.Starting)
        return ++recoveryToken
    }

    /**
     * Bumped on every Restart tap, so a delayed failure callback from an
     * earlier tap can't redisplay an error a later tap already superseded.
     * Lives here rather than on `MainActivity` because `completeUpdate()`'s
     * failure is asynchronous and carries no Android lifecycle scoping — it
     * still fires even after the activity that started it is destroyed, so
     * an activity-local counter resets on every recreation while the
     * callback it's meant to invalidate survives: two attempts made in two
     * different activity instances (a rotation between them) could both
     * land attempt number 1, and the old instance's stale failure would
     * still pass the check. This `ViewModel` is retained across
     * configuration changes, so the identity survives exactly as long as
     * the callback that needs invalidating does (Codex on PR #648, round 6).
     */
    private var latestRestartAttempt = 0

    /**
     * Burns the current [latestRestartAttempt] id so a still-pending
     * `completeUpdate()` callback for it can no longer pass
     * [setPlayUpdateRestartFailed]'s check. Called wherever progress leaves
     * `Downloaded` for a reason *other* than a new Restart tap (which
     * already invalidates the prior id itself, via
     * [beginPlayUpdateRestartAttempt]'s own increment): if the same version
     * leaves and later re-enters `Downloaded` (a failed install recovered
     * by a fresh download) while that old attempt is still in flight, its
     * eventual failure would otherwise pass both the version and progress
     * checks and redisplay against a download it was never about (Codex on
     * PR #648, round 9).
     */
    private fun invalidatePendingRestartAttempt() {
        latestRestartAttempt++
    }

    /**
     * The banner's Restart, tapped again after [_uiState]'s
     * `playUpdateRestartFailed` was last set. Cleared on the way in, like
     * every other failure line on these screens — the next tap supersedes
     * whatever the last one reported, whichever way this one goes.
     *
     * [setPlayUpdateAvailable] and [setPlayUpdateProgress] also clear it
     * whenever progress leaves `Downloaded` for any other reason (a newer
     * version offered, the update becoming unavailable, progress otherwise
     * reset) — a stale "Couldn't restart" from the update this replaced must
     * not appear to describe the one now showing (Codex on PR #648).
     */
    fun clearPlayUpdateRestartFailed() {
        _uiState.update { it.copy(playUpdateRestartFailed = false) }
    }

    /**
     * The banner's Restart tap: clears any previous failure and returns the
     * attempt id to pass back into [setPlayUpdateRestartFailed] alongside
     * the version code being restarted, so that callback can tell this
     * attempt apart from both a later retry and one made before an activity
     * recreation.
     */
    fun beginPlayUpdateRestartAttempt(): Int {
        clearPlayUpdateRestartFailed()
        return ++latestRestartAttempt
    }

    /**
     * `PlayUpdateChecker.completeFlexibleUpdate`'s failure callback.
     * [attempt] is the id [beginPlayUpdateRestartAttempt] returned when this
     * failure's tap was made; ignored once a later tap has bumped
     * [latestRestartAttempt] past it, whether that later tap is still in
     * flight or has already resolved — the version+progress check below
     * can't tell two attempts on the *same* build apart on its own (Codex on
     * Simmo PR #238). [attemptedVersionCode] is the version that tap was
     * actually restarting, captured by the caller at tap time — the install
     * is asynchronous, so by the time this lands the banner may already show
     * a different build (a recheck switched it, or made the update
     * unavailable), and setting the flag unconditionally would show that
     * build the *previous* attempt's failure (Codex on Simmo PR #238, the
     * identical bug). Applied only while the banner is still showing that
     * same build, still `Downloaded` — a resumed download for the same
     * version code, still pending, is not the completion this failure was
     * about either.
     */
    fun setPlayUpdateRestartFailed(attempt: Int, attemptedVersionCode: Int?) {
        if (attempt != latestRestartAttempt) return
        val current = _uiState.value.playUpdate as? PlayUpdateState.Available ?: return
        if (current.versionCode != attemptedVersionCode || current.progress != UpdateProgress.Downloaded) return
        _uiState.update { it.copy(playUpdateRestartFailed = true) }
        logState("setPlayUpdateRestartFailed")
    }

    fun openPlayStoreListing() {
        LauncherDebugLog.event("openPlayStoreListing package=%s", app.packageName)
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${app.packageName}"))
        try {
            startActivity(marketIntent)
        } catch (exception: ActivityNotFoundException) {
            LauncherDebugLog.failure(exception, "openPlayStoreListing market intent unavailable")
            try {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=${app.packageName}"),
                    ),
                )
            } catch (browserException: ActivityNotFoundException) {
                // No Play Store *and* no browser (stripped-down OEM / kiosk
                // builds) — launching the web fallback unguarded crashed the
                // launcher. Nothing more to fall back to, so just log it.
                LauncherDebugLog.failure(browserException, "openPlayStoreListing web fallback unavailable")
            }
        }
    }

    /**
     * Open the app store to search for [query] — the "No matches" action when a
     * typed name is not an installed app. Tries the Play Store app first, falls
     * back to its web listing, and toasts only when neither a store nor a
     * browser can take it. The query is the user's typed search text, so it is
     * privacy-sensitive: log its length, never its content (see the Privacy
     * rule in AGENTS.md).
     */
    fun searchAppStore(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        // A fixed breadcrumb only. The query is the user's search text, so
        // nothing derived from it — not the text, not even its length — is
        // logged, matching the filter-timing telemetry that excludes both
        // (Privacy rule; off-device sinks mirror numeric values too).
        LauncherDebugLog.event("searchAppStore invoked")
        // Store app first, then the web listing, then a toast. Failures log a
        // reason and the exception *type* only — never the throwable itself:
        // ActivityNotFoundException.getMessage() embeds the whole intent
        // including its `market://search?q=<query>` data URI, so recording it
        // would carry the user's typed query into the retained log and
        // Crashlytics (Privacy rule).
        if (launchAppStoreSearch(playStoreSearchIntent(trimmed), "market")) return
        if (launchAppStoreSearch(playStoreSearchWebIntent(trimmed), "web fallback")) return
        // No store app *and* no browser, or device policy denies both
        // (stripped-down OEM / kiosk / managed builds). Nothing left to try, so
        // tell the user rather than failing silently.
        Toast.makeText(app, R.string.app_store_search_unavailable, Toast.LENGTH_SHORT).show()
    }

    /**
     * Start one app-store-search [intent], returning whether it launched.
     * Catches both the "no handler" ([ActivityNotFoundException]) and the
     * "policy-denied" ([SecurityException]) cases a managed device can raise, so
     * a denied store launch falls through to the web fallback and a denied
     * fallback reaches the toast instead of crashing. [reason] labels the
     * attempt in the log; neither branch logs the throwable (see [searchAppStore]).
     */
    private fun launchAppStoreSearch(intent: Intent, reason: String): Boolean =
        try {
            startActivity(intent)
            true
        } catch (exception: ActivityNotFoundException) {
            LauncherDebugLog.event("searchAppStore %s unavailable: %s", reason, exception.javaClass.simpleName)
            false
        } catch (exception: SecurityException) {
            LauncherDebugLog.event("searchAppStore %s denied: %s", reason, exception.javaClass.simpleName)
            false
        }

    fun setDockEnabled(isEnabled: Boolean) {
        dockSettingsStore.isDockEnabled = isEnabled
        _uiState.update { it.copy(isDockEnabled = isEnabled) }
        refreshLists()
        logState("setDockEnabled")
    }

    fun setAppListLayout(layout: AppListLayout) {
        dockSettingsStore.appListLayout = layout
        // Choosing a style is an answer to the grid offer too.
        dockSettingsStore.isGridOfferAnswered = true
        _uiState.update { it.copy(appListLayout = layout, isGridOfferPending = false) }
        logState("setAppListLayout")
    }

    /** "Show grid" on Home's one-time offer: the names-below grid. */
    fun acceptGridOffer() {
        setAppListLayout(AppListLayout.NameBelow)
    }

    /** Declines Home's offer to show apps as a grid, for good. */
    fun dismissGridOffer() {
        dockSettingsStore.isGridOfferAnswered = true
        _uiState.update { it.copy(isGridOfferPending = false) }
        logState("dismissGridOffer")
    }

    fun setDockLayout(layout: DockLayout) {
        dockSettingsStore.dockLayout = layout
        _uiState.update { it.copy(dockLayout = layout) }
        logState("setDockLayout")
    }

    fun setAppListSortOrder(sortOrder: AppListSortOrder) {
        dockSettingsStore.appListSortOrder = sortOrder
        _uiState.update { it.copy(appListSortOrder = sortOrder) }
        refreshLists()
        logState("setAppListSortOrder")
    }

    fun setLetterStripEnabled(isEnabled: Boolean) {
        dockSettingsStore.isLetterStripEnabled = isEnabled
        _uiState.update { it.copy(isLetterStripEnabled = isEnabled) }
        // A name sort keeps its order in the Compact tier while the strip is on
        // (see effectiveAppListSortOrder), so the lists may reorder.
        refreshLists()
        logState("setLetterStripEnabled=%s", isEnabled)
    }

    /**
     * "Group apps into folders". Using the switch also answers the Home offer,
     * so it never asks about something the user has already chosen.
     */
    fun setAppFoldersEnabled(isEnabled: Boolean) {
        appFolderStore.isEnabled = isEnabled
        appFolderStore.isOfferAnswered = true
        _uiState.update { it.copy(isAppFoldersEnabled = isEnabled, isAppFoldersOfferPending = false) }
        refreshFolderSearch()
        if (isEnabled) {
            maybeStartAiSort()
        } else {
            stopAiSort()
            refreshPlaySort()
        }
        logState("setAppFoldersEnabled=%s", isEnabled)
    }

    /**
     * "Sort with on-device AI". Using the switch, or the offer at the top of
     * Other, answers that offer for good.
     */
    fun setAiSortEnabled(isEnabled: Boolean) {
        appFolderStore.isAiSortEnabled = isEnabled
        appFolderStore.isAiOfferAnswered = true
        _uiState.update {
            it.copy(
                isAiSortEnabled = isEnabled,
                isAiSortOfferPending = false,
                aiSort = if (isEnabled) it.aiSort else AiSortProgress(),
            )
        }
        if (isEnabled) {
            aiSortPausedUntilReturn = false
            maybeStartAiSort()
        } else {
            stopAiSort()
            // Its choices no longer count, so Other may have more to offer.
            refreshPlaySort()
        }
        refreshFolderSearch()
        logState("setAiSortEnabled=%s", isEnabled)
    }

    /** Declines the offer at the top of Other to sort with AI, for good. */
    fun dismissAiSortOffer() {
        appFolderStore.isAiOfferAnswered = true
        _uiState.update { it.copy(isAiSortOfferPending = false) }
        logState("dismissAiSortOffer")
    }

    /** "Re-sort all apps": forgets the AI's choices, keeps the user's, and sorts again. */
    fun resortAppsWithAi() {
        stopAiSort()
        appFolderStore.clearAiAssignments()
        // A fresh sort gives every app its full retries (Codex on PR #857).
        aiSortMisses.clear()
        _uiState.update { it.copy(appFolderAiAssignments = emptyMap(), aiSort = AiSortProgress()) }
        aiSortPausedUntilReturn = false
        maybeStartAiSort()
        logState("resortAppsWithAi")
    }

    /**
     * Whether the launcher is the top app. AICore runs a model only for the
     * foreground app, so sorting runs while Home is showing and stops when
     * it isn't, picking up where it left off on the next return.
     */
    fun setLauncherForeground(isForeground: Boolean) {
        if (launcherForeground == isForeground) return
        launcherForeground = isForeground
        if (isForeground) {
            aiSortPausedUntilReturn = false
            // Returning to Home does not change installed apps or folders;
            // only AI sorting needs to resume.
            maybeStartAiSort(refreshPlay = false)
        } else {
            stopAiSort()
        }
    }

    // --- "Sort using Google Play" ------------------------------------------


    /**
     * Works out which apps Google Play could sort: the personal apps left in
     * Other once everything on the phone has had its say (the user's filings,
     * our rules, the AI when on, manifests, guesses), that Google Play hasn't
     * been asked about. Work-profile apps are left out: their installer can't
     * be read from here. Then offers them, at the top of the list, once the AI
     * has finished sorting (maintainer, 2026-11-21: ask proactively, after
     * on-device sorting, for the apps it couldn't place), or, with "Sort new
     * apps using Google Play" on, looks them up straight away.
     */
    /** The categories looked up for this phone, over the shipped catalog. */
    private fun playCategories(): Map<String, String> =
        LayeredPlayCategories(playSortStore.categories, playCatalogCategories)

    /**
     * Reads the shipped catalog off the main thread, then files the apps it
     * knows and offers Google Play only for the rest.
     */
    private fun loadPlayCatalog() {
        viewModelScope.launch {
            val catalog = withContext(ioDispatcher) { playCatalog() }
            playCatalogCategories = catalog
            isPlayCatalogRead = true
            if (catalog.isNotEmpty()) {
                _uiState.update { state -> state.copy(playCategories = playCategories()) }
                // Folder search lists members it worked out from the old categories.
                refreshFolderSearch()
            }
            refreshPlaySort()
        }
    }

    private fun refreshPlaySort() {
        if (!isPlayCatalogRead) return
        playCandidatesJob?.cancel()
        if (!_uiState.value.isAppFoldersEnabled) {
            _uiState.update { now ->
                if (!now.playSort.showOffer && now.playSort.candidates.isEmpty() && now.guessCheck.isEmpty()) {
                    now
                } else {
                    now.copy(
                        playSort = now.playSort.copy(candidates = emptyList(), showOffer = false),
                        guessCheck = emptyList(),
                    )
                }
            }
            return
        }
        playCandidatesJob = viewModelScope.launch {
            // Snapshot main-thread state up front, then run the full-inventory
            // classification, installer IPCs, and guess-check scan on
            // ioDispatcher so none of it blocks a resume or frame.
            val folders = appFolderStore.folders
            val filings = appFolderStore.assignments
            val known = playCategories()
            val pending = playSortStore.pending.toSet()
            val state = _uiState.value
            val aiFilings = if (state.isAiSortEnabled) appFolderStore.aiAssignments else emptyMap()
            val visibleApps = visibleInstalledApps()
            val dismissedSnapshot = playSortStore.dismissed
            val offeredGuesses = appFolderStore.guessesOffered
            val ownPackageName = this@LauncherViewModel.app.packageName
            val (candidates, guesses) = withContext(ioDispatcher) {
                val activeKeys = folders.mapTo(HashSet()) { it.key }
                val other = AppCategory.Other.storageKey
                val apps = visibleApps
                    .filter { app ->
                        // A pinned website carries its browser's package, which
                        // says nothing about the site (see knownCategory).
                        !app.isWorkApp &&
                            !app.isShortcut &&
                            !filings.containsKey(app.id) &&
                            effectiveFolderKey(app, activeKeys, filings, aiFilings, known) == other &&
                            app.packageName !in known &&
                            app.packageName !in pending &&
                            app.packageName != ownPackageName
                    }
                    .distinctBy { app -> app.packageName }
                    .sortedBy { app -> app.displayName.lowercase() }
                val playCandidates = apps.map { app ->
                    val installer = installers.getOrPut(app.packageName) { installerOf(app.packageName).orEmpty() }
                    PlaySortCandidate(
                        app,
                        fromPlay = installer == GOOGLE_PLAY_INSTALLER,
                        declined = app.packageName in dismissedSnapshot,
                    )
                }
                val guessList = computeGuessCheck(
                    visibleApps = visibleApps,
                    activeKeys = activeKeys,
                    filings = filings,
                    aiFilings = aiFilings,
                    playCategories = known,
                    playCandidates = playCandidates,
                    playPending = pending,
                    offered = offeredGuesses,
                    ownPackageName = ownPackageName,
                )
                playCandidates to guessList
            }
            val offered = candidates.filter { it.fromPlay }.map { it.app.packageName }
            // Apps the user unticked, or said "Not now" to, are never looked up
            // on their own, even with "Sort new apps using Google Play" on.
            val dismissed = playSortStore.dismissed
            val newApps = offered.filter { it !in dismissed }
            // Re-read retired guesses on Main after the background scan so a
            // "Not now" / "Check" tap that landed mid-scan is never overwritten.
            val liveOfferedGuesses = appFolderStore.guessesOffered
            val liveGuesses = guesses.filter { it.id !in liveOfferedGuesses }
            // After "Sort again", the offer lists everything, unticked apps
            // still unticked, until the user answers it.
            val reoffer = playSortReoffer && offered.isNotEmpty()
            val auto = playSortStore.isAutoEnabled && newApps.isNotEmpty()
            _uiState.update { now ->
                // While the AI is on and hasn't finished (or started), apps may
                // yet leave Other. A pause (out of quota, say) doesn't hold the
                // offer back, since it may not resume for a while.
                val aiBusy = now.isAiSortEnabled && now.isAiSortSupported &&
                    now.aiSort.phase in setOf(AiSortPhase.Idle, AiSortPhase.Downloading, AiSortPhase.Sorting)
                now.copy(
                    playSort = now.playSort.copy(
                        candidates = candidates,
                        showOffer = now.isAppFoldersEnabled && !auto && !aiBusy &&
                            (newApps.isNotEmpty() || reoffer) &&
                            now.playSort.phase != PlaySortPhase.Sorting &&
                            now.playSort.phase != PlaySortPhase.Paused,
                    ),
                    guessCheck = if (now.isAppFoldersEnabled && !aiBusy) liveGuesses else emptyList(),
                )
            }
            if (auto) startPlaySort(newApps, silent = true)
        }
    }

    /**
     * "Check guessed folders" (maintainer, 2026-11-21): the apps placed only
     * by a guess (a word in the name, the AI, or package words) that it
     * hasn't offered yet. Offered once on-device sorting is done, after
     * Google Play's offer.
     */
    private fun computeGuessCheck(
        visibleApps: List<InstalledApp>,
        activeKeys: Set<String>,
        filings: Map<String, String?>,
        aiFilings: Map<String, String>,
        playCategories: Map<String, String>,
        playCandidates: List<PlaySortCandidate>,
        playPending: Set<String>,
        offered: Set<String>,
        ownPackageName: String,
    ): List<InstalledApp> {
        // Google Play's offer covers the apps in Other it can look up.
        val lookedUpLater = playCandidates.filter { it.fromPlay }.mapTo(HashSet()) { it.app.id }
        return visibleApps
            .filter { app ->
                if (app.id in offered || app.packageName == ownPackageName) return@filter false
                val source = folderSource(app, activeKeys, filings, aiFilings, playCategories)
                // Also what nothing could place and Google Play can't look up:
                // pinned websites, WebAPKs, apps from elsewhere, and apps
                // Google Play had no folder for (maintainer, 2026-11-21: "or
                // just asking the user to file").
                // And apps that fit two folders about equally, unless the
                // user filed them (maintainer, 2026-11-21).
                // And apps only a broad Play category placed (maintainer,
                // 2026-11-22: Tools and Productivity are a last resort).
                source.isGuess || source == FolderSource.GooglePlayLastResort ||
                    (source == FolderSource.Rule && app.eitherWayFolders().isNotEmpty()) ||
                    (source == FolderSource.None && app.id !in lookedUpLater && app.packageName !in playPending)
            }
            .distinctBy { app -> app.id }
            .sortedBy { app -> app.displayName.lowercase() }
    }

    /** "Not now" on "Check guessed folders": it isn't offered again for these apps. */
    fun dismissGuessCheck() {
        val apps = _uiState.value.guessCheck
        if (apps.isEmpty()) return
        appFolderStore.guessesOffered = appFolderStore.guessesOffered + apps.map { it.id }
        _uiState.update { state -> state.copy(guessCheck = emptyList()) }
        logState("dismissGuessCheck")
    }

    /**
     * "Check": opens the sheet for the offered apps, grouped by what guessed
     * them, and retires the offer for them.
     */
    fun startGuessCheck() {
        val apps = _uiState.value.guessCheck
        if (apps.isEmpty()) return
        val folders = appFolderStore.folders
        val activeKeys = folders.mapTo(HashSet()) { it.key }
        val filings = appFolderStore.assignments
        val aiFilings = if (_uiState.value.isAiSortEnabled) appFolderStore.aiAssignments else emptyMap()
        val categories = playCategories()
        // Only those still placed by a guess: one filed since the offer
        // appeared isn't (Codex on PR #890).
        val sources = apps.associateWith { app -> folderSource(app, activeKeys, filings, aiFilings, categories) }
        val eitherWay = apps.filter { app ->
            sources.getValue(app) == FolderSource.Rule && app.eitherWayFolders().isNotEmpty()
        }
        val (byAi, byName) = apps.filter { sources.getValue(it).isGuess }
            .partition { app -> sources.getValue(app) == FolderSource.Ai }
        val byPlay = apps.filter { sources.getValue(it) == FolderSource.GooglePlayLastResort }
        val unsorted = apps.filter { sources.getValue(it) == FolderSource.None }
        appFolderStore.guessesOffered = appFolderStore.guessesOffered + apps.map { it.id }
        _uiState.update { state ->
            state.copy(
                guessCheck = emptyList(),
                guessReviewEitherWay = eitherWay,
                guessReviewByName = byName,
                guessReviewByAi = byAi,
                guessReviewByPlay = byPlay,
                guessReviewUnsorted = unsorted,
            )
        }
        logState("startGuessCheck")
    }

    /** Closing "Check guessed folders". */
    fun endGuessCheck() {
        _uiState.update { state ->
            state.copy(
                guessReviewEitherWay = emptyList(),
                guessReviewByName = emptyList(),
                guessReviewByAi = emptyList(),
                guessReviewByPlay = emptyList(),
                guessReviewUnsorted = emptyList(),
            )
        }
    }

    /**
     * Looks up [packageNames] on Google Play, after the user agreed to, one at
     * a time. A [silent] run (new apps, with "Sort new apps using Google Play"
     * on) shows no result when it finishes; one the user started does.
     */
    fun startPlaySort(packageNames: List<String>, silent: Boolean = false, unticked: List<String> = emptyList()) {
        if (!silent) playSortReoffer = false
        // The sheet's ticks are the user's latest word: unticked apps are kept
        // out, and ticked ones the user had kept out before are let in.
        playSortStore.dismissed = playSortStore.dismissed - packageNames.toSet() + unticked
        if (packageNames.isEmpty()) return
        playSortSilent = silent && (playSortJob?.isActive != true || playSortSilent)
        playSortStore.pending = (playSortStore.pending + packageNames).distinct()
        playSortStore.hasUsed = true
        _uiState.update { state ->
            val active = state.playSort.phase == PlaySortPhase.Sorting || state.playSort.phase == PlaySortPhase.Paused
            state.copy(
                playSort = state.playSort.copy(
                    showOffer = false,
                    hasUsed = true,
                    phase = if (state.playSort.phase == PlaySortPhase.Paused && playSortJob?.isActive == true) {
                        PlaySortPhase.Paused
                    } else {
                        PlaySortPhase.Sorting
                    },
                    done = if (active) state.playSort.done else 0,
                    total = if (active) {
                        state.playSort.done + playSortStore.pending.size
                    } else {
                        playSortStore.pending.size
                    },
                    sorted = if (active) state.playSort.sorted else 0,
                    unsorted = if (active) state.playSort.unsorted else 0,
                    reviewed = if (active) state.playSort.reviewed else emptyList(),
                ),
            )
        }
        logState("startPlaySort count=%s", packageNames.size)
        resumePlaySort()
    }

    /** Retries paused Google Play lookups right away instead of waiting for the retry delay. */
    fun resumePlaySortNow() {
        if (_uiState.value.playSort.phase != PlaySortPhase.Paused) return
        if (playSortStore.pending.isEmpty()) {
            _uiState.update { state -> state.copy(playSort = state.playSort.copy(phase = PlaySortPhase.Idle)) }
            return
        }
        playSortJob?.cancel()
        playSortJob = null
        _uiState.update { state -> state.copy(playSort = state.playSort.copy(phase = PlaySortPhase.Sorting)) }
        logState("resumePlaySortNow pending=%s", playSortStore.pending.size)
        resumePlaySort()
    }

    /**
     * Cancels in-progress or paused Google Play lookups and clears the saved
     * queue. Remaining unlooked-up apps are marked dismissed so neither the
     * offer nor "Sort new apps" restarts them immediately.
     */
    fun cancelPlaySort() {
        val phase = _uiState.value.playSort.phase
        if (phase != PlaySortPhase.Sorting && phase != PlaySortPhase.Paused) return
        val remaining = playSortStore.pending
        playSortJob?.cancel()
        playSortJob = null
        playSortSilent = false
        playSortStore.pending = emptyList()
        if (remaining.isNotEmpty()) {
            playSortStore.dismissed = playSortStore.dismissed + remaining
        }
        _uiState.update { state ->
            state.copy(
                playSort = state.playSort.copy(
                    phase = PlaySortPhase.Idle,
                    done = 0,
                    total = 0,
                    sorted = 0,
                    unsorted = 0,
                    reviewed = emptyList(),
                ),
            )
        }
        logState("cancelPlaySort remaining=%s", remaining.size)
        refreshPlaySort()
    }

    private fun resumePlaySort() {
        if (playSortJob?.isActive == true || playSortStore.pending.isEmpty()) return
        playSortJob = viewModelScope.launch { runPlaySort() }
    }

    /**
     * Works through the pending lookups. Google Play asking us to slow down, or
     * no answer at all, pauses for [PLAY_SORT_RETRY_MILLIS] and tries the same
     * app again; the queue is saved, so a restart picks up where it left off.
     * Logs counts only: package names never reach the log.
     */
    private suspend fun runPlaySort() {
        LauncherDebugLog.event("playSort started pending=%s", playSortStore.pending.size)
        while (true) {
            val packageName = playSortStore.pending.firstOrNull() ?: break
            when (val result = playCategoryFetcher.fetch(packageName)) {
                is PlayLookup.Found, PlayLookup.NotListed -> {
                    val category = (result as? PlayLookup.Found)?.category.orEmpty()
                    playSortStore.record(packageName, category)
                    playSortStore.pending = playSortStore.pending - packageName
                    val placed = folderForPlayCategory(category)?.storageKey in
                        appFolderStore.folders.mapTo(HashSet()) { it.key }
                    _uiState.update { state ->
                        state.copy(
                            playCategories = playCategories(),
                            playSort = state.playSort.copy(
                                phase = PlaySortPhase.Sorting,
                                done = state.playSort.done + 1,
                                sorted = state.playSort.sorted + if (placed) 1 else 0,
                                unsorted = state.playSort.unsorted + if (placed) 0 else 1,
                                // What a silent run finds isn't reported, so isn't reviewed.
                                reviewed = if (playSortSilent) {
                                    state.playSort.reviewed
                                } else {
                                    state.playSort.reviewed + visibleInstalledApps().filter { app ->
                                        app.packageName == packageName && !app.isWorkApp
                                    }.take(1)
                                },
                            ),
                        )
                    }
                    refreshFolderSearch()
                    if (playSortStore.pending.isNotEmpty()) playSortDelay(PLAY_SORT_SPACING_MILLIS)
                }
                PlayLookup.SlowDown, PlayLookup.Failed -> {
                    LauncherDebugLog.event("playSort paused reason=%s", result.javaClass.simpleName)
                    _uiState.update { state -> state.copy(playSort = state.playSort.copy(phase = PlaySortPhase.Paused)) }
                    playSortDelay(PLAY_SORT_RETRY_MILLIS)
                    _uiState.update { state -> state.copy(playSort = state.playSort.copy(phase = PlaySortPhase.Sorting)) }
                }
            }
        }
        val run = _uiState.value.playSort
        LauncherDebugLog.event("playSort done sorted=%s unsorted=%s", run.sorted, run.unsorted)
        // New apps sorted on their own say nothing; a run the user started reports back.
        val phase = if (playSortSilent) PlaySortPhase.Idle else PlaySortPhase.Done
        _uiState.update { state -> state.copy(playSort = state.playSort.copy(phase = phase)) }
        playSortSilent = false
        refreshPlaySort()
    }


    /** "Not now": hides the offer until apps it didn't list land in Other. */
    fun dismissPlaySortOffer() {
        playSortReoffer = false
        playSortStore.dismissed = playSortStore.dismissed + _uiState.value.playSort.offered.map { it.app.packageName }
        _uiState.update { state -> state.copy(playSort = state.playSort.copy(showOffer = false)) }
        logState("dismissPlaySortOffer")
    }

    /** "Done" on the result. */
    fun acknowledgePlaySortResult() {
        _uiState.update { state -> state.copy(playSort = state.playSort.copy(phase = PlaySortPhase.Idle)) }
    }

    /** "Sort new apps using Google Play". */
    fun setPlaySortAutoEnabled(isEnabled: Boolean) {
        playSortStore.isAutoEnabled = isEnabled
        _uiState.update { state -> state.copy(playSort = state.playSort.copy(isAutoEnabled = isEnabled)) }
        logState("setPlaySortAutoEnabled=%s", isEnabled)
        refreshPlaySort()
    }

    /**
     * "Sort again using Google Play": forgets every answer, so the offer
     * returns, listing every app with the ones the user kept out still
     * unticked. Nothing is looked up until the user answers it, even with
     * "Sort new apps" on, beyond apps the user had already agreed to.
     */
    fun resortWithPlay() {
        playSortReoffer = true
        playSortJob?.cancel()
        playSortStore.pending = emptyList()
        playSortStore.clearCategories()
        _uiState.update { state ->
            state.copy(
                playCategories = playCategories(),
                playSort = state.playSort.copy(phase = PlaySortPhase.Idle, done = 0, total = 0, sorted = 0, unsorted = 0),
            )
        }
        refreshFolderSearch()
        logState("resortWithPlay")
        refreshPlaySort()
    }

    private var launcherForeground = false

    // Set when sorting pauses (out of quota, busy too long, no model, a
    // failure), so the next app-list refresh doesn't start it straight back
    // up against a service that just said no. Cleared by the next return to
    // Home, or by the user turning sorting on or asking to re-sort.
    private var aiSortPausedUntilReturn = false
    private var aiSortJob: Job? = null
    // Incremented on Main whenever maybeStartAiSort sees a potential change to
    // apps, folders, or filings, so runAiSort retries before accepting an empty
    // aiSortWork() snapshot that overlapped with an inventory refresh.
    private var aiSortCheckGeneration = 0

    // Answers each app was left out of this session (see AI_SORT_MAX_MISSES).
    private val aiSortMisses = HashMap<String, Int>()
    private var aiModel: AppCategoryModel? = null

    /** Starts sorting if it's wanted, possible now, and not already running. */
    private fun maybeStartAiSort(refreshPlay: Boolean = true) {
        aiSortCheckGeneration++
        // Called whenever the apps or folders change, which is also when the
        // Google Play offer needs working out again. Returning to foreground
        // only resumes AI sorting and skips the Play-sort rescan.
        if (refreshPlay) refreshPlaySort()
        val state = _uiState.value
        if (!state.isAppFoldersEnabled || !state.isAiSortEnabled || !state.isAiSortSupported) return
        if (!launcherForeground || aiSortPausedUntilReturn || aiSortJob?.isActive == true) return
        aiSortJob = viewModelScope.launch { runAiSort() }
    }

    private fun stopAiSort() {
        aiSortJob?.cancel()
        aiSortJob = null
    }

    /** The apps AI sorting is for, and those it hasn't sorted yet. */
    private class AiSortWork(val total: Int, val pending: List<AiSortInput>)

    // Every app the user hasn't filed, manifest category or not: manifests are
    // often wrong (a broker declaring "productivity"), so with AI sorting on
    // the AI decides. Visible apps only, so a hidden or paused app isn't asked
    // about. Snapshots main-thread state up front and evaluates the rules on
    // ioDispatcher so resuming Home never scans the full inventory on Main.
    private suspend fun aiSortWork(): AiSortWork {
        val filings = appFolderStore.assignments
        val sorted = appFolderStore.aiAssignments
        val folders = appFolderStore.folders
        val visibleApps = visibleInstalledApps()
        return withContext(ioDispatcher) {
            // A well-known app goes where its rule says, unless that folder was
            // deleted; then the AI finds it a home like any other. With folders
            // of the user's own, every app is asked about, since the AI's pick of
            // one of those beats the rule.
            val activeKeys = folders.mapTo(HashSet()) { it.key }
            val hasUsersFolders = folders.any { it.category == null }
            val candidates = visibleApps
                .filter { app ->
                    !filings.containsKey(app.id) &&
                        (hasUsersFolders || app.ruledCategory()?.storageKey !in activeKeys)
                }
                .distinctBy { app -> app.id }
            val pending = candidates
                .filter { app -> app.id !in sorted }
                .map { app ->
                    AiSortInput(app.id, app.name, app.packageName, app.suggestedCategory())
                }
            AiSortWork(total = candidates.size, pending = pending)
        }
    }

    private fun publishAiSort(phase: AiSortPhase, work: AiSortWork? = null) {
        _uiState.update { state ->
            state.copy(
                aiSort = AiSortProgress(
                    phase = phase,
                    sorted = work?.let { it.total - it.pending.size } ?: state.aiSort.sorted,
                    total = work?.total ?: state.aiSort.total,
                ),
            )
        }
        // Finished, paused or unavailable: what the AI didn't place can now be
        // offered to Google Play (see refreshPlaySort).
        if (phase != AiSortPhase.Sorting && phase != AiSortPhase.Downloading) refreshPlaySort()
    }

    /**
     * Sorts the pending apps a batch at a time, after downloading the model if
     * AICore hasn't yet. Logs counts only: app names never reach the log.
     */
    private suspend fun runAiSort() {
        // Nothing new to sort after a finished run: don't touch the model at
        // all. Recheck if an inventory/folder refresh arrived while aiSortWork
        // was suspended on ioDispatcher.
        if (_uiState.value.aiSort.phase == AiSortPhase.Done) {
            while (true) {
                val generation = aiSortCheckGeneration
                if (aiSortWork().pending.isNotEmpty()) break
                if (generation == aiSortCheckGeneration) return
            }
        }
        LauncherDebugLog.event("aiSort started")
        val model = aiModel ?: aiModelFactory().also { aiModel = it }
        try {
            when (model.status()) {
                AiModelStatus.Unavailable -> {
                    LauncherDebugLog.event("aiSort model unavailable")
                    publishAiSort(AiSortPhase.Unavailable)
                    aiSortPausedUntilReturn = true
                    return
                }
                AiModelStatus.Downloadable, AiModelStatus.Downloading -> {
                    publishAiSort(AiSortPhase.Downloading)
                    model.download().collect { }
                    LauncherDebugLog.event("aiSort model downloaded")
                }
                AiModelStatus.Available -> Unit
            }
            var busyRetries = 0
            while (true) {
                val generation = aiSortCheckGeneration
                val work = aiSortWork()
                if (work.pending.isEmpty()) {
                    if (generation != aiSortCheckGeneration) continue
                    publishAiSort(AiSortPhase.Done, work)
                    LauncherDebugLog.event("aiSort done total=%s", work.total)
                    return
                }
                publishAiSort(AiSortPhase.Sorting, work)
                val batch = work.pending.take(AI_SORT_BATCH_SIZE)
                // The folders in use; a change to them restarts the sort.
                val folders = AiSortFolders(appFolderStore.folders)
                try {
                    val parsed = parseAiSortAnswer(model.generate(buildAiSortPrompt(batch, folders)), batch, folders)
                    // An app the answer left out is asked about again, up to
                    // AI_SORT_MAX_MISSES times, then filed in Other.
                    val choices = LinkedHashMap(parsed)
                    for (app in batch) {
                        if (app.id in parsed) continue
                        val misses = (aiSortMisses[app.id] ?: 0) + 1
                        aiSortMisses[app.id] = misses
                        if (misses >= AI_SORT_MAX_MISSES) choices[app.id] = AppCategory.Other.storageKey
                    }
                    LauncherDebugLog.event(
                        "aiSort batch size=%s answered=%s",
                        batch.size,
                        parsed.size,
                    )
                    // A folder change while the model was answering cancels
                    // this sort; its answer is for the old folders.
                    currentCoroutineContext().ensureActive()
                    appFolderStore.assignByAi(choices)
                    _uiState.update { it.copy(appFolderAiAssignments = appFolderStore.aiAssignments) }
                    refreshFolderSearch()
                    busyRetries = 0
                } catch (exception: AiModelException.Busy) {
                    // A burst limit: back off, then try the same batch again.
                    busyRetries++
                    if (busyRetries > AI_SORT_MAX_BUSY_RETRIES) throw exception
                    val wait = exception.retryAfterMillis
                        ?: (AI_SORT_FIRST_RETRY_MILLIS shl (busyRetries - 1)).coerceAtMost(AI_SORT_MAX_RETRY_MILLIS)
                    LauncherDebugLog.event("aiSort busy retry=%s waitMs=%s", busyRetries, wait)
                    aiRetryDelay(wait)
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: AiModelException) {
            // Busy for too long, out of quota, or no longer the top app: pause,
            // and pick up on the next return to Home. Anything else is logged
            // as a failure and handled the same way.
            if (exception is AiModelException.Failed) {
                LauncherDebugLog.failure(exception, "aiSort failed")
            } else {
                LauncherDebugLog.event("aiSort paused reason=%s", exception::class.simpleName)
            }
            publishAiSort(AiSortPhase.Paused)
            aiSortPausedUntilReturn = true
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "aiSort failed")
            publishAiSort(AiSortPhase.Paused)
            aiSortPausedUntilReturn = true
        }
    }

    /** Declines the Home offer to group apps into folders, for good. */
    fun dismissAppFoldersOffer() {
        appFolderStore.isOfferAnswered = true
        _uiState.update { it.copy(isAppFoldersOfferPending = false) }
        logState("dismissAppFoldersOffer")
    }

    /** Files [app] into the folder [key], or keeps it out of every folder when null. */
    fun moveAppToFolder(app: InstalledApp, key: String?) {
        LauncherDebugLog.event("moveAppToFolder package=%s folder=%s", app.packageName, key)
        appFolderStore.assign(app.id, key)
        _uiState.update { it.copy(appFolderAssignments = appFolderStore.assignments) }
        refreshFolderSearch()
        // A filed app is no longer a guess, nor in Other for Google Play
        // (Codex on PR #890).
        refreshPlaySort()
        logState("moveAppToFolder")
    }

    /**
     * Makes a folder named [name] with [icon] and files [app] into it. A
     * blank name makes nothing. The folder's name stays out of the log: it's
     * the user's own text.
     */
    fun createAppFolder(app: InstalledApp, name: String, icon: FolderIcon) {
        if (name.isBlank()) return
        val folder = appFolderStore.createFolder(name, icon)
        LauncherDebugLog.event("createAppFolder folder=%s icon=%s", folder.key, icon.storageKey)
        appFolderStore.assign(app.id, folder.key)
        publishAppFolders()
        logState("createAppFolder")
    }

    /**
     * Settings' "Edit folders" → "New folder": an empty folder, for apps to
     * be moved into, or the AI to sort into.
     */
    fun createAppFolder(name: String, icon: FolderIcon) {
        if (name.isBlank()) return
        val folder = appFolderStore.createFolder(name, icon)
        LauncherDebugLog.event("createAppFolder folder=%s icon=%s", folder.key, icon.storageKey)
        publishAppFolders()
        logState("createAppFolder")
    }

    /** Renames a folder the user made, or changes its icon. */
    fun editAppFolder(folder: AppFolderDef, name: String, icon: FolderIcon) {
        if (name.isBlank()) return
        appFolderStore.editFolder(folder.key, name, icon)
        LauncherDebugLog.event("editAppFolder folder=%s icon=%s", folder.key, icon.storageKey)
        publishAppFolders()
        logState("editAppFolder")
    }

    /**
     * Deletes [folder]; its apps stay installed and are sorted again: by the
     * AI while that's on, else by their manifest, else into Other.
     */
    fun deleteAppFolder(folder: AppFolderDef) {
        appFolderStore.deleteFolder(folder.key)
        LauncherDebugLog.event("deleteAppFolder folder=%s", folder.key)
        publishAppFolders()
        logState("deleteAppFolder")
    }

    /**
     * "Merge into…": files every app in [source] into [target], as if the
     * user had moved each one, then deletes [source].
     */
    fun mergeAppFolder(source: AppFolderDef, target: AppFolderDef) {
        if (source.key == target.key || source.isOther) return
        val state = _uiState.value
        val activeKeys = state.appFolders.mapTo(HashSet()) { it.key }
        val aiFilings = if (state.isAiSortEnabled) state.appFolderAiAssignments else emptyMap()
        // Every installed app, hidden and paused ones too, so they're in the
        // folder when they come back; the store moves their filings anyway.
        val members = installedApps.asSequence()
            .filter { app -> effectiveFolderKey(app, activeKeys, state.appFolderAssignments, aiFilings, state.playCategories) == source.key }
            .mapTo(LinkedHashSet()) { it.id }
        appFolderStore.mergeFolder(source.key, target.key, members)
        LauncherDebugLog.event("mergeAppFolder from=%s into=%s apps=%s", source.key, target.key, members.size)
        publishAppFolders()
        logState("mergeAppFolder")
    }

    /** Settings' "Restore deleted folders": brings back the built-in folders. */
    fun restoreAppFolders() {
        appFolderStore.restoreBuiltInFolders()
        LauncherDebugLog.event("restoreAppFolders")
        publishAppFolders()
        logState("restoreAppFolders")
    }

    // A folder added, deleted, renamed or restored changes what the AI is
    // asked to sort into, so its earlier choices go and it sorts again.
    private fun publishAppFolders() {
        if (appFolderStore.forgetAiChoicesUnlessMadeBy(AiSortFolders(appFolderStore.folders).version)) {
            // Also when nothing was stored yet: an answer in flight is for
            // the old folders.
            LauncherDebugLog.event("aiSort folders changed; sorting again")
            stopAiSort()
            aiSortMisses.clear()
        }
        _uiState.update {
            it.copy(
                appFolders = appFolderStore.folders,
                hasDeletedAppFolders = appFolderStore.hasDeletedBuiltIns,
                appFolderAssignments = appFolderStore.assignments,
                appFolderAiAssignments = appFolderStore.aiAssignments,
            )
        }
        refreshFolderSearch()
        maybeStartAiSort()
    }

    // A search that found folders by name is redone when the folders or
    // their filings change under it, so it never shows a deleted folder or an
    // app that has moved out of one.
    private fun refreshFolderSearch() {
        if (_uiState.value.query.isNotBlank()) refreshFilteredApps()
    }

    fun setDockPlacement(placement: DockPlacement) {
        dockSettingsStore.dockPlacement = placement
        _uiState.update { it.copy(dockPlacement = placement) }
        logState("setDockPlacement=%s", placement)
    }

    fun setLandscapeDockPosition(position: LandscapeDockPosition) {
        dockSettingsStore.landscapeDockPosition = position
        _uiState.update { it.copy(landscapeDockPosition = position) }
        logState("setLandscapeDockPosition")
    }

    fun setKeyboardAutoShown(isAutoShown: Boolean) {
        dockSettingsStore.isKeyboardAutoShown = isAutoShown
        _uiState.update { it.copy(isKeyboardAutoShown = isAutoShown) }
        logState("setKeyboardAutoShown=%s", isAutoShown)
    }

    fun setSearchBarPosition(position: SearchBarPosition) {
        dockSettingsStore.searchBarPosition = position
        _uiState.update { it.copy(searchBarPosition = position) }
        logState("setSearchBarPosition=%s", position)
    }

    fun setWallpaperShown(isShown: Boolean) {
        dockSettingsStore.isWallpaperShown = isShown
        _uiState.update { it.copy(isWallpaperShown = isShown) }
        logState("setWallpaperShown=%s", isShown)
    }

    fun setAgendaEnabled(isEnabled: Boolean) {
        dockSettingsStore.isAgendaEnabled = isEnabled
        _uiState.update { state ->
            val onAgenda = state.destination is LauncherDestination.Agenda
            state.copy(
                isAgendaEnabled = isEnabled,
                destination = if (!isEnabled && onAgenda) LauncherDestination.Home else state.destination,
                isRecentsOpen = state.isRecentsOpen && !onAgenda,
            )
        }
        logState("setAgendaEnabled=%s", isEnabled)
        if (isEnabled) {
            triggerInitialAgendaLoadIfEnabled(reason = "agendaEnabled")
        }
    }

    /**
     * Settings → "Search contacts". Only ever called with `true` after
     * READ_CONTACTS is granted (`MainActivity` gates the toggle on the
     * permission request), so enabled implies queryable. Enabling loads the
     * index; disabling drops it and empties the section immediately.
     */
    fun setContactSearchEnabled(isEnabled: Boolean) {
        dockSettingsStore.isContactSearchEnabled = isEnabled
        _uiState.update { it.copy(isContactSearchEnabled = isEnabled) }
        logState("setContactSearchEnabled=%s", isEnabled)
        if (isEnabled) {
            refreshContentSearchIndices(reason = "contactSearchEnabled")
        } else {
            // Invalidate any in-flight index load so it can't republish after
            // this clear — a disabled source must hold nothing in memory, not
            // just render nothing. The invalidation also discards an in-flight
            // load for the *other* source, so re-kick the refresh: it no-ops
            // when nothing is still enabled and reloads the survivor otherwise.
            contentSearchVersion++
            contactIndex = emptyList()
            // A disabled source holds nothing in memory — drop any pending
            // favorite overrides too; the writes still commit to the provider,
            // and a re-enable reload reads the committed value.
            pendingStars.clear()
            // The "holds nothing in memory" contract covers decoded photo
            // thumbnails too, not just the name index.
            ContactPhotoLoader.evictAll()
            refreshFilteredApps()
            refreshContentSearchIndices(reason = "contactSearchDisabled")
        }
    }

    /**
     * Settings → "Search calendar events". Mirrors [setContactSearchEnabled]
     * for the events section (gated on READ_CALENDAR).
     */
    fun setCalendarSearchEnabled(isEnabled: Boolean) {
        dockSettingsStore.isCalendarSearchEnabled = isEnabled
        _uiState.update { it.copy(isCalendarSearchEnabled = isEnabled) }
        logState("setCalendarSearchEnabled=%s", isEnabled)
        if (isEnabled) {
            refreshContentSearchIndices(reason = "calendarSearchEnabled")
        } else {
            // Same in-flight invalidation + survivor re-kick as
            // setContactSearchEnabled.
            contentSearchVersion++
            searchEventIndex = emptyList()
            refreshFilteredApps()
            refreshContentSearchIndices(reason = "calendarSearchDisabled")
        }
    }

    /**
     * Settings → "Open apps with Tellyport". Only called with
     * true once Tellyport's permission is granted (the toggle requests it).
     */
    fun setTellyportEnabled(isEnabled: Boolean) {
        dockSettingsStore.isTellyportEnabled = isEnabled
        _uiState.update { it.copy(isTellyportEnabled = isEnabled) }
        logState("setTellyportEnabled=%s", isEnabled)
        if (isEnabled) tellyportApps.refresh("enabled") else tellyportApps.stop()
    }

    /** "Not now" on Settings' card offering "Open apps with Tellyport": it doesn't come back. */
    fun dismissTellyportCard() {
        if (_uiState.value.isTellyportCardDismissed) return
        dockSettingsStore.isTellyportCardDismissed = true
        _uiState.update { it.copy(isTellyportCardDismissed = true) }
        logState("dismissTellyportCard")
    }

    /**
     * Whether Tellyport is installed (a package lookup, off the main thread),
     * which decides whether Settings shows its row, then a reload of the apps
     * it has a profile for while the setting is on.
     */
    private fun refreshTellyport(reason: String) {
        viewModelScope.launch {
            val installed = withContext(ioDispatcher) { tellyportSource.isInstalled() }
            if (installed != _uiState.value.isTellyportInstalled) {
                LauncherDebugLog.event("tellyport installed=%s", installed)
                _uiState.update { it.copy(isTellyportInstalled = installed) }
            }
            if (_uiState.value.isTellyportEnabled) tellyportApps.refresh(reason)
        }
    }

    /**
     * Hands [packageName] to Tellyport, which switches to its region and opens
     * it. False, logged, when Tellyport can't take it (uninstalled, or its
     * permission revoked since the list loaded), so the caller opens the app
     * directly instead.
     */
    @WorkerThread
    private fun openThroughTellyport(packageName: String): Boolean = try {
        tellyportSource.openApp(packageName)
        LauncherDebugLog.event("launchApp opened through tellyport")
        true
    } catch (exception: ActivityNotFoundException) {
        LauncherDebugLog.failure(exception, "launchApp tellyport not found, opening directly")
        false
    } catch (exception: SecurityException) {
        LauncherDebugLog.failure(exception, "launchApp tellyport refused, opening directly")
        false
    }

    /**
     * Turns a persisted content-search toggle back off when its runtime
     * permission is gone. Android's permission auto-reset (and a backup
     * restore onto a fresh install) can leave `contact_search_enabled` /
     * `calendar_search_enabled` true with no permission behind them — the
     * switch would render on while the source silently loads nothing, and the
     * first tap would turn it *off* instead of prompting. Coercing the flag to
     * off keeps the settings honest and makes the next tap the permission
     * request. Checked at construction and on every resume; the permission
     * check is gated on the flag so users who never enabled a source pay
     * nothing.
     */
    private fun coerceContentSearchSettingsToPermissions() {
        if (dockSettingsStore.isContactSearchEnabled && !hasContactsPermission()) {
            LauncherDebugLog.event("contact search disabled: permission not granted")
            setContactSearchEnabled(false)
        }
        if (dockSettingsStore.isCalendarSearchEnabled && !hasCalendarPermission()) {
            LauncherDebugLog.event("calendar search disabled: permission not granted")
            setCalendarSearchEnabled(false)
        }
        if (dockSettingsStore.isTellyportEnabled && !hasTellyportPermission(app)) {
            // Also how uninstalling Tellyport reads: its permission goes with it.
            LauncherDebugLog.event("tellyport disabled: permission not granted")
            setTellyportEnabled(false)
        }
        if (dockSettingsStore.isKioskDimWhenIdle && !hasCameraPermission()) {
            LauncherDebugLog.event("kiosk dim when idle disabled: permission not granted")
            setKioskDimWhenIdle(false)
        }
    }

    /**
     * Reloads the in-memory contact / calendar-event indices off the main
     * thread for whichever sources are enabled. Called from home-ready (the
     * deferred cold-start load), the Settings enable path, the permission-grant
     * callback, and every resume — never from the keystroke path, which only
     * filters the already-loaded indices. A version counter deconflicts
     * overlapping loads the same way `agendaVersion` does; when a load lands
     * mid-typing, the visible results are recomputed so the sections fill in
     * under the current query.
     */
    private fun refreshContentSearchIndices(reason: String) {
        val state = _uiState.value
        val wantContacts = state.isContactSearchEnabled
        val wantEvents = state.isCalendarSearchEnabled
        if (!wantContacts && !wantEvents) {
            // Nothing to load, so nothing to wait on — clear the gate the
            // store-search action reads (a prior enabled load may have set it).
            if (_uiState.value.isLoadingSearchContent) {
                _uiState.update { it.copy(isLoadingSearchContent = false) }
            }
            return
        }
        val requestVersion = ++contentSearchVersion
        // Mark the enabled indices as loading so the no-match store action stays
        // hidden until they settle; the winning request clears it on completion
        // (a superseded one returns early, and the newer request that superseded
        // it owns the clear).
        _uiState.update { it.copy(isLoadingSearchContent = true) }
        viewModelScope.launch {
            // Each IO stage re-checks the version before touching its provider:
            // a disable that lands while this load is queued must not *query*
            // the just-opted-out source at all — the publish check below only
            // stops the result from landing, not the read itself.
            // Captured *before* the read so pending favorite overrides can tell a
            // pre-commit read (overlay) from a post-commit one (drop). Capturing
            // after the query would misjudge a write that commits between the read
            // and the capture — the read still holds the old value, yet the higher
            // epoch would drop the override as authoritative. Reading before is
            // conservative: a write committing during/after the read keeps a higher
            // commit epoch, so the override stays overlaid (harmless if the read
            // already saw the new value). Defaults to the current epoch for the
            // "source disabled, keep the index" branch.
            var readEpoch = favoriteCommitEpoch
            val contacts = if (wantContacts) {
                withContext(ioDispatcher) {
                    if (contentSearchVersion == requestVersion) {
                        readEpoch = favoriteCommitEpoch
                        loadContactIndex()
                    } else {
                        emptyList()
                    }
                }
            } else {
                contactIndex
            }
            val events = if (wantEvents) {
                withContext(ioDispatcher) {
                    if (contentSearchVersion == requestVersion) loadSearchEventIndex() else emptyList()
                }
            } else {
                searchEventIndex
            }
            if (contentSearchVersion != requestVersion) return@launch
            contactIndex = contacts.withPendingStars(readEpoch)
            searchEventIndex = events
            // Drop cached photo thumbnails whenever the contact index reloads:
            // a photo edited in the Contacts app keeps its stable
            // PHOTO_THUMBNAIL_URI, so the cache key alone can never observe the
            // change — the index reload (resume, enable, permission grant) is
            // the freshness boundary, same as for display names. Cheap in
            // practice: photos only decode for rendered search rows, so the
            // repopulation cost is a handful of thumbnail reads after the next
            // keystroke, off the main thread.
            if (wantContacts) ContactPhotoLoader.evictAll()
            LauncherDebugLog.event(
                "%s content search indices loaded contacts=%s events=%s",
                reason,
                contacts.size,
                events.size,
            )
            _uiState.update { it.copy(isLoadingSearchContent = false) }
            if (_uiState.value.query.isNotBlank()) refreshFilteredApps()
        }
    }

    /**
     * The in-memory index sizes, exposed for tests only: the opt-out contract
     * ("a disabled source holds nothing in memory") is otherwise invisible
     * from [uiState] — a stale index renders nothing while its setting is off,
     * so only the retention itself can be asserted.
     */
    @VisibleForTesting
    internal fun contentSearchIndexSizesForTest(): Pair<Int, Int> =
        contactIndex.size to searchEventIndex.size

    fun setThemeMode(mode: ThemeMode) {
        dockSettingsStore.themeMode = mode
        // Re-resolve the themed-icon palette: with the Monochrome icon theme,
        // plates must flip with the launcher's effective dark/light appearance
        // (the loader evicts its cache when the resolved colors change, so
        // on-screen icons re-rasterize with the new palette).
        AppIconLoader.setThemedIconPalette(app, isLauncherThemeDark(mode))
        _uiState.update { it.copy(themeMode = mode) }
        logState("setThemeMode=%s", mode)
    }

    /**
     * Resolves the launcher's effective dark/light appearance for [mode]:
     * `System` follows the device night mode, `Light` / `Dark` pin it
     * regardless. The same resolution `MainActivity.applyEdgeToEdgeForThemeMode`
     * and `TypeLauncherTheme` apply.
     */
    private fun isLauncherThemeDark(mode: ThemeMode): Boolean {
        val systemDark = (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (mode) {
            ThemeMode.System -> systemDark
            ThemeMode.Light -> false
            ThemeMode.Dark -> true
        }
    }

    fun setIconShape(shape: IconShape) {
        dockSettingsStore.iconShape = shape
        _uiState.update { it.copy(iconShape = shape) }
        logState("setIconShape=%s", shape)
    }

    fun setCallMethod(method: CallMethod) {
        dockSettingsStore.callMethod = method
        _uiState.update { it.copy(callMethod = method) }
        logState("setCallMethod=%s", method)
    }

    fun setIconTheme(theme: IconTheme) {
        dockSettingsStore.iconTheme = theme
        AppIconLoader.iconTheme = theme
        // Every cached tile was rasterized under the previous theme and the
        // cache key carries no rendering-mode component, so drop them all —
        // the next render of each icon re-rasterizes with (or without) the
        // themed plate + glyph. The next `persistIconSnapshot` then snapshots
        // the re-rendered cache, so the on-disk snapshot follows along.
        AppIconLoader.evictAll()
        _uiState.update { it.copy(iconTheme = theme) }
        logState("setIconTheme=%s", theme)
    }

    // The Settings slider still picks a per-row *count*; store the icon *size*
    // (dp) that fills that many icons at the current width, so the rendered count
    // round-trips and the stored size then adapts to other widths / Display
    // sizes on its own.
    fun setDockVisibleIconCount(count: Int) {
        val configuration = app.resources.configuration
        val shortEdgeDp = minOf(configuration.screenWidthDp, configuration.screenHeightDp)
        val clampedCount = count.coerceIn(dockSlotCountRange(shortEdgeDp))
        val targetIconSizeDp = dockIconSizeForSlotCount(shortEdgeDp, clampedCount)
        dockSettingsStore.dockIconSizeDp = targetIconSizeDp
        _uiState.update { it.copy(dockIconSizeDp = targetIconSizeDp) }
        logState("setDockVisibleIconCount requested=%s", count)
    }

    /**
     * Toggles the "Show work dock" preference. When flipped on for the first
     * time and a work profile is active, runs the work-dock prefill against
     * the current installed-app list so the row paints with seeded icons on
     * the very next composition rather than appearing empty. The prefill
     * latches `hasBeenPrefilled` so a subsequent off → on toggle does not
     * re-seed.
     */
    fun setWorkDockEnabled(isEnabled: Boolean) {
        dockSettingsStore.isWorkDockEnabled = isEnabled
        // Update state *before* prefilling so `maybePrefillWorkDock`'s guard
        // on `_uiState.value.isWorkDockEnabled` sees the new value. The
        // previous order let the guard fire on the stale `false`, so toggling
        // the switch on never seeded the store.
        _uiState.update { it.copy(isWorkDockEnabled = isEnabled) }
        if (isEnabled) {
            maybePrefillWorkDock(installedApps)
        }
        refreshLists()
        logState("setWorkDockEnabled=%s", isEnabled)
    }

    private fun refreshLists() {
        val query = _uiState.value.query.trim()
        _uiState.update { state ->
            val dockedIds = dockedAppIdsForState(state)
            val workDockedIds = workDockedAppIdsForState(state)
            val visibleApps = visibleInstalledApps()
            // Compute the new recents list first so the exclusion sees the
            // post-filterRecent display list rather than `state.recentApps`,
            // which is a snapshot from before this update and may not include
            // a launch that just landed via `recordLaunch` → `refreshLists`.
            val newRecentApps = visibleApps.filterRecent(appLaunchStatsStore.recentAppIds).markVisibility()
            val filtered = visibleApps.filterByName(
                query = query,
                appLaunchStatsStore = appLaunchStatsStore,
                excludedAppIds = excludedFromAppList(state, dockedIds),
                dockedAppIds = floatingDockedIdsForState(state, dockedIds, workDockedIds),
                sortOrder = state.renderedAppListSortOrder(),
            ).markVisibility()
            val search = folderSearchFor(state, query, visibleApps, filtered, dockedIds, workDockedIds)
            state.copy(
                filteredApps = search.apps,
                searchFolders = search.folders,
                queryMatchesInstalledApp = search.apps.isNotEmpty() || queryMatchesAnyInstalledApp(query),
                dockedApps = visibleApps.filterDocked(dockedIds).markVisibility(),
                dockPositions = dockedAppStore.dockedAppPositions,
                dockFolders = resolvedDockFolders(visibleApps, dockedAppStore),
                shouldShowDockAddHint = dockedAppStore.shouldShowAddButtonHint,
                workDockedApps = visibleApps.filterDocked(workDockedIds).markVisibility(),
                workDockPositions = workDockedAppStore.dockedAppPositions,
                workDockFolders = resolvedDockFolders(visibleApps, workDockedAppStore),
                shouldShowWorkDockAddHint = workDockedAppStore.shouldShowAddButtonHint,
                isWorkProfileConfigured = installedApps.any { it.isWorkApp },
                isWorkProfileActive = installedApps.any { it.isWorkApp && !it.isQuietMode },
                recentApps = newRecentApps,
                hiddenApps = installedApps.filterHidden(hiddenAppStore.hiddenAppIds).markVisibility(),
                contactResults = contactResultsFor(state, query),
                eventResults = eventResultsFor(state, query),
            )
        }
        // New or newly visible apps may need sorting.
        maybeStartAiSort()
    }

    /**
     * Times [refreshFilteredApps], which runs on the main thread for every keystroke.
     *
     * Here to answer one question with a number instead of an argument: is the
     * per-keystroke filter actually eating the frame budget? Moving it off Main would
     * not make it faster -- it is the same sequential sort either way -- it would free
     * Main to draw and let `mapLatest` cancel the filters a fast typist supersedes.
     * That is worth doing at 5 ms a keystroke and actively harmful at 1 ms, where it
     * would only add a frame of latency. Nobody has measured it.
     *
     * Blank and typed queries are counted separately because they are different code
     * paths in `filterByName` -- the blank one sorts the whole inventory, the typed one
     * matches and ranks -- and averaging them together would hide whichever is slower.
     */
    private class FilterTiming {
        var samples = 0
        var totalNanos = 0L
        var maxNanos = 0L

        fun record(elapsedNanos: Long) {
            samples++
            totalNanos += elapsedNanos
            if (elapsedNanos > maxNanos) maxNanos = elapsedNanos
        }

        fun avgMicros(): Long = if (samples == 0) 0 else (totalNanos / samples) / 1_000
        fun maxMicros(): Long = maxNanos / 1_000
        fun reset() {
            samples = 0
            totalNanos = 0
            maxNanos = 0
        }
    }

    /**
     * Whether [query] matches any app in the *full* installed set — including
     * the hidden and quiet-mode work apps that [visibleInstalledApps] keeps out
     * of the results. Reuses the launcher matcher over the list the launcher
     * already holds (no extra inventory load), and callers only consult it when
     * the visible result list is empty, so this second match runs solely on a
     * no-match query. Gates the store-search action so it never offers to search
     * for something that is actually installed, just not shown. It cannot see a
     * profile a degraded enumeration failed to read — that edge stays accepted
     * (see TODO.md).
     */
    /** What a query finds by folder name: the folders, and the results with their apps added. */
    private class FolderSearch(val apps: List<InstalledApp>, val folders: List<AppListFolder>)

    /**
     * Search by folder name (maintainer, 2026-11-19): typing a folder's name
     * shows the folder, above the results, and its apps, after the apps that
     * match by their own names, so Enter still launches the best name match.
     * With folders off, the apps still show, without the folder.
     * Only folders the browse list shows (see [groupAppList]) are found, so
     * opening one lands where the user expects. Folder names are checked
     * first; the browse list is grouped only when one matches, keeping a
     * keystroke that matches no folder as cheap as before.
     */
    private fun folderSearchFor(
        state: LauncherUiState,
        query: String,
        visibleApps: List<InstalledApp>,
        filtered: List<InstalledApp>,
        dockedIds: List<String>,
        workDockedIds: List<String>,
    ): FolderSearch {
        if (query.isBlank()) return FolderSearch(filtered, emptyList())
        // With folders off, Other isn't a name anyone types to find an app.
        val named = state.appFolders.filter { folder ->
            (state.isAppFoldersEnabled || !folder.isOther) && folderNameMatches(folderLabel(folder), query)
        }
        if (named.isEmpty()) return FolderSearch(filtered, emptyList())
        val aiFilings = if (state.isAiSortEnabled) state.appFolderAiAssignments else emptyMap()
        val namedKeys = named.mapTo(HashSet()) { it.key }
        val shown = filtered.mapTo(HashSet()) { it.id }
        if (!state.isAppFoldersEnabled) {
            // Folders off (maintainer, 2026-11-19): each app's folder name is
            // still text search matches, so "games" finds the games, with no
            // folder to show for them. From the list as typing shows it, dock
            // and all, since the dock hides while typing and there's no folder
            // to open to reach a docked app.
            val searchable = visibleApps.filterByName(
                query = "",
                appLaunchStatsStore = appLaunchStatsStore,
                excludedAppIds = excludedFromAppList(state, dockedIds),
                dockedAppIds = floatingDockedIdsForState(state, dockedIds, workDockedIds),
                sortOrder = state.renderedAppListSortOrder(),
            ).markVisibility()
            val activeKeys = state.appFolders.mapTo(HashSet()) { it.key }
            val added = searchable.filter { app ->
                effectiveFolderKey(app, activeKeys, state.appFolderAssignments, aiFilings, state.playCategories) in namedKeys &&
                    shown.add(app.id)
            }
            return FolderSearch(filtered + added, emptyList())
        }
        // The list as it'll be once the query is cleared, docked apps left out
        // while the dock shows, so a folder found here opens there.
        val browseState = state.copy(query = "")
        val browse = visibleApps.filterByName(
            query = "",
            appLaunchStatsStore = appLaunchStatsStore,
            excludedAppIds = excludedFromAppList(browseState, dockedIds),
            dockedAppIds = floatingDockedIdsForState(browseState, dockedIds, workDockedIds),
            sortOrder = browseState.renderedAppListSortOrder(),
        ).markVisibility()
        val folders = groupAppList(browse, state.appFolders, state.appFolderAssignments, aiFilings, state.playCategories)
            .folders.filter { it.folder.key in namedKeys }
        if (folders.isEmpty()) return FolderSearch(filtered, emptyList())
        val added = folders.flatMap { it.apps }.filter { shown.add(it.id) }
        return FolderSearch(filtered + added, folders)
    }

    private fun folderLabel(folder: AppFolderDef): String =
        folder.category?.let { app.getString(it.labelRes()) } ?: folder.name

    private fun queryMatchesAnyInstalledApp(query: String): Boolean =
        query.isNotBlank() && installedApps.anyMatchesName(query)

    private fun refreshFilteredApps() {
        val query = _uiState.value.query.trim()
        val startedAtNanos = SystemClock.elapsedRealtimeNanos()
        _uiState.update { state ->
            val dockedIds = dockedAppIdsForState(state)
            val workDockedIds = workDockedAppIdsForState(state)
            val visibleApps = visibleInstalledApps()
            val filtered = visibleApps.filterByName(
                query = query,
                appLaunchStatsStore = appLaunchStatsStore,
                excludedAppIds = excludedFromAppList(state, dockedIds),
                dockedAppIds = floatingDockedIdsForState(state, dockedIds, workDockedIds),
                sortOrder = state.renderedAppListSortOrder(),
            ).markVisibility()
            val search = folderSearchFor(state, query, visibleApps, filtered, dockedIds, workDockedIds)
            state.copy(
                filteredApps = search.apps,
                searchFolders = search.folders,
                // Only run the full-inventory match when nothing is visibly
                // matching — that's the sole moment the store action is offered.
                queryMatchesInstalledApp = search.apps.isNotEmpty() || queryMatchesAnyInstalledApp(query),
                contactResults = contactResultsFor(state, query),
                eventResults = eventResultsFor(state, query),
            )
        }
        recordFilterTiming(
            elapsedNanos = SystemClock.elapsedRealtimeNanos() - startedAtNanos,
            typed = query.isNotEmpty(),
        )
    }

    /**
     * Accumulates rather than logging per keystroke, and emits off the main thread.
     *
     * Both halves matter. Logging every keystroke would put the measurement on the
     * path it is measuring; batching alone only makes that intermittent, and an
     * intermittent hitch on one keystroke in 25 is indistinguishable from the very
     * symptom this exists to diagnose. `LauncherDebugLog.event` formats the message
     * twice, takes the buffer lock, and fans out to its sinks -- one of which writes
     * to disk. None of that belongs on a keystroke.
     *
     * Only the emit moves. The accumulate-and-reset stays synchronous (three
     * arithmetic ops) so a burst of keystrokes cannot race the reset and report the
     * same window twice.
     */
    private fun recordFilterTiming(elapsedNanos: Long, typed: Boolean) {
        val timing = if (typed) typedFilterTiming else blankFilterTiming
        timing.record(elapsedNanos)
        if (timing.samples < FILTER_TIMING_SAMPLE_INTERVAL) return
        val samples = timing.samples
        val avgMicros = timing.avgMicros()
        val maxMicros = timing.maxMicros()
        val appCount = installedApps.size
        timing.reset()
        viewModelScope.launch(ioDispatcher) {
            LauncherDebugLog.event(
                // No query text or length: the query is search history, which stays
                // off every artifact that leaves the device, logs included. `typed`
                // is the only thing about it worth knowing here.
                "refreshFilteredApps timing typed=%s samples=%s avgMicros=%s maxMicros=%s apps=%s",
                typed,
                samples,
                avgMicros,
                maxMicros,
                appCount,
            )
        }
    }

    // The typed-search content sections, recomputed wherever `filteredApps` is
    // (the keystroke fast-path and the full refresh) so the sections always
    // describe the same query as the app results beside them. Blank queries and
    // disabled sources return the `emptyList()` singleton, so the empty-query
    // copy keeps reference equality and recomposes nothing.
    private fun contactResultsFor(state: LauncherUiState, query: String): List<ContactResult> =
        if (state.isContactSearchEnabled) contactIndex.filterContactResults(query) else emptyList()

    private fun eventResultsFor(state: LauncherUiState, query: String): List<AgendaEvent> {
        if (!state.isCalendarSearchEnabled) return emptyList()
        // The time column shows now-relative labels ("Today", "Fri", an
        // in-progress range), so it is formatted here against the current
        // clock rather than baked into the index at load — otherwise a row
        // would keep the label it had when the index loaded, e.g. still show
        // "Today 9:00 AM" after a foreground-open launcher crosses the event's
        // start time instead of flipping to the in-progress range. Only the
        // matched rows (a handful) are formatted, and `now` is read once, so
        // the keystroke path stays cheap.
        val now = System.currentTimeMillis()
        return searchEventIndex.filterEventResults(query)
            .map { event -> event.copy(displayTime = event.formatSearchTime(app, now)) }
    }

    private fun dockedAppIdsForState(state: LauncherUiState): List<String> =
        dockedAppStore.dockedAppIdsFor(
            sortOrder = state.renderedAppListSortOrder(),
            columnCount = deviceRenderableDockIconCount(state.dockIconSizeDp),
        )

    private fun workDockedAppIdsForState(state: LauncherUiState): List<String> =
        workDockedAppStore.dockedAppIdsFor(
            sortOrder = state.renderedAppListSortOrder(),
            columnCount = deviceRenderableDockIconCount(state.dockIconSizeDp),
        )

    /**
     * The docked IDs that should float to the top of the main app list (the
     * "docked first" rule that makes pinned apps rank as if they had the
     * highest usage). Personal docked apps always float — they back the
     * empty-query rule and the typed-search surfacing, and (per SPEC) keep
     * floating even when the personal dock is disabled. Work docked apps only
     * float while their dock row is hidden and the list is the surface showing
     * them — i.e. during a typed search (when both docks disappear) or in the
     * cramped-landscape Compact state (when both docks are dropped) — and only
     * when the work dock is enabled with an active, non-quiet work profile.
     * Without that gate, stale pins left in the work store after the user turned
     * the work dock off would wrongly outrank real matches and could even become
     * the Enter/search launch target. When the work dock is on screen (a blank
     * query in the Full state) its apps live there, not floated in the list.
     * Personal IDs lead so the personal dock's muscle-memory order wins ties.
     */
    private fun floatingDockedIdsForState(
        state: LauncherUiState,
        personalDockedIds: List<String>,
        workDockedIds: List<String>,
    ): List<String> {
        // Folder members are docked too (inside a folder), so they float in the
        // list like loose docked apps when the dock is hidden. Expand folder
        // occupants to their members *in place* so a foldered app floats at the
        // folder's own dock-rank position, not after every top-level occupant.
        val personalFloating = dockedAppStore.expandFolderOccupants(personalDockedIds)
        val workFloating = workDockedAppStore.expandFolderOccupants(workDockedIds)
        // The work dock row is hidden — so its apps belong in the list and float
        // like personal pins — whenever a query is active, the Compact state has
        // dropped the docks, or the keyboard has suppressed the DockNoKeyboard
        // dock (matching `excludedFromAppList`, which surfaces those pins in the
        // list there). A blank query with the dock on screen keeps the work dock
        // visible, so only personal pins float then.
        val workDockHidden = state.query.isNotBlank() ||
            state.homeLandscapeTier == HomeLandscapeTier.Compact ||
            state.dockSuppressedByKeyboard
        if (!workDockHidden) return personalFloating
        // Re-derive the active-profile flag from `installedApps` for the same
        // reason `excludedFromAppList` does: the `state` snapshot visible here
        // can lag the package reload by a frame.
        val isWorkProfileActive = installedApps.any { it.isWorkApp && !it.isQuietMode }
        return if (state.isWorkDockEnabled && isWorkProfileActive) {
            // `distinct()` keeps the first (personal) occurrence of an app that
            // is pinned to both docks, so it ranks by its personal-dock
            // coordinates. Without it, `filterByName`'s `withIndex().associate`
            // would let the later work-dock index overwrite the personal one
            // and demote the app below its intended personal-order position.
            (personalFloating + workFloating).distinct()
        } else {
            personalFloating
        }
    }

    /**
     * The per-row dock count this device actually renders for [targetIconSizeDp]
     * (defaulting to the persisted `dockIconSizeDp`): how many target-sized icons
     * fit the current window's short edge (see [dockIconSizing]). Every
     * dock-store interaction that depends on the column grid (first-run prefill,
     * `dock`/`move` position writes, and the position→rank reads that order
     * docked apps in the list) sizes itself from this, so the persisted grid
     * always matches the grid the user sees — including when the system Display
     * size shrinks the dp-width and renders fewer, bigger icons.
     *
     * Uses the *current window's* short edge — `minOf(screenWidthDp,
     * screenHeightDp)`, the exact expression HomeScreen's `dockReferenceWidthDp`
     * uses — rather than `smallestScreenWidthDp`, which still reports the
     * device's smallest width in a narrower window (split-screen, free-form, a
     * foldable cover) where HomeScreen renders against the narrower window.
     */
    private fun deviceRenderableDockIconCount(targetIconSizeDp: Int = _uiState.value.dockIconSizeDp): Int {
        val configuration = app.resources.configuration
        val shortEdgeDp = minOf(configuration.screenWidthDp, configuration.screenHeightDp)
        return dockIconSizing(shortEdgeDp, targetIconSizeDp).slotCount
    }

    /**
     * Runs the one-time work-dock prefill the first time the user enables the
     * work dock on a device that has a managed profile. Latched independently
     * of the personal-dock prefill flag so toggling "Show work dock" off and
     * back on does not re-prefill — and so a user who never enables the work
     * dock never has anything written to the work store. Skips when the
     * profile is currently paused (quiet mode), so the seed sees the apps the
     * user actually has access to; the prefill retries on the next fresh load
     * after the profile is resumed.
     */
    private fun maybePrefillWorkDock(loadedApps: List<InstalledApp>) {
        if (!_uiState.value.isWorkDockEnabled) return
        if (workDockedAppStore.hasBeenPrefilled) return
        // The paused check below skips a paused profile and promises to seed
        // on a later fresh load. A *guessed* "not paused" — the latest load
        // could not read the flag — would break that promise permanently: it
        // seeds a dock of apps the user cannot open and latches the real seed
        // away for good. So an unreadable paused state defers this the same
        // way an actually-paused profile does; resuming or the next reload
        // brings it back with a readable flag.
        if (isQuietModeUnknown) return
        if (workDockedAppStore.dockedAppIds.isNotEmpty()) {
            workDockedAppStore.markPrefilled()
            return
        }
        if (loadedApps.none { it.isWorkApp && !it.isQuietMode }) return
        // Clamp to the device's renderable column count for the same reason as
        // the personal dock: on a narrow phone the stored count can exceed what
        // HomeScreen renders, so the popular-fallback tier must reserve a real
        // free cell for the "+" hint rather than fill the clamped row.
        val deviceDockIconCount = deviceRenderableDockIconCount()
        prefillWorkDock(
            installedApps = loadedApps,
            // Include personal-folder members: a work app pinned to the personal
            // dock and then grouped into a folder is still "on the personal
            // dock", so tier (a) should copy it into the work dock on first
            // enable (its loose id is gone — only the folder occupant remains).
            personalDockedIds = dockedAppStore.dockedOrFolderedAppIds,
            appLaunchStatsStore = appLaunchStatsStore,
            workDockStore = workDockedAppStore,
            maxSlots = deviceDockIconCount,
        )
        // Same ordering rule as the personal dock: set the hint flag *after*
        // `prefillWorkDock` returns so its internal `dock()` seeds don't
        // self-clear it. Typically false when tiers (a)/(b) contributed (they
        // target the full row), true when only tier (c)'s popular fallback
        // ran and reserved a slot.
        workDockedAppStore.setShowAddButtonHint(
            workDockedAppStore.dockedAppIds.size < deviceDockIconCount,
        )
        workDockedAppStore.markPrefilled()
    }

    /**
     * Returns the IDs of apps that should be omitted from the main app list
     * because they already render on another always-visible surface. Docked
     * apps are hidden from the list only while the dock row is actually on
     * screen (the dock row already shows them) — that is, with an empty query.
     * A non-blank query hides the dock row, so docked apps always surface in
     * the typed-search list (where they float to the top of their tier).
     * Secondary bars such as recents do not dedupe from the app list.
     */
    private fun excludedFromAppList(
        state: LauncherUiState,
        dockedIds: List<String>,
    ): Set<String> {
        val excluded = mutableSetOf<String>()
        // Docked apps are only deduped out of the main list while their dock
        // row is actually on screen. Two things hide the dock: typing a query
        // (which hides both docks — see `isDockSlotPresent` in HomeScreen) and
        // the cramped-landscape Compact state (which drops the docks entirely).
        // In either case the exclusion must stop, or the docked apps would
        // vanish from every surface and become unreachable — the Compact app
        // list is the *only* surface, so it must contain all launchable apps.
        // The dock is on screen with a blank query in any non-Compact state —
        // Full (which includes all of portrait) and the keyboard-down
        // DockNoKeyboard landscape state both render it — so the dedupe must
        // match `isDockSlotPresent` and resume there too. The exception is
        // DockNoKeyboard with the keyboard raised: that hides the dock to make
        // room, so its apps must reappear in the list (the only surface left)
        // until the keyboard is dismissed.
        val isDockUiVisible = state.query.isBlank() &&
            state.homeLandscapeTier != HomeLandscapeTier.Compact &&
            !state.dockSuppressedByKeyboard
        if (isDockUiVisible && state.isDockEnabled) {
            // Loose docked apps ∪ folder members (folder occupant ids excluded)
            // — a folder member dedupes out of the list under the same rule as a
            // loose docked app.
            excluded.addAll(dockedAppStore.dockedOrFolderedAppIds)
        }
        // Re-derive `isWorkProfileActive` from the authoritative
        // `installedApps` instead of reading `state.isWorkProfileActive`.
        // The `_uiState.update { state -> ... }` lambdas compute the new
        // value in the same `state.copy(...)` call that also produces the
        // filtered list, so the `state` parameter visible to this function
        // is the *old* snapshot and would skip the exclusion on the very
        // frame the work dock first becomes visible (leaving a duplicate
        // work-docked entry in the main list until the next refresh).
        // `state.isDockEnabled` is a persistent setting unaffected by package
        // reloads, so it stays correct from `state`.
        val isWorkProfileActive = installedApps.any { it.isWorkApp && !it.isQuietMode }
        if (
            isDockUiVisible &&
            state.isWorkDockEnabled &&
            isWorkProfileActive
        ) {
            excluded.addAll(workDockedAppStore.dockedOrFolderedAppIds)
        }
        return excluded
    }

    private fun visibleInstalledApps(): List<InstalledApp> {
        // Drop every work-profile app whose profile is currently in quiet
        // mode so paused work icons disappear from every derived surface
        // (search, dock, recents) without per-surface plumbing. The full `installedApps` list is left intact so the
        // entries reappear automatically when the work profile is resumed
        // (the broadcast receiver triggers a reload that flips `isQuietMode`
        // back to false). Personal-profile apps are never
        // `isQuietMode = true` (the `loadInstalledApps` per-profile lookup
        // excludes the personal user), so the predicate only drops work
        // entries.
        return installedApps.filterNot { app ->
            hiddenAppStore.contains(app.id) || (app.isWorkApp && app.isQuietMode)
        }
    }

    // Opening an app from its icon adds its own front-door flags first; see
    // [asLauncherTaskIntent] for why nothing else may have them.
    private fun startActivity(intent: Intent) {
        val taskIntent = intent.asNewTaskIntent()
        LauncherDebugLog.event("startActivity intent=%s", taskIntent.debugSummary())
        app.startActivity(taskIntent)
    }

    private fun loadAgendaState(): AgendaUiState {
        val hasPermission = hasCalendarPermission()
        LauncherDebugLog.event("loadAgendaState hasPermission=%s", hasPermission)
        if (!hasPermission) {
            return AgendaUiState.PermissionRequired
        }
        val events = loadAgendaEvents()
        LauncherDebugLog.event("loadAgendaState events=%s", events.size)
        return if (events.isEmpty()) AgendaUiState.Empty else AgendaUiState.Events(events)
    }

    private fun hasCalendarPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /**
     * Loads the in-memory contact index for the typed-search contacts section:
     * every visible aggregated contact (the same set the Contacts app lists —
     * invisible auto-collected addresses are excluded), pre-sorted starred
     * contacts first (mirroring how the app list floats docked apps to the top
     * of their match tier) and alphabetically within each starred/non-starred
     * group via the locale-aware display-name collator, so the per-keystroke
     * filter's stable sort inherits that order within each match tier. Runs on
     * [ioDispatcher] only; a missing permission or a provider exception yields
     * an empty index rather than an error surface.
     */
    private fun loadContactIndex(): List<ContactResult> {
        if (!hasContactsPermission()) return emptyList()
        val contacts = mutableListOf<ContactResult>()
        val projection = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.LOOKUP_KEY,
            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
            ContactsContract.Contacts.STARRED,
        )
        try {
            app.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                projection,
                "${ContactsContract.Contacts.IN_VISIBLE_GROUP} = 1",
                null,
                null,
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
                val lookupIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.LOOKUP_KEY)
                val nameIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                val photoIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.PHOTO_THUMBNAIL_URI)
                val starredIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.STARRED)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: continue
                    val lookupKey = cursor.getString(lookupIndex) ?: continue
                    contacts += ContactResult(
                        contactId = cursor.getLong(idIndex),
                        lookupKey = lookupKey,
                        displayName = name,
                        photoThumbnailUri = cursor.getString(photoIndex)?.takeIf { it.isNotBlank() },
                        starred = cursor.getInt(starredIndex) != 0,
                    )
                }
            }
        } catch (exception: SecurityException) {
            LauncherDebugLog.failure(exception, "loadContactIndex security exception")
            return emptyList()
        } catch (exception: RuntimeException) {
            // A provider-side failure (disabled/corrupt OEM contacts provider,
            // transient database error) surfaces here as a RuntimeException.
            // An optional search source must degrade to no results, never
            // crash the launcher's index-load coroutine.
            LauncherDebugLog.failure(exception, "loadContactIndex provider failure")
            return emptyList()
        }
        // Sort here, once per load, rather than per keystroke: the filter's
        // stable tier sort keeps this order as the within-tier tie-break.
        // Starred (descending, so true sorts first) is the primary key so a
        // favorited contact always ranks above a non-favorited one within the
        // same match tier; alphabetical is the tie-break within each group.
        val order = displayNameOrder()
        return contacts.sortedWith(
            compareByDescending<ContactResult> { contact -> contact.starred }
                .thenBy(order) { contact -> contact.displayName },
        )
    }

    /**
     * Loads the in-memory event index for the typed-search calendar section —
     * the same `CalendarContract.Instances` query the agenda uses, over a
     * wider [SEARCH_EVENT_LOOKAHEAD_DAYS] window so search reaches further
     * ahead than the 7-day agenda page. Runs on [ioDispatcher] only.
     */
    private fun loadSearchEventIndex(): List<AgendaEvent> {
        if (!hasCalendarPermission()) return emptyList()
        return try {
            loadAgendaEvents(
                lookaheadDays = SEARCH_EVENT_LOOKAHEAD_DAYS,
                // forSearch, not forNow: the agenda's intersects-today all-day
                // rule would drop a next-week vacation/birthday from the index.
                organize = AgendaEventOrganizer::forSearch,
                // The now-relative time label is formatted per query in
                // `eventResultsFor`, not baked here, so it can't go stale
                // between index loads; the index only needs the raw event.
                formatDisplayTime = { _, _ -> "" },
            )
        } catch (exception: RuntimeException) {
            // Same provider-failure containment as loadContactIndex: the shared
            // calendar query only guards SecurityException itself (the agenda
            // page's long-standing behavior), but the search index also loads
            // on every resume, so a flaky provider must degrade to an empty
            // section rather than crash the launcher.
            LauncherDebugLog.failure(exception, "loadSearchEventIndex provider failure")
            emptyList()
        }
    }

    private fun loadAgendaEvents(
        nowMillis: Long = System.currentTimeMillis(),
        lookaheadDays: Long = AGENDA_LOOKAHEAD_DAYS,
        organize: (List<AgendaEvent>, Long, Long, Long) -> List<AgendaEvent> = AgendaEventOrganizer::forNow,
        // The agenda groups events under day headers, so its rows show time
        // only; search results are a flat, headerless list, so they need the
        // day/date baked into the time column (see [formatSearchTime]).
        formatDisplayTime: (AgendaEvent, Long) -> String = { event, _ -> event.formatTime(app) },
    ): List<AgendaEvent> {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val startOfDay = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val utcTodayStart = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val utcTomorrowStart = today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val queryEnd = today.plusDays(lookaheadDays).atStartOfDay(zone).toInstant().toEpochMilli()
        val instanceUri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, startOfDay)
            ContentUris.appendId(this, queryEnd)
        }.build()
        val events = mutableListOf<AgendaEvent>()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
        )

        try {
            app.contentResolver.query(
                instanceUri,
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { cursor ->
                val eventIdIndex = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_ID)
                val titleIndex = cursor.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
                val beginIndex = cursor.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
                val endIndex = cursor.getColumnIndexOrThrow(CalendarContract.Instances.END)
                val allDayIndex = cursor.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
                while (cursor.moveToNext()) {
                    events += AgendaEvent(
                        title = cursor.getString(titleIndex)?.takeIf { it.isNotBlank() }
                            ?: app.getString(R.string.agenda_event_untitled),
                        beginMillis = cursor.getLong(beginIndex),
                        endMillis = cursor.getLong(endIndex),
                        isAllDay = cursor.getInt(allDayIndex) == 1,
                        displayTime = "",
                        eventId = cursor.getLong(eventIdIndex),
                    )
                }
            }
        } catch (exception: SecurityException) {
            LauncherDebugLog.failure(exception, "loadAgendaEvents security exception")
            return emptyList()
        }

        return organize(events, nowMillis, utcTodayStart, utcTomorrowStart)
            .map { event -> event.copy(displayTime = formatDisplayTime(event, nowMillis)) }
    }

    /**
     * Folds the current local date into the `iconCacheToken` of every
     * [DYNAMIC_CALENDAR_PACKAGES] app so its [InstalledApp.iconCacheId] — and
     * therefore its `AppIconLoader` cache key and `IconSnapshotStore` file — is
     * distinct per calendar day, forcing a fresh resolve when the day rolls over.
     * Applied both to the freshly-loaded list and to the cold-start metadata
     * prefill, so the prefill always reflects today regardless of which day the
     * persisted token was stamped on: a same-day cold start still hits the
     * snapshot, a cross-day cold start misses it and reloads today's dated icon
     * rather than painting yesterday's. Apps with a user-supplied custom icon are
     * left alone — that override is static, so there's nothing to refresh daily.
     */
    private fun List<InstalledApp>.applyDynamicCalendarToken(
        today: String = currentLocalDateKey(),
    ): List<InstalledApp> = map { app ->
        if (app.customIconPath != null) return@map app
        val stamped = dynamicCalendarIconToken(app.packageName, app.iconCacheToken, today)
        if (app.iconCacheToken == stamped) app else app.copy(iconCacheToken = stamped)
    }

    private fun currentLocalDateKey(): String = LocalDate.now(ZoneId.systemDefault()).toString()

    // Wraps a raw app label in the locale's work prefix when [isWork] is true
    // (e.g. en-US "Calendar" → "Work Calendar"). Returns the label unchanged
    // for personal apps. See [applyWorkPrefix] for the strip-then-format
    // policy (collapsing any pre-existing leading "Work " tokens before
    // re-prepending exactly one).
    private fun workLabel(rawLabel: String, isWork: Boolean): String {
        if (!isWork) return rawLabel
        return applyWorkPrefix(
            rawLabel = rawLabel,
            prefixWord = app.getString(R.string.app_label_with_work_prefix, "").trimEnd(),
        ) { stripped -> app.getString(R.string.app_label_with_work_prefix, stripped) }
    }

    // The un-prefixed noun a work-profile app searches by — the same stripped
    // label [workLabel] embeds in the "Work <noun>" template, so an app whose
    // own label already starts with the locale's work token (e.g. "Work Email")
    // still searches by its noun ("Email") rather than the still-prefixed raw
    // name. Returns the label unchanged for personal apps; consumed by
    // [InstalledApp.workPrefixStrippedSearchName].
    private fun workSearchName(rawLabel: String, isWork: Boolean): String {
        if (!isWork) return rawLabel
        return stripWorkPrefix(
            rawLabel = rawLabel,
            prefixWord = app.getString(R.string.app_label_with_work_prefix, "").trimEnd(),
        )
    }

    /**
     * The outcome of one [loadInstalledApps] call: the apps it read, and
     * whether any profile's enumeration failed at the binder level.
     *
     * A degraded result's [apps] is the part that *did* come back, which is
     * why it is never published on its own — a profile that failed to
     * enumerate is indistinguishable from a profile whose apps were all
     * uninstalled, and publishing it would silently drop apps that are still
     * installed (dock entries included).
     */
    private data class AppLoadResult(
        val apps: List<InstalledApp>,
        /**
         * What this read vouches for, per profile. A profile whose
         * enumeration *failed* has no entry at all: absence is the whole of
         * "we did not learn anything about this profile", so there is no
         * flag to forget to check and no empty list to mistake for "this
         * profile has no apps". A profile that was *refused* — one leaving
         * the profile group — does get an entry, an empty one, because
         * "gone" is something the read genuinely learned.
         */
        val inventories: Map<UserHandle, ProfileInventory>,
        /**
         * The `PackageManager` fallback's apps, kept out of [inventories]
         * deliberately. They are not a profile read and must not stand in
         * for one: the fallback sees only the personal profile and only what
         * `queryIntentActivities` returns, so letting it fill the personal
         * entry would let a failed enumeration look recovered — the read
         * would claim to have vouched for a profile it never managed to
         * enumerate. Re-derived per attempt rather than merged across them,
         * since it is a property of the attempt, not of a profile.
         */
        val fallbackApps: List<InstalledApp>,
        /**
         * Every profile this read listed, or null when listing them was
         * itself what failed — a real distinction, since "no profile called
         * X exists" and "we could not ask" want opposite answers when a
         * later attempt merges an earlier one's reads.
         *
         * What it buys is a merge that needs no special case for a healthy
         * read: keeping only the earlier entries whose profile is still
         * listed drops one that has since been removed, and a healthy read
         * — which by construction has an entry for every profile it listed
         * — then overwrites every entry that survived. So the one
         * expression that recovers a degraded read leaves a healthy one
         * authoritative, with nothing to branch on.
         */
        val listedProfiles: Set<UserHandle>?,
        /**
         * Profiles that were listed but whose read failed — the degradation
         * a later attempt can actually undo, by reading one of them. Held
         * apart from [degradedBeyondProfiles] because merging attempts fixes
         * exactly this and nothing else.
         */
        val unreadProfiles: Set<UserHandle>,
        /**
         * Degraded for a reason no merge of profile reads can repair: the
         * profile listing itself failed, or the `PackageManager` fallback
         * did. Retrying may still fix it — the next attempt re-reads all of
         * it — but no accumulation of earlier reads will.
         */
        val degradedBeyondProfiles: Boolean,
        val isDegraded: Boolean,
        /**
         * True when a work profile's paused state could not be read, so
         * every app carries a *guessed* `isQuietMode = false`. Not degrading
         * the read — the apps themselves came back fine — but the work
         * dock's once-ever seed is gated on exactly that flag, so a guess
         * here would seed it from a profile the user cannot open and latch
         * the real seed away for good.
         */
        val isQuietModeUnknown: Boolean,
    )

    private fun loadInstalledApps(): AppLoadResult {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        // The pinned shortcuts the list already shows, per profile, kept for a
        // profile whose shortcut read fails below. Read once, from this IO
        // thread: the field holds an immutable list, so at worst this sees
        // the one a just-finished load replaced.
        val previousShortcuts = installedApps.filter { app -> app.isShortcut }.groupBy { app -> app.user }
        val personalUser = Process.myUserHandle()
        // Logcat-only, here and for the two lines below. A reload costs eight
        // buffer entries and a device installing updates runs one every minute,
        // which is what left real reports covering barely an hour of a run that
        // had gone on for eight; every fact they carried now rides on the single
        // completion line at the end of this function instead.
        // Buffered, not logcat-only, unlike the per-profile progress lines
        // below: if the enumeration hangs or throws, the completion line
        // never runs, and without this the previous-run report would carry no
        // trace that app loading had even started (Codex on PR #689).
        LauncherDebugLog.event("loadInstalledApps begin")
        val launcherApps = app.getSystemService<LauncherApps>()
        val userManager = app.getSystemService<UserManager>()
        // Set when a profile's enumeration fails for a reason that is *not*
        // "this profile is going away" — see the RuntimeException catch below.
        var degraded = false
        // Distinct from `degraded`: it says the profile *list* is unknown,
        // not merely that some profile's apps are. See
        // [AppLoadResult.listedProfiles].
        var profilesUnreadable = false
        // Listed but unread — the recoverable half of degradation.
        val unreadProfiles = mutableSetOf<UserHandle>()
        // The other half: tracked separately rather than inferred from
        // `unreadProfiles` being empty, since a read can fail both ways at
        // once and inferring would then let the fallback's failure vanish.
        var degradedBeyondProfiles = false
        // Listing the profiles is itself a binder transaction, and it runs
        // before the per-profile guard below — so a full buffer or a dead
        // system service here used to escape the load coroutine and take the
        // launcher down, exactly the crash the per-profile guard exists to
        // stop (Codex on PR #725).
        val profiles = try {
            launcherApps?.profiles.orEmpty()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: RuntimeException) {
            // Every profile is unread, the personal one included, so this
            // is as degraded as a read gets and the caller keeps the list it
            // already has.
            degraded = true
            profilesUnreadable = true
            degradedBeyondProfiles = true
            LauncherDebugLog.failure(exception, "loadInstalledApps profile discovery failed")
            emptyList()
        }.also { profiles -> LauncherDebugLog.trace("loadInstalledApps profiles=${profiles.size}") }
        // Per-profile counts for that completion line, in profile order.
        val profileSummaries = mutableListOf<String>()
        // Resolve quiet mode once per profile rather than per activity. The
        // personal profile is never in quiet mode, so skip the binder call for
        // it. `isQuietModeEnabled` is documented since API 24 and requires no
        // permission for any profile in the calling user's profile group —
        // but a profile being removed can leave the group between the
        // `profiles` snapshot and this call, so tolerate the rejection, and
        // the same binder failure the enumeration below tolerates can land
        // here too. Not degrading the read on either: the profile's apps are
        // still readable, and only the paused-badge state is guessed, so
        // withholding the whole list over it would cost far more than it
        // saves. The next reload resolves it.
        val quietModeUnknownFor = mutableSetOf<UserHandle>()
        val quietByUser: Map<UserHandle, Boolean> = profiles.associateWith { user ->
            user != personalUser && try {
                userManager?.isQuietModeEnabled(user) == true
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: RuntimeException) {
                // The badge is guessed, and that is the cheap half. The
                // expensive half is the work dock's once-ever seed, which is
                // gated on this very flag — so record that it was guessed and
                // let the caller hold that one decision back. Recorded
                // against the profile rather than against the load: a later
                // attempt that reads this profile cleanly should clear it
                // without having to re-read every other profile too.
                quietModeUnknownFor += user
                LauncherDebugLog.failure(
                    exception,
                    // Which *kind* of profile failed, not which one: a
                    // yes/no crosses the boundary by type, and personal
                    // versus work is the whole of what a reader needs from
                    // this line. The per-profile summary below keeps the
                    // identifier itself, on device.
                    "loadInstalledApps quiet mode unreadable work=%s",
                    user != personalUser,
                )
                false
            }
        }
        // Built per profile rather than flat-mapped: which profile an app
        // came from is what a later attempt needs in order to replace that
        // profile's read and leave the rest standing.
        val inventories = LinkedHashMap<UserHandle, ProfileInventory>()
        profiles
            .forEach { user ->
                // Enumeration *and* mapping are inside the guard, not just
                // the `getActivityList` call: reading each activity's label
                // and its package's update time are binder transactions too,
                // so a buffer that is full for the enumeration is full for
                // them, and a guard drawn around one call leaves the others
                // able to take the process down exactly when the load is
                // trying to survive a buffer that has already overflowed.
                try {
                    // Only the enumeration's own rejection means "this
                    // profile is going away" (the catch below). A
                    // `SecurityException` from the per-app reads that follow
                    // says the same word for a different thing — a package
                    // gone mid-read, a profile locking — and cannot be told
                    // apart from a profile that is simply still there, so it
                    // belongs with the degraded failures rather than being
                    // taken as proof the profile is dead. Hence the inner
                    // try: it is drawn around the enumeration alone.
                    val activities = try {
                        launcherApps
                            ?.let { service -> enumerateLauncherActivities(service, user) }
                            .orEmpty()
                    } catch (exception: SecurityException) {
                        // The profile left the caller's profile group after
                        // the `profiles` snapshot — the window during
                        // work-profile removal where teardown's package
                        // events schedule reloads while access is already
                        // revoked. Same race `resolveProfileApplicationInfo`
                        // and AppIconLoader tolerate; skip the dying profile
                        // instead of letting the exception crash the launcher
                        // out of the load coroutine. The removal's own
                        // callback triggers a fresh reload that no longer
                        // lists this profile.
                        profileSummaries += "${user.hashCode()}:rejected"
                        LauncherDebugLog.failure(
                            exception,
                            "loadInstalledApps profile rejected work=%s",
                            user != personalUser,
                        )
                        // Vouched, and empty: "this profile is going away"
                        // is something the read established, so it must
                        // clear whatever an earlier attempt held for it
                        // rather than letting that stand as current.
                        inventories[user] = ProfileInventory(
                            apps = emptyList(),
                            isQuietModeKnown = user !in quietModeUnknownFor,
                        )
                        return@forEach
                    }
                    val quiet = quietByUser[user] == true
                    profileSummaries += "${user.hashCode()}:${activities.size}" + if (quiet) "(quiet)" else ""
                    LauncherDebugLog.trace(
                        "loadInstalledApps profile=${user.hashCode()} activities=${activities.size} quiet=$quiet",
                    )
                    val mapped = activities.map { activity ->
                        val rawLabel = activity.label.toString()
                        val workApp = user != personalUser ||
                            activity.applicationInfo.packageName in workPackages
                        InstalledApp(
                            name = rawLabel,
                            packageName = activity.applicationInfo.packageName,
                            launchIntent = Intent.makeMainActivity(activity.componentName),
                            user = user,
                            isWorkApp = workApp,
                            launchWithLauncherApps = true,
                            iconCacheToken = activity.applicationInfo.iconCacheToken(app.packageManager),
                            isQuietMode = quiet,
                            isUninstallable = activity.applicationInfo.isUninstallable,
                            declaredCategory = declaredAppCategory(
                                activity.applicationInfo.category,
                                activity.applicationInfo.flags,
                            ),
                            displayBase = workLabel(rawLabel, workApp),
                            unprefixedName = workSearchName(rawLabel, workApp),
                        )
                    }
                    // Pinned shortcuts (web pages, PWAs without a WebAPK)
                    // join the profile's inventory so every surface — search,
                    // dock, recents, rename — treats them like apps. A paused
                    // or locked profile always throws IllegalStateException
                    // from LauncherApps.getShortcuts, so skip the doomed IPC
                    // and keep the ones the last load had for this profile
                    // (same fallback as a transient binder failure), avoiding
                    // repeated stack-trace warnings in the bug-report log.
                    val profileLocked = user != personalUser && userManager != null && try {
                        !userManager.isUserUnlocked(user)
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: RuntimeException) {
                        LauncherDebugLog.failure(
                            exception,
                            "loadInstalledApps unlock check unreadable work=%s",
                            user != personalUser,
                        )
                        false
                    }
                    val read = if (quiet || profileLocked) {
                        null
                    } else {
                        launcherApps?.let { service -> pinnedShortcutsOrNull { queryShortcuts(service, user) } }
                    }
                    val shortcuts = if (read == null && launcherApps != null) {
                        previousShortcuts[user].orEmpty().map { entry -> entry.copy(isQuietMode = quiet) }
                    } else {
                        pinnedShortcutEntries(
                            shortcuts = read.orEmpty(),
                            user = user,
                            isWorkApp = { packageName -> user != personalUser || packageName in workPackages },
                            isQuietMode = quiet,
                            displayBase = ::workLabel,
                            unprefixedName = ::workSearchName,
                        )
                    }
                    inventories[user] = ProfileInventory(
                        apps = mapped + shortcuts,
                        isQuietModeKnown = user !in quietModeUnknownFor,
                    )
                } catch (exception: CancellationException) {
                    // Never a failed read: the load is being torn down, and
                    // swallowing this would break structured concurrency.
                    throw exception
                } catch (exception: RuntimeException) {
                    // The transaction itself failed rather than being refused:
                    // DeadObjectException / BadParcelableException /
                    // TransactionTooLargeException out of
                    // `ILauncherApps$Stub$Proxy.getLauncherActivities` or out
                    // of the per-app reads above, which is what a full binder
                    // buffer looks like from this side — "Failure retrieving
                    // array; only received 332 of 490". A `SecurityException`
                    // raised by those per-app reads lands here too, and
                    // deliberately: a read that lost half a profile is
                    // degraded whatever it was refused by, and calling it a
                    // removal instead would publish the remaining profiles
                    // as the whole truth. This used to escape
                    // the load coroutine and take the process down (a crash
                    // the user only saw as the launcher having restarted).
                    // The read is *incomplete*, not empty, so mark it
                    // degraded and let the caller keep the list it already
                    // has rather than publishing a list missing every app
                    // this profile couldn't return.
                    degraded = true
                    profileSummaries += "${user.hashCode()}:failed"
                    LauncherDebugLog.failure(
                        exception,
                        "loadInstalledApps profile read failed work=%s",
                        user != personalUser,
                    )
                    // Deliberately no entry: this profile is *unknown*, not
                    // empty, and the difference is the whole point of the
                    // map. An empty inventory here would read as "every app
                    // in this profile is gone" to anything merging reads.
                    unreadProfiles += user
                }
            }
        // Every launcher activity of the personal profile, read through
        // `PackageManager` instead of `LauncherApps` — the fallback for a
        // device whose `LauncherApps` yields nothing at all.
        fun packageManagerApps(): List<InstalledApp> = try {
            // Guarded end to end for the same reason as the profile read
            // above: the query is the big transaction, but the label and
            // package-timestamp reads per result are transactions too, and
            // this runs precisely when the buffer has already overflowed.
            val resolveInfos = app.packageManager.queryIntentActivities(launcherIntent, 0)
            LauncherDebugLog.event("loadInstalledApps packageManagerFallback activities=%s", resolveInfos.size)
            resolveInfos
                .map { resolveInfo ->
                    val activityInfo = resolveInfo.activityInfo
                    val rawLabel = resolveInfo.loadLabel(app.packageManager).toString()
                    val workApp = activityInfo.packageName in workPackages
                    InstalledApp(
                        name = rawLabel,
                        packageName = activityInfo.packageName,
                        launchIntent = Intent.makeMainActivity(
                            ComponentName(activityInfo.packageName, activityInfo.name),
                        ),
                        user = personalUser,
                        isWorkApp = workApp,
                        launchWithLauncherApps = false,
                        iconCacheToken = activityInfo.applicationInfo.iconCacheToken(app.packageManager),
                        isUninstallable = activityInfo.applicationInfo.isUninstallable,
                        declaredCategory = declaredAppCategory(
                            activityInfo.applicationInfo.category,
                            activityInfo.applicationInfo.flags,
                        ),
                        displayBase = workLabel(rawLabel, workApp),
                        unprefixedName = workSearchName(rawLabel, workApp),
                    )
                }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: RuntimeException) {
            degraded = true
            // No profile read can stand in for this one: it is the path
            // taken precisely because the profile reads produced nothing.
            degradedBeyondProfiles = true
            LauncherDebugLog.failure(exception, "loadInstalledApps packageManagerFallback failed")
            emptyList()
        }

        // The long-standing fallback for a device whose `LauncherApps`
        // surfaces nothing at all (no profiles, no service). Taken on a
        // degraded read too, unchanged from before the guards above existed:
        // a cold start has to publish *something*, and this is the only path
        // left when every profile failed to enumerate. It stays inside the
        // degraded flag, so a reload still declines to publish what it
        // returns — the flag says what the read knows, not where it came
        // from.
        // Activities only: pinned shortcuts are not a launcher activity read,
        // so a device whose enumeration yields nothing but shortcuts still
        // takes the fallback.
        val rawFallbackApps = if (inventories.values.all { inventory -> inventory.apps.all { app -> app.isShortcut } }) {
            packageManagerApps()
        } else {
            emptyList()
        }
        // Where the fallback's apps belong is [attributeFallbackApps]' call —
        // see it for why they are a profile inventory rather than something
        // travelling beside one, and for the case where they are not.
        val attributed = attributeFallbackApps(
            inventories = inventories,
            personalUser = personalUser,
            fallbackApps = rawFallbackApps,
            isPersonalQuietModeKnown = personalUser !in quietModeUnknownFor,
        )
        val fallbackApps = attributed.unattributedApps
        val apps = assembleApps(attributed.inventories, fallbackApps)
        if (degraded) {
            LauncherDebugLog.event(
                "loadInstalledApps degraded: profile enumeration incomplete, apps=%s",
                apps.size,
            )
        }
        LauncherDebugLog.event(
            "loadInstalledApps complete apps=%s profiles=%s activities=%s",
            apps.size,
            profiles.size,
            // One argument rather than a line per profile, so a
            // work-profile reload still costs one entry. A String, so
            // the default-withhold rule keeps the profile identifiers
            // on device; the app count beside it is the number that
            // carries to the mirror.
            profileSummaries.joinToString(separator = " ").ifEmpty { "(none)" },
        )
        return AppLoadResult(
            apps = apps,
            inventories = attributed.inventories,
            fallbackApps = fallbackApps,
            listedProfiles = if (profilesUnreadable) null else profiles.toSet(),
            unreadProfiles = unreadProfiles,
            degradedBeyondProfiles = degradedBeyondProfiles,
            isDegraded = degraded,
            isQuietModeUnknown = attributed.inventories.values.any { inventory -> !inventory.isQuietModeKnown },
        )
    }

    /**
     * Flatten per-profile reads into the list the launcher publishes.
     *
     * The passes below are cross-profile — the disambiguator compares names
     * across everything it is given — so they run here, over the assembled
     * list, and never over one profile's inventory. That is what makes
     * merging reads from different attempts safe: the merge happens on raw
     * inventories and this runs once over the result, so an app recovered
     * from an earlier attempt is disambiguated against the current read
     * rather than carrying badges computed without it.
     */
    private fun assembleApps(
        inventories: Map<UserHandle, ProfileInventory>,
        fallbackApps: List<InstalledApp>,
    ): List<InstalledApp> =
        // Profile reads first, so a component read through `LauncherApps`
        // wins the dedup below over the same component read through
        // `PackageManager` (the former launches through `LauncherApps`,
        // which is the path that works across profiles).
        (inventories.values.flatMap { inventory -> inventory.apps } + fallbackApps)
            // Keying dedup on `id` (userHandle.hashCode():componentName) lets distinct
            // apps that happen to share a display name survive — e.g. Chase US
            // (com.chase.sig.android) and Chase UK (com.chase.uk.*) both show up,
            // and the disambiguator pass below tags them with regional badges.
            .distinctBy { launcherApp -> launcherApp.id }
            .sortedWith(compareBy(displayNameOrder()) { launcherApp -> launcherApp.name })
            .applyDisambiguators()
            .applyRenameOverrides()
            .applyCustomBadges()
            .applyIconOverrides()
            .applyDynamicCalendarToken()

    /**
     * Mirror persisted [CustomBadgeStore] entries onto each [InstalledApp]
     * in the freshly-loaded list so the badge override is visible on the
     * very first frame after a cold start. Same rationale as
     * [applyRenameOverrides]: `markVisibility` later re-applies the same
     * value, but it runs after `filterByName`, so without this pass the
     * first paint would briefly show the auto-disambiguator badge before
     * the user-chosen one takes over.
     */
    private fun List<InstalledApp>.applyCustomBadges(): List<InstalledApp> =
        map { app ->
            val customBadge = customBadgeStore.customBadgeFor(app.id)
            if (app.customBadge == customBadge) app else app.copy(customBadge = customBadge)
        }

    /**
     * Mirror persisted [RenamedAppStore] entries onto each [InstalledApp] in
     * the freshly-loaded list so `filterByName` (which sorts and matches
     * against `displayName`, which honours `customName` when set) sees the
     * override on the very first call after a cold start or package-event
     * reload. Without this pass, the master `installedApps` list comes back
     * with `customName = null` for every app and the override only attaches
     * later via `markVisibility` — which runs *after* `filterByName`, so
     * typing a previously-saved override label returns no matches until
     * the in-process `renameApp` patch (which mirrors customName onto
     * `installedApps` directly) is invoked.
     */
    private fun List<InstalledApp>.applyRenameOverrides(): List<InstalledApp> =
        map { app ->
            val customName = renamedAppStore.customNameFor(app.id)
            if (app.customName == customName) app else app.copy(customName = customName)
        }

    /**
     * Mirror persisted [IconOverrideStore] entries onto each [InstalledApp]
     * in the freshly-loaded list so `AppIconLoader.cached`/`load` (which key
     * by `iconCacheId`, which folds in the override version when one is set)
     * see the override on the very first frame after a cold start or
     * package-event reload. Without this pass, `iconCacheId` would resolve to
     * the system-icon variant and the renderer would briefly show the
     * pre-override icon.
     *
     * Skipped entirely when no overrides are persisted so the empty-overrides
     * case stays a single map call without touching the file system.
     */
    private fun List<InstalledApp>.applyIconOverrides(): List<InstalledApp> {
        val overriddenIds = iconOverrideStore.overriddenAppIds()
        if (overriddenIds.isEmpty()) return this
        return map { app ->
            if (app.id !in overriddenIds) {
                if (app.customIconPath == null) app else app.copy(customIconPath = null, customIconVersion = 0L)
            } else {
                val file = iconOverrideStore.iconFileFor(app.id)
                if (file == null) {
                    if (app.customIconPath == null) app else app.copy(customIconPath = null, customIconVersion = 0L)
                } else {
                    val path = file.absolutePath
                    val version = iconOverrideStore.iconVersionFor(app.id)
                    if (app.customIconPath == path && app.customIconVersion == version) {
                        app
                    } else {
                        app.copy(customIconPath = path, customIconVersion = version)
                    }
                }
            }
        }
    }

    private fun List<InstalledApp>.applyDisambiguators(): List<InstalledApp> {
        val labels = computeDisambiguators(this)
        if (labels.isEmpty()) return this
        return map { app -> labels[app.id]?.let { app.copy(disambiguator = it) } ?: app }
    }

    private fun loadAvailableWidgets(): List<WidgetProvider> {
        val widgetManager = AppWidgetManager.getInstance(app)
        val personalUser = Process.myUserHandle()
        val userManager = app.getSystemService<UserManager>()
        // Enumerate every available profile (personal + any work profiles) so
        // the picker surfaces work-profile widgets alongside personal ones.
        // `getInstalledProvidersForProfile` is the cross-profile counterpart to
        // `installedProviders`; it dispatches to the same AppWidgetService and
        // is restricted by the platform to profiles the launcher already has
        // access to. Falling back to `Process.myUserHandle()` keeps the picker
        // populated when LauncherApps is unavailable (test / non-launcher
        // contexts).
        val allProfiles = try {
            launcherAppsService?.profiles?.takeIf { it.isNotEmpty() }
        } catch (exception: RuntimeException) {
            // A profile mid-removal can make LauncherApps reject the call (the
            // same guard loadInstalledApps carries); the picker then shows the
            // personal user's providers rather than crashing the launcher.
            LauncherDebugLog.failure(exception, "loadAvailableWidgets: profiles unavailable")
            null
        } ?: listOf(personalUser)
        // Mirror `loadInstalledApps`: drop work-profile providers whose
        // profile is currently in quiet mode so the picker hides them
        // alongside the launcher icons. Also mirror its SecurityException
        // guard — a profile being removed can leave the caller's profile
        // group between the `profiles` snapshot and this call, and the
        // rejection would otherwise escape `showWidgetPicker`'s launch and
        // crash the launcher. Drop the dying profile like a quiet one; the
        // removal's own broadcast triggers a reload without it.
        val profiles = allProfiles.filterNot { profile ->
            profile != personalUser && try {
                userManager?.isQuietModeEnabled(profile) == true
            } catch (exception: SecurityException) {
                LauncherDebugLog.failure(exception, "loadAvailableWidgets profile rejected user=%s", profile.hashCode())
                true
            }
        }
        return profiles
            .flatMap { profile ->
                val providers = try {
                    widgetManager.getInstalledProvidersForProfile(profile)
                } catch (exception: RuntimeException) {
                    // Same window as above, one call later: the profile's
                    // providers are simply left out of this load.
                    LauncherDebugLog.failure(exception, "loadAvailableWidgets: providers unavailable profile=%s", profile.hashCode())
                    emptyList()
                }
                LauncherDebugLog.event(
                    "loadAvailableWidgets profile=%s providers=%s",
                    profile.hashCode(),
                    providers.size,
                )
                // One kind lookup (a Binder call) per profile, not per
                // provider: the answer is the profile's, and reading it once
                // also keeps a profile's providers together under one group
                // should the lookup fail partway.
                val isManagedProfile = profile != personalUser && launcherAppsService.isManagedProfile(profile) == true
                providers
                    .filter { info ->
                        info.widgetFeatures and AppWidgetProviderInfo.WIDGET_FEATURE_HIDE_FROM_PICKER == 0
                    }
                    .map { info ->
                        info.toWidgetProvider(
                            app,
                            personalUser,
                            isManagedProfile = { isManagedProfile },
                            resolveProfileApp = ::resolveProfileApplicationInfo,
                        )
                    }
            }
            .distinctBy { provider -> provider.id }
            .sortedWith(
                displayNameOrder().let { displayNameOrder ->
                    compareBy<WidgetProvider, String>(displayNameOrder) { provider -> provider.appName }
                        .thenBy(displayNameOrder) { provider -> provider.label }
                },
            )
            .also { providers -> LauncherDebugLog.event("loadAvailableWidgets providers=%s", providers.size) }
    }

    // Cross-profile ApplicationInfo lookup for widget-picker sections whose
    // package the personal-user PackageManager can't see (work-only apps).
    // SecurityException covers the profile leaving the caller's profile group
    // mid-load (same race AppIconLoader tolerates for icons).
    private fun resolveProfileApplicationInfo(packageName: String, profile: UserHandle): ApplicationInfo? =
        try {
            launcherAppsService?.getApplicationInfo(packageName, 0, profile)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }

    private fun showWidgetPicker(availableWidgets: List<WidgetProvider>) {
        val pageIndex = _uiState.value.lastWidgetPage
        pendingWidgetPlacement = PendingWidgetPlacement(
            pageIndex = pageIndex,
            addToNewPageAfterSelection = false,
        )
        _uiState.update {
            it.copy(
                destination = LauncherDestination.Widgets(pageIndex),
                lastWidgetPage = pageIndex,
                isAddingWidget = true,
                isLoadingAvailableWidgets = false,
                availableWidgets = availableWidgets,
            )
        }
        logState("showWidgetPicker")
    }

    private fun List<InstalledApp>.markVisibility(): List<InstalledApp> =
        // Inputs always come from `installedApps` (via visibleInstalledApps()
        // and the filter helpers, none of which mutate elements), so each
        // app's `isWorkApp` is already authoritative — don't re-lookup.
        // The previous `installedApps.firstOrNull { it.id == app.id }` made
        // this O(n²) over the full installed-app list on every keystroke.
        map { app ->
            val isDocked = dockedAppStore.contains(app.id)
            val isWorkDocked = workDockedAppStore.contains(app.id)
            val isInFolder = dockedAppStore.isFolderMember(app.id) ||
                workDockedAppStore.isFolderMember(app.id)
            val isHidden = hiddenAppStore.contains(app.id)
            val customName = renamedAppStore.customNameFor(app.id)
            val customBadge = customBadgeStore.customBadgeFor(app.id)
            val overrideFile = iconOverrideStore.iconFileFor(app.id)
            val customIconPath = overrideFile?.absolutePath
            // Read the cached version rather than `overrideFile.lastModified()`:
            // this runs per overridden app on every keystroke refresh, and a
            // disk stat here re-hits the file system on the main thread each time.
            val customIconVersion = if (overrideFile == null) 0L else iconOverrideStore.iconVersionFor(app.id)
            if (app.isDocked == isDocked &&
                app.isWorkDocked == isWorkDocked &&
                app.isInFolder == isInFolder &&
                app.isHidden == isHidden &&
                app.customName == customName &&
                app.customBadge == customBadge &&
                app.customIconPath == customIconPath &&
                app.customIconVersion == customIconVersion
            ) {
                app
            } else {
                app.copy(
                    isDocked = isDocked,
                    isWorkDocked = isWorkDocked,
                    isInFolder = isInFolder,
                    isHidden = isHidden,
                    customName = customName,
                    customBadge = customBadge,
                    customIconPath = customIconPath,
                    customIconVersion = customIconVersion,
                )
            }
        }

    companion object {
        fun factory(app: Application, workPackages: Set<String>): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    LauncherViewModel(app, workPackages) as T
            }
    }

    /**
     * [reason] is the caller's hard-coded format string — the same contract as
     * [LauncherDebugLog.event], forwarded one level — and [args] are its values,
     * each classified on its own. Assembling the reason at the call site and
     * passing the finished string would have made it one opaque `String`: either
     * withheld whole, losing the transition name that explains the snapshot
     * beneath it, or trusted whole, which would carry whatever a future caller
     * interpolated into it.
     */
    private fun logState(reason: String, vararg args: Any?) {
        LauncherDebugLog.event("$reason %s", *args, _uiState.value.debugSummary())
    }
}

private data class PendingWidgetPlacement(
    val pageIndex: Int,
    val addToNewPageAfterSelection: Boolean,
    // The widget joins Home's own set; pageIndex is then unused.
    val toHome: Boolean = false,
    // The selected provider's target width in grid columns, or null for a
    // full row; see rememberSelectedWidgetWidth.
    val defaultSpan: Int? = null,
)

private fun Int.coerceInWidgetPages(widgetPages: List<List<Int>>): Int =
    coerceIn(0, widgetPages.lastIndex.coerceAtLeast(0))

private fun AgendaEvent.formatTime(context: Context): String {
    if (isAllDay) {
        return context.getString(R.string.agenda_all_day_label)
    }
    return DateUtils.formatDateRange(context, beginMillis, endMillis, DateUtils.FORMAT_SHOW_TIME).toString()
}

/**
 * The time-column text for a typed-search event row. Search results are a flat,
 * headerless list spanning the whole [SEARCH_EVENT_LOOKAHEAD_DAYS] window, so —
 * unlike the agenda, which leans on day-header separators for date context —
 * an upcoming row has to carry its own day or a match reads as if it were today.
 *
 * Called per query against the current [nowMillis] (see `eventResultsFor`), not
 * baked into the index at load, so the label can't go stale between reloads —
 * a row flips to the in-progress range the moment the event starts even while
 * the launcher stays foreground.
 *
 * A timed event that is happening *right now* keeps the agenda's start–end
 * range (so an in-progress event never reads as if it starts later — an
 * overnight event that began yesterday must not look like a future
 * "Today 11:00 PM"). Every other row stacks a day label over its start time:
 * "Today" for a match later today, an abbreviated weekday ("Sun") for the next
 * six days — before weekday names repeat within the window — then an
 * abbreviated month + day ("Jul 25") from a week out. Spaces inside each half
 * are made non-breaking and the two halves are joined with a newline so the
 * 64dp column never wraps a single label mid-token onto a clipped third line
 * (same reasoning as [formatTimeForRow]'s range stacking).
 */
internal fun AgendaEvent.formatSearchTime(context: Context, nowMillis: Long): String {
    // In progress now: show the range (which [formatTimeForRow] stacks), never
    // a day label over a start time that may be on a previous day.
    if (!isAllDay && beginMillis <= nowMillis && endMillis > nowMillis) {
        return formatTime(context)
    }
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    // An all-day event's begin is UTC midnight of its day (an Android calendar
    // quirk), so read it in UTC; a timed event's begin is a real instant.
    val eventDate = if (isAllDay) {
        Instant.ofEpochMilli(beginMillis).atZone(ZoneOffset.UTC).toLocalDate()
    } else {
        Instant.ofEpochMilli(beginMillis).atZone(zone).toLocalDate()
    }
    val daysAhead = eventDate.toEpochDay() - today.toEpochDay()
    val labelMillis = eventDate.atStartOfDay(zone).toInstant().toEpochMilli()
    val dateLabel = when {
        // Today (an event still to start today, or an all-day event covering
        // today — an in-progress timed event took the range path above).
        daysAhead <= 0 -> context.getString(R.string.agenda_day_today)
        // Within the week, before weekday names repeat inside the window.
        daysAhead < 7 -> DateUtils.formatDateTime(
            context,
            labelMillis,
            DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY,
        )
        else -> DateUtils.formatDateTime(
            context,
            labelMillis,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_NO_YEAR,
        )
    }.makeNonBreaking()
    val timeLabel = if (isAllDay) {
        context.getString(R.string.agenda_all_day_label)
    } else {
        DateUtils.formatDateTime(context, beginMillis, DateUtils.FORMAT_SHOW_TIME)
    }.makeNonBreaking()
    return "$dateLabel\n$timeLabel"
}

private fun String.makeNonBreaking(): String = replace(' ', '\u00A0')

// Internal (not private) so unit tests can drive the work-only resolver
// fallback with a fake resolver — Robolectric can't register a package in a
// managed profile's PackageManager.
internal fun AppWidgetProviderInfo.toWidgetProvider(
    context: Context,
    personalUser: UserHandle,
    // Resolves a package against the provider's own profile (backed by
    // LauncherApps in production). The personal-user PackageManager lookup
    // below can't see packages installed only in a work profile, and without
    // this fallback their picker sections render the raw package name with no
    // app icon.
    // Whether a non-personal profile is a managed (work) profile — only those
    // are labeled and badged as work; a private space or clone profile is a
    // section of its own without the work dressing, as is a profile whose
    // kind can't be read (the dressing is cosmetic, so unknown reads as
    // plain). Ahead of the resolver so callers can keep passing that as a
    // trailing lambda.
    isManagedProfile: (UserHandle) -> Boolean = { true },
    resolveProfileApp: (packageName: String, profile: UserHandle) -> ApplicationInfo?,
): WidgetProvider {
    val packageManager = context.packageManager
    val appInfo = try {
        packageManager.getApplicationInfo(provider.packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        resolveProfileApp(provider.packageName, profile)
    }
    val appName = appInfo?.loadLabel(packageManager)?.toString()
        ?.takeIf { label -> label.isNotBlank() }
        ?: provider.packageName
    val appIcon = appInfo?.loadIcon(packageManager)
    return WidgetProvider(
        appName = appName,
        label = loadLabel(packageManager).takeIf { label -> label.isNotBlank() } ?: appName,
        componentName = provider,
        profile = profile,
        icon = loadIcon(context, 0) ?: appIcon,
        appIcon = appIcon,
        minWidth = minWidth,
        minHeight = minHeight,
        targetCellWidth = targetCellWidth.takeIf { it > 0 } ?: estimateCellSpan(minWidth),
        targetCellHeight = targetCellHeight.takeIf { it > 0 } ?: estimateCellSpan(minHeight),
        previewImage = loadPreviewImage(context, 0),
        isWorkProvider = profile != personalUser && isManagedProfile(profile),
    )
}

private fun estimateCellSpan(sizeDp: Int): Int =
    ((sizeDp + WIDGET_CELL_ESTIMATE_DP - 1) / WIDGET_CELL_ESTIMATE_DP).coerceAtLeast(1)

// Whether Android will let the user uninstall this app. A preinstalled app
// that has never been updated cannot be removed, so the long-press menu leaves
// the item out; one that *has* been updated can, and uninstalling it reverts
// to the factory version. Reads two flag bits already in hand — no binder call,
// so it costs nothing on the load path.
//
// Internal so unit tests can exercise it directly.
internal val ApplicationInfo.isUninstallable: Boolean
    get() = flags and ApplicationInfo.FLAG_SYSTEM == 0 ||
        flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0

// Internal (not private) so unit tests can exercise the work-only fallback
// directly — building a cross-profile LauncherActivityInfo under Robolectric
// is not practical.
internal fun ApplicationInfo.iconCacheToken(packageManager: PackageManager): String? {
    val packageInfo = try {
        packageManager.getPackageInfo(packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
    return packageInfo?.lastUpdateTime?.takeIf { time -> time > 0L }?.toString()
        // A package installed only in a work profile is invisible to the
        // launcher's own (personal-user) PackageManager, so the lookup above
        // throws and a work-only app would get no version token at all — its
        // icon cache entry would never be invalidated, painting stale art
        // indefinitely after the app updates while the launcher process is
        // dead (no LauncherApps callback fires for an update that completed
        // before registration). Fall back to the install path recorded in
        // this profile's own ApplicationInfo: the platform moves the APK to a
        // fresh directory on every update, so the path changes exactly when
        // the icon art can.
        ?: sourceDir?.takeIf { path -> path.isNotEmpty() }
}

// Packages whose launcher icon redraws to show the current date without bumping
// the package's `lastUpdateTime`. Their normal token-based cache key therefore
// never changes on its own, so the launcher would keep painting a stale
// (yesterday's) icon; `applyDynamicCalendarToken` folds the current local date
// into their cache key instead. Extend this set as other date-aware calendar
// apps are confirmed.
/**
 * The icon cache ids worth keeping, out of [apps], for the priority apps named by
 * [priorityAppIds] (ids, not cache ids -- an app's cache id carries tokens the caller
 * does not have to reconstruct).
 *
 * [includeDynamicCalendar] is the single point where memory retention and disk
 * persistence differ, and the asymmetry is deliberate rather than an oversight.
 *
 * A dynamic calendar icon depicts one specific day, and its cache id carries that day
 * as a token. **On disk** that is a hazard: a saved bitmap outlives the process, so it
 * must not be written -- and leaving it out of the set means the next save also prunes
 * any previously-saved, now-stale file. **In memory** the same token is the protection:
 * a new day derives a different cache id, so yesterday's entry can never be served for
 * today, and dropping it only costs a docked calendar app its warm icon for no gain.
 *
 * Keeping one derivation with one named difference, rather than two sets, is the point:
 * two independently-maintained lists would drift, which is the bug this shape avoids.
 */
/**
 * The apps whose icons are worth keeping: everything in [dockedOrFolderedIds], plus the
 * first [headCount] entries of [renderedOrder] that are not already docked.
 *
 * Split out from the view model so the rule itself is testable without one. The two
 * halves answer different questions and neither subsumes the other: the dock is drawn
 * on every Home frame whatever the list does, while the list head is the screenful
 * behind it, and under an alphabetical sort a pin can sit far enough down the list to
 * fall outside the head while still being on screen.
 *
 * **Everything docked is kept, always.** Not conditional on the dock setting, on the
 * dock being drawn, or on where its apps rank in the list: the dock can be switched off
 * and back on at any time, and its icons are among the first a cold start paints.
 * Callers must therefore pass the dock stores' own contents, not a visibility-filtered
 * view of them.
 *
 * The head is the screenful *behind* the dock, and dock members are skipped while
 * taking it precisely because the line above already keeps them -- counting them twice
 * would spend the head on apps that are kept regardless. That matters because pins
 * float to the front of [renderedOrder], so a dock with a full folder in it could
 * otherwise fill the whole head by itself and push out every row the user is looking
 * at. Skipping a docked app from the head never drops it; it only lets the head reach
 * one row further down the list.
 *
 * [renderedOrder] must be the order the list actually renders in (see
 * [LauncherViewModel.renderedAppListOrder]), not a ranking rebuilt here. Ranking by
 * launch count matches the screen only under a Usage sort.
 */
internal fun priorityAppIdsFor(
    dockedOrFolderedIds: Set<String>,
    renderedOrder: List<InstalledApp>,
    headCount: Int = PRIORITY_LIST_HEAD_COUNT,
): Set<String> = dockedOrFolderedIds +
    renderedOrder.asSequence()
        .map { installed -> installed.id }
        .filterNot { id -> id in dockedOrFolderedIds }
        .take(headCount)
        .toSet()

internal fun priorityIconCacheIdsFor(
    apps: List<InstalledApp>,
    priorityAppIds: Set<String>,
    includeDynamicCalendar: Boolean,
): Set<String> = apps
    .asSequence()
    .filter { app -> app.id in priorityAppIds }
    .filter { app -> includeDynamicCalendar || app.packageName !in DYNAMIC_CALENDAR_PACKAGES }
    .map { app -> app.iconCacheId }
    .toSet()

internal val DYNAMIC_CALENDAR_PACKAGES = setOf(
    "com.google.android.calendar", // Google Calendar
    "com.samsung.android.calendar", // Samsung Calendar
    "com.android.calendar", // AOSP / common OEM calendars
)

// Separator marking the date segment appended to a dynamic-calendar app's
// `iconCacheToken`. Re-stamping strips any existing segment before appending the
// new date, so the token can't accumulate one segment per day as it round-trips
// through `AppMetadataStore`.
private const val CALENDAR_TOKEN_SEPARATOR = "|cal:"

/**
 * Returns [baseToken] unchanged for an ordinary app. For a package in
 * [DYNAMIC_CALENDAR_PACKAGES], strips any previously-appended date segment and
 * appends [today] (an ISO local date such as `"2026-06-02"`), yielding a token
 * that is distinct per calendar day so the app re-resolves its dated icon when
 * the day rolls over.
 */
internal fun dynamicCalendarIconToken(packageName: String, baseToken: String?, today: String): String? {
    if (packageName !in DYNAMIC_CALENDAR_PACKAGES) return baseToken
    val base = baseToken?.substringBefore(CALENDAR_TOKEN_SEPARATOR)?.takeIf { it.isNotEmpty() }
    return (base ?: "") + CALENDAR_TOKEN_SEPARATOR + today
}

/**
 * True when [iconCacheId] (e.g. `"0:com.google.android.calendar/…@token"`) belongs
 * to a [DYNAMIC_CALENDAR_PACKAGES] package. Used to keep date-specific calendar
 * icons out of `IconSnapshotStore` — both excluding them from a fresh save and
 * skipping any already on disk when restoring — so they always re-resolve to
 * today rather than painting a persisted (stale) day. Matches the `package/`
 * component prefix so an unrelated package that merely starts with a calendar
 * package name can't false-positive.
 */
internal fun isDynamicCalendarIconId(iconCacheId: String): Boolean =
    DYNAMIC_CALENDAR_PACKAGES.any { pkg -> iconCacheId.contains("$pkg/") }

/**
 * How many reads a reload spends on one package event before giving up and
 * leaving the list stale until the next one — **counting the read that
 * first came back degraded**, so three here is that read plus two retries.
 *
 * Three because this is the only recovery budget there is: a degraded cold
 * start hands its recovery to a reload rather than looping, so anything
 * spent here is what stands between a transient binder failure and a list
 * that stays stale until the user happens to install something. It stays
 * bounded because a reload always has a list already on screen — the cost
 * of stopping is staleness, not a wrong list — and because a package storm
 * brings its own next event along to try again.
 */
private const val MAX_DEGRADED_RELOAD_ATTEMPTS = 3

/** Multiplied by the attempt number, so each retry waits longer. */
private const val DEGRADED_LOAD_RETRY_MILLIS = 300L

private const val SETTINGS_QUERY = "settings"
private const val AGENDA_LOOKAHEAD_DAYS = 7L

// The typed-search calendar section looks twice as far ahead as the agenda
// page: search is "find that appointment", not "what's next", so a 7-day
// horizon misses the dentist visit a week from Friday, while the index stays
// small enough to filter per keystroke.
private const val SEARCH_EVENT_LOOKAHEAD_DAYS = 14L
private const val WIDGET_CELL_ESTIMATE_DP = 56

/**
 * The pixel sizes the launcher's surfaces render icons at, as reported by the UI.
 *
 * Three rather than one because each surface draws a different set of apps: the dock
 * a handful, folder mini-cells a few per folder, and the list every app there is. The
 * launcher tracks all three so a size change can retire the keys it orphaned, which
 * nothing will read again but which still occupy the cache's budget.
 */
internal data class RenderedIconSizes(val listPx: Int, val dockPx: Int, val folderPx: Int)

// How far down the rendered app list to treat as the screenful worth keeping, beyond
// the dock. Sized to cover the visible rows on a typical phone (~12 text rows or ~24
// icon-only grid cells) plus a margin so a short scroll also paints without flashing,
// while keeping the resident set and cold-start file IO bounded.
internal const val PRIORITY_LIST_HEAD_COUNT = 50

// Enough samples to average out a single scheduling hiccup, few enough that a normal
// search emits a line rather than needing a long typing session to say anything.
internal const val FILTER_TIMING_SAMPLE_INTERVAL = 25

/**
 * Collapses any leading [prefixWord]-as-whole-word tokens in [rawLabel] and
 * then runs the stripped label through [format] (which embeds it in the
 * locale's "Work %1$s" template). The strip pass means a system label that
 * already begins with the prefix doesn't double up on the work-profile copy:
 *
 *   "Work Email"          → "Work Email"      (one in, one out)
 *   "Work Work Something" → "Work Something"  (doubled prefix collapses to one)
 *   "Workplace"           → "Work Workplace"  (single word, prefix added)
 *
 * The whitespace-after check is what spares "Workplace" / "Workspace" — those
 * are single words that merely *start with* the same four letters, not a
 * leading "Work " token. Pulled out of [LauncherViewModel.workLabel] as a
 * top-level helper so unit tests can exercise the policy without spinning up
 * the ViewModel.
 */
internal fun applyWorkPrefix(
    rawLabel: String,
    prefixWord: String,
    format: (String) -> String,
): String = format(stripWorkPrefix(rawLabel, prefixWord))

/**
 * Returns [rawLabel] with any leading [prefixWord]-as-whole-word tokens removed
 * — the underlying noun the user thinks of the app by, before the work-profile
 * prefix is (re-)applied. "Work Email" → "Email", "Work Work Something" →
 * "Something", "Workplace" → "Workplace" (no leading "Work " token to strip).
 * This is the canonical un-prefixed name used both as the base for the visible
 * "Work <noun>" label (via [applyWorkPrefix]) and as the typed-search signal in
 * [InstalledApp.workPrefixStrippedSearchName], so an app whose own label already
 * begins with the locale's work token still searches by its noun.
 */
internal fun stripWorkPrefix(rawLabel: String, prefixWord: String): String {
    var stripped = rawLabel
    while (prefixWord.isNotEmpty() &&
        stripped.length > prefixWord.length &&
        stripped.startsWith(prefixWord, ignoreCase = true) &&
        stripped[prefixWord.length].isWhitespace()
    ) {
        stripped = stripped.substring(prefixWord.length).trimStart()
    }
    return stripped
}
