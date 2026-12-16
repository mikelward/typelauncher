package app.typelauncher

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The groups Settings is split into, in page order. Each is a titled card on the
 * one scrolling page, and a chip in the quick-nav row that jumps to it.
 */
internal enum class SettingsSection(@StringRes val titleRes: Int) {
    AppList(R.string.settings_section_app_list),
    // Between the two it sizes: "Icons per row" sets the app list's icons and
    // the dock's.
    Appearance(R.string.settings_section_appearance),
    Dock(R.string.settings_section_dock),
    Search(R.string.settings_section_search),
    HomeScreen(R.string.settings_section_home_screen),
    Privacy(R.string.settings_section_privacy),
    ;

    val headerTag: String get() = "$SETTINGS_SECTION_TAG:$name"
    val chipTag: String get() = "$SETTINGS_QUICK_NAV_CHIP_TAG:$name"
}

/**
 * The pages Settings opens in place of itself, for groups of settings that only
 * matter to people who turned the feature on.
 */
internal enum class SettingsSubPage { Folders, Kiosk }

/**
 * The section that the page is scrolled to: the last one whose header is at or
 * above the top of the viewport, plus a little slack so a jump that lands a
 * header exactly at the top selects it. Before the first header is reached
 * (banners and the default-launcher button sit above it), the first section.
 *
 * Short sections at the end can't scroll their headers up to the top before the
 * page runs out, and the last one that can may reach it only just before the
 * bottom. So when any can't, those sections and the last one that can share the
 * rest of the scroll evenly: each gets a real turn, never later than its header
 * reaching the top, and the last is selected at the bottom (maintainer,
 * 2026-12-16).
 */
internal fun currentSettingsSection(
    headerOffsets: Map<SettingsSection, Int>,
    scrollPosition: Int,
    slackPx: Int,
    maxScroll: Int,
): SettingsSection {
    val present = SettingsSection.entries.filter { it in headerOffsets }
    val reachAt = present.associateWith { headerOffsets.getValue(it) - slackPx }.toMutableMap()
    if (maxScroll > 0) {
        val firstUnreachable = present.indexOfFirst { reachAt.getValue(it) > maxScroll }
        if (firstUnreachable >= 0) {
            // The last reachable section joins the share; the one before it
            // keeps its own start as the share's.
            val shareStart = (firstUnreachable - 1).coerceAtLeast(0)
            val sharing = present.subList(shareStart, present.size)
            val base = present.getOrNull(shareStart - 1)?.let { reachAt.getValue(it).coerceAtLeast(0) } ?: 0
            sharing.forEachIndexed { i, section ->
                val shared = base + (maxScroll - base) * (i + 1) / sharing.size
                reachAt[section] = minOf(reachAt.getValue(section), shared)
            }
        }
    }
    return present.lastOrNull { reachAt.getValue(it) <= scrollPosition } ?: SettingsSection.entries.first()
}

/**
 * The quick-nav row under the Settings title: one chip per section, the current
 * one selected. It scrolls sideways when the chips don't fit, and fades out at
 * whichever edge has more chips past it, so the cut-off chip reads as "more
 * this way" rather than a clipped label. The fade is a mask on the chips
 * themselves rather than a band painted in the page color, because with "Show
 * wallpaper" on the page behind them is the wallpaper.
 */
@Composable
internal fun SettingsQuickNav(
    selected: SettingsSection,
    onSectionClick: (SettingsSection) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    // Right to left, the row starts at the right, so "more before" is off the
    // right edge and "more after" off the left.
    val layoutDirection = LocalLayoutDirection.current
    val fades by remember(layoutDirection) {
        derivedStateOf {
            settingsQuickNavFades(listState.canScrollBackward, listState.canScrollForward, layoutDirection)
        }
    }
    // Keep the selected chip on screen as the page scrolls past sections whose
    // chips are off the end of the row.
    LaunchedEffect(selected) {
        val index = selected.ordinal
        val visible = listState.layoutInfo.visibleItemsInfo
        val fullyVisible = visible.any { item ->
            item.index == index &&
                item.offset >= listState.layoutInfo.viewportStartOffset &&
                item.offset + item.size <= listState.layoutInfo.viewportEndOffset
        }
        if (!fullyVisible) listState.animateScrollToItem(index)
    }
    LazyRow(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .testTag(SETTINGS_QUICK_NAV_TAG)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val fadeWidth = SETTINGS_QUICK_NAV_FADE_DP.dp.toPx()
                if (fades.right) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Black, Color.Transparent),
                            startX = size.width - fadeWidth,
                            endX = size.width,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
                if (fades.left) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, Color.Black),
                            startX = 0f,
                            endX = fadeWidth,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                }
            },
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(SettingsSection.entries) { _, section ->
            FilterChip(
                selected = section == selected,
                onClick = { onSectionClick(section) },
                label = { Text(stringResource(section.titleRes)) },
                // Opaque, unselected too: over the wallpaper a transparent chip
                // would leave its label on whatever the wallpaper is.
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                modifier = Modifier.testTag(section.chipTag),
            )
        }
    }
}

/**
 * A section's title above its card. It sits on the page rather than in the
 * card, so it takes the page's bare-text color, which follows the wallpaper
 * while "Show wallpaper" is on.
 */
@Composable
internal fun SettingsSectionHeader(
    section: SettingsSection,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Text(
        text = stringResource(section.titleRes),
        style = MaterialTheme.typography.titleSmall,
        color = color,
        modifier = modifier
            .padding(start = 4.dp, top = 8.dp)
            .semantics { heading() }
            .testTag(section.headerTag),
    )
}

/**
 * A row that opens another page: its title, what it is set to now, and a
 * chevron. The whole row is the tap target.
 */
@Composable
internal fun SettingsNavRow(
    title: String,
    summary: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else SETTINGS_DISABLED_ROW_ALPHA),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (summary != null) {
                Text(
                    summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            LauncherIcons.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * A page Settings opens in place of itself, with the same header shape as
 * Settings and Licenses: the title on the left, the way back on the right.
 * System Back returns to Settings too: this handler sits below
 * TypeLauncherApp's settings-wide one, so it wins while the page is up.
 */
@Composable
internal fun SettingsSubPageScaffold(
    title: String,
    innerPadding: PaddingValues,
    background: Color,
    titleColor: Color,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(enabled = true, onBack = onBack)
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(background)
            .padding(innerPadding),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.headlineSmall,
                color = titleColor,
            )
            Button(
                onClick = onBack,
                modifier = Modifier.testTag(SETTINGS_SUBPAGE_BACK_BUTTON_TAG),
            ) {
                Text(stringResource(R.string.settings_licenses_back_button))
            }
        }
        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .settingsSearchVerticalScroll(scrollState)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            content()
        }
    }
}

/** Material's disabled-content opacity, for a row that can't be used yet. */
private const val SETTINGS_DISABLED_ROW_ALPHA = 0.38f

/** How far into the quick-nav row its edge fade reaches. */
internal const val SETTINGS_QUICK_NAV_FADE_DP = 48

/** Which physical edges of the quick-nav row fade, given where more chips are. */
internal data class SettingsQuickNavFades(val left: Boolean, val right: Boolean)

internal fun settingsQuickNavFades(
    canScrollBackward: Boolean,
    canScrollForward: Boolean,
    layoutDirection: LayoutDirection,
): SettingsQuickNavFades = when (layoutDirection) {
    LayoutDirection.Ltr -> SettingsQuickNavFades(left = canScrollBackward, right = canScrollForward)
    LayoutDirection.Rtl -> SettingsQuickNavFades(left = canScrollForward, right = canScrollBackward)
}
