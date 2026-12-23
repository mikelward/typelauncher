package app.typelauncher

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tellyport (`tv.tellyport`, by the same developer) switches the VPN and
 * location to an app's region, then opens it. Settings → "Open apps with
 * Tellyport" sends a tap on an app Tellyport has a profile for to
 * Tellyport instead of opening it directly. Everything here stays on the
 * device: Type Launcher reads which apps have a profile and names the tapped
 * one to Tellyport.
 */
internal object Tellyport {
    const val PACKAGE = "tv.tellyport"

    /** Android asks the user before granting it; Tellyport defines it. */
    const val PERMISSION = "tv.tellyport.permission.OPEN_APPS"

    const val ACTION_OPEN_APP_IN_REGION = "tv.tellyport.action.OPEN_APP_IN_REGION"

    /** One row per app with a Tellyport profile. */
    val APPS_URI: Uri = "content://tv.tellyport.apps/apps".toUri()

    const val COLUMN_PACKAGE = "package_name"

    /** Asks Tellyport to switch to [packageName]'s region, then open it. */
    fun openAppIntent(packageName: String): Intent =
        Intent(ACTION_OPEN_APP_IN_REGION)
            .setPackage(PACKAGE)
            .putExtra(Intent.EXTRA_PACKAGE_NAME, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * Whether a tap on [app] goes to Tellyport: the setting is on, the app is
     * a whole app (not a pinned shortcut), it is in the personal profile,
     * where Tellyport lives, and Tellyport has a profile for it.
     */
    fun opensThrough(app: InstalledApp, isEnabled: Boolean, mappedPackages: Set<String>): Boolean =
        isEnabled && !app.isShortcut && !app.isWorkApp && app.packageName in mappedPackages
}

/** What Type Launcher asks of Tellyport. Every call is IPC: never on the main thread. */
internal interface TellyportSource {
    @WorkerThread
    fun isInstalled(): Boolean

    /** The apps Tellyport has a profile for; empty when it can't say. */
    @WorkerThread
    fun mappedPackages(): Set<String>

    /** False when the observer couldn't be registered (Tellyport missing, or not allowed). */
    @WorkerThread
    fun registerObserver(observer: ContentObserver): Boolean

    @WorkerThread
    fun unregisterObserver(observer: ContentObserver)

    /** Throws as `startActivity` does when Tellyport is gone or the permission was revoked. */
    @WorkerThread
    fun openApp(packageName: String)
}

internal class AndroidTellyportSource(private val context: Context) : TellyportSource {
    private val resolver: ContentResolver get() = context.contentResolver

