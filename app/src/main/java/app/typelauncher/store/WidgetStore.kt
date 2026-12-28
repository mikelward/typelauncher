package app.typelauncher

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context

internal enum class WidgetMoveDirection { UP, DOWN }

/** Columns in the widget grid; a widget spans 1..this many (the default is all). */
internal const val WIDGET_GRID_COLUMNS = 4

/** Which kind of profile a hosted widget's provider lives in; see [WidgetProviderRecord.profileKind]. */
internal enum class WidgetProfileKind(val token: String) {
    /** The user the launcher runs as. */
    PERSONAL("personal"),

    /** A managed (work) profile, on a device that could tell — see `widgetProfileKind`. */
    WORK("work"),

    /**
     * A non-personal profile recorded before API 35, where no public API
     * tells a managed profile from a clone profile: certainly not the
     * personal user's widget, and probably a work one, but the record can't
     * say. See [conflictsWith] and `resolveRestoreProfile` for what that
     * leaves certain.
     */
    NON_PERSONAL("nonpersonal"),

    /**
     * Some other profile the launcher can see — a private space or clone
     * profile. Such a widget re-binds only where a profile of this kind still
     * carries its serial; which of several it was is never guessed.
     */
    OTHER("other"),
    ;

    /**
     * Whether a widget recorded as this kind is certainly *not* in a profile
     * of [other]'s kind — the judgement the misbound sweep may release a
     * binding on. Only the personal / non-personal line is certain: a
     * [NON_PERSONAL] record can't say which non-personal profile it meant,
     * and the platform's restore mistake — the one this exists to catch — is
     * always a non-personal widget bound to the personal user, never one
     * non-personal profile swapped for another. So personal against anything
     * else conflicts, and nothing else does.
     */
    fun conflictsWith(other: WidgetProfileKind): Boolean = (this == PERSONAL) != (other == PERSONAL)

    companion object {
        fun fromToken(token: String): WidgetProfileKind? = entries.firstOrNull { kind -> kind.token == token }
    }
}

/**
 * The identity of the widget provider behind a hosted widget, remembered at add
 * time so a widget whose binding is lost in a backup restore can be re-bound to
 * the same provider later instead of dropped. [component] and [profileSerial]
 * (the [android.os.UserManager] serial for the widget's user, used because a
 * raw `UserHandle` can't be persisted and rebuilt) together locate the provider
 * for a fresh bind on the device that recorded them; [label] is the human name
 * shown on the restore placeholder.
 *
 * [profileKind] is the half of the identity that survives a device change.
 * User serials are per-device — the work profile a cross-device restore
 * recreates gets whatever serial that device hands out next, and it is created
 * only at the end of setup, after the launcher's data has already landed — so
 * a serial alone can't say which profile the widget belonged to. The kind can:
 * a [WidgetProfileKind.PERSONAL] widget re-binds to the personal user, a
 * [WidgetProfileKind.WORK] widget waits for a managed profile to exist and
 * re-binds into it (see `resolveRestoreProfile`; a
 * [WidgetProfileKind.NON_PERSONAL] one, recorded before the platform could
 * tell work from a clone profile, only when the choice is unambiguous), and a restored binding whose
 * profile disagrees with the kind is recognized as the platform's mistake
 * rather than the user's widget (see `misboundRestoredWidgetIds`) — for
 * every kind, so a [WidgetProfileKind.OTHER] widget (a private space or
 * clone profile) that came back bound to the personal user is caught too.
 * What an OTHER record can't do is name a home: it re-binds only into a
 * profile of that same kind whose serial still matches, never a work
 * profile a reused serial happens to name. It is `null` for a record written
 * before the kind existed, or whose profile couldn't be classified when the
 * widget was added; its only profile evidence is then the serial, and
 * nothing is inferred from it.
 */
