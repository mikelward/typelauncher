package app.typelauncher

import android.content.Context
import android.content.SharedPreferences
import java.util.LinkedHashSet

/**
 * Row sentinel passed to dock reorder/drop callbacks when an icon is dropped
 * on a dock card's top edge drop bar to create a new row above the first shown
 * row (shifting existing rows down). Appending a new row below passes the
 * rendered row count, which [DockedAppStore.keptRow] maps past the last kept
 * row.
 */
internal const val DOCK_NEW_TOP_ROW = -1

internal class DockedAppStore(
    context: Context,
    preferencesName: String = DEFAULT_PREFERENCES_NAME,
) {
    private val sharedPreferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    // Guards every read and write of the in-memory dock state below. `dock`,
    // `undock`, and `move` each read the current `dockedIds` /
    // `dockPositions`, compute a new value, then write it back — a classic
    // read-modify-write. Without a lock, two of these running concurrently
    // (a user drag on the main thread racing a background reader, or any
    // future off-main-thread caller) can lose one update, and a reader can
    // observe `dockedIds` and `dockPositions` mid-mutation — half-applied
    // state where the two maps disagree, or a `ConcurrentModificationException`
    // thrown out of `toList()` / `joinToString` while another thread mutates
    // the `LinkedHashSet`. Holding `lock` across each whole operation makes the
    // mutations atomic and the snapshots returned by the getters internally
    // consistent. Contention is effectively nil (dock edits are rare and
    // user-driven), so the uncontended monitor acquisition adds no measurable
    // cost to the main thread.
    private val lock = Any()

    private var dockedIds = sharedPreferences.getString(KEY_DOCKED_APP_IDS, "").orEmpty()
        .split(DOCKED_APP_ID_SEPARATOR)
        .filter { appId -> appId.isNotBlank() }
        .toCollection(LinkedHashSet())
    private var dockPositions = sharedPreferences.getString(KEY_DOCKED_APP_POSITIONS, "").orEmpty()
        .parseDockPositions()

    // Folders are occupants too: their ids live in `dockedIds` / `dockPositions`
    // alongside app ids, and only the member-app mapping lives here. Keyed by
    // folder id, insertion-ordered for a stable serialization round-trip.
    private var folders: LinkedHashMap<String, DockFolder> =
        sharedPreferences.getString(KEY_DOCK_FOLDERS, "").orEmpty().parseDockFolders()

    val dockedAppIds: List<String>
        get() = synchronized(lock) { dockedIds.toList() }

    val dockedAppPositions: Map<String, DockPosition>
        get() = synchronized(lock) { dockPositions.toMap() }

    /** Snapshot of every folder in this dock (occupant id, members, name). */
    val dockFolders: List<DockFolder>
        get() = synchronized(lock) { folders.values.toList() }

    /** Every app id that currently lives inside any folder in this dock. */
    val folderMemberAppIds: Set<String>
        get() = synchronized(lock) { folders.values.flatMapTo(mutableSetOf()) { it.memberAppIds } }

    /**
     * Every app id that is "on the dock": loose docked apps ∪ all folder members
     * (folder occupant ids themselves excluded). The single source of truth for
     * "is this app docked?" — used by the main-list dedup, search docked-first
     * ranking, cold-start icon-snapshot priority, and work-dock prefill — so a
     * folder member is treated like a docked app everywhere without each
     * call-site re-deriving the union.
     */
    val dockedOrFolderedAppIds: Set<String>
        get() = synchronized(lock) {
            dockedIds.filterNotTo(mutableSetOf()) { it.isDockFolderId() } +
                folders.values.flatMap { it.memberAppIds }
        }

    /**
     * Expand any folder occupant in [occupantIds] to its members **in place**,
     * preserving order; a loose app id passes through unchanged. Used by the
     * search docked-first ranking so a foldered app floats at the folder's own
     * dock-rank position rather than after every top-level occupant.
     */
    fun expandFolderOccupants(occupantIds: List<String>): List<String> = synchronized(lock) {
        occupantIds.flatMap { id -> folders[id]?.memberAppIds ?: listOf(id) }
    }

    private fun isFolderMemberLocked(appId: String): Boolean =
        folders.values.any { folder -> appId in folder.memberAppIds }

    /** True when [appId] is a member of any folder in this dock. */
    fun isFolderMember(appId: String): Boolean = synchronized(lock) { isFolderMemberLocked(appId) }

    /** The id of the folder containing [appId], or null if it is not in one. */
    fun folderIdContaining(appId: String): String? = synchronized(lock) {
        folders.entries.firstOrNull { (_, folder) -> appId in folder.memberAppIds }?.key
    }

    fun dockedAppIdsFor(sortOrder: AppListSortOrder, columnCount: Int): List<String> =
        synchronized(lock) {
            dockedAppIdsInGridRankOrder(dockedIds.toList(), dockPositions, columnCount, sortOrder)
        }

    fun contains(appId: String): Boolean = synchronized(lock) { appId in dockedIds }

    fun dock(appId: String, columnCount: Int = DEFAULT_DOCK_ICON_COUNT) = synchronized(lock) {
        // A folder member is already on the dock (inside a folder), so dock() is
        // a no-op for it. Taking it out of the folder is the explicit
        // "Move out of folder" action (see [folderIdContaining] / removeFromFolder).
        if (appId in dockedIds || isFolderMemberLocked(appId)) {
            return@synchronized
        }
        // Re-resolve the persisted coordinates into their compacted form before
        // picking the new slot. resolvedDockPositions collapses empty rows for
        // rendering, so an app deleted from the top row leaves the survivors
        // persisted at row >= 1 even though they render at row 0. Choosing the
        // next slot against the raw sparse map would hand the new app a
        // coordinate that collides with a survivor, displacing it on the next
        // resolve. Compacting first keeps the persisted map and the new slot in
        // the same coordinate space, matching what `move` already does.
        dockPositions = resolvedDockPositions(dockedIds.toList(), dockPositions, columnCount).toMutableMap()
        dockPositions[appId] = nextAvailableDockPosition(dockedIds.toList(), dockPositions, columnCount)
        dockedIds.add(appId)
        // The "+" add-button hint is a one-shot onboarding affordance set after
        // prefill (LauncherViewModel.setShowAddButtonHint). Any successful dock
        // — prefill's own seeds *or* a user-initiated `toggleDock` — clears it.
        // Prefill calls this before the ViewModel turns the flag on, so it
        // can't clear what was never set; the first user dock after prefill
        // is the only path that actually flips it off.
        save(clearShowAddButtonHint = true)
    }

    fun undock(appId: String) = synchronized(lock) {
        if (dockedIds.remove(appId)) {
            dockPositions.remove(appId)
            save()
        }
    }

    /**
     * The row [move] takes for the [shownRow]th row on screen, where only
     * [shownIds] are drawn. A row whose every occupant is out of sight (paused
     * work apps, hidden or uninstalled apps) isn't drawn at all, so the rows
     * below it sit higher on screen than they're kept. A row past the last one
     * drawn becomes a new row after every kept one.
     */
    fun keptRow(shownRow: Int, shownIds: Set<String>, columnCount: Int): Int = synchronized(lock) {
        val kept = resolvedDockPositions(dockedIds.toList(), dockPositions, columnCount)
        val shownRows = kept.filterKeys { it in shownIds }.values.map { it.row }.distinct().sorted()
        shownRows.getOrNull(shownRow.coerceAtLeast(0))
            ?: ((kept.values.maxOfOrNull { it.row } ?: -1) + 1)
    }

    fun move(appId: String, row: Int, column: Int, columnCount: Int, sortOrder: AppListSortOrder) =
        synchronized(lock) {
            if (appId !in dockedIds) return@synchronized
            val columns = columnCount.coerceAtLeast(1)
            val target = DockPosition(row.coerceAtLeast(0), column.coerceIn(0, columns - 1))
            val currentPositions = resolvedDockPositions(dockedIds.toList(), dockPositions, columns)
            val previous = currentPositions[appId]
            val occupant = currentPositions.entries.firstOrNull { (id, position) ->
                id != appId && position == target
            }?.key
            // Rebase the persisted map onto the compacted view before mutating.
            // `previous`, `occupant`, and `target` are all coordinates in the
            // compacted space the user sees, while the persisted map can still
            // hold sparse rows left behind by `undock` (it only removes the
            // entry). Writing compacted coordinates into the sparse map mixes
            // the two spaces: a bystander still persisted at a stale row keeps
            // that row, and because the moved/swapped apps now occupy the rows
            // in between, the row-collapse pass in `resolvedDockPositions`
            // can no longer repair it — the bystander is stranded on its own
            // row and the corruption is saved. Compact-first matches `dock`.
            dockPositions = currentPositions.toMutableMap()
            dockPositions[appId] = target
            if (occupant != null && previous != null) {
                dockPositions[occupant] = previous
            }
            dockPositions = resolvedDockPositions(dockedIds.toList(), dockPositions, columns).toMutableMap()
            dockedIds = LinkedHashSet(dockedAppIdsInGridRankOrder(dockedIds.toList(), dockPositions, columns, sortOrder))
            save()
        }

    /**
     * Move [appId] onto a freshly-inserted row immediately above [beforeRow],
     * shifting every other kept occupant at `row >= beforeRow` down by one.
     * Any row left empty by [appId] departing its previous slot is collapsed by
     * [resolvedDockPositions], matching [move].
     */
    fun insertRowAbove(
        appId: String,
        beforeRow: Int,
        column: Int,
        columnCount: Int,
        sortOrder: AppListSortOrder,
    ) = synchronized(lock) {
        if (appId !in dockedIds) return@synchronized
        val columns = columnCount.coerceAtLeast(1)
        val insertRow = beforeRow.coerceAtLeast(0)
        val targetColumn = column.coerceIn(0, columns - 1)
        val currentPositions = resolvedDockPositions(dockedIds.toList(), dockPositions, columns)
        val shifted = LinkedHashMap<String, DockPosition>(currentPositions.size)
        currentPositions.forEach { (id, position) ->
            if (id != appId) {
                shifted[id] = if (position.row >= insertRow) {
                    DockPosition(position.row + 1, position.column)
                } else {
                    position
                }
            }
        }
        shifted[appId] = DockPosition(insertRow, targetColumn)
        dockPositions = resolvedDockPositions(dockedIds.toList(), shifted, columns).toMutableMap()
        dockedIds = LinkedHashSet(dockedAppIdsInGridRankOrder(dockedIds.toList(), dockPositions, columns, sortOrder))
        save()
    }

    /**
     * Merge two dock occupants into a folder and return the resulting folder id.
     * When [targetId] is already a folder, [sourceId] (or, if it too is a folder,
     * its members) is appended to it. Otherwise a new folder is created at the
     * target's slot holding `[targetId, sourceId]` (target first, so the existing
     * icon stays the primary mini-icon corner). The source occupant is removed
     * from the top-level list; the resulting folder takes the target's slot.
     * No-op (returns null) when the ids are equal, an id is missing, or the
     * merge would exceed [MAX_DOCK_FOLDER_MEMBERS].
     */
    fun mergeIntoFolder(sourceId: String, targetId: String, columnCount: Int = DEFAULT_DOCK_ICON_COUNT): String? =
        synchronized(lock) {
            if (sourceId == targetId) return@synchronized null
            if (sourceId !in dockedIds || targetId !in dockedIds) return@synchronized null
            val columns = columnCount.coerceAtLeast(1)
            compactLocked(columns)
            val sourceMembers = folders[sourceId]?.memberAppIds ?: listOf(sourceId)
            val targetFolder = folders[targetId]
            val resultId: String
            if (targetFolder != null) {
                val merged = (targetFolder.memberAppIds + sourceMembers).distinct()
                if (merged.size > MAX_DOCK_FOLDER_MEMBERS) return@synchronized null
                folders[targetId] = targetFolder.copy(memberAppIds = merged)
                removeOccupantLocked(sourceId)
                resultId = targetId
            } else {
                val members = (listOf(targetId) + sourceMembers).distinct()
                if (members.size > MAX_DOCK_FOLDER_MEMBERS) return@synchronized null
                val targetPosition = dockPositions[targetId] ?: return@synchronized null
                val folderId = newDockFolderId()
                removeOccupantLocked(sourceId)
                removeOccupantLocked(targetId)
                folders[folderId] = DockFolder(folderId, members)
                dockedIds.add(folderId)
                dockPositions[folderId] = targetPosition
                resultId = folderId
            }
            compactLocked(columns)
            save()
            resultId
        }

    /** Add a loose docked app into an existing folder. */
    fun addToFolder(folderId: String, appId: String, columnCount: Int = DEFAULT_DOCK_ICON_COUNT) =
        synchronized(lock) {
            val folder = folders[folderId] ?: return@synchronized
            if (appId !in dockedIds || appId.isDockFolderId()) return@synchronized
            if (appId in folder.memberAppIds) return@synchronized
            if (folder.memberAppIds.size >= MAX_DOCK_FOLDER_MEMBERS) return@synchronized
            val columns = columnCount.coerceAtLeast(1)
            compactLocked(columns)
            folders[folderId] = folder.copy(memberAppIds = folder.memberAppIds + appId)
            removeOccupantLocked(appId)
            compactLocked(columns)
            save()
        }

    /**
     * Remove [appId] from [folderId] and re-dock it as a loose icon. If the
     * folder is left with a single member, it auto-collapses: the lone member takes
     * over the folder's slot and the folder record is deleted.
     */
    fun removeFromFolder(folderId: String, appId: String, columnCount: Int = DEFAULT_DOCK_ICON_COUNT) =
        synchronized(lock) {
            val folder = folders[folderId] ?: return@synchronized
            if (appId !in folder.memberAppIds) return@synchronized
            val columns = columnCount.coerceAtLeast(1)
            compactLocked(columns)
            val remaining = folder.memberAppIds - appId
            if (remaining.size <= 1) {
                val folderPosition = dockPositions[folderId]
                removeOccupantLocked(folderId)
                folders.remove(folderId)
                val lone = remaining.firstOrNull()
                if (lone != null) {
                    dockedIds.add(lone)
                    if (folderPosition != null) {
                        dockPositions[lone] = folderPosition
                    } else {
                        dockPositions[lone] = nextAvailableDockPosition(dockedIds.toList(), dockPositions, columns)
                    }
                }
                placeAtNextSlotLocked(appId, columns)
            } else {
                folders[folderId] = folder.copy(memberAppIds = remaining)
                placeAtNextSlotLocked(appId, columns)
            }
            compactLocked(columns)
            save()
        }

    /**
     * Rename a folder. A blank name clears it back to unnamed. The name is
     * sanitized of the field/record separators (`\t`, `\n`, `\r`) used by the
     * `docked_folders` serialization, so a pasted name containing one can't
     * corrupt the on-disk format and make the folder unparsable on reload.
     */
    fun renameFolder(folderId: String, name: String?) = synchronized(lock) {
        val folder = folders[folderId] ?: return@synchronized
        val sanitized = name
            ?.replace('\t', ' ')
            ?.replace('\n', ' ')
            ?.replace('\r', ' ')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        folders[folderId] = folder.copy(name = sanitized)
        save()
    }

    /**
     * Move [appId] onto [targetMemberId]'s position within [folderId]'s member
     * order (a no-op if the folder or either app is gone, or they already
     * coincide). Backs the Overlay folder card's drag-to-reorder.
     *
     * The target is named by id, not by index: the open-folder UI renders a
     * *filtered* member list (hidden apps and quiet-profile work apps are
     * dropped), so an index into the displayed grid does not match a position
     * in the unfiltered [memberAppIds] whenever the folder holds an invisible
     * member — a display-index reorder then lands in the wrong cell or
     * silently no-ops. "Put [appId] where [targetMemberId] sits" is exact in
     * both lists.
     */
    fun reorderFolderMember(folderId: String, appId: String, targetMemberId: String) = synchronized(lock) {
        val folder = folders[folderId] ?: return@synchronized
        val currentIndex = folder.memberAppIds.indexOf(appId)
        val targetIndex = folder.memberAppIds.indexOf(targetMemberId)
        if (currentIndex < 0 || targetIndex < 0 || currentIndex == targetIndex) return@synchronized
        val reordered = folder.memberAppIds.toMutableList()
        reordered.removeAt(currentIndex)
        // `targetIndex` was measured before the removal, so inserting at it
        // post-removal lands the member exactly on the target's old slot:
        // dragging right places it after the target, dragging left before it
        // — the same geometry as the previous index-based remove-then-insert.
        reordered.add(targetIndex, appId)
        folders[folderId] = folder.copy(memberAppIds = reordered)
        save()
    }

    /**
     * Explode a folder: replace the folder occupant with its members as loose
     * icons (the first member takes the folder's slot, the rest fill the next
     * available slots).
     */
    fun explodeFolder(folderId: String, columnCount: Int = DEFAULT_DOCK_ICON_COUNT) = synchronized(lock) {
        val folder = folders[folderId] ?: return@synchronized
        val columns = columnCount.coerceAtLeast(1)
        compactLocked(columns)
        val folderPosition = dockPositions[folderId]
        removeOccupantLocked(folderId)
        folders.remove(folderId)
        folder.memberAppIds.forEachIndexed { index, memberId ->
            if (index == 0 && folderPosition != null) {
                dockedIds.add(memberId)
                dockPositions[memberId] = folderPosition
            } else {
                placeAtNextSlotLocked(memberId, columns)
            }
        }
        compactLocked(columns)
        save()
    }

    // Re-resolve the persisted coordinates into their compacted form, matching
    // what `dock` / `move` do before mutating. Keeps the persisted map and any
    // newly chosen slot in the same coordinate space.
    private fun compactLocked(columns: Int) {
        dockPositions = resolvedDockPositions(dockedIds.toList(), dockPositions, columns).toMutableMap()
    }

    private fun removeOccupantLocked(occupantId: String) {
        dockedIds.remove(occupantId)
        dockPositions.remove(occupantId)
    }

    private fun placeAtNextSlotLocked(occupantId: String, columns: Int) {
        dockPositions[occupantId] = nextAvailableDockPosition(dockedIds.toList(), dockPositions, columns)
        dockedIds.add(occupantId)
    }

    val hasBeenPrefilled: Boolean
        get() = sharedPreferences.getBoolean(KEY_DOCK_PREFILLED, false)

    fun markPrefilled() {
        sharedPreferences.edit().putBoolean(KEY_DOCK_PREFILLED, true).apply()
    }

    /**
     * One-shot onboarding flag for the dock's "+" add-button hint. Defaults to
     * `false`, so upgrade installs (and any state never reached via prefill)
     * never advertise the hint. Set true by `LauncherViewModel` right after a
     * fresh-install prefill that left an empty slot in the first row; cleared
     * inside [dock] the first time the user adds an app to this dock.
     */
    val shouldShowAddButtonHint: Boolean
        get() = sharedPreferences.getBoolean(KEY_SHOW_ADD_BUTTON_HINT, false)

    fun setShowAddButtonHint(show: Boolean) {
        sharedPreferences.edit().putBoolean(KEY_SHOW_ADD_BUTTON_HINT, show).apply()
    }

    private fun save(clearShowAddButtonHint: Boolean = false) {
        // Drop folders that are no longer valid occupants (their id fell out of
        // `dockedIds`, e.g. undocked) or that have decayed to zero members, so a
        // stale record can never be re-loaded as a phantom slot.
        folders.entries.removeAll { (folderId, folder) ->
            folderId !in dockedIds || folder.memberAppIds.isEmpty()
        }
        val editor = sharedPreferences.edit()
            .putString(KEY_DOCKED_APP_IDS, dockedIds.joinToString(DOCKED_APP_ID_SEPARATOR))
            .putString(
                KEY_DOCKED_APP_POSITIONS,
                dockPositions.filterKeys { appId -> appId in dockedIds }.toPreferencesString(),
            )
            .putString(KEY_DOCK_FOLDERS, foldersToPreferencesString(folders))
        if (clearShowAddButtonHint) {
            editor.putBoolean(KEY_SHOW_ADD_BUTTON_HINT, false)
        }
        editor.apply()
    }

    companion object {
        internal const val DEFAULT_PREFERENCES_NAME = "docked_apps"
        internal const val WORK_PREFERENCES_NAME = "work_docked_apps"
        private const val KEY_DOCKED_APP_IDS = "docked_app_ids"
        private const val KEY_DOCKED_APP_POSITIONS = "docked_app_positions"
        private const val KEY_DOCK_FOLDERS = "docked_folders"
        private const val KEY_DOCK_PREFILLED = "dock_prefilled"
        private const val KEY_SHOW_ADD_BUTTON_HINT = "show_add_button_hint"
        private const val DOCKED_APP_ID_SEPARATOR = "\n"
        private const val DOCK_POSITION_FIELD_SEPARATOR = "\t"
        private const val DOCK_FOLDER_MEMBER_SEPARATOR = ","
    }

    private fun String.parseDockPositions(): MutableMap<String, DockPosition> =
        lineSequence()
            .mapNotNull { line ->
                val fields = line.split(DOCK_POSITION_FIELD_SEPARATOR)
                if (fields.size != 3) return@mapNotNull null
                val row = fields[1].toIntOrNull() ?: return@mapNotNull null
                val column = fields[2].toIntOrNull() ?: return@mapNotNull null
                fields[0].takeIf { it.isNotBlank() }?.let { appId -> appId to DockPosition(row, column) }
            }
            .toMap()
            .toMutableMap()

    private fun Map<String, DockPosition>.toPreferencesString(): String =
        entries.joinToString(DOCKED_APP_ID_SEPARATOR) { (appId, position) ->
            listOf(appId, position.row.toString(), position.column.toString())
                .joinToString(DOCK_POSITION_FIELD_SEPARATOR)
        }

    // One folder per line: folderId \t name \t memberId,memberId,... The name
    // field may be empty (unnamed). Member ids are "${int}:${component}" and
    // never contain a comma, so a comma-joined list round-trips cleanly.
    private fun String.parseDockFolders(): LinkedHashMap<String, DockFolder> {
        val result = LinkedHashMap<String, DockFolder>()
        lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val fields = line.split(DOCK_POSITION_FIELD_SEPARATOR)
            if (fields.size != 3) return@forEach
            val folderId = fields[0].takeIf { it.isNotBlank() } ?: return@forEach
            val name = fields[1].takeIf { it.isNotBlank() }
            val members = fields[2].split(DOCK_FOLDER_MEMBER_SEPARATOR).filter { it.isNotBlank() }
            if (members.isEmpty()) return@forEach
            result[folderId] = DockFolder(folderId, members, name)
        }
        return result
    }

    private fun foldersToPreferencesString(folders: Map<String, DockFolder>): String =
        folders.entries.joinToString(DOCKED_APP_ID_SEPARATOR) { (folderId, folder) ->
            listOf(
                folderId,
                folder.name.orEmpty(),
                folder.memberAppIds.joinToString(DOCK_FOLDER_MEMBER_SEPARATOR),
            ).joinToString(DOCK_POSITION_FIELD_SEPARATOR)
        }
}