    override fun isInstalled(): Boolean = try {
        context.packageManager.getPackageInfo(Tellyport.PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        // The usual answer: most people don't have Tellyport.
        false
    } catch (exception: RuntimeException) {
        LauncherDebugLog.failure(exception, "tellyport installed lookup failed")
        false
    }

    override fun mappedPackages(): Set<String> = try {
        resolver.query(Tellyport.APPS_URI, arrayOf(Tellyport.COLUMN_PACKAGE), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(Tellyport.COLUMN_PACKAGE)
            if (column < 0) {
                LauncherDebugLog.warning("tellyport apps query has no package column")
                return emptySet()
            }
            buildSet {
                while (cursor.moveToNext()) {
                    cursor.getString(column)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        } ?: run {
            // No provider: Tellyport is missing, or too old to offer the list.
            LauncherDebugLog.event("tellyport apps query returned no cursor")
            emptySet()
        }
    } catch (exception: SecurityException) {
        LauncherDebugLog.failure(exception, "tellyport apps query denied")
        emptySet()
    } catch (exception: RuntimeException) {
        LauncherDebugLog.failure(exception, "tellyport apps query failed")
        emptySet()
    }

    override fun registerObserver(observer: ContentObserver): Boolean = try {
        resolver.registerContentObserver(Tellyport.APPS_URI, false, observer)
        true
    } catch (exception: SecurityException) {
        // Android refuses to watch a provider that isn't installed or that
        // this app may not read; the next refresh tries again.
        LauncherDebugLog.failure(exception, "tellyport observer not registered")
        false
    }

    override fun unregisterObserver(observer: ContentObserver) {
        try {
            resolver.unregisterContentObserver(observer)
        } catch (exception: RuntimeException) {
            LauncherDebugLog.failure(exception, "tellyport observer unregister failed")
        }
    }

    override fun openApp(packageName: String) {
        context.startActivity(Tellyport.openAppIntent(packageName))
    }
}

/**
 * The apps Tellyport has a profile for, kept in memory so a tap decides
 * without IPC. Loaded on [ioDispatcher] when the setting turns on, on every
 * resume and whenever Tellyport says the list changed. Main thread only,
 * apart from the observer's callback, which only hops back.
 */
internal class TellyportMappedApps(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val source: TellyportSource,
    // Every register and unregister runs here, one at a time in the order they
    // were asked for, so a stop's unregister can't land after a newer
    // refresh's register and undo it. Outlives [scope], so [close] can stop
    // watching off the main thread after the ViewModel's scope is cancelled.
    private val observerScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + oneAtATime(ioDispatcher)),
) {
    /** Empty while the setting is off, and until the first load lands. */
    var packages: Set<String> = emptySet()
        private set

    private var isActive = false

    // Bumped on every refresh and stop, so a load that finishes after a newer
    // one started, or after the setting turned off, is dropped.
    private var generation = 0

    // NONE, then REGISTERING while one refresh is out registering, then
    // REGISTERED: a second refresh meanwhile neither registers again nor
    // undoes the first one's registration.
    private var observerState = ObserverState.NONE

    // Set by [close], read on the IO thread: a registration that lands after
    // close is undone there.
    @Volatile private var isClosed = false

    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            // A binder thread: hop to the main thread before touching state.
            scope.launch {
                if (isActive) refresh("changed")
            }
        }
    }

    /** Starts watching and loads the list, or reloads it when already watching. */
    @MainThread
    fun refresh(reason: String) {
        isActive = true
        val requested = ++generation
        val registerObserver = observerState == ObserverState.NONE
        if (registerObserver) observerState = ObserverState.REGISTERING
        scope.launch {
            val registered = registerObserver && observerScope.async {
                val registered = source.registerObserver(observer)
                // Closed while this waited its turn: nothing is left to undo it.
                if (registered && isClosed) source.unregisterObserver(observer)
                registered && !isClosed
            }.await()
            val loaded = withContext(ioDispatcher) { source.mappedPackages() }
            if (registerObserver) {
                observerState = when {
                    !registered -> ObserverState.NONE
                    isActive -> ObserverState.REGISTERED
                    else -> {
                        // Stopped while this one was out registering.
                        observerScope.launch { source.unregisterObserver(observer) }
                        ObserverState.NONE
                    }
                }
            }
            if (requested != generation) return@launch
            packages = loaded
            LauncherDebugLog.event("tellyport apps loaded reason=%s count=%s", reason, loaded.size)
        }
    }

    /** Forgets the list and stops watching it. */
    @MainThread
    fun stop() {
        isActive = false
        generation++
        packages = emptySet()
        // While REGISTERING, the refresh that's out undoes its own registration.
        if (observerState == ObserverState.REGISTERED) {
            observerState = ObserverState.NONE
            observerScope.launch { source.unregisterObserver(observer) }
        }
    }

    /** For [androidx.lifecycle.ViewModel.onCleared], when the scope is already cancelled. */
    fun close() {
        isActive = false
        generation++
        packages = emptySet()
        isClosed = true
        // A refresh still registering can't finish once the scope is cancelled,
        // so undo either state; unregistering an observer that isn't registered
        // does nothing. Binder IPC, so not on the main thread.
        if (observerState != ObserverState.NONE) {
            observerState = ObserverState.NONE
            observerScope.launch { source.unregisterObserver(observer) }
        }
    }

    private enum class ObserverState { NONE, REGISTERING, REGISTERED }

    private companion object {
        // Unconfined (as tests inject) already runs each call inline, in
        // order, and can't be limited.
        fun oneAtATime(dispatcher: CoroutineDispatcher): CoroutineDispatcher =
            if (dispatcher === Dispatchers.Unconfined) dispatcher else dispatcher.limitedParallelism(1)
    }
}

internal fun hasTellyportPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Tellyport.PERMISSION) == PackageManager.PERMISSION_GRANTED
