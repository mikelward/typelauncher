package app.typelauncher

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Everything Settings search can find: each setting's title, where it lives,
 * the options it offers, and a few other words people use for it. In page
 * order, which is also how results tie.
 *
 * [isVisible] mirrors the conditions the page itself shows the row under, so a
 * result never leads to a row that isn't there. A row on a sub-page is only
 * found while the row that opens that page shows.
 */
internal enum class SettingsSearchTarget(
    @StringRes val titleRes: Int,
    val section: SettingsSection?,
    val page: SettingsSubPage? = null,
    @StringRes val optionRes: List<Int> = emptyList(),
    @StringRes val keywordsRes: Int? = null,
    val isVisible: (LauncherUiState) -> Boolean = { true },
) {
    DefaultLauncher(
        R.string.settings_default_launcher_button,
        section = null,
        keywordsRes = R.string.settings_search_keywords_default_launcher,
        isVisible = { !it.isDefaultLauncher },
    ),
    AppListStyle(
        R.string.settings_app_list_layout_title,
        SettingsSection.AppList,
        optionRes = listOf(
            R.string.settings_app_list_layout_option_name_beside,
            R.string.settings_app_list_layout_option_name_below,
            R.string.settings_app_list_layout_option_icon_only,
        ),
        keywordsRes = R.string.settings_search_keywords_app_list_style,
    ),
    SortApps(
        R.string.settings_app_list_sort_title,
        SettingsSection.AppList,
        optionRes = listOf(
            R.string.settings_app_list_sort_option_usage,
            R.string.settings_app_list_sort_option_usage_reversed,
            R.string.settings_app_list_sort_option_name,
            R.string.settings_app_list_sort_option_name_reversed,
        ),
        keywordsRes = R.string.settings_search_keywords_sort_apps,
    ),
    LetterStrip(
        R.string.settings_letter_strip_title,
        SettingsSection.AppList,
        keywordsRes = R.string.settings_search_keywords_letter_strip,
    ),
    Folders(
        R.string.settings_folders_title,
        SettingsSection.AppList,
        keywordsRes = R.string.settings_search_keywords_folders,
    ),
    HiddenApps(
        R.string.settings_hidden_apps_dialog_title,
        SettingsSection.AppList,
        keywordsRes = R.string.settings_search_keywords_hidden_apps,
    ),
    GroupIntoFolders(
        R.string.settings_app_folders_title,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_folders,
    ),
    EditFolders(
        R.string.settings_app_folders_edit,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_edit_folders,
        isVisible = { it.isAppFoldersEnabled },
    ),
    RestoreFolders(
        R.string.settings_app_folders_restore,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_restore_folders,
        isVisible = { it.isAppFoldersEnabled && it.hasDeletedAppFolders },
    ),
    AiSort(
        R.string.settings_ai_sort_title,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_ai_sort,
        isVisible = { it.isAppFoldersEnabled && it.isAiSortSupported },
    ),
    AiResort(
        R.string.settings_ai_sort_resort,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_ai_sort,
        isVisible = {
            it.isAppFoldersEnabled && it.isAiSortSupported && it.isAiSortEnabled &&
                it.aiSort.phase != AiSortPhase.Unavailable
        },
    ),
    PlaySortAuto(
        R.string.settings_play_sort_auto_title,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_play_sort,
        isVisible = { it.isAppFoldersEnabled && it.playSort.hasUsed },
    ),
    PlaySortResort(
        R.string.settings_play_sort_resort,
        SettingsSection.AppList,
        page = SettingsSubPage.Folders,
        keywordsRes = R.string.settings_search_keywords_play_sort,
        isVisible = { it.isAppFoldersEnabled && it.playSort.hasUsed },
    ),
    Theme(
        R.string.settings_theme_title,
        SettingsSection.Appearance,
        optionRes = listOf(
            R.string.settings_theme_option_system,
            R.string.settings_theme_option_light,
            R.string.settings_theme_option_dark,
        ),
        keywordsRes = R.string.settings_search_keywords_theme,
    ),
    IconShape(
        R.string.settings_icon_shape_title,
        SettingsSection.Appearance,
        optionRes = listOf(
            R.string.settings_icon_shape_option_system,
            R.string.settings_icon_shape_option_circle,
            R.string.settings_icon_shape_option_squircle,
        ),
        keywordsRes = R.string.settings_search_keywords_icon_shape,
    ),
    IconTheme(
        R.string.settings_icon_theme_title,
        SettingsSection.Appearance,
        optionRes = listOf(
            R.string.settings_icon_theme_option_default,
            R.string.settings_icon_theme_option_monochrome,
        ),
        keywordsRes = R.string.settings_search_keywords_icon_theme,
    ),
    IconsPerRow(
        R.string.settings_icons_per_row_title,
        SettingsSection.Appearance,
        keywordsRes = R.string.settings_search_keywords_icons_per_row,
    ),
    ShowDock(
        R.string.settings_dock_enabled_title,
        SettingsSection.Dock,
        keywordsRes = R.string.settings_search_keywords_show_dock,
    ),
    WorkDock(
        R.string.settings_work_dock_enabled_title,
        SettingsSection.Dock,
        keywordsRes = R.string.settings_search_keywords_work_dock,
        isVisible = { it.isWorkProfileConfigured },
    ),
    DockStyle(
        R.string.settings_dock_layout_title,
        SettingsSection.Dock,
        optionRes = listOf(
            R.string.settings_app_list_layout_option_icon_only,
            R.string.settings_app_list_layout_option_name_below,
        ),
        keywordsRes = R.string.settings_search_keywords_dock_style,
    ),
    DockPosition(
        R.string.settings_dock_placement_title,
        SettingsSection.Dock,
        optionRes = listOf(
            R.string.settings_dock_placement_option_bottom,
            R.string.settings_dock_placement_option_top,
        ),
        keywordsRes = R.string.settings_search_keywords_dock_position,
    ),
    LandscapeDock(
        R.string.settings_landscape_dock_position_title,
        SettingsSection.Dock,
        optionRes = listOf(
            R.string.settings_landscape_dock_position_option_bottom,
            R.string.settings_landscape_dock_position_option_right,
            R.string.settings_landscape_dock_position_option_both_sides,
        ),
        keywordsRes = R.string.settings_search_keywords_landscape_dock,
    ),
    SearchBar(
        R.string.settings_search_bar_position_title,
        SettingsSection.Search,
        optionRes = listOf(
            R.string.settings_search_bar_position_option_top,
            R.string.settings_search_bar_position_option_bottom,
        ),
        keywordsRes = R.string.settings_search_keywords_search_bar,
    ),
    KeyboardAutoShow(
        R.string.settings_keyboard_auto_show_title,
        SettingsSection.Search,
        keywordsRes = R.string.settings_search_keywords_keyboard,
    ),
    SearchContacts(
        R.string.settings_search_contacts_title,
        SettingsSection.Search,
        keywordsRes = R.string.settings_search_keywords_contacts,
    ),
    CallUsing(
        R.string.settings_call_using_title,
        SettingsSection.Search,
        optionRes = listOf(
            R.string.settings_call_using_option_phone_app,
            R.string.settings_call_using_option_ask,
        ),
        keywordsRes = R.string.settings_search_keywords_call_using,
        isVisible = { it.isContactSearchEnabled },
    ),
    SearchCalendar(
        R.string.settings_search_calendar_title,
        SettingsSection.Search,
        keywordsRes = R.string.settings_search_keywords_calendar,
    ),
    ShowWallpaper(
        R.string.settings_show_wallpaper_title,
        SettingsSection.HomeScreen,
        keywordsRes = R.string.settings_search_keywords_wallpaper,
    ),
    Wallpaper(
        R.string.settings_wallpaper_title,
        SettingsSection.HomeScreen,
        keywordsRes = R.string.settings_search_keywords_wallpaper,
    ),
    HomeWidgets(
        R.string.settings_home_widgets_title,
        SettingsSection.HomeScreen,
    ),
    EditHomeWidgets(
        R.string.settings_home_widgets_edit_title,
        SettingsSection.HomeScreen,
        keywordsRes = R.string.settings_search_keywords_edit_widgets,
        isVisible = { it.isHomeWidgetsShown },
    ),
    Kiosk(
        R.string.settings_kiosk_mode_title,
        SettingsSection.HomeScreen,
        keywordsRes = R.string.settings_search_keywords_kiosk,
    ),
    ShowAgenda(
        R.string.settings_show_agenda_title,
        SettingsSection.HomeScreen,
        keywordsRes = R.string.settings_search_keywords_agenda,
    ),
    KioskMode(
        R.string.settings_kiosk_mode_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk,
        isVisible = { it.isHomeWidgetsShown },
    ),
    KioskLock(
        R.string.settings_kiosk_lock_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk_lock,
        isVisible = { it.isHomeWidgetsShown && it.isKioskMode },
    ),
    KioskWakeOnCamera(
        R.string.settings_kiosk_dim_when_idle_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk_camera,
        isVisible = { it.isHomeWidgetsShown && it.isKioskMode },
    ),
    KioskWakeOnLight(
        R.string.settings_kiosk_wake_on_light_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk_light,
        isVisible = { it.isHomeWidgetsShown && it.isKioskMode },
    ),
    KioskLightLevel(
        R.string.settings_kiosk_light_level_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk_light,
        isVisible = { it.isHomeWidgetsShown && it.isKioskMode && it.isKioskWakeOnLight },
    ),
    KioskBlankWhenIdle(
        R.string.settings_kiosk_blank_when_idle_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk_blank,
        isVisible = { it.isHomeWidgetsShown && it.isKioskMode },
    ),
    KioskBlankAtNight(
        R.string.settings_kiosk_blank_at_night_title,
        SettingsSection.HomeScreen,
        page = SettingsSubPage.Kiosk,
        keywordsRes = R.string.settings_search_keywords_kiosk_blank_at_night,
        isVisible = { it.isHomeWidgetsShown && it.isKioskMode },
    ),
    Analytics(
        R.string.settings_analytics_title,
        SettingsSection.Privacy,
        keywordsRes = R.string.settings_search_keywords_analytics,
    ),
    OpenWithTellyport(
        R.string.settings_tellyport_title,
        SettingsSection.Privacy,
        keywordsRes = R.string.settings_search_keywords_tellyport,
        isVisible = { it.isTellyportInstalled },
    ),
    // The overflow menu's items: a result does what the item does.
    About(
        R.string.settings_about_action,
        section = null,
        keywordsRes = R.string.settings_search_keywords_about,
    ),
    AppInfo(
        R.string.settings_app_info_action,
        section = null,
        keywordsRes = R.string.settings_search_keywords_app_info,
    ),
    ReportBug(
        R.string.settings_report_bug_action,
        section = null,
        keywordsRes = R.string.settings_search_keywords_report_bug,
    ),
    ;

    val isMenuItem: Boolean get() = this == About || this == AppInfo || this == ReportBug
    val rowTag: String get() = "$SETTINGS_SEARCH_RESULT_TAG:$name"
}