internal data class WidgetProviderRecord(
    val component: ComponentName,
    val profileSerial: Long,
    val label: String,
    val profileKind: WidgetProfileKind? = null,
) {
    // "<serial>|<profile kind>|<component>|<label>" — serial is numeric, the
    // kind is one of a few fixed words, and a flattened ComponentName never
    // contains '|', so a limit-4 split recovers the label verbatim even if it
    // (the only free-form field) contains a '|'. A record without a kind
    // keeps the pre-kind "<serial>|<component>|<label>" layout, so re-saving
    // it never invents one.
    fun serialize(): String = when (profileKind) {
        null -> "$profileSerial|${component.flattenToShortString()}|$label"
        else -> "$profileSerial|${profileKind.token}|${component.flattenToShortString()}|$label"
    }

    companion object {
        fun parse(value: String): WidgetProviderRecord? {
            val parts = value.split('|', limit = 4)
            if (parts.size < 3) return null
            val serial = parts[0].toLongOrNull() ?: return null
            // The pre-kind format was "<serial>|<component>|<label>". A
            // component always contains '/', the kind words never do, so the
            // second field tells the two layouts apart; a legacy record's label
            // is everything after the component, '|' included.
            val kind = WidgetProfileKind.fromToken(parts[1])
            if (kind == null) {
                val legacyParts = value.split('|', limit = 3)
                val component = ComponentName.unflattenFromString(legacyParts[1]) ?: return null
                return WidgetProviderRecord(component, serial, legacyParts[2])
            }
            if (parts.size != 4) return null
            val component = ComponentName.unflattenFromString(parts[2]) ?: return null
            return WidgetProviderRecord(component, serial, parts[3], profileKind = kind)
        }
    }
}

internal class WidgetStore(context: Context) {
    private val sharedPreferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private var pages = loadPages()

    // The Home screen's own widget set ("Widgets on home screen"), kept apart
    // from the carousel pages but in this same store so every whole-store
    // pass — orphan reconciliation, backup-restore remapping, heights,
    // provider records — covers it without a second code path.
    private var homeIds = loadHomeIds()

    /** Every tracked widget: the carousel pages' and Home's. */
    val widgetIds: List<Int>
        get() = pages.flatten() + homeIds

    /** The widgets shown in Home's app-list slot, top to bottom. */
    val homeWidgetIds: List<Int>
        get() = homeIds.toList()

    val widgetPages: List<List<Int>>
        get() = pages.map { ids -> ids.toList() }

    val customHeights: Map<Int, Int>
        get() = widgetIds.mapNotNull { id ->
            val h = sharedPreferences.getInt(heightKey(id), -1)
            if (h == -1) null else id to h
        }.toMap()

    /**
     * Column spans (1 until [WIDGET_GRID_COLUMNS]) for widgets narrower than a
     * full row, per widget ID. A widget absent from the map spans the whole
     * row — every widget added before spans existed keeps its full width.
     */
    val customSpans: Map<Int, Int>
        get() = widgetIds.mapNotNull { id ->
            val span = sharedPreferences.getInt(spanKey(id), -1)
            if (span in 1 until WIDGET_GRID_COLUMNS) id to span else null
        }.toMap()

    /** The provider name to show on the restore placeholder, per widget ID. */
    val providerLabels: Map<Int, String>
        get() = widgetIds.mapNotNull { id -> providerRecord(id)?.let { id to it.label } }.toMap()