internal class DockSettingsStore(context: Context) {
    private val sharedPreferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    var isDockEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_DOCK_ENABLED, true)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_DOCK_ENABLED, value)
                .apply()
        }

    // The dock's target icon size, in dp. The rendered per-row count and the
    // grown-to-fill icon size are both derived from this against the live screen
    // width (see `dockIconSizing`), so the dock tracks the system Display size
    // (a dp grows in pixels as density grows) and is immune to screen-resolution
    // changes. Source of truth is [KEY_DOCK_TARGET_ICON_SIZE_DP]; older installs
    // migrate from the #433-era per-row count, then the pre-#433 legacy size.
    var dockIconSizeDp: Int
        get() {
            val preferences = sharedPreferences
            val raw = when {
                preferences.contains(KEY_DOCK_TARGET_ICON_SIZE_DP) ->
                    preferences.getInt(KEY_DOCK_TARGET_ICON_SIZE_DP, DEFAULT_DOCK_APP_ICON_SIZE_DP)
                preferences.contains(KEY_DOCK_ICON_COUNT) ->
                    dockIconSizeForSlotCount(
                        DEFAULT_DOCK_SCREEN_WIDTH_DP,
                        preferences.getInt(KEY_DOCK_ICON_COUNT, DEFAULT_DOCK_ICON_COUNT),
                    )
                preferences.contains(LEGACY_KEY_DOCK_ICON_SIZE_DP) ->
                    preferences.getInt(LEGACY_KEY_DOCK_ICON_SIZE_DP, DEFAULT_DOCK_APP_ICON_SIZE_DP)
                else -> DEFAULT_DOCK_APP_ICON_SIZE_DP
            }
            return raw.coerceIn(MIN_DOCK_APP_ICON_SIZE_DP, MAX_DOCK_APP_ICON_SIZE_DP)
        }
        set(value) {
            sharedPreferences.edit()
                .putInt(
                    KEY_DOCK_TARGET_ICON_SIZE_DP,
                    value.coerceIn(MIN_DOCK_APP_ICON_SIZE_DP, MAX_DOCK_APP_ICON_SIZE_DP),
                )
                .apply()
        }

    var isWorkDockEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_WORK_DOCK_ENABLED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_WORK_DOCK_ENABLED, value)
                .apply()
        }

    /**
     * How the installed-app list renders (see [AppListLayout]). Stored by name
     * so an unknown value (a renamed entry from a newer build) falls back to the
     * default. When no enum value has been written yet, migrates the pre-enum
     * boolean [KEY_APP_LIST_ICON_ONLY]: `true` → [AppListLayout.IconOnly],
     * `false`/absent → [AppListLayout.NameBeside].
     */
    var appListLayout: AppListLayout
        get() {
            val name = sharedPreferences.getString(KEY_APP_LIST_LAYOUT, null)
            if (name != null) {
                return runCatching { AppListLayout.valueOf(name) }.getOrNull()
                    ?: AppListLayout.NameBeside
            }
            return if (sharedPreferences.getBoolean(KEY_APP_LIST_ICON_ONLY, false)) {
                AppListLayout.IconOnly
            } else {
                AppListLayout.NameBeside
            }
        }
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_APP_LIST_LAYOUT, value.name)
                .apply()
        }

    /**
     * How every dock slot renders (see [DockLayout]). Stored by name so an
     * unknown value (a renamed entry from a newer build) falls back to the
     * default. Defaults to [DockLayout.IconOnly], which matches the
     * pre-setting behavior.
     */
    var dockLayout: DockLayout
        get() = sharedPreferences.enumOrDefault(KEY_DOCK_LAYOUT, DockLayout.IconOnly)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_DOCK_LAYOUT, value.name)
                .apply()
        }

    /**
     * Where Home's dock sits in portrait (see [DockPlacement]). Stored by name
     * so an unknown value falls back to [DockPlacement.Bottom], the pre-setting
     * behavior.
     */
    var dockPlacement: DockPlacement
        get() = sharedPreferences.enumOrDefault(KEY_DOCK_PLACEMENT, DockPlacement.Bottom)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_DOCK_PLACEMENT, value.name)
                .apply()
        }

    /**
     * Where the dock sits in landscape (see [LandscapeDockPosition]). Stored by
     * name so an unknown value falls back to [LandscapeDockPosition.Bottom],
     * the pre-setting behavior.
     */
    var landscapeDockPosition: LandscapeDockPosition
        get() = sharedPreferences.enumOrDefault(KEY_LANDSCAPE_DOCK_POSITION, LandscapeDockPosition.Bottom)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_LANDSCAPE_DOCK_POSITION, value.name)
                .apply()
        }

    /**
     * How every app icon's tile is rendered. [IconTheme.Default] keeps each
     * app's own icon art; [IconTheme.Monochrome] re-renders icons from their
     * app's monochrome themed-icon glyph in theme colors. Stored by name so an
     * unknown value (a renamed entry from a newer build) falls back to
     * [IconTheme.Default].
     */
    var iconTheme: IconTheme
        get() = sharedPreferences.enumOrDefault(KEY_ICON_THEME, IconTheme.Default)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_ICON_THEME, value.name)
                .apply()
        }

    var appListSortOrder: AppListSortOrder
        get() = sharedPreferences.enumOrDefault(KEY_APP_LIST_SORT_ORDER, AppListSortOrder.Usage)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_APP_LIST_SORT_ORDER, value.name)
                .apply()
        }

    /**
     * Controls whether the soft keyboard is auto-shown when Home is brought to
     * the foreground. When `true` (default) the search field is focused and
     * `keyboard.show()` runs on cold start, matching the original always-typing
     * launcher behavior. When `false` the search field is not auto-focused and
     * `MainActivity` applies `stateAlwaysHidden` so retained focus doesn't undo
     * the preference when the launcher resumes.
     */
    var isKeyboardAutoShown: Boolean
        get() = sharedPreferences.getBoolean(KEY_KEYBOARD_AUTO_SHOWN, true)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KEYBOARD_AUTO_SHOWN, value)
                .apply()
        }

    /**
     * Whether the last settled keyboard floated (took no screen space). A
     * property of the keyboard app's mode, not of the configuration, so one
     * flag rather than a per-configuration reservation. Defaults off: a
     * keyboard is assumed docked until one is seen floating.
     */
    var isKeyboardFloating: Boolean
        get() = sharedPreferences.getBoolean(KEY_KEYBOARD_FLOATING, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KEYBOARD_FLOATING, value)
                .apply()
        }

    /**
     * Where Home's search bar sits (see [SearchBarPosition]). Stored by name so
     * an unknown value falls back to [SearchBarPosition.Top], the pre-setting
     * behavior.
     */
    var searchBarPosition: SearchBarPosition
        get() = sharedPreferences.enumOrDefault(KEY_SEARCH_BAR_POSITION, SearchBarPosition.Top)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_SEARCH_BAR_POSITION, value.name)
                .apply()
        }

    /**
     * "Letter strip": while the app list sorts by name, a letter strip down each
     * side of it jumps the list to a letter. Opt-in, so it defaults off.
     */
    var isLetterStripEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_LETTER_STRIP, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_LETTER_STRIP, value)
                .apply()
        }

    /**
     * True once the one-time offer on Home to show apps as a grid has been
     * answered, either way, or the "App list/grid style" setting has been
     * changed, which answers it too.
     */
    var isGridOfferAnswered: Boolean
        get() = sharedPreferences.getBoolean(KEY_GRID_OFFER_ANSWERED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_GRID_OFFER_ANSWERED, value)
                .apply()
        }

    /**
     * When on, the empty-query Home shows the device wallpaper in the app-list
     * slot instead of the browse list until the user starts typing — an opt-in,
     * so it defaults off to preserve the browse-first Home for existing users.
     */
    var isWallpaperShown: Boolean
        get() = sharedPreferences.getBoolean(KEY_SHOW_WALLPAPER, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_SHOW_WALLPAPER, value)
                .apply()
        }

    /**
     * When on, the empty-query Home shows the user's Home widget set in the
     * app-list slot until the user starts typing. Opt-in, so it defaults off.
     */
    var isHomeWidgetsShown: Boolean
        get() = sharedPreferences.getBoolean(KEY_SHOW_HOME_WIDGETS, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_SHOW_HOME_WIDGETS, value)
                .apply()
        }

    /**
     * When on (and Home widgets are on), Home becomes a glanceable display:
     * only Home's widgets, no touch interaction, screen kept on while plugged
     * in. Opt-in, so it defaults off.
     */
    var isKioskMode: Boolean
        get() = sharedPreferences.getBoolean(KEY_KIOSK_MODE, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KIOSK_MODE, value)
                .apply()
        }

    /**
     * Kiosk mode's "Lock screen automatically": lock the device whenever the
     * display shows. Only persisted on once the device admin grant it needs is
     * held, and turned back off with kiosk mode. Defaults off.
     */
    var isKioskLock: Boolean
        get() = sharedPreferences.getBoolean(KEY_KIOSK_LOCK, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KIOSK_LOCK, value)
                .apply()
        }

    /**
     * Kiosk mode's "Wake up using camera": dim the display when the front
     * camera sees no motion for a while. Only persisted on once the camera
     * permission is granted. Defaults off.
     */
    var isKioskDimWhenIdle: Boolean
        get() = sharedPreferences.getBoolean(KEY_KIOSK_DIM_WHEN_IDLE, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KIOSK_DIM_WHEN_IDLE, value)
                .apply()
        }

    /**
     * Kiosk mode's "Blank at night": the display goes black between
     * [kioskBlankStartMinutes] and [kioskBlankEndMinutes] whenever nobody is
     * there. Defaults on: a display nobody is watching overnight is where most
     * of an OLED's burn-in would come from.
     */
    var isKioskBlankAtNight: Boolean
        get() = sharedPreferences.getBoolean(KEY_KIOSK_BLANK_AT_NIGHT, true)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KIOSK_BLANK_AT_NIGHT, value)
                .apply()
        }

    /**
     * Kiosk mode's "Blank when idle": the display goes black after a quiet
     * minute at any hour. Defaults off.
     */
    var isKioskBlankWhenIdle: Boolean
        get() = sharedPreferences.getBoolean(KEY_KIOSK_BLANK_WHEN_IDLE, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KIOSK_BLANK_WHEN_IDLE, value)
                .apply()
        }

    /**
     * Kiosk mode's "Wake up using light level": the light sensor keeps the
     * display awake while the room is lit by [kioskLightWakeLux], and wakes it
     * when the room becomes lit. Defaults off.
     */
    var isKioskWakeOnLight: Boolean
        get() = sharedPreferences.getBoolean(KEY_KIOSK_WAKE_ON_LIGHT, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_KIOSK_WAKE_ON_LIGHT, value)
                .apply()
        }

    /** The light level, in lux, that "Wake up using light level" counts as lit. */
    var kioskLightWakeLux: Float
        get() = kioskLightWakeLux(sharedPreferences.getFloat(KEY_KIOSK_LIGHT_WAKE_LUX, KIOSK_LIGHT_WAKE_DEFAULT_LUX))
        set(value) {
            sharedPreferences.edit()
                .putFloat(KEY_KIOSK_LIGHT_WAKE_LUX, value)
                .apply()
        }

    /** Start of "Blank at night", in minutes after local midnight. */
    var kioskBlankStartMinutes: Int
        get() = sharedPreferences.getInt(KEY_KIOSK_BLANK_START_MINUTES, KIOSK_BLANK_DEFAULT_START_MINUTES)
            .takeIf { it in 0 until KIOSK_MINUTES_PER_DAY } ?: KIOSK_BLANK_DEFAULT_START_MINUTES
        set(value) {
            sharedPreferences.edit()
                .putInt(KEY_KIOSK_BLANK_START_MINUTES, value)
                .apply()
        }

    /** End of "Blank at night", in minutes after local midnight. */
    var kioskBlankEndMinutes: Int
        get() = sharedPreferences.getInt(KEY_KIOSK_BLANK_END_MINUTES, KIOSK_BLANK_DEFAULT_END_MINUTES)
            .takeIf { it in 0 until KIOSK_MINUTES_PER_DAY } ?: KIOSK_BLANK_DEFAULT_END_MINUTES
        set(value) {
            sharedPreferences.edit()
                .putInt(KEY_KIOSK_BLANK_END_MINUTES, value)
                .apply()
        }

    /**
     * Last non-navigation-bar-inclusive IME bottom inset reported while the
     * keyboard was opening, paired with the configuration it was measured
     * under and the source that produced it. Used to reserve Home's
     * keyboard slot before the IME reports its next animation target,
     * avoiding one full-height pre-keyboard frame on warm starts and
     * carousel returns. The configuration fingerprint makes the cache
     * shrink-safe: on rotation, density change, navigation-mode switch,
     * or any other property that changes the IME's pixel height, the
     * persisted value is ignored on the next cold start so a stale
     * too-large reservation cannot survive the configuration change.
     *
     * Legacy installs that wrote only [KEY_KEYBOARD_RESERVATION_BOTTOM_PX]
     * (without the fingerprint keys) are loaded with a null fingerprint
     * and treated as a wildcard until the next IME observation overwrites
     * them, so upgrades still benefit from the cached value.
     */
    var keyboardReservation: KeyboardReservation
        get() {
            val bottomPx = sharedPreferences.getInt(KEY_KEYBOARD_RESERVATION_BOTTOM_PX, 0)
                .coerceAtLeast(0)
            val hasConfig = sharedPreferences.contains(KEY_KEYBOARD_RESERVATION_ORIENTATION)
            val configFingerprint = if (hasConfig) {
                KeyboardReservationConfig(
                    orientation = sharedPreferences.getInt(KEY_KEYBOARD_RESERVATION_ORIENTATION, 0),
                    screenWidthDp = sharedPreferences.getInt(KEY_KEYBOARD_RESERVATION_SCREEN_WIDTH_DP, 0),
                    screenHeightDp = sharedPreferences.getInt(KEY_KEYBOARD_RESERVATION_SCREEN_HEIGHT_DP, 0),
                    densityDpi = sharedPreferences.getInt(KEY_KEYBOARD_RESERVATION_DENSITY_DPI, 0),
                    navBottomPx = sharedPreferences.getInt(KEY_KEYBOARD_RESERVATION_NAV_BOTTOM_PX, 0),
                )
            } else {
                null
            }
            val source = sharedPreferences.enumOrDefault(
                KEY_KEYBOARD_RESERVATION_SOURCE,
                KeyboardReservationSource.AnimationTarget,
            )
            return KeyboardReservation(
                bottomPx = bottomPx,
                configFingerprint = configFingerprint,
                source = source,
            )
        }
        set(value) {
            val editor = sharedPreferences.edit()
                .putInt(KEY_KEYBOARD_RESERVATION_BOTTOM_PX, value.bottomPx.coerceAtLeast(0))
                .putString(KEY_KEYBOARD_RESERVATION_SOURCE, value.source.name)
            val fingerprint = value.configFingerprint
            if (fingerprint == null) {
                editor
                    .remove(KEY_KEYBOARD_RESERVATION_ORIENTATION)
                    .remove(KEY_KEYBOARD_RESERVATION_SCREEN_WIDTH_DP)
                    .remove(KEY_KEYBOARD_RESERVATION_SCREEN_HEIGHT_DP)
                    .remove(KEY_KEYBOARD_RESERVATION_DENSITY_DPI)
                    .remove(KEY_KEYBOARD_RESERVATION_NAV_BOTTOM_PX)
            } else {
                editor
                    .putInt(KEY_KEYBOARD_RESERVATION_ORIENTATION, fingerprint.orientation)
                    .putInt(KEY_KEYBOARD_RESERVATION_SCREEN_WIDTH_DP, fingerprint.screenWidthDp)
                    .putInt(KEY_KEYBOARD_RESERVATION_SCREEN_HEIGHT_DP, fingerprint.screenHeightDp)
                    .putInt(KEY_KEYBOARD_RESERVATION_DENSITY_DPI, fingerprint.densityDpi)
                    .putInt(KEY_KEYBOARD_RESERVATION_NAV_BOTTOM_PX, fingerprint.navBottomPx)
            }
            editor.apply()
        }

    /**
     * Controls whether Agenda participates in the carousel. Defaults to true
     * to preserve the existing three-page launcher for current users.
     */
    var isAgendaEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_AGENDA_ENABLED, true)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_AGENDA_ENABLED, value)
                .apply()
        }

    /**
     * Settings → "Search contacts". Off by default: the contacts section of
     * Home's typed search only loads, queries, or renders anything after the
     * user opts in here (which is also where READ_CONTACTS is requested).
     */
    var isContactSearchEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_CONTACT_SEARCH_ENABLED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_CONTACT_SEARCH_ENABLED, value)
                .apply()
        }

    /**
     * Settings → "Search calendar events". Off by default, mirroring
     * [isContactSearchEnabled] for the calendar-events section of Home's
     * typed search. Independent of the Agenda screen's `Show agenda` toggle.
     */
    var isCalendarSearchEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_CALENDAR_SEARCH_ENABLED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_CALENDAR_SEARCH_ENABLED, value)
                .apply()
        }

    /**
     * Settings → "Open apps with Tellyport". Off by default;
     * only in effect while Tellyport's permission is granted too.
     */
    var isTellyportEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_TELLYPORT_ENABLED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_TELLYPORT_ENABLED, value)
                .apply()
        }

    /**
     * Whether the user chose "Not now" on Settings' card offering "Open apps
     * with Tellyport". The card never comes back; the setting stays in Settings.
     */
    var isTellyportCardDismissed: Boolean
        get() = sharedPreferences.getBoolean(KEY_TELLYPORT_CARD_DISMISSED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_TELLYPORT_CARD_DISMISSED, value)
                .apply()
        }

    /**
     * Settings → "Theme" mode. Defaults to [ThemeMode.System] so the launcher
     * follows the device's night-mode configuration; users can pin to
     * [ThemeMode.Light] or [ThemeMode.Dark] to override the system.
     */
    var themeMode: ThemeMode
        get() = sharedPreferences.enumOrDefault(KEY_THEME_MODE, ThemeMode.System)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_THEME_MODE, value.name)
                .apply()
        }

    /**
     * Settings → "Icon shape". Defaults to [IconShape.System] so the launcher
     * follows the device's adaptive-icon mask; users can pin to [IconShape.Circle]
     * or [IconShape.Squircle] to override it.
     */
    var iconShape: IconShape
        get() = sharedPreferences.enumOrDefault(KEY_ICON_SHAPE, IconShape.System)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_ICON_SHAPE, value.name)
                .apply()
        }

    /**
     * Settings → "Call using". Defaults to [CallMethod.PhoneApp] so choosing a
     * contact's number starts the call in the phone's calling app with nothing
     * in between; [CallMethod.AskWhichApp] restores Android's app-chooser step
     * for users who place calls through something other than their dialer.
     */
    var callMethod: CallMethod
        get() = sharedPreferences.enumOrDefault(KEY_CALL_METHOD, CallMethod.PhoneApp)
        set(value) {
            sharedPreferences.edit()
                .putString(KEY_CALL_METHOD, value.name)
                .apply()
        }

    /**
     * When true, the bug-report consent dialog is suppressed and Settings →
     * "Report bug" shares immediately. Set by the "Don't show this again"
     * checkbox on the consent dialog itself.
     */
    var isBugReportConsentSuppressed: Boolean
        get() = sharedPreferences.getBoolean(KEY_BUG_REPORT_CONSENT_SUPPRESSED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_BUG_REPORT_CONSENT_SUPPRESSED, value)
                .apply()
        }

    /**
     * Settings → "Analytics". Gates Firebase Crashlytics and
     * Performance Monitoring at runtime ([LauncherTelemetry.applyCollectionPreference]).
     *
     * Defaults to **off**. Nothing is collected until the user answers the
     * consent card, so a default of `true` would only ever have described an
     * install that had already said yes — and it would have left the launcher's
     * own record disagreeing with what it actually does. Off is the honest
     * default and the safe one. The Firebase SDKs persist their own copy of the
     * flag, so this is the launcher-side record of the user's choice,
     * re-asserted once per start.
     */
    var isTelemetryEnabled: Boolean
        get() = sharedPreferences.getBoolean(KEY_TELEMETRY_ENABLED, false)
        set(value) {
            sharedPreferences.edit()
                .putBoolean(KEY_TELEMETRY_ENABLED, value)
                .apply()
        }

    /**
     * Whether the user has actually answered the Analytics question — by the
     * consent card, or by touching the Settings switch either way.
     *
     * Separate from [isTelemetryEnabled] because "hasn't been asked" and "said
     * no" now store the *same* value — both leave it off — and only this tells
     * them apart. Which matters, because only an answered question takes the
     * consent card and the gear badge down; without it a user who had declined
     * would be asked again on every launch.
     */
    val isTelemetryChoiceAnswered: Boolean
        get() = sharedPreferences.getBoolean(KEY_TELEMETRY_CHOICE_ANSWERED, false)

    /**
     * Records an explicit "yes" — the choice and the fact that it was made —
     * returning whether it reached disk.
     *
     * `commit()`, like its opt-out counterpart, and for a less obvious reason.
     * Losing this write looks like the safe direction — the question reads
     * unanswered, so the launcher withholds collection — but the transition it
     * precedes turns Firebase's *own* persisted flags on, and those survive
     * independently. A dropped consent write would leave the next launch
     * believing nobody had answered while the SDKs auto-started enabled: the
     * exact state the consent gate exists to prevent, reached by way of an
     * optimization.
     */
    @Suppress("ApplySharedPref")
    fun recordTelemetryOptIn(): Boolean {
        val firstAnswer = !isTelemetryChoiceAnswered
        val editor = sharedPreferences.edit()
            .putBoolean(KEY_TELEMETRY_ENABLED, true)
            .putBoolean(KEY_TELEMETRY_CHOICE_ANSWERED, true)
        // A *first* yes still owes the discard. Anything Crashlytics wrote while
        // the question stood was recorded without consent, and saying yes now
        // permits future reports rather than retroactively permitting those —
        // which is what `PRIVACY.md` promises. Owing it here rather than leaving
        // it to the startup transition is what makes the promise hold when the
        // user answers before that transition has run. In the same transaction,
        // so a death between cannot leave consent stored with the debt lost.
        if (firstAnswer) editor.putBoolean(KEY_REPORT_DISCARD_OWED, true)
        return editor.commit()
    }

    /**
     * Whether an opt-out promised to discard Crashlytics' unsent reports and
     * that discard has not yet succeeded.
     *
     * Persisted rather than kept in memory because the promise has to outlive
     * the process. An opt-out followed by an opt-in and then a process death —
     * before the background transition ran — leaves the stored preference
     * reading `true`, so nothing on the next launch would know a discard was
     * ever owed, and the reports captured during the off period become
     * sendable again. That is the one hole `PRIVACY.md`'s promise had left.
     *
     * Written with `commit()` rather than `apply()`: the caller is recording a
     * promise immediately before doing the work that could be interrupted, and
     * an `apply()` that is still in flight when the process dies loses exactly
     * the case this exists for.
     */
    val isReportDiscardOwed: Boolean
        get() = sharedPreferences.getBoolean(KEY_REPORT_DISCARD_OWED, false)

    /**
     * Records or clears that outstanding discard, reporting whether the write
     * actually reached disk.
     *
     * A function rather than a setter because the result is not incidental:
     * `commit()` returns `false` for a write that never landed, and a caller
     * that discards it would treat a promise as durable when it is not.
     */
    /**
     * Records an opt-out and the discard it promises in a single durable write.
     *
     * One transaction rather than two, because the pair is only meaningful
     * together: a process death between "a discard is owed" and "the user said
     * no" leaves the next launch reading *enabled, owed*, which it services by
     * deleting the reports and then resuming collection — keeping the promise
     * about the data while losing the choice that produced it.
     */
    @Suppress("ApplySharedPref")
    fun recordTelemetryOptOut(): Boolean =
        sharedPreferences.edit()
            .putBoolean(KEY_TELEMETRY_ENABLED, false)
            .putBoolean(KEY_REPORT_DISCARD_OWED, true)
            // Saying no is answering the question, so it takes the card and the
            // badge down as surely as saying yes does. In the same transaction
            // as the rest: a death that left this unset would re-ask a user who
            // had already declined.
            .putBoolean(KEY_TELEMETRY_CHOICE_ANSWERED, true)
            .commit()

    @Suppress("ApplySharedPref")
    fun setReportDiscardOwed(owed: Boolean): Boolean =
        sharedPreferences.edit()
            .putBoolean(KEY_REPORT_DISCARD_OWED, owed)
            .commit()

    private companion object {
        const val PREFERENCES_NAME = "dock_settings"
        const val KEY_REPORT_DISCARD_OWED = "telemetry_report_discard_owed"
        const val KEY_TELEMETRY_CHOICE_ANSWERED = "telemetry_choice_answered"
        const val KEY_DOCK_ENABLED = "dock_enabled"
        const val KEY_DOCK_TARGET_ICON_SIZE_DP = "dock_target_icon_size_dp"
        const val KEY_DOCK_ICON_COUNT = "dock_icon_count"
        const val KEY_WORK_DOCK_ENABLED = "work_dock_enabled"
        // Legacy boolean, kept for migration into KEY_APP_LIST_LAYOUT only.
        const val KEY_APP_LIST_ICON_ONLY = "app_list_icon_only"
        const val KEY_APP_LIST_LAYOUT = "app_list_layout"
        const val KEY_DOCK_LAYOUT = "dock_layout"
        const val KEY_DOCK_PLACEMENT = "dock_placement"
        const val KEY_LANDSCAPE_DOCK_POSITION = "landscape_dock_position"
        const val KEY_ICON_THEME = "icon_theme"
        const val KEY_APP_LIST_SORT_ORDER = "app_list_sort_order"
        const val KEY_LETTER_STRIP = "letter_strip"
        const val KEY_GRID_OFFER_ANSWERED = "grid_offer_answered"
        const val KEY_KEYBOARD_AUTO_SHOWN = "keyboard_auto_shown"
        const val KEY_SEARCH_BAR_POSITION = "search_bar_position"
        const val KEY_KEYBOARD_FLOATING = "keyboard_floating"
        const val KEY_SHOW_WALLPAPER = "show_wallpaper"
        const val KEY_SHOW_HOME_WIDGETS = "show_home_widgets"
        const val KEY_KIOSK_MODE = "kiosk_mode"
        const val KEY_KIOSK_LOCK = "kiosk_lock"
        const val KEY_KIOSK_DIM_WHEN_IDLE = "kiosk_dim_when_idle"
        const val KEY_KIOSK_BLANK_AT_NIGHT = "kiosk_blank_at_night"
        const val KEY_KIOSK_BLANK_WHEN_IDLE = "kiosk_blank_when_idle"
        const val KEY_KIOSK_BLANK_START_MINUTES = "kiosk_blank_start_minutes"
        const val KEY_KIOSK_BLANK_END_MINUTES = "kiosk_blank_end_minutes"
        const val KEY_KIOSK_WAKE_ON_LIGHT = "kiosk_wake_on_light"
        const val KEY_KIOSK_LIGHT_WAKE_LUX = "kiosk_light_wake_lux"
        // Legacy wallpaper companions ("show_wallpaper_all_pages",
        // "card_opacity") may remain on disk after upgrade but are no longer
        // read: the wallpaper now always backs every page, at full card
        // opacity, whenever KEY_SHOW_WALLPAPER is on.
        const val KEY_KEYBOARD_RESERVATION_BOTTOM_PX = "keyboard_reservation_bottom_px"
        const val KEY_KEYBOARD_RESERVATION_ORIENTATION = "keyboard_reservation_orientation"
        const val KEY_KEYBOARD_RESERVATION_SCREEN_WIDTH_DP = "keyboard_reservation_screen_width_dp"
        const val KEY_KEYBOARD_RESERVATION_SCREEN_HEIGHT_DP = "keyboard_reservation_screen_height_dp"
        const val KEY_KEYBOARD_RESERVATION_DENSITY_DPI = "keyboard_reservation_density_dpi"
        const val KEY_KEYBOARD_RESERVATION_NAV_BOTTOM_PX = "keyboard_reservation_nav_bottom_px"
        const val KEY_KEYBOARD_RESERVATION_SOURCE = "keyboard_reservation_source"
        const val KEY_AGENDA_ENABLED = "agenda_enabled"
        const val KEY_CONTACT_SEARCH_ENABLED = "contact_search_enabled"
        const val KEY_CALENDAR_SEARCH_ENABLED = "calendar_search_enabled"
        const val KEY_TELLYPORT_ENABLED = "tellyport_enabled"
        const val KEY_TELLYPORT_CARD_DISMISSED = "tellyport_card_dismissed"
        // Legacy "use_default_dialer" may remain on disk after upgrade but is
        // no longer read: a contact's Call action always places the call, and
        // KEY_CALL_METHOD now decides how. Deliberately not migrated — the old
        // key chose between placing the call and handing off to the dialer,
        // which is no longer a choice (the hand-off is only ever a fallback).
        const val KEY_CALL_METHOD = "call_method"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_ICON_SHAPE = "icon_shape"
        const val KEY_BUG_REPORT_CONSENT_SUPPRESSED = "bug_report_consent_suppressed"
        const val KEY_TELEMETRY_ENABLED = "telemetry_enabled"
    }
}

private const val LEGACY_KEY_DOCK_ICON_SIZE_DP = "dock_icon_size_dp"

/**
 * Reads an enum persisted by name, falling back to [default] when the key is
 * absent or holds a name no longer in the enum (a renamed entry written by a
 * newer or older build).
 */
private inline fun <reified T : Enum<T>> SharedPreferences.enumOrDefault(key: String, default: T): T =
    getString(key, null)
        ?.let { name -> runCatching { enumValueOf<T>(name) }.getOrNull() }
        ?: default