/** One target with its text resolved, ready to match against. */
internal class SettingsSearchEntry(
    val target: SettingsSearchTarget,
    val title: String,
    // Where the setting lives, shown under its title: "Dock", "App list › Folders".
    val location: String,
    val options: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
)

/** What besides the title a result matched, shown after its location. */
internal data class SettingsSearchAlso(val isOption: Boolean, val text: String, val highlight: List<Int>)

internal data class SettingsSearchResult(
    val target: SettingsSearchTarget,
    val title: String,
    val location: String,
    val titleHighlight: List<Int>,
    val also: SettingsSearchAlso?,
)

/**
 * Titles each word, keeping the length, so the launcher matcher sees every word
 * start as an anchor: "Show dock" matches "dock" at a word start, as it would in
 * an app called "Show Dock", rather than only as a substring.
 */
internal fun settingsSearchKey(text: String): String = buildString(text.length) {
    text.forEachIndexed { index, char ->
        val wordStart = index == 0 || (!text[index - 1].isLetterOrDigit() && text[index - 1] != '\'')
        append(if (wordStart) char.uppercaseChar() else char)
    }
}

/**
 * The entries [query] finds, best first: a title that starts with it, a title
 * word that starts with it, the title anywhere, an option or other word that
 * starts with it, a loose (fuzzy) title match, then the location. Ties keep
 * page order.
 *
 * Options and other words count only from a word start: anywhere in them,
 * "round" would find "Show wallpaper" by way of "background".
 */
