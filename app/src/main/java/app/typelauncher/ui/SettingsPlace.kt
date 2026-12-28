package app.typelauncher

/**
 * Where the user is on the Settings page: its scroll offset and search text.
 * Kept outside composition, in the view model, so the activity restart that a
 * "Show wallpaper" toggle needs can hand it to the new activity, which reopens
 * Settings at the same place instead of the top.
 */
internal class SettingsPlace {
    data class Snapshot(val scroll: Int, val query: String)

    var scroll: Int = 0
    var query: String = ""
    private var pendingRestore: Snapshot? = null

    /** The next Settings page opens at [snapshot], once. */
    fun restore(snapshot: Snapshot) {
        pendingRestore = snapshot
    }

    /** The place to open at, or null to open at the top; clears it either way. */
    fun consumeRestore(): Snapshot? = pendingRestore.also { pendingRestore = null }
}
