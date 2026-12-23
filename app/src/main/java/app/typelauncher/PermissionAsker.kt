package app.typelauncher

import androidx.annotation.MainThread

/**
 * Settings switches that need a runtime permission. Android stops showing its
 * prompt once the user has denied a permission twice and refuses further
 * requests at once, so a switch that only asked would do nothing when tapped.
 * Once a permission has been asked for, isn't granted and Android no longer
 * offers a rationale (its sign that it won't prompt), a tap opens Type
 * Launcher's app settings instead, and a grant made there turns the switch on
 * when the user comes back.
 *
 * Which permissions have been asked for is kept by the caller ([remember],
 * [load]): before Android has asked once, its rationale flag is false too.
 * Until that list has loaded, a tap asks as before.
 *
 * A switch is named by a key the caller turns on through [turnOn], so a wait
 * on settings can be saved with the activity's state ([waitingState],
 * [restoreWaiting]) and survive its recreation while settings is open.
 *
 * Main thread only: taps, the activity's lifecycle and permission results
 * feed it. It makes no system calls itself: the caller looks up whether a
 * permission is granted and whether Android offers a rationale (Binder calls)
 * off the main thread and passes the answers in.
 */
@MainThread
internal class PermissionAsker(
    private val openAppSettings: () -> Unit,
    private val remember: (String) -> Unit,
    private val turnOn: (switch: String) -> Unit,
) {
    private var asked: Set<String>? = null

    // A switch waiting on a grant in the app's settings.
    private var waiting: Waiting? = null
    private var leftForSettings = false

    private class Waiting(val permission: String, val switch: String)

    /** The permissions asked for before, read off the main thread. */
    fun load(asked: Set<String>) {
        this.asked = asked + this.asked.orEmpty()
    }

    /**
     * A tap on [switch], which needs [permission]: turns it on if that's
     * [granted], [request]s it, or opens settings when Android won't prompt
     * (it gives no [rationale] for a permission it has asked about before).
     */
    fun ask(permission: String, switch: String, granted: Boolean, rationale: Boolean, request: () -> Unit) {
        waiting = null
        val askedBefore = asked?.contains(permission)
        when {
            granted -> turnOn(switch)
            askedBefore == true && !rationale -> {
                LauncherDebugLog.event("permission no longer prompted; opening app settings")
                waiting = Waiting(permission, switch)
                leftForSettings = false
                openAppSettings()
            }
            else -> {
                if (askedBefore == false) {
                    asked = asked.orEmpty() + permission
                    remember(permission)
                }
                request()
            }
        }
    }

    /** From the request's result, or the check on return from settings. A denial leaves the switch off. */
    fun onResult(switch: String, granted: Boolean) {
        if (granted) turnOn(switch)
    }

    /** The permission and switch waiting on settings, to save with the activity's state. */
    val waitingState: Pair<String, String>?
        get() = waiting?.let { it.permission to it.switch }

    /** After recreation: the activity was saved while settings was open. */
    fun restoreWaiting(permission: String, switch: String) {
        waiting = Waiting(permission, switch)
        leftForSettings = true
    }

    fun onPause() {
        if (waiting != null) leftForSettings = true
    }

    /**
     * On resume: the permission and switch to check if the user is back from
     * settings, which the caller passes to [onResult] once it knows whether
     * the permission is now granted.
     */
    fun takeReturnFromSettings(): Pair<String, String>? {
        val pending = waiting ?: return null
        if (!leftForSettings) return null
        waiting = null
        return pending.permission to pending.switch
    }
}