internal fun searchSettings(entries: List<SettingsSearchEntry>, query: String): List<SettingsSearchResult> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    val ranked = entries.mapIndexedNotNull { index, entry ->
        rankSettingsEntry(entry, q)?.let { (band, result) -> Triple(band, index, result) }
    }
    return ranked.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
}

private fun rankSettingsEntry(entry: SettingsSearchEntry, q: String): Pair<Int, SettingsSearchResult>? {
    fun result(highlight: List<Int> = emptyList(), also: SettingsSearchAlso? = null) =
        SettingsSearchResult(entry.target, entry.title, entry.location, highlight, also)

    val titleKey = settingsSearchKey(entry.title)
    val titleTier = titleKey.launcherMatchTier(q, digitSpellings = emptySet())
    val titleHighlight = { launcherMatchHighlightIndices(titleKey, q) }
    when (titleTier) {
        LauncherMatchTier.Prefix -> return 0 to result(titleHighlight())
        LauncherMatchTier.Anchored -> return 1 to result(titleHighlight())
        LauncherMatchTier.Substring -> return 2 to result(titleHighlight())
        else -> Unit
    }
    entry.options.firstNotNullOfOrNull { wordStartMatch(it, q, isOption = true) }?.let { return 3 to result(also = it) }
    entry.keywords.firstNotNullOfOrNull { wordStartMatch(it, q, isOption = false) }?.let { return 4 to result(also = it) }
    if (titleTier == LauncherMatchTier.Fuzzy) return 5 to result(titleHighlight())
    if (wordStartMatch(entry.location, q, isOption = false) != null) return 6 to result()
    return null
}

