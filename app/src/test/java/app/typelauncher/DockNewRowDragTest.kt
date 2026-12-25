package app.typelauncher

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.os.Looper
import android.os.Process
import android.view.ViewConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Covers dragging to create a new dock row via the top/bottom edge drop bars:
 * pure edge hit-testing, [DockedAppStore.insertRowAbove], ViewModel top/bottom
 * row moves (including unseen rows), and end-to-end Compose interactions across
 * Bottom and Top dock placements, app-list drops onto a full dock, zero
 * mid-drag height shift, cancel safety, and undock precedence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class DockNewRowDragTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @After
    fun clearPrefs() {
        listOf("docked_apps", "work_docked_apps", "dock_settings", "hidden_apps").forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun fakeApp(name: String, isWorkApp: Boolean = false): InstalledApp =
        InstalledApp(
            name = name,
            packageName = "app.typelauncher.fake.$name",
            launchIntent = Intent(),
            user = Process.myUserHandle(),
            isWorkApp = isWorkApp,
            launchWithLauncherApps = false,
        )

    private fun seedApp(name: String, pkg: String) {
        val shadowPm = shadowOf(context.packageManager)
        val packageInfo = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = name
            }
        }
        shadowPm.installPackage(packageInfo)
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                this.name = "$pkg.MainActivity"
                applicationInfo = packageInfo.applicationInfo
                nonLocalizedLabel = name
            }
        }
        val intent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        shadowPm.addResolveInfoForIntent(intent, resolveInfo)
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    // --- Pure edge hit-testing ---

    private val sampleBounds = Rect(left = 0f, top = 500f, right = 400f, bottom = 640f)
    private val sampleSlots = mapOf(
        DockPosition(0, 0) to Offset(50f, 570f),
        DockPosition(0, 1) to Offset(150f, 570f),
        DockPosition(0, 2) to Offset(250f, 570f),
        DockPosition(0, 3) to Offset(350f, 570f),
    )

    @Test
    fun resolveDockNewRowEdge_hitsTopAndBottomRimsWithNearestColumn() {
        assertEquals(
            DockNewRowTarget(DockNewRowEdge.Top, column = 2),
            resolveDockNewRowEdge(
                point = Offset(245f, 512f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
            ),
        )
        assertEquals(
            DockNewRowTarget(DockNewRowEdge.Bottom, column = 3),
            resolveDockNewRowEdge(
                point = Offset(360f, 628f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
            ),
        )
        // Row center stays clear of both edge strips.
        assertNull(
            resolveDockNewRowEdge(
                point = Offset(150f, 570f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
            ),
        )
    }

    @Test
    fun resolveDockNewRowEdge_outerSlopRespectsAppListAndSiblingDockBounds() {
        val appListAbove = Rect(left = 0f, top = 100f, right = 400f, bottom = 492f)
        val workDockBelow = Rect(left = 0f, top = 650f, right = 400f, bottom = 790f)

        // Overshoot below the card in the upper half of the 10 px gap above the
        // work dock hits Bottom; the lower half belongs to the work dock instead.
        assertEquals(
            DockNewRowTarget(DockNewRowEdge.Bottom, column = 1),
            resolveDockNewRowEdge(
                point = Offset(150f, 644f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
                outerSlopPx = 20f,
                appListBounds = appListAbove,
                siblingDockBounds = workDockBelow,
            ),
        )
        assertNull(
            resolveDockNewRowEdge(
                point = Offset(150f, 648f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
                outerSlopPx = 20f,
                appListBounds = appListAbove,
                siblingDockBounds = workDockBelow,
            ),
        )
        // Entering the app list cancels the top edge zone so undock wins.
        assertNull(
            resolveDockNewRowEdge(
                point = Offset(150f, 488f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
                outerSlopPx = 20f,
                appListBounds = appListAbove,
                siblingDockBounds = workDockBelow,
            ),
        )
        // Entering the sibling work dock cancels the personal dock's bottom slop.
        assertNull(
            resolveDockNewRowEdge(
                point = Offset(150f, 655f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
                outerSlopPx = 20f,
                appListBounds = appListAbove,
                siblingDockBounds = workDockBelow,
            ),
        )
        // When search-time dock reveal floats as a drop shelf over the app list,
        // points inside the dock card's own edge rims still resolve while points
        // outside the dock card in the app list do not.
        val overlappingAppList = Rect(left = 0f, top = 100f, right = 400f, bottom = 700f)
        assertEquals(
            DockNewRowTarget(DockNewRowEdge.Top, column = 1),
            resolveDockNewRowEdge(
                point = Offset(150f, 512f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
                outerSlopPx = 20f,
                appListBounds = overlappingAppList,
            ),
        )
        assertNull(
            resolveDockNewRowEdge(
                point = Offset(150f, 495f),
                dockBounds = sampleBounds,
                slotCenters = sampleSlots,
                columns = 4,
                edgeInsetPx = 24f,
                outerSlopPx = 20f,
                appListBounds = overlappingAppList,
            ),
        )
    }

    @Test
    fun resolveFolderMemberDrop_edgeDropTargetsNewTopOrBottomRow() {
        val occupants = mapOf(
            DockPosition(0, 0) to "a",
            DockPosition(0, 1) to "b",
            DockPosition(0, 2) to "c",
            DockPosition(0, 3) to "d",
        )
        assertEquals(
            FolderMemberDropTarget.DockSlot(DOCK_NEW_TOP_ROW, 1),
            resolveFolderMemberDrop(
                dropCenter = Offset(150f, 510f),
                sourceFolderId = "",
                dockBounds = sampleBounds,
                dockSlotCenters = sampleSlots,
                occupantByPosition = occupants,
                mergeRadiusPx = 40f,
                newRowEdgeInsetPx = 24f,
                dockRowCount = 1,
                dockColumnCount = 4,
            ),
        )
        assertEquals(
            FolderMemberDropTarget.DockSlot(1, 2),
            resolveFolderMemberDrop(
                dropCenter = Offset(250f, 630f),
                sourceFolderId = "",
                dockBounds = sampleBounds,
                dockSlotCenters = sampleSlots,
                occupantByPosition = occupants,
                mergeRadiusPx = 40f,
                newRowEdgeInsetPx = 24f,
                dockRowCount = 1,
                dockColumnCount = 4,
            ),
        )
    }

    // --- Store & ViewModel ---

    @Test
    fun insertRowAbove_shiftsExistingRowsDownAndPersistsSparseColumn() {
        val store = DockedAppStore(context)
        listOf("a", "b", "c", "d").forEach { store.dock(it, columnCount = 4) }

        store.insertRowAbove("d", beforeRow = 0, column = 2, columnCount = 4, sortOrder = AppListSortOrder.Usage)

        val reloaded = DockedAppStore(context)
        assertEquals(DockPosition(0, 2), reloaded.dockedAppPositions["d"])
        assertEquals(DockPosition(1, 0), reloaded.dockedAppPositions["a"])
        assertEquals(DockPosition(1, 1), reloaded.dockedAppPositions["b"])
        assertEquals(DockPosition(1, 2), reloaded.dockedAppPositions["c"])
    }

    @Test
    fun insertRowAbove_preservesUnseenRowsAboveBeforeRow() {
        context.getSharedPreferences("docked_apps", Context.MODE_PRIVATE).edit()
            .putString("docked_app_ids", "gone\nmail\nmaps")
            .putString("docked_app_positions", "gone\t0\t0\nmail\t1\t0\nmaps\t1\t1")
            .commit()
        val store = DockedAppStore(context)

        store.insertRowAbove("maps", beforeRow = 1, column = 3, columnCount = 4, sortOrder = AppListSortOrder.Usage)

        assertEquals(DockPosition(0, 0), store.dockedAppPositions["gone"])
        assertEquals(DockPosition(1, 3), store.dockedAppPositions["maps"])
        assertEquals(DockPosition(2, 0), store.dockedAppPositions["mail"])
    }

    @Test
    fun viewModel_newTopAndBottomRowsRespectUnseenRows() {
        listOf("Mail", "Maps", "Clock").forEach { seedApp(it, "com.example.${it.lowercase()}") }
        fun newViewModel() = LauncherViewModel(
            app = context,
            workPackages = emptySet(),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val viewModel = newViewModel()
        idle()
        val (mail, maps, clock) = listOf("Mail", "Maps", "Clock").map { name ->
            viewModel.uiState.value.filteredApps.first { it.name == name }
        }
        context.getSharedPreferences("docked_apps", Context.MODE_PRIVATE).edit()
            .putString("docked_app_ids", listOf("gone", mail.id, maps.id).joinToString("\n"))
            .putString("docked_app_positions", "gone\t0\t0\n${mail.id}\t1\t0\n${maps.id}\t1\t1")
            .commit()
        val reloaded = newViewModel()
        idle()

        // Dock Clock onto a new row above the first visible row (row 1, below unseen row 0).
        reloaded.dockAppAtPosition(clock.id, row = DOCK_NEW_TOP_ROW, column = 2)
        idle()
        val posAfterTop = reloaded.uiState.value.dockPositions
        assertEquals(0, posAfterTop.getValue("gone").row)
        assertEquals(DockPosition(1, 2), posAfterTop.getValue(clock.id))
        assertEquals(2, posAfterTop.getValue(mail.id).row)
        assertEquals(2, posAfterTop.getValue(maps.id).row)

        // Move Mail onto a new row below the last visible row.
        reloaded.reorderDockedApps(mail.id, row = 2, column = 1)
        idle()
        val posAfterBottom = reloaded.uiState.value.dockPositions
        assertEquals(0, posAfterBottom.getValue("gone").row)
        assertEquals(DockPosition(3, 1), posAfterBottom.getValue(mail.id))
    }

    // --- Compose UI end-to-end interactions ---

    private class CountingKeyboardController : SoftwareKeyboardController {
        var showCount = 0
        var hideCount = 0

        override fun show() {
            showCount += 1
        }

        override fun hide() {
            hideCount += 1
        }
    }

    private fun setLauncher(
        docked: List<InstalledApp>,
        listApps: List<InstalledApp> = emptyList(),
        dockFolders: List<ResolvedDockFolder> = emptyList(),
        dockPositions: Map<String, DockPosition> = emptyMap(),
        dockPlacement: DockPlacement = DockPlacement.Bottom,
        keyboardReservation: KeyboardReservation = KeyboardReservation(),
        keyboardController: SoftwareKeyboardController? = null,
        onReorderDock: (String, Int, Int) -> Unit = { _, _, _ -> },
        onDockAppAtPosition: (String, Int, Int) -> Unit = { _, _, _ -> },
        onDockAppIntoOccupant: (String, String) -> Unit = { _, _ -> },
        onMoveDockFolderMemberToDock: (String, String, Int, Int) -> Unit = { _, _, _, _ -> },
        onToggleDock: (InstalledApp, Int) -> Unit = { _, _ -> },
    ) {
        val state = LauncherUiState(
            filteredApps = listApps,
            dockedApps = docked,
            dockFolders = dockFolders,
            dockPositions = dockPositions,
            dockIconSizeDp = dockIconSizeForSlotCount(411, 4),
            dockPlacement = dockPlacement,
            keyboardReservation = keyboardReservation,
        )
        composeRule.setContent {
            val content: @androidx.compose.runtime.Composable () -> Unit = {
                TypeLauncherTheme {
                    TypeLauncherApp(
                        state = state,
                        onQueryChanged = {},
                        onClearQuery = {},
                        onLaunchActiveApp = {},
                        onLaunchApp = {},
                        onOpenAppInfo = {},
                        onToggleDock = onToggleDock,
                        onReorderDock = onReorderDock,
                        onDockAppAtPosition = onDockAppAtPosition,
                        onDockAppIntoOccupant = onDockAppIntoOccupant,
                        onMoveDockFolderMemberToDock = onMoveDockFolderMemberToDock,
                        onResetRank = {},
                        onRenameApp = { _, _ -> },
                        onHideApp = {},
                        onUninstallApp = {},
                        onUnhideApp = {},
                        onOpenSettings = {},
                        onCloseSettings = {},
                        onRequestDefaultLauncher = {},
                        onDockEnabledChanged = {},
                        onAppListLayoutChanged = {},
                        onDockVisibleIconCountChanged = {},
                        onAppListSortOrderChanged = {},
                        onShowAgenda = {},
                        onShowWidgets = {},
                        onShowHome = {},
                        appWidgetHost = null,
                        appWidgetManager = null,
                        onAddWidget = {},
                        onDismissWidgetPicker = {},
                        onSelectWidget = {},
                        onRemoveWidget = {},
                        onRequestCalendarPermission = {},
                        onOpenAgendaEvent = {},
                    )
                }
            }
            if (keyboardController != null) {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboardController) {
                    content()
                }
            } else {
                content()
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun draggingDockIconToBottomEdgeBar_createsNewRowWithoutGrowingCardMidDrag() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        setLauncher(
            docked = docked,
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
        )

        // At rest, edge bars are hidden.
        composeRule.onNodeWithTag(DOCK_NEW_ROW_TOP_BAR_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(DOCK_NEW_ROW_BOTTOM_BAR_TAG).assertDoesNotExist()
        val restingHeight = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot.height

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val appBounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").fetchSemanticsNode().boundsInRoot
        val targetBottomBarY = dockBounds.bottom - 10f
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        // Drag App01 down to the bottom edge bar and hold mid-drag.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            val start = Offset(width / 2f, height / 2f)
            down(start)
            move(longPressMs + 100)
            moveBy(Offset(0f, targetBottomBarY - appBounds.center.y))
        }
        composeRule.waitForIdle()

        // Both edge bars appear, column 0 on the bottom bar is highlighted, the
        // dragged icon floats unclipped in the overlay, and card height did not move.
        composeRule.onNodeWithTag(DOCK_NEW_ROW_TOP_BAR_TAG).assertExists()
        composeRule.onNodeWithTag(DOCK_NEW_ROW_BOTTOM_BAR_TAG).assertExists()
        composeRule.onNodeWithTag("$DOCK_NEW_ROW_BOTTOM_BAR_TAG:0").assertExists()
        composeRule.onNodeWithTag(DRAG_OVERLAY_TAG).assertExists()
        val draggingHeight = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot.height
        assertEquals("dock height must stay unchanged mid-drag", restingHeight, draggingHeight, 0.5f)
        assertTrue("new row must not commit before release", reorders.isEmpty())

        // Release commits a new row below (row = 1, column = 0) and clears the overlay.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput { up() }
        composeRule.waitForIdle()

        assertEquals(listOf(Triple(docked[0].id, 1, 0)), reorders)
        composeRule.onNodeWithTag(DOCK_NEW_ROW_BOTTOM_BAR_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(DRAG_OVERLAY_TAG).assertDoesNotExist()
    }

    @Test
    fun draggingDockIconToTopEdgeBar_insertsNewTopRow() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        val undocked = mutableListOf<String>()
        setLauncher(
            docked = docked,
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
            onToggleDock = { app, _ -> undocked += app.id },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val appBounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App02").fetchSemanticsNode().boundsInRoot
        val targetTopBarY = dockBounds.top + 10f
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:App02").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, targetTopBarY - appBounds.center.y))
            up()
        }
        composeRule.waitForIdle()

        assertEquals(listOf(Triple(docked[1].id, DOCK_NEW_TOP_ROW, 1)), reorders)
        assertTrue("top edge drop must not undock", undocked.isEmpty())
    }

    @Test
    fun draggingDockIconPastTopEdgeIntoAppList_stillUndocks() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        val undocked = mutableListOf<String>()
        setLauncher(
            docked = docked,
            listApps = listOf(fakeApp("List01")),
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
            onToggleDock = { app, _ -> undocked += app.id },
        )

        val appsBounds = composeRule.onNodeWithTag(APPS_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val appBounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, appsBounds.center.y - appBounds.center.y))
            up()
        }
        composeRule.waitForIdle()

        assertEquals(listOf(docked[0].id), undocked)
        assertTrue("undock must not also commit a new row", reorders.isEmpty())
    }

    @Test
    fun draggingDockIconWhenDockAtTop_bottomBarCreatesRowAndFurtherDownUndocks() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        val undocked = mutableListOf<String>()
        setLauncher(
            docked = docked,
            listApps = listOf(fakeApp("List01")),
            dockPlacement = DockPlacement.Top,
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
            onToggleDock = { app, _ -> undocked += app.id },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val appsBounds = composeRule.onNodeWithTag(APPS_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val app1Bounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        // Stop on the bottom edge bar -> new row below.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, (dockBounds.bottom - 10f) - app1Bounds.center.y))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(Triple(docked[0].id, 1, 0)), reorders)
        assertTrue(undocked.isEmpty())

        // Drag past the bottom edge into the app list below -> undock.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App02").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, appsBounds.center.y - app1Bounds.center.y))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(docked[1].id), undocked)
    }

    @Test
    fun canceledEdgeBarDrag_doesNotCreateNewRow() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        setLauncher(
            docked = docked,
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val appBounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, (dockBounds.bottom - 10f) - appBounds.center.y))
            cancel()
        }
        composeRule.waitForIdle()

        assertTrue("canceled drag must not commit a new row", reorders.isEmpty())
    }

    @Test
    fun draggingAppFromListOntoFullDockEdgeBar_createsNewRowInsteadOfMerging() {
        val docked = (1..4).map { fakeApp("Dock0$it").copy(isDocked = true) }
        val listApp = fakeApp("ExtraApp")
        val drops = mutableListOf<Triple<String, Int, Int>>()
        val merges = mutableListOf<Pair<String, String>>()
        setLauncher(
            docked = docked,
            listApps = listOf(listApp),
            onDockAppAtPosition = { id, row, col -> drops += Triple(id, row, col) },
            onDockAppIntoOccupant = { id, target -> merges += id to target },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val rowBounds = composeRule.onNodeWithTag("$APP_ROW_TAG:ExtraApp").fetchSemanticsNode().boundsInRoot
        val col2Bounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:Dock03").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        composeRule.onNodeWithTag("$APP_ROW_TAG:ExtraApp").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            // Drag onto the bottom edge drop bar under column 2.
            moveBy(
                Offset(
                    col2Bounds.center.x - rowBounds.center.x,
                    (dockBounds.bottom - 10f) - rowBounds.center.y,
                ),
            )
            up()
        }
        composeRule.waitForIdle()

        assertEquals(listOf(Triple(listApp.id, 1, 2)), drops)
        assertTrue("edge bar drop must not merge into a folder", merges.isEmpty())
    }

    @Test
    fun singleOccupantDockDrag_doesNotShowEdgeBars() {
        val docked = listOf(fakeApp("Solo").copy(isDocked = true))
        setLauncher(docked = docked)

        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        composeRule.onNodeWithTag("$DOCK_APP_TAG:Solo").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(20f, 0f))
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(DOCK_NEW_ROW_TOP_BAR_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(DOCK_NEW_ROW_BOTTOM_BAR_TAG).assertDoesNotExist()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:Solo").performTouchInput { up() }
    }

    @Test
    fun draggingDockIcon_dismissesKeyboardAndPinsReservationUntilRelease() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val keyboard = CountingKeyboardController()
        setLauncher(
            docked = docked,
            keyboardReservation = KeyboardReservation(bottomPx = 900),
            keyboardController = keyboard,
        )

        val dockTopBefore = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot.top
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        // A bare long-press (opening the context menu without crossing drag slop)
        // must preserve the soft keyboard.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            up()
        }
        composeRule.waitForIdle()
        assertEquals("bare long-press menu must not hide keyboard", 0, keyboard.hideCount)

        // Crossing touch slop starts a real drag: hides the keyboard while holding
        // the dock's vertical position steady until release.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App02").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(40f, 0f))
        }
        composeRule.waitForIdle()
        assertEquals("starting a dock drag should hide the keyboard", 1, keyboard.hideCount)
        val dockTopMidDrag = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot.top
        assertEquals("keyboard reservation must stay pinned mid-drag", dockTopBefore, dockTopMidDrag, 0.5f)

        // Release unpins the reservation so the dock settles into the freed space.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App02").performTouchInput { up() }
        composeRule.waitForIdle()
        val dockTopAfter = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot.top
        assertTrue(
            "dock should settle down after drag ends (before=$dockTopBefore, after=$dockTopAfter)",
            dockTopAfter > dockTopBefore + 100f,
        )
    }

    @Test
    fun draggingAppFromList_dismissesKeyboard() {
        val docked = (1..2).map { fakeApp("Dock0$it").copy(isDocked = true) }
        val listApp = fakeApp("List01")
        val keyboard = CountingKeyboardController()
        setLauncher(
            docked = docked,
            listApps = listOf(listApp),
            keyboardController = keyboard,
        )

        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        composeRule.onNodeWithTag("$APP_ROW_TAG:List01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, 60f))
            cancel()
        }
        composeRule.waitForIdle()

        assertEquals("starting an app-list drag should hide the keyboard", 1, keyboard.hideCount)
    }

    @Test
    fun draggingFolderMemberOutOntoBottomEdgeBar_createsNewRowAndDismissesKeyboard() {
        val loose = fakeApp("Loose01").copy(isDocked = true)
        val memberA = fakeApp("MemberA").copy(isInFolder = true)
        val memberB = fakeApp("MemberB").copy(isInFolder = true)
        val folder = ResolvedDockFolder(id = "folder:1", name = null, members = listOf(memberA, memberB))
        val keyboard = CountingKeyboardController()
        val moves = mutableListOf<Triple<String, Int, Int>>()
        setLauncher(
            docked = listOf(loose),
            dockFolders = listOf(folder),
            dockPositions = mapOf(
                loose.id to DockPosition(0, 0),
                folder.id to DockPosition(0, 1),
            ),
            keyboardController = keyboard,
            onMoveDockFolderMemberToDock = { _, appId, row, col -> moves += Triple(appId, row, col) },
        )

        // Open the folder in place.
        composeRule.onNodeWithTag("$DOCK_FOLDER_TAG:${folder.id}").performClick()
        composeRule.waitForIdle()

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val memberBounds = composeRule
            .onNodeWithTag("$DOCK_FOLDER_POPUP_TAG:MemberA")
            .fetchSemanticsNode()
            .boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        // Drag MemberA up outside the dock card to collapse the folder, then down
        // onto the bottom edge drop bar (row = 1).
        composeRule.onNodeWithTag("$DOCK_FOLDER_POPUP_TAG:MemberA").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, (dockBounds.top - 80f) - memberBounds.center.y))
            moveBy(Offset(0f, (dockBounds.bottom - 10f) - (dockBounds.top - 80f)))
            up()
        }
        composeRule.waitForIdle()

        assertEquals("folder member drag should hide the keyboard", 1, keyboard.hideCount)
        assertEquals(1, moves.size)
        assertEquals(memberA.id, moves.single().first)
        assertEquals(1, moves.single().second)
    }

    @Test
    fun overshootingBottomEdgeBarAndReturning_rearmsDropZoneWithoutSwapping() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        setLauncher(
            docked = docked,
            keyboardReservation = KeyboardReservation(bottomPx = 900),
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val app1Bounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").fetchSemanticsNode().boundsInRoot
        val app3Bounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App03").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        val barY = dockBounds.bottom - 10f
        val overshootY = dockBounds.bottom + 140f

        // Drag App01 onto bottom edge bar col 2, then overshoot well past outer slop.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(app3Bounds.center.x - app1Bounds.center.x, barY - app1Bounds.center.y))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("$DOCK_NEW_ROW_BOTTOM_BAR_TAG:2").assertExists()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            moveBy(Offset(0f, overshootY - barY))
        }
        composeRule.waitForIdle()
        // Edge bars remain visible (unhighlighted) and overshooting did not fire a swap.
        composeRule.onNodeWithTag(DOCK_NEW_ROW_BOTTOM_BAR_TAG).assertExists()
        composeRule.onNodeWithTag("$DOCK_NEW_ROW_BOTTOM_BAR_TAG:2").assertDoesNotExist()
        assertTrue("overshooting past edge bar must not swap occupants", reorders.isEmpty())

        // Pull back onto bottom edge bar col 2 -> highlight returns and release commits new row.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            moveBy(Offset(0f, barY - overshootY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("$DOCK_NEW_ROW_BOTTOM_BAR_TAG:2").assertExists()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(listOf(Triple(docked[0].id, 1, 2)), reorders)
    }

    @Test
    fun draggingOutToAppListAndReturningToDock_rearmsEdgeDropZoneWithoutUndocking() {
        val docked = (1..4).map { fakeApp("App0$it").copy(isDocked = true) }
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        val undocked = mutableListOf<String>()
        setLauncher(
            docked = docked,
            listApps = listOf(fakeApp("List01")),
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
            onToggleDock = { app, _ -> undocked += app.id },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val appsBounds = composeRule.onNodeWithTag(APPS_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val app1Bounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        val barY = dockBounds.bottom - 10f

        // Drag up into the app list, return back to the dock center, then move to the bottom edge bar.
        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(0f, appsBounds.center.y - app1Bounds.center.y))
            moveBy(Offset(0f, app1Bounds.center.y - appsBounds.center.y))
            moveBy(Offset(0f, barY - app1Bounds.center.y))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("$DOCK_NEW_ROW_BOTTOM_BAR_TAG:0").assertExists()

        composeRule.onNodeWithTag("$DOCK_APP_TAG:App01").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(listOf(Triple(docked[0].id, 1, 0)), reorders)
        assertTrue("returning to dock must not undock", undocked.isEmpty())
    }

    @Test
    fun overshootingFolderDragPastEdgeBar_doesNotSwapAndRearmsOnReturn() {
        val loose1 = fakeApp("Loose01").copy(isDocked = true)
        val loose2 = fakeApp("Loose02").copy(isDocked = true)
        val memberA = fakeApp("MemberA").copy(isInFolder = true)
        val memberB = fakeApp("MemberB").copy(isInFolder = true)
        val folder = ResolvedDockFolder(id = "folder:1", name = null, members = listOf(memberA, memberB))
        val reorders = mutableListOf<Triple<String, Int, Int>>()
        setLauncher(
            docked = listOf(loose1, loose2),
            dockFolders = listOf(folder),
            dockPositions = mapOf(
                folder.id to DockPosition(0, 0),
                loose1.id to DockPosition(0, 1),
                loose2.id to DockPosition(0, 2),
            ),
            keyboardReservation = KeyboardReservation(bottomPx = 900),
            onReorderDock = { id, row, col -> reorders += Triple(id, row, col) },
        )

        val dockBounds = composeRule.onNodeWithTag(DOCK_CARD_TAG).fetchSemanticsNode().boundsInRoot
        val folderBounds = composeRule.onNodeWithTag("$DOCK_FOLDER_TAG:${folder.id}").fetchSemanticsNode().boundsInRoot
        val col2Bounds = composeRule.onNodeWithTag("$DOCK_APP_TAG:Loose02").fetchSemanticsNode().boundsInRoot
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

        val barY = dockBounds.bottom - 10f
        val overshootY = dockBounds.bottom + 140f

        composeRule.onNodeWithTag("$DOCK_FOLDER_TAG:${folder.id}").performTouchInput {
            down(Offset(width / 2f, height / 2f))
            move(longPressMs + 100)
            moveBy(Offset(col2Bounds.center.x - folderBounds.center.x, barY - folderBounds.center.y))
            moveBy(Offset(0f, overshootY - barY))
            moveBy(Offset(0f, 15f))
            moveBy(Offset(0f, barY - (overshootY + 15f)))
        }
        composeRule.waitForIdle()
        assertTrue("folder overshoot must not fire a spurious swap", reorders.isEmpty())
        composeRule.onNodeWithTag("$DOCK_NEW_ROW_BOTTOM_BAR_TAG:2").assertExists()

        composeRule.onNodeWithTag("$DOCK_FOLDER_TAG:${folder.id}").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(listOf(Triple(folder.id, 1, 2)), reorders)
    }
}
