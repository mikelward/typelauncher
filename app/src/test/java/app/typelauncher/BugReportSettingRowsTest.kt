package app.typelauncher

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BugReportSettingRowsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        listOf("dock_settings", "app_folders", PlaySortStore.PREFERENCES_NAME).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun rowsReflectStoredSettings() {
        val store = DockSettingsStore(context)
        val appFolders = AppFolderStore(context)
        val playSort = PlaySortStore(context)
        store.isLetterStripEnabled = true
        store.searchBarPosition = SearchBarPosition.Bottom
        appFolders.isEnabled = true
        appFolders.isAiSortEnabled = true
        playSort.isAutoEnabled = true
        store.isKeyboardAutoShown = false
        store.isEarlyKeyboardOpenEnabled = true
        store.isKeyboardFloating = true
        store.isHomeWidgetsShown = true
        store.isKioskMode = true
        store.isKioskLock = true
        store.isKioskDimWhenIdle = true
        store.isKioskBlankAtNight = true
        store.isKioskBlankWhenIdle = true
        store.kioskBlankStartMinutes = 22 * 60
        store.kioskBlankEndMinutes = 6 * 60
        store.isKioskWakeOnLight = true
        store.kioskLightWakeLux = 35f
        store.isWallpaperShown = true
        store.themeMode = ThemeMode.Dark

        val rows = bugReportSettingRows(store, appFolders = appFolders, playSort = playSort).toMap()

        assertEquals("true", rows["Letter strip enabled"])
        assertEquals("Bottom", rows["Search bar position"])
        assertEquals("true", rows["App folders enabled"])
        assertEquals("true", rows["AI sort enabled"])
        assertEquals("true", rows["Play sort auto-enabled"])
        assertEquals("false", rows["Keyboard auto-shown"])
        assertEquals("true", rows["Early keyboard open"])
        assertEquals("true", rows["Keyboard floating"])
        assertEquals("true", rows["Home widgets shown"])
        assertEquals("true", rows["Kiosk mode"])
        assertEquals("true", rows["Kiosk lock"])
        assertEquals("true", rows["Kiosk dim when idle"])
        assertEquals("true", rows["Kiosk blank at night"])
        assertEquals("true", rows["Kiosk blank when idle"])
        assertEquals("22:00", rows["Kiosk blank from"])
        assertEquals("06:00", rows["Kiosk blank until"])
        assertEquals("true", rows["Kiosk wake on light"])
        assertEquals("35 lux", rows["Kiosk light wake level"])
        assertEquals("true", rows["Wallpaper shown"])
        assertEquals("Dark", rows["Theme"])
    }

    @Test
    fun analyticsRowIsTheConsentGatedChoice() {
        val store = DockSettingsStore(context)
        // A legacy "on" with the consent question never answered collects nothing.
        store.isTelemetryEnabled = true
        assertEquals(
            (!TELEMETRY_REQUIRES_CONSENT).toString(),
            bugReportSettingRows(store).toMap()["Analytics enabled"],
        )
        store.recordTelemetryOptIn()
        assertEquals("true", bugReportSettingRows(store).toMap()["Analytics enabled"])
    }

    @Test
    fun rowsAreChoicesTogglesNumbersAndTimesOnly() {
        // Privacy floor: nothing that could name something of the user's. The
        // kiosk blank times are allowed (maintainer's call): they explain a
        // display that went dark. So is the light-wake level, a number the
        // user set, for a display that woke (or didn't) when the lights changed.
        val allowed = Regex("""^(true|false|\d+px \([A-Za-z]+\)|[A-Z][A-Za-z]*|\d{2}:\d{2}|\d+ lux)$""")
        bugReportSettingRows(
            settings = DockSettingsStore(context),
            appFolders = AppFolderStore(context),
            playSort = PlaySortStore(context),
        ).forEach { (name, value) ->
            assertTrue("$name has an unexpected value: $value", allowed.matches(value))
        }
    }
}