private fun wordStartMatch(text: String, q: String, isOption: Boolean): SettingsSearchAlso? {
    val key = settingsSearchKey(text)
    return when (key.launcherMatchTier(q, digitSpellings = emptySet())) {
        LauncherMatchTier.Prefix, LauncherMatchTier.Anchored ->
            SettingsSearchAlso(isOption, text, launcherMatchHighlightIndices(key, q))
        else -> null
    }
}

/**
 * The row a search result asked for: the page scrolls it to the top and
 * flashes it. Bumping [generation] repeats that for the same row.
 */
@Stable
internal class SettingsSearchFocus {
    var target: SettingsSearchTarget? by mutableStateOf(null)
        private set
    var generation: Int by mutableIntStateOf(0)
        private set

    /** The scrolling page on screen, which a focused row scrolls to its top. */
    internal var container: SettingsSearchScrollContainer? = null

    /**
     * How far the page must be able to scroll, so a row near the bottom (or on
     * a page shorter than the screen) can still reach the top: the page grows
     * blank space at its end to get there, against the screen's height as it
     * is now, so the keyboard closing doesn't leave it short. Kept until the
     * page leaves, so the page never jumps back while the user is looking at it.
     */
    var reachPx: Int by mutableIntStateOf(0)

    /** A setting whose dropdown a result asked to open, once it is at the top. */
    var opening: SettingsSearchTarget? by mutableStateOf(null)

    fun focus(target: SettingsSearchTarget) {
        this.target = target
        generation++
    }

    fun clear(target: SettingsSearchTarget) {
        if (this.target == target) this.target = null
    }
}

internal class SettingsSearchScrollContainer(val scrollState: ScrollState) {
    var coordinates: LayoutCoordinates? = null
}

internal val LocalSettingsSearchFocus = staticCompositionLocalOf<SettingsSearchFocus?> { null }

// A row a result opened flashes twice, 600 ms in all, each flash up in the
// first 40% of its time and fading over the rest: the same as StopDash's
// National Rail key row (maintainer, 2026-10-16: three over 1.8 s was much
// too long, three in 600 ms too aggressive).
private const val SETTINGS_SEARCH_FLASHES = 2
private const val SETTINGS_SEARCH_FLASH_MS = 600
private const val SETTINGS_SEARCH_FLASH_UP = 0.4f

/** A flashing row's highlight at [progress] (0 to 1) through its flashes: none before or after. */
internal fun settingsSearchFlashAlpha(progress: Float): Float {
    if (progress <= 0f || progress >= 1f) return 0f
    val phase = (progress * SETTINGS_SEARCH_FLASHES) % 1f
    return if (phase < SETTINGS_SEARCH_FLASH_UP) {
        phase / SETTINGS_SEARCH_FLASH_UP
    } else {
        (1f - phase) / (1f - SETTINGS_SEARCH_FLASH_UP)
    }
}

