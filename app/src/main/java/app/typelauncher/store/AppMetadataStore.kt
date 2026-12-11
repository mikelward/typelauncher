package app.typelauncher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Persists a small metadata snapshot for installed apps (personal and work profiles, plus pinned
 * shortcuts) so the personal dock, work dock, and app list can render ahead of the slow
 * `LauncherApps` query on cold start.
 *
 * [load] reads personal-profile entries synchronously without any system-service calls so
 * `LauncherViewModel` construction never blocks the main thread on binder IPC. [loadWorkApps]
 * reads work-profile entries on a background dispatcher, resolving each profile's `UserHandle`
 * from its `UserManager` serial number and checking live `UserManager.isQuietModeEnabled` so a
 * work profile paused or removed while the launcher was dead never flashes a stale work dock.
 */
internal class AppMetadataStore(
    context: Context,
    private val serialForUser: (UserHandle) -> Long = defaultSerialForUser(context),
    private val userForSerial: (Long) -> UserHandle? = defaultUserForSerial(context),
    private val isQuietMode: (UserHandle) -> Boolean? = defaultIsQuietMode(context),
) {
    private val sharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    /**
     * Whether the last [load] saw any work-profile entries in the snapshot, so callers can skip
     * scheduling [loadWorkApps] on personal-only devices and cold first runs.
     */
    @Volatile
    var hasCachedWorkApps: Boolean = false
        private set

    /**
     * Loads cached personal-profile apps without touching `UserManager`, safe to call during
     * main-thread `LauncherViewModel` construction.
     */
    fun load(): List<InstalledApp> {
        val raw = sharedPreferences.getString(KEY_APPS, null)
        if (raw == null) {
            hasCachedWorkApps = false
            return emptyList()
        }
        val personal = Process.myUserHandle()
        var sawWorkApp = false
        return try {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    if (obj.has(KEY_USER_SERIAL)) {
                        sawWorkApp = true
                        continue
                    }
                    parseEntry(
                        obj = obj,
                        user = personal,
                        quiet = obj.optBoolean(KEY_IS_QUIET_MODE, false),
                    )?.let(::add)
                }
            }.also { hasCachedWorkApps = sawWorkApp }
        } catch (e: JSONException) {
            hasCachedWorkApps = false
            LauncherDebugLog.failure(e, "AppMetadataStore.load JSON parse failed")
            emptyList()
        }
    }

    /**
     * Loads cached work-profile apps, resolving each unique `UserManager` serial number and
     * live quiet-mode state. Must be called off the main thread.
     */
    fun loadWorkApps(): List<InstalledApp> {
        val raw = sharedPreferences.getString(KEY_APPS, null) ?: return emptyList()
        val usersBySerial = HashMap<Long, UserHandle?>()
        val quietByUser = HashMap<UserHandle, Boolean?>()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    if (!obj.has(KEY_USER_SERIAL)) continue
                    val serial = obj.optLong(KEY_USER_SERIAL, -1L)
                    val user = usersBySerial.getOrPut(serial) {
                        if (serial >= 0L) userForSerial(serial) else null
                    } ?: continue
                    val liveQuiet = quietByUser.getOrPut(user) { isQuietMode(user) }
                    // Default to hidden (quiet = true) if the live check fails so a
                    // transient UserManager error never flashes a paused work dock.
                    val quiet = liveQuiet ?: true
                    parseEntry(obj = obj, user = user, quiet = quiet)?.let(::add)
                }
            }
        } catch (e: JSONException) {
            LauncherDebugLog.failure(e, "AppMetadataStore.loadWorkApps JSON parse failed")
            emptyList()
        }
    }

    private fun parseEntry(obj: JSONObject, user: UserHandle, quiet: Boolean): InstalledApp? {
        val packageName = obj.getString(KEY_PACKAGE)
        // A pinned shortcut is cached so it renders on the first
        // frame like the apps around it; its component, when the
        // system recorded one, is its publisher's activity.
        val shortcutId = obj.optString(KEY_SHORTCUT_ID).takeIf { it.isNotEmpty() }
        val component = ComponentName.unflattenFromString(obj.optString(KEY_COMPONENT))
        val launchIntent = when {
            component != null -> Intent.makeMainActivity(component)
            shortcutId != null -> Intent().setPackage(packageName)
            else -> return null
        }
        val name = obj.getString(KEY_NAME)
        val displayBase = obj.optString(KEY_DISPLAY_BASE).takeIf { it.isNotEmpty() } ?: name
        val unprefixedName = obj.optString(KEY_UNPREFIXED_NAME).takeIf { it.isNotEmpty() } ?: name
        return InstalledApp(
            name = name,
            packageName = packageName,
            launchIntent = launchIntent,
            user = user,
            isWorkApp = obj.optBoolean(KEY_IS_WORK_APP, false),
            launchWithLauncherApps = obj.optBoolean(KEY_LAUNCH_WITH_LAUNCHER_APPS, true),
            iconCacheToken = obj.optString(KEY_ICON_CACHE_TOKEN).takeIf { it.isNotEmpty() },
            isQuietMode = quiet,
            // Defaults to true for a snapshot written before
            // this key existed: the app list it came from is
            // mostly ordinary apps, and the worst a wrong
            // optimistic value costs is one Uninstall item on
            // a system app until the live load replaces it.
            isUninstallable = obj.optBoolean(KEY_IS_UNINSTALLABLE, true),
            disambiguator = obj.optString(KEY_DISAMBIGUATOR).takeIf { it.isNotEmpty() },
            displayBase = displayBase,
            unprefixedName = unprefixedName,
            shortcutId = shortcutId,
            declaredCategory = AppCategory.fromStorageKey(obj.optString(KEY_CATEGORY)),
        )
    }

    fun save(apps: List<InstalledApp>) {
        val personal = Process.myUserHandle()
        val serialsByUser = HashMap<UserHandle, Long>()
        val array = JSONArray()
        for (app in apps) {
            val userSerial = if (app.user == personal) {
                null
            } else {
                val serial = serialsByUser.getOrPut(app.user) { serialForUser(app.user) }
                if (serial < 0L) continue
                serial
            }
            val component = app.launchIntent.component
            if (component == null && app.shortcutId == null) continue
            val obj = JSONObject().apply {
                put(KEY_NAME, app.name)
                put(KEY_PACKAGE, app.packageName)
                component?.let { put(KEY_COMPONENT, it.flattenToString()) }
                app.shortcutId?.let { put(KEY_SHORTCUT_ID, it) }
                userSerial?.let { put(KEY_USER_SERIAL, it) }
                put(KEY_IS_WORK_APP, app.isWorkApp)
                if (app.isQuietMode) put(KEY_IS_QUIET_MODE, true)
                put(KEY_LAUNCH_WITH_LAUNCHER_APPS, app.launchWithLauncherApps)
                put(KEY_IS_UNINSTALLABLE, app.isUninstallable)
                app.iconCacheToken?.let { put(KEY_ICON_CACHE_TOKEN, it) }
                app.disambiguator?.takeIf { it.isNotEmpty() }?.let { put(KEY_DISAMBIGUATOR, it) }
                if (app.displayBase != app.name) put(KEY_DISPLAY_BASE, app.displayBase)
                if (app.unprefixedName != app.name) put(KEY_UNPREFIXED_NAME, app.unprefixedName)
                app.declaredCategory?.let { put(KEY_CATEGORY, it.storageKey) }
            }
            array.put(obj)
        }
        sharedPreferences.edit()
            .putString(KEY_APPS, array.toString())
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "app_metadata"
        const val KEY_APPS = "apps"
        const val KEY_NAME = "name"
        const val KEY_PACKAGE = "package"
        const val KEY_COMPONENT = "component"
        const val KEY_USER_SERIAL = "userSerial"
        const val KEY_IS_WORK_APP = "isWorkApp"
        const val KEY_IS_QUIET_MODE = "isQuietMode"
        const val KEY_LAUNCH_WITH_LAUNCHER_APPS = "launchWithLauncherApps"
        const val KEY_IS_UNINSTALLABLE = "isUninstallable"
        const val KEY_ICON_CACHE_TOKEN = "iconCacheToken"
        const val KEY_DISAMBIGUATOR = "disambiguator"
        const val KEY_DISPLAY_BASE = "displayBase"
        const val KEY_UNPREFIXED_NAME = "unprefixedName"
        const val KEY_SHORTCUT_ID = "shortcutId"
        const val KEY_CATEGORY = "category"

        fun defaultSerialForUser(context: Context): (UserHandle) -> Long {
            val userManager = context.getSystemService(UserManager::class.java)
            return { user ->
                try {
                    userManager?.getSerialNumberForUser(user) ?: -1L
                } catch (e: RuntimeException) {
                    LauncherDebugLog.failure(e, "AppMetadataStore getSerialNumberForUser failed")
                    -1L
                }
            }
        }

        fun defaultUserForSerial(context: Context): (Long) -> UserHandle? {
            val userManager = context.getSystemService(UserManager::class.java)
            return { serial ->
                try {
                    userManager?.getUserForSerialNumber(serial)
                } catch (e: RuntimeException) {
                    LauncherDebugLog.failure(e, "AppMetadataStore getUserForSerialNumber failed")
                    null
                }
            }
        }

        fun defaultIsQuietMode(context: Context): (UserHandle) -> Boolean? {
            val userManager = context.getSystemService(UserManager::class.java)
            return { user ->
                try {
                    userManager?.isQuietModeEnabled(user)
                } catch (e: RuntimeException) {
                    LauncherDebugLog.failure(e, "AppMetadataStore isQuietModeEnabled failed")
                    null
                }
            }
        }
    }
}
