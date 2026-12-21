package app.typelauncher

import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WidgetStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun clearPrefs() {
        context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun addCanInsertNewPageAfterTargetPage() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)

        store.add(appWidgetId = 3, pageIndex = 0, addToNewPageAfter = true)

        assertEquals(listOf(listOf(1, 2), listOf(3)), store.widgetPages)
        assertEquals(listOf(1, 2, 3), store.widgetIds)
    }

    @Test
    fun addWithoutNewPageAppendsToTargetPage() {
        val store = WidgetStore(context)
        store.add(1)

        store.add(appWidgetId = 2, pageIndex = 0)

        assertEquals(listOf(listOf(1, 2)), store.widgetPages)
    }

    @Test
    fun pagesPersistAcrossStoreReload() {
        WidgetStore(context).apply {
            add(1)
            add(appWidgetId = 2, pageIndex = 0, addToNewPageAfter = true)
        }

        val reloaded = WidgetStore(context)

        assertEquals(listOf(listOf(1), listOf(2)), reloaded.widgetPages)
    }

    @Test
    fun legacyFlatIdsLoadAsSinglePage() {
        context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
            .edit()
            .putString("app_widget_ids", "7\n8")
            .commit()

        val store = WidgetStore(context)

        assertEquals(listOf(listOf(7, 8)), store.widgetPages)
    }

    @Test
    fun removingLastWidgetFromPageDropsEmptyPage() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(appWidgetId = 2, pageIndex = 0, addToNewPageAfter = true)

        store.remove(2)

        assertEquals(listOf(listOf(1)), store.widgetPages)
    }

    @Test
    fun moveDownSwapsWidgetWithNextOnSamePage() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.add(3)

        store.move(1, WidgetMoveDirection.DOWN)

        assertEquals(listOf(listOf(2, 1, 3)), store.widgetPages)
    }

    @Test
    fun moveUpSwapsWidgetWithPreviousOnSamePage() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.add(3)

        store.move(3, WidgetMoveDirection.UP)

        assertEquals(listOf(listOf(1, 3, 2)), store.widgetPages)
    }

    @Test
    fun moveUpAtTopOfPageIsNoOp() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)

        store.move(1, WidgetMoveDirection.UP)

        assertEquals(listOf(listOf(1, 2)), store.widgetPages)
    }

    @Test
    fun moveDownAtBottomOfPageIsNoOp() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)

        store.move(2, WidgetMoveDirection.DOWN)

        assertEquals(listOf(listOf(1, 2)), store.widgetPages)
    }

    @Test
    fun moveDoesNotCrossPageBoundaries() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(appWidgetId = 2, pageIndex = 0, addToNewPageAfter = true)

        // 1 is the only (and last) widget on page 0; moving it down must not
        // pull it onto page 1.
        store.move(1, WidgetMoveDirection.DOWN)

        assertEquals(listOf(listOf(1), listOf(2)), store.widgetPages)
    }

    @Test
    fun moveOnlyReordersWithinItsOwnPage() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.add(appWidgetId = 3, pageIndex = 0, addToNewPageAfter = true)
        store.add(appWidgetId = 4, pageIndex = 1)

        store.move(4, WidgetMoveDirection.UP)

        assertEquals(listOf(listOf(1, 2), listOf(4, 3)), store.widgetPages)
    }

    @Test
    fun moveUnknownWidgetIsNoOp() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)

        store.move(99, WidgetMoveDirection.UP)

        assertEquals(listOf(listOf(1, 2)), store.widgetPages)
    }

    @Test
    fun movePersistsAcrossStoreReload() {
        WidgetStore(context).apply {
            add(1)
            add(2)
            move(1, WidgetMoveDirection.DOWN)
        }

        val reloaded = WidgetStore(context)

        assertEquals(listOf(listOf(2, 1)), reloaded.widgetPages)
    }

    @Test
    fun applyRestoredIdMappingRewritesPagesPreservingLayout() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.add(appWidgetId = 3, pageIndex = 0, addToNewPageAfter = true)

        store.applyRestoredIdMapping(mapOf(1 to 51, 2 to 52, 3 to 53))

        assertEquals(listOf(listOf(51, 52), listOf(53)), store.widgetPages)
        assertEquals(listOf(listOf(51, 52), listOf(53)), WidgetStore(context).widgetPages)
    }

    @Test
    fun applyRestoredIdMappingKeepsUnmappedWidgetWithProviderRecord() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(appWidgetId = 2, pageIndex = 0, addToNewPageAfter = true)
        // 2 has a remembered provider, so it can become a restore placeholder.
        store.setProvider(2, WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "X"))

        // 2 wasn't in the restore mapping, but it's kept in its slot as a
        // restore placeholder rather than dropped; 1 is remapped.
        store.applyRestoredIdMapping(mapOf(1 to 51))

        assertEquals(listOf(listOf(51), listOf(2)), store.widgetPages)
    }

    @Test
    fun applyRestoredIdMappingDropsUnmappedWidgetWithoutProviderRecord() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(appWidgetId = 2, pageIndex = 0, addToNewPageAfter = true)

        // 2 is a legacy widget with no remembered provider — it can't be
        // restored, so it is dropped rather than left as a permanent dead card.
        store.applyRestoredIdMapping(mapOf(1 to 51))

        assertEquals(listOf(listOf(51)), store.widgetPages)
    }

    @Test
    fun applyRestoredIdMappingDropsUnmappedIdCollidingWithNewId() {
        val store = WidgetStore(context)
        store.add(5)
        store.add(7)

        // old 5 becomes new 7; old 7 is unmapped, has no provider record, and
        // collides with that new id, so the stale duplicate is dropped and the
        // remapped widget owns 7.
        store.applyRestoredIdMapping(mapOf(5 to 7))

        assertEquals(listOf(listOf(7)), store.widgetPages)
    }

    @Test
    fun applyRestoredIdMappingPreservesCollidingUnmappedWidgetWithProviderRecord() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.addToHome(3)
        val calendar = WidgetProviderRecord(ComponentName("p", "p.Calendar"), 10L, "Calendar", WidgetProfileKind.WORK)
        val weather = WidgetProviderRecord(ComponentName("p", "p.Weather"), 0L, "Weather", WidgetProfileKind.PERSONAL)
        val clock = WidgetProviderRecord(ComponentName("p", "p.Clock"), 0L, "Clock", WidgetProfileKind.PERSONAL)
        store.setProvider(1, calendar)
        store.setCustomHeight(1, 240)
        store.setCustomSpan(1, 2)
        store.setProvider(2, weather)
        store.setCustomHeight(2, 180)
        store.setProvider(3, clock)

        // Platform restores 2 -> 1 and 3 -> 2, colliding with unmapped widget 1.
        // Because 1 has a provider record it must survive in its slot under a
        // non-colliding negative placeholder ID rather than be dropped.
        store.applyRestoredIdMapping(mapOf(2 to 1, 3 to 2))

        val reloaded = WidgetStore(context)
        assertEquals(listOf(listOf(-1, 1)), reloaded.widgetPages)
        assertEquals(listOf(2), reloaded.homeWidgetIds)
        assertEquals(calendar, reloaded.providerRecord(-1))
        assertEquals(weather, reloaded.providerRecord(1))
        assertEquals(clock, reloaded.providerRecord(2))
        assertEquals(mapOf(-1 to 240, 1 to 180), reloaded.customHeights)
        assertEquals(mapOf(-1 to 2), reloaded.customSpans)

        // Tapping restore later swaps the synthetic placeholder ID in place.
        reloaded.replaceId(-1, 50)
        assertEquals(listOf(listOf(50, 1)), reloaded.widgetPages)
        assertEquals(calendar, reloaded.providerRecord(50))
        assertEquals(mapOf(50 to 240, 1 to 180), reloaded.customHeights)
        assertEquals(mapOf(50 to 2), reloaded.customSpans)
    }

    @Test
    fun reloadRefreshesPagesAndHomeIdsFromSharedPreferences() {
        val liveStore = WidgetStore(context)
        liveStore.add(10)
        liveStore.addToHome(11)

        // Simulates WidgetRestoredReceiver updating SharedPreferences through
        // its own WidgetStore instance while the ViewModel holds liveStore.
        WidgetStore(context).applyRestoredIdMapping(mapOf(10 to 40, 11 to 41))
        assertEquals(listOf(listOf(10)), liveStore.widgetPages)

        liveStore.reload()

        assertEquals(listOf(listOf(40)), liveStore.widgetPages)
        assertEquals(listOf(41), liveStore.homeWidgetIds)
    }

    @Test
    fun applyRestoredIdMappingMovesCustomHeightsToNewIds() {
        val store = WidgetStore(context)
        store.add(1)
        store.setCustomHeight(1, 240)

        store.applyRestoredIdMapping(mapOf(1 to 51))

        val reloaded = WidgetStore(context)
        assertEquals(mapOf(51 to 240), reloaded.customHeights)
    }

    @Test
    fun applyRestoredIdMappingPreservesHeightsWhenIdSpacesOverlap() {
        val store = WidgetStore(context)
        store.add(2)
        store.add(3)
        store.setCustomHeight(2, 220)
        store.setCustomHeight(3, 330)

        // The restored new IDs overlap the old ones: old 2 -> new 3 while old
        // 3 -> new 4. Each widget must keep its own height across the remap.
        store.applyRestoredIdMapping(mapOf(2 to 3, 3 to 4))

        val reloaded = WidgetStore(context)
        assertEquals(listOf(listOf(3, 4)), reloaded.widgetPages)
        assertEquals(mapOf(3 to 220, 4 to 330), reloaded.customHeights)
    }

    @Test
    fun applyRestoredIdMappingKeepsHeightOfUnmappedWidgetWithProviderRecord() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.setCustomHeight(2, 300)
        store.setProvider(2, WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "X"))

        // 2 is kept in place (it has a provider record), so its height stays.
        store.applyRestoredIdMapping(mapOf(1 to 51))

        assertEquals(mapOf(2 to 300), WidgetStore(context).customHeights)
    }

    @Test
    fun applyRestoredIdMappingWithEmptyMappingReconcilesRatherThanNoOp() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        // 1 has a provider record (kept as placeholder); 2 has none (dropped).
        store.setProvider(1, WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "X"))

        // An empty but real restore (nothing came back) still reconciles: a
        // widget with no way to re-bind is dropped rather than left stranded.
        store.applyRestoredIdMapping(emptyMap())

        assertEquals(listOf(listOf(1)), store.widgetPages)
    }

    @Test
    fun setProviderRoundTripsAndSurfacesLabel() {
        val store = WidgetStore(context)
        store.add(1)
        val record = WidgetProviderRecord(
            component = ComponentName("com.example", "com.example.WeatherWidget"),
            profileSerial = 0L,
            label = "Weather",
        )

        store.setProvider(1, record)

        assertEquals(record, WidgetStore(context).providerRecord(1))
        assertEquals(mapOf(1 to "Weather"), WidgetStore(context).providerLabels)
    }

    @Test
    fun providerRecordSurvivesLabelsContainingTheSeparator() {
        val store = WidgetStore(context)
        store.add(1)
        val record = WidgetProviderRecord(
            component = ComponentName("com.example", "com.example.W"),
            profileSerial = 7L,
            label = "A | B",
        )

        store.setProvider(1, record)

        assertEquals(record, WidgetStore(context).providerRecord(1))
    }

    @Test
    fun removeAlsoDropsProviderRecord() {
        val store = WidgetStore(context)
        store.add(1)
        store.setProvider(1, WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "X"))

        store.remove(1)

        assertEquals(null, WidgetStore(context).providerRecord(1))
    }

    @Test
    fun applyRestoredIdMappingCarriesProviderRecordToNewId() {
        val store = WidgetStore(context)
        store.add(1)
        val record = WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "X")
        store.setProvider(1, record)

        store.applyRestoredIdMapping(mapOf(1 to 51))

        val reloaded = WidgetStore(context)
        assertEquals(record, reloaded.providerRecord(51))
        assertEquals(null, reloaded.providerRecord(1))
    }

    @Test
    fun replaceIdSwapsInPlaceCarryingHeightAndProvider() {
        val store = WidgetStore(context)
        store.add(10)
        store.add(appWidgetId = 20, pageIndex = 0, addToNewPageAfter = true)
        store.setCustomHeight(20, 260)
        val record = WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "Weather")
        store.setProvider(20, record)

        store.replaceId(20, 99)

        val reloaded = WidgetStore(context)
        assertEquals(listOf(listOf(10), listOf(99)), reloaded.widgetPages)
        assertEquals(mapOf(99 to 260), reloaded.customHeights)
        assertEquals(record, reloaded.providerRecord(99))
        assertEquals(null, reloaded.providerRecord(20))
    }

    @Test
    fun replaceIdIsNoOpWhenNewIdAlreadyTracked() {
        val store = WidgetStore(context)
        store.add(10)
        store.add(20)

        store.replaceId(10, 20)

        assertEquals(listOf(listOf(10, 20)), store.widgetPages)
    }

    @Test
    fun replaceIdIsNoOpForUnknownOldId() {
        val store = WidgetStore(context)
        store.add(10)

        store.replaceId(99, 100)

        assertEquals(listOf(listOf(10)), store.widgetPages)
    }

    @Test
    fun providerRecordRoundTripsTheWorkProfileFlag() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        val work = WidgetProviderRecord(
            component = ComponentName("com.example", "com.example.CalendarWidget"),
            profileSerial = 10L,
            label = "Schedule",
            profileKind = WidgetProfileKind.WORK,
        )
        // A personal record with a nonzero serial (a headless-system-user
        // device, or simply an explicit flag) must not be read back as work.
        val personal = WidgetProviderRecord(
            component = ComponentName("com.example", "com.example.CalendarWidget"),
            profileSerial = 10L,
            label = "Schedule",
            profileKind = WidgetProfileKind.PERSONAL,
        )

        val other = WidgetProviderRecord(
            component = ComponentName("com.example", "com.example.CalendarWidget"),
            profileSerial = 12L,
            label = "Schedule",
            profileKind = WidgetProfileKind.OTHER,
        )
        val nonPersonal = WidgetProviderRecord(
            component = ComponentName("com.example", "com.example.CalendarWidget"),
            profileSerial = 13L,
            label = "Schedule",
            profileKind = WidgetProfileKind.NON_PERSONAL,
        )
        store.add(3)
        store.add(4)

        store.setProvider(1, work)
        store.setProvider(2, personal)
        store.setProvider(3, other)
        store.setProvider(4, nonPersonal)

        assertEquals(work, WidgetStore(context).providerRecord(1))
        assertEquals(personal, WidgetStore(context).providerRecord(2))
        assertEquals(other, WidgetStore(context).providerRecord(3))
        assertEquals(nonPersonal, WidgetStore(context).providerRecord(4))
    }

    @Test
    fun providerRecordParsesTheFormatWrittenBeforeTheWorkProfileFlag() {
        // "<serial>|<component>|<label>", as every record persisted before the
        // flag was written — including one whose label carries the separator.
        assertEquals(
            WidgetProviderRecord(ComponentName("p", "p.W"), 0L, "A | B", profileKind = null),
            WidgetProviderRecord.parse("0|p/p.W|A | B"),
        )
        // A legacy record carries no flag: nothing is inferred from its serial,
        // which came from whichever device wrote it.
        val legacy = WidgetProviderRecord.parse("11|p/p.W|work")
        assertEquals(WidgetProviderRecord(ComponentName("p", "p.W"), 11L, "work", profileKind = null), legacy)
        // Re-saving a legacy record keeps the legacy layout rather than
        // inventing a kind.
        assertEquals("11|p/.W|work", legacy!!.serialize())
        assertEquals(null, WidgetProviderRecord.parse("0|work|notacomponent"))
        assertEquals(null, WidgetProviderRecord.parse("x|personal|p/p.W|L"))
    }

    @Test
    fun homeWidgetsAreTrackedApartFromPagesAndPersist() {
        WidgetStore(context).apply {
            add(1)
            addToHome(2)
            addToHome(3)
        }

        val reloaded = WidgetStore(context)

        assertEquals(listOf(listOf(1)), reloaded.widgetPages)
        assertEquals(listOf(2, 3), reloaded.homeWidgetIds)
        // Every whole-store pass (orphan reconciliation, restore) reads
        // widgetIds, so Home's widgets must be in it.
        assertEquals(listOf(1, 2, 3), reloaded.widgetIds)
    }

    @Test
    fun addToHomeIgnoresAnIdAlreadyTracked() {
        val store = WidgetStore(context)
        store.add(1)
        store.addToHome(2)

        store.addToHome(1)
        store.addToHome(2)
        store.add(2)

        assertEquals(listOf(listOf(1)), store.widgetPages)
        assertEquals(listOf(2), store.homeWidgetIds)
    }

    @Test
    fun homeWidgetsNeverLeakIntoTheLegacyFlatList() {
        val store = WidgetStore(context)
        store.add(1)
        store.addToHome(2)

        val legacy = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
            .getString("app_widget_ids", null)

        assertEquals("1", legacy)
    }

    @Test
    fun removeDropsAHomeWidgetAndItsHeight() {
        val store = WidgetStore(context)
        store.addToHome(2)
        store.addToHome(3)
        store.setCustomHeight(2, 120)

        store.remove(2)

        assertEquals(listOf(3), store.homeWidgetIds)
        assertEquals(emptyMap<Int, Int>(), store.customHeights)
    }

    @Test
    fun moveReordersWithinHomeOnly() {
        val store = WidgetStore(context)
        store.add(1)
        store.addToHome(2)
        store.addToHome(3)

        store.move(3, WidgetMoveDirection.UP)
        assertEquals(listOf(3, 2), store.homeWidgetIds)

        // The top Home widget can't move up onto a page.
        store.move(3, WidgetMoveDirection.UP)
        assertEquals(listOf(3, 2), store.homeWidgetIds)
        assertEquals(listOf(listOf(1)), store.widgetPages)
    }

    @Test
    fun restoreMappingRemapsHomeWidgets() {
        val store = WidgetStore(context)
        store.add(1)
        store.addToHome(2)
        store.setCustomHeight(2, 96)

        store.applyRestoredIdMapping(mapOf(1 to 11, 2 to 12))

        assertEquals(listOf(listOf(11)), store.widgetPages)
        assertEquals(listOf(12), store.homeWidgetIds)
        assertEquals(mapOf(12 to 96), store.customHeights)
    }

    @Test
    fun replaceIdKeepsAHomeWidgetsSlot() {
        val store = WidgetStore(context)
        store.addToHome(2)
        store.addToHome(3)

        store.replaceId(2, 20)

        assertEquals(listOf(20, 3), store.homeWidgetIds)
    }

    @Test
    fun aHomeIdAlsoOnAPageLoadsOnThePageOnly() {
        context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
            .edit()
            .putString("app_widget_pages", "1\n2")
            .putString("home_widget_ids", "2\n3")
            .commit()

        val store = WidgetStore(context)

        assertEquals(listOf(listOf(1, 2)), store.widgetPages)
        assertEquals(listOf(3), store.homeWidgetIds)
    }

    @Test
    fun spansPersistAndAFullRowSpanIsNotStored() {
        WidgetStore(context).apply {
            add(1)
            add(2)
            addToHome(3)
            setCustomSpan(1, 2)
            setCustomSpan(2, 4)
            setCustomSpan(3, 0)
        }

        // 4 is a full row (no entry); 0 clamps to a single column.
        assertEquals(mapOf(1 to 2, 3 to 1), WidgetStore(context).customSpans)
    }

    @Test
    fun spansFollowRemoveReplaceAndRestore() {
        val store = WidgetStore(context)
        store.add(1)
        store.add(2)
        store.add(3)
        store.setCustomSpan(1, 2)
        store.setCustomSpan(2, 3)
        store.setCustomSpan(3, 1)

        store.remove(1)
        store.replaceId(2, 20)
        store.applyRestoredIdMapping(mapOf(20 to 21, 3 to 31))

        assertEquals(mapOf(21 to 3, 31 to 1), store.customSpans)
    }
}