    fun add(appWidgetId: Int, pageIndex: Int = pages.lastIndex, addToNewPageAfter: Boolean = false) {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID || appWidgetId in widgetIds) {
            return
        }
        val targetPage = pageIndex.coerceIn(0, pages.lastIndex.coerceAtLeast(0))
        pages = if (addToNewPageAfter) {
            val insertionIndex = (targetPage + 1).coerceAtMost(pages.size)
            pages.toMutableList().apply { add(insertionIndex, listOf(appWidgetId)) }
        } else {
            pages.ensureAtLeastOnePage().mapIndexed { index, ids ->
                if (index == targetPage) ids + appWidgetId else ids
            }
        }
        save()
    }

    /** Appends [appWidgetId] to the bottom of Home's widget set. */
    fun addToHome(appWidgetId: Int) {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID || appWidgetId in widgetIds) {
            return
        }
        homeIds = homeIds + appWidgetId
        save()
    }

    fun remove(appWidgetId: Int) {
        if (widgetIds.contains(appWidgetId)) {
            pages = pages
                .map { ids -> ids.filterNot { id -> id == appWidgetId } }
                .filter { ids -> ids.isNotEmpty() }
                .ensureAtLeastOnePage()
            homeIds = homeIds.filterNot { id -> id == appWidgetId }
            sharedPreferences.edit()
                .remove(heightKey(appWidgetId))
                .remove(spanKey(appWidgetId))
                .remove(providerKey(appWidgetId))
                .apply()
            save()
        }
    }

    fun setCustomHeight(appWidgetId: Int, heightDp: Int) {
        sharedPreferences.edit().putInt(heightKey(appWidgetId), heightDp).apply()
    }

    /**
     * Sets how many of the [WIDGET_GRID_COLUMNS] grid columns [appWidgetId]
     * spans, clamped to 1..[WIDGET_GRID_COLUMNS]. A full-row span is stored
     * as "no custom span", so the map only ever names narrow widgets.
     */
    fun setCustomSpan(appWidgetId: Int, span: Int) {
        val clamped = span.coerceIn(1, WIDGET_GRID_COLUMNS)
        sharedPreferences.edit().apply {
            if (clamped == WIDGET_GRID_COLUMNS) remove(spanKey(appWidgetId)) else putInt(spanKey(appWidgetId), clamped)
        }.apply()
    }

    /** Remembers [record] as the provider behind [appWidgetId] for later restore. */
    fun setProvider(appWidgetId: Int, record: WidgetProviderRecord) {
        sharedPreferences.edit().putString(providerKey(appWidgetId), record.serialize()).apply()
    }

    fun providerRecord(appWidgetId: Int): WidgetProviderRecord? =
        sharedPreferences.getString(providerKey(appWidgetId), null)?.let(WidgetProviderRecord::parse)

    /**
     * Refreshes the in-memory page and Home ID lists from [sharedPreferences].
     * Called when [WidgetRestoredReceiver] rewrites the store in place while
     * the launcher process is already running, so a live ViewModel adopts the
     * remapped IDs instead of rendering stale ones or overwriting them on the
     * next mutation.
     */
    fun reload() {
        pages = loadPages()
        homeIds = loadHomeIds()
    }

    /**
     * Rewrites every persisted widget reference from its old, backed-up ID to
     * the new ID the platform reallocated on this device, applying the mapping
     * the restore broadcast supplied (see [restoredWidgetIdMapping]). Called
     * from [WidgetRestoredReceiver] on
     * [android.appwidget.AppWidgetManager.ACTION_APPWIDGET_HOST_RESTORED].
     *
     * Page order and grouping are preserved. A mapped ID takes its new value.
     * An old ID absent from [oldToNew] was not restored by the platform (its
     * provider opted out of backup, or its binding didn't survive). If it has a
     * valid remembered provider ([providerRecord]) it is **kept in place** to
     * render as a re-bindable "restore" placeholder, so the user recovers the
     * widget in its original slot; when its old ID collides with another
     * widget's remapped new ID (common on a fresh device where new IDs also
     * start at 1), it is moved to a non-colliding negative placeholder ID so
     * both widgets survive. If it has no valid record — a legacy widget added
     * before provider capture — it can't be restored, so it is dropped rather
     * than left as a permanent dead card. Custom heights, spans, and provider
     * records follow each surviving widget to its result ID.
     */
    fun applyRestoredIdMapping(oldToNew: Map<Int, Int>) {
        // No early-out on an empty map: an empty *but real* restore (nothing came
        // back) must still run the reconciliation below so an unmapped widget
        // without a provider record is dropped rather than stranded. The receiver
        // filters malformed broadcasts out before calling, so this only runs for
        // a genuine restore.
        val previousIds = widgetIds
        val remappedNewIds = oldToNew.values.toHashSet()
        // Snapshot every old height/span/provider before touching the store, then
        // clear all old keys and write the new ones. Widget IDs are host-local
        // and the old and new ID spaces can overlap (e.g. old 2 -> new 3 while
        // old 3 -> new 4): a single interleaved read/remove/write pass would
        // remove `height_3` for old widget 3 *after* it had just been written
        // as old widget 2's result key, silently dropping old widget 2's value.
        // Two phases — capture, then remove-all-then-write-all in one editor,
        // where a later put on a key wins over an earlier remove — keeps every
        // value with its widget across an overlapping remap.
        val oldHeights = previousIds.associateWith { id -> sharedPreferences.getInt(heightKey(id), -1) }
        val oldSpans = previousIds.associateWith { id -> sharedPreferences.getInt(spanKey(id), -1) }
        val oldProviders = previousIds.associateWith { id -> sharedPreferences.getString(providerKey(id), null) }
        val hasValidProvider = previousIds.associateWith { id ->
            oldProviders[id]?.let(WidgetProviderRecord::parse) != null
        }

        val usedIds = HashSet<Int>(remappedNewIds)
        val resolvedIds = LinkedHashMap<Int, Int?>(previousIds.size)
        for (oldId in previousIds) {
            when {
                oldToNew.containsKey(oldId) -> {
                    val target = oldToNew.getValue(oldId)
                    resolvedIds[oldId] = target
                    usedIds += target
                }
                hasValidProvider[oldId] == true && oldId !in remappedNewIds -> {
                    resolvedIds[oldId] = oldId
                    usedIds += oldId
                }
            }
        }
        var nextPlaceholderId = -1
        for (oldId in previousIds) {
            if (resolvedIds.containsKey(oldId)) continue
            if (hasValidProvider[oldId] == true) {
                while (nextPlaceholderId in usedIds || nextPlaceholderId == AppWidgetManager.INVALID_APPWIDGET_ID) {
                    nextPlaceholderId--
                }
                resolvedIds[oldId] = nextPlaceholderId
                usedIds += nextPlaceholderId
                nextPlaceholderId--
            } else {
                resolvedIds[oldId] = null
            }
        }

        pages = pages
            .map { ids -> ids.mapNotNull { id -> resolvedIds[id] } }
            .filter { ids -> ids.isNotEmpty() }
            .ensureAtLeastOnePage()
        homeIds = homeIds.mapNotNull { id -> resolvedIds[id] }

        val editor = sharedPreferences.edit()
        previousIds.forEach { oldId ->
            editor.remove(heightKey(oldId))
            editor.remove(spanKey(oldId))
            editor.remove(providerKey(oldId))
        }
        for (oldId in previousIds) {
            val target = resolvedIds[oldId] ?: continue
            oldHeights.getValue(oldId).let { height -> if (height != -1) editor.putInt(heightKey(target), height) }
            oldSpans.getValue(oldId).let { span -> if (span != -1) editor.putInt(spanKey(target), span) }
            oldProviders[oldId]?.let { record -> editor.putString(providerKey(target), record) }
        }
        editor.apply()
        save()
    }

    /**
     * Swaps a widget's [oldId] for the freshly-bound [newId] in place, keeping
     * its page and slot and carrying its custom height and provider record
     * across. Used when the user re-binds a restore placeholder: the old ID had
     * no live binding on this device, so only the persisted reference moves.
     * No-op if [oldId] is unknown or [newId] is invalid or already tracked
     * (guarding against a duplicate ID in the store).
     */
    fun replaceId(oldId: Int, newId: Int) {
        if (oldId !in widgetIds || newId == AppWidgetManager.INVALID_APPWIDGET_ID || newId in widgetIds) return
        pages = pages.map { ids -> ids.map { id -> if (id == oldId) newId else id } }
        homeIds = homeIds.map { id -> if (id == oldId) newId else id }
        val height = sharedPreferences.getInt(heightKey(oldId), -1)
        val span = sharedPreferences.getInt(spanKey(oldId), -1)
        val provider = sharedPreferences.getString(providerKey(oldId), null)
        val editor = sharedPreferences.edit()
            .remove(heightKey(oldId))
            .remove(spanKey(oldId))
            .remove(providerKey(oldId))
        if (height != -1) editor.putInt(heightKey(newId), height)
        if (span != -1) editor.putInt(spanKey(newId), span)
        if (provider != null) editor.putString(providerKey(newId), provider)
        editor.apply()
        save()
    }

    /**
     * Moves [appWidgetId] one slot up or down within the page it currently
     * lives on (Home's set counts as its own page). No-op if the widget is
     * unknown or already at the page edge in the requested direction — moving
     * widgets across pages is intentionally out of scope, so a widget at the
     * top of a page cannot leave it via [WidgetMoveDirection.UP].
     */
    fun move(appWidgetId: Int, direction: WidgetMoveDirection) {
        if (appWidgetId in homeIds) {
            homeIds.swappedWithNeighbor(appWidgetId, direction)?.let { reordered ->
                homeIds = reordered
                save()
            }
            return
        }
        val pageIndex = pages.indexOfFirst { ids -> ids.contains(appWidgetId) }
        if (pageIndex == -1) return
        val reorderedPage = pages[pageIndex].swappedWithNeighbor(appWidgetId, direction) ?: return
        pages = pages.toMutableList().apply { this[pageIndex] = reorderedPage }
        save()
    }

    private fun loadLegacyIds(): List<Int> =
        sharedPreferences.getString(KEY_APP_WIDGET_IDS, "").orEmpty()
            .split(APP_WIDGET_ID_SEPARATOR)
            .mapNotNull { value -> value.toIntOrNull() }

    private fun loadPages(): List<List<Int>> {
        val persistedPages = sharedPreferences.getString(KEY_APP_WIDGET_PAGES, null)
            ?.split(APP_WIDGET_PAGE_SEPARATOR)
            ?.map { page ->
                page.split(APP_WIDGET_ID_SEPARATOR)
                    .mapNotNull { value -> value.toIntOrNull() }
            }
            ?.filter { ids -> ids.isNotEmpty() }
        return (persistedPages ?: listOf(loadLegacyIds()))
            .filter { ids -> ids.isNotEmpty() }
            .ensureAtLeastOnePage()
    }

    private fun loadHomeIds(): List<Int> =
        sharedPreferences.getString(KEY_HOME_WIDGET_IDS, "").orEmpty()
            .split(APP_WIDGET_ID_SEPARATOR)
            .mapNotNull { value -> value.toIntOrNull() }
            // A home ID also on a page (never written by this store, but a
            // hand-edited or corrupt file could) stays on its page only, so
            // one ID never backs two host views.
            .filterNot { id -> pages.any { ids -> id in ids } }
            .distinct()

    private fun save() {
        // KEY_APP_WIDGET_IDS is the legacy flat list, read only as the
        // pre-pages migration source; it stays pages-only so a downgrade
        // never surfaces Home's widgets on a widget page.
        val flatIds = pages.flatten()
        sharedPreferences.edit()
            .putString(KEY_HOME_WIDGET_IDS, homeIds.joinToString(APP_WIDGET_ID_SEPARATOR))
            .putString(KEY_APP_WIDGET_IDS, flatIds.joinToString(APP_WIDGET_ID_SEPARATOR))
            .putString(
                KEY_APP_WIDGET_PAGES,
                pages.joinToString(APP_WIDGET_PAGE_SEPARATOR) { ids ->
                    ids.joinToString(APP_WIDGET_ID_SEPARATOR)
                },
            )
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "widgets"
        const val KEY_APP_WIDGET_IDS = "app_widget_ids"
        const val KEY_APP_WIDGET_PAGES = "app_widget_pages"
        const val KEY_HOME_WIDGET_IDS = "home_widget_ids"
        const val APP_WIDGET_ID_SEPARATOR = "\n"
        const val APP_WIDGET_PAGE_SEPARATOR = "\n\n"

        fun heightKey(appWidgetId: Int) = "height_$appWidgetId"

        fun spanKey(appWidgetId: Int) = "span_$appWidgetId"

        fun providerKey(appWidgetId: Int) = "provider_$appWidgetId"
    }
}

private fun List<List<Int>>.ensureAtLeastOnePage(): List<List<Int>> =
    if (isEmpty()) listOf(emptyList()) else this

/** This list with [id] swapped one slot in [direction], or null if it can't move. */
private fun List<Int>.swappedWithNeighbor(id: Int, direction: WidgetMoveDirection): List<Int>? {
    val fromIndex = indexOf(id)
    if (fromIndex == -1) return null
    val toIndex = when (direction) {
        WidgetMoveDirection.UP -> fromIndex - 1
        WidgetMoveDirection.DOWN -> fromIndex + 1
    }
    if (toIndex !in indices) return null
    return toMutableList().apply { this[fromIndex] = set(toIndex, this[fromIndex]) }
}