/** Room left above a row a result scrolled to the top, so it isn't flush. */
private const val SETTINGS_SEARCH_TOP_MARGIN_DP = 8

/**
 * Scrolls a Settings page vertically, in place of `verticalScroll`, so a search
 * result's row on it can scroll to the top: the page grows blank space at its
 * end when the row is too near the bottom to get there.
 */
internal fun Modifier.settingsSearchVerticalScroll(scrollState: ScrollState): Modifier = composed {
    val focus = LocalSettingsSearchFocus.current ?: return@composed Modifier.verticalScroll(scrollState)
    val container = remember(scrollState) { SettingsSearchScrollContainer(scrollState) }
    // Only the page on top owns the end space. A page composed beneath it, for
    // the slide or under a back swipe the user may still cancel, leaves it
    // alone, so the page on top keeps its place (Codex on PR #941).
    val onTop = LocalPageOnTop.current
    DisposableEffect(focus, container, onTop) {
        if (!onTop) return@DisposableEffect onDispose { }
        // A page arriving on top starts with no end space of its own.
        focus.container = container
        focus.reachPx = 0
        onDispose {
            // The page is going (to the results, another page, or beneath
            // one): its end space goes with it, unless another page has
            // already taken over.
            if (focus.container === container) {
                focus.container = null
                focus.reachPx = 0
            }
        }
    }
    // The page's height on screen, taken before it scrolls; the content below
    // grows to that plus how far it must scroll, in the same layout pass.
    val viewport = remember { IntArray(1) }
    Modifier
        .layout { measurable, constraints ->
            viewport[0] = if (constraints.hasBoundedHeight) constraints.maxHeight else 0
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
        .verticalScroll(scrollState)
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val reach = if (focus.container === container) focus.reachPx else 0
            val height = settingsSearchPageHeight(placeable.height, reach, viewport[0])
            layout(placeable.width, height) { placeable.place(0, 0) }
        }
        .onPlaced { container.coordinates = it }
}

/**
 * Marks the row a [SettingsSearchTarget] stands for, so a search result can
 * scroll it to the top of the page and flash it. Outside Settings (no
 * [LocalSettingsSearchFocus]) it does nothing.
 */
internal fun Modifier.settingsSearchTarget(target: SettingsSearchTarget): Modifier = composed {
    val focus = LocalSettingsSearchFocus.current ?: return@composed Modifier
    val flash = remember { Animatable(0f) }
    val bringIntoView = remember { BringIntoViewRequester() }
    val rowCoordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val color = MaterialTheme.colorScheme.primaryContainer
    val topMarginPx = with(LocalDensity.current) { SETTINGS_SEARCH_TOP_MARGIN_DP.dp.roundToPx() }
    val isFocused = focus.target == target
    LaunchedEffect(isFocused, focus.generation) {
        if (!isFocused) return@LaunchedEffect
        // A row on a page that just opened, or on the page coming back from the
        // results, isn't placed until the next frame.
        withFrameNanos { }
        // The default-launcher button isn't on the scrolling page but in the
        // pinned stack above the search field, which scrolls on its own when
        // it outgrows its share of the screen: there it only needs showing.
        if (target == SettingsSearchTarget.DefaultLauncher) {
            bringIntoView.bringIntoView()
        } else {
            scrollRowToTop(focus, rowCoordinates[0], topMarginPx)
        }
        // A setting with options opens its menu, so the result goes straight to
        // picking one.
        if (target.optionRes.isNotEmpty()) focus.opening = target
        flash.snapTo(0f)
        flash.animateTo(1f, tween(durationMillis = SETTINGS_SEARCH_FLASH_MS, easing = LinearEasing))
        flash.snapTo(0f)
        focus.clear(target)
    }
    Modifier
        .bringIntoViewRequester(bringIntoView)
        .onPlaced { rowCoordinates[0] = it }
        .drawBehind {
            val alpha = settingsSearchFlashAlpha(flash.value)
            if (alpha > 0f) {
                drawRoundRect(color.copy(alpha = alpha), cornerRadius = CornerRadius(8.dp.toPx()))
            }
        }
}

private suspend fun scrollRowToTop(focus: SettingsSearchFocus, row: LayoutCoordinates?, topMarginPx: Int) {
    val container = focus.container ?: return
    val content = container.coordinates ?: return
    if (row == null || !row.isAttached || !content.isAttached) return
    val rowTop = content.localPositionOf(row, Offset.Zero).y.roundToInt()
    val target = settingsSearchScrollTarget(rowTop, topMarginPx)
    val reach = maxOf(focus.reachPx, target)
    if (reach != focus.reachPx) {
        focus.reachPx = reach
        // Let the page grow before scrolling into the new space.
        withFrameNanos { }
    }
    container.scrollState.animateScrollTo(target)
}

/**
 * Calls [open] when a search result for [target] has scrolled it to the top,
 * for a dropdown to open its menu.
 */
@Composable
internal fun OpenWhenSearchedFor(target: SettingsSearchTarget, open: () -> Unit) {
    val focus = LocalSettingsSearchFocus.current ?: return
    val opening = focus.opening
    LaunchedEffect(opening) {
        if (opening == target) {
            focus.opening = null
            open()
        }
    }
}

/** Where the page scrolls to put a row, [rowTop] down its content, at the top. */
internal fun settingsSearchScrollTarget(rowTop: Int, topMarginPx: Int): Int = (rowTop - topMarginPx).coerceAtLeast(0)

/**
 * How tall a page whose content is [contentHeight] lays out, so it can scroll
 * [reach] on a screen [viewportHeight] tall: the content, or that plus blank
 * space when it falls short (a page shorter than the screen included).
 */
internal fun settingsSearchPageHeight(contentHeight: Int, reach: Int, viewportHeight: Int): Int =
    if (reach <= 0) contentHeight else maxOf(contentHeight, reach + viewportHeight)

/**
 * The results of a Settings search, in one flat list: each setting's title with
 * the typed letters in bold, where it lives, what else matched, and what it is
 * set to now.
 */
@Composable
internal fun SettingsSearchResults(
    query: String,
    results: List<SettingsSearchResult>,
    valueOf: @Composable (SettingsSearchTarget) -> String?,
    onResultClick: (SettingsSearchTarget) -> Unit,
    noMatchColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp)
            .testTag(SETTINGS_SEARCH_RESULTS_TAG),
    ) {
        if (results.isEmpty()) {
            Text(
                stringResource(R.string.settings_search_no_match, query.trim()),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 48.dp)
                    .testTag(SETTINGS_SEARCH_NO_MATCH_TAG),
                style = MaterialTheme.typography.titleMedium,
                color = noMatchColor,
                textAlign = TextAlign.Center,
            )
            return@Column
        }
        SectionCard(contentPadding = PaddingValues(vertical = 8.dp)) {
            val highlight = SpanStyle(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            val optionTemplate = stringResource(R.string.settings_search_also_option)
            val keywordTemplate = stringResource(R.string.settings_search_also_keyword)
            for (result in results) {
                val value = valueOf(result.target)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable { onResultClick(result.target) }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag(result.target.rowTag),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            highlighted(result.title, result.titleHighlight, highlight),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            buildAnnotatedString {
                                append(result.location)
                                val also = result.also
                                if (also != null) {
                                    append(" · ")
                                    val template = if (also.isOption) optionTemplate else keywordTemplate
                                    val at = template.indexOf(SETTINGS_SEARCH_TEMPLATE_ARG)
                                    if (at < 0) {
                                        append(highlighted(also.text, also.highlight, highlight))
                                    } else {
                                        append(template.substring(0, at))
                                        append(highlighted(also.text, also.highlight, highlight))
                                        append(template.substring(at + SETTINGS_SEARCH_TEMPLATE_ARG.length))
                                    }
                                }
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (value != null) {
                        Text(
                            value,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private const val SETTINGS_SEARCH_TEMPLATE_ARG = "%1\$s"

private fun highlighted(text: String, indices: List<Int>, style: SpanStyle): AnnotatedString =
    buildAnnotatedString {
        append(text)
        for (range in indices.toContiguousRanges(text.length)) addStyle(style, range.first, range.last + 1)
    }
