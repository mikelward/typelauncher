package app.typelauncher

import android.content.ComponentName
import android.content.Intent
import android.os.Process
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
class AppMetadataStoreTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @After
    fun clearPrefs() {
        context.getSharedPreferences("app_metadata", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun roundTripsPersonalApp() {
        val app = personalApp(name = "Browser", packageName = "app.browser")
        val store = AppMetadataStore(context)
        store.save(listOf(app))

        val loaded = AppMetadataStore(context).load()
        assertEquals(1, loaded.size)
        val restored = loaded.first()
        assertEquals("Browser", restored.name)
        assertEquals("app.browser", restored.packageName)
        assertEquals(app.id, restored.id)
        assertEquals(app.launchIntent.component, restored.launchIntent.component)
        assertEquals(Process.myUserHandle(), restored.user)
    }

    @Test
    fun preservesIconCacheToken() {
        val app = personalApp(name = "Browser", packageName = "app.browser")
        AppMetadataStore(context).save(listOf(app))

        assertEquals("1234", AppMetadataStore(context).load().single().iconCacheToken)
    }

    @Test
    fun preservesDeclaredCategory() {
        // So the app-list folders are right on the first frame of a cold start,
        // not regrouped once the fresh load lands.
        val game = personalApp(name = "Chess", packageName = "app.chess").copy(declaredCategory = AppCategory.Games)
        val plain = personalApp(name = "Mail", packageName = "app.mail")
        AppMetadataStore(context).save(listOf(game, plain))

        val restored = AppMetadataStore(context).load().associateBy { it.name }
        assertEquals(AppCategory.Games, restored.getValue("Chess").declaredCategory)
        assertEquals(null, restored.getValue("Mail").declaredCategory)
    }

    @Test
    fun preservesIsWorkAppFlagForPersonalProfileApps() {
        // Personal-profile apps tagged via TEST_WORK_PACKAGES_EXTRA still need
        // to round-trip their work identity across cold starts.
        val app = personalApp(name = "Work mail", packageName = "app.workmail").copy(isWorkApp = true)
        AppMetadataStore(context).save(listOf(app))

        val restored = AppMetadataStore(context).load().single()
        assertTrue(restored.isWorkApp)
    }

    @Test
    fun preservesDisambiguator() {
        // Regional siblings (Chase US / Chase UK, Amex US / UK / AU) need the
        // disambiguator to round-trip so the badge is on screen for the very
        // first frame of a warm start, ahead of the fresh LauncherApps load
        // that recomputes it.
        val app = personalApp(name = "Chase", packageName = "com.chase.sig.android")
            .copy(disambiguator = "US")
        AppMetadataStore(context).save(listOf(app))

        assertEquals("US", AppMetadataStore(context).load().single().disambiguator)
    }

    @Test
    fun loadsNullDisambiguatorFromOlderSnapshotWithoutField() {
        // Existing on-device snapshots saved before the field was added must
        // still load gracefully — the next fresh load recomputes the badge.
        val legacy = """[{"name":"Chase","package":"com.chase.sig.android",""" +
            """"component":"com.chase.sig.android/com.chase.sig.android.LaunchActivity",""" +
            """"isWorkApp":false,"launchWithLauncherApps":true}]"""
        context.getSharedPreferences("app_metadata", android.content.Context.MODE_PRIVATE)
            .edit().putString("apps", legacy).commit()

        assertEquals(null, AppMetadataStore(context).load().single().disambiguator)
    }

    @Test
    fun returnsEmptyListWhenNothingSaved() {
        val store = AppMetadataStore(context)
        assertEquals(emptyList<InstalledApp>(), store.load())
    }

    @Test
    fun returnsEmptyListWhenStoredJsonIsCorrupt() {
        context.getSharedPreferences("app_metadata", android.content.Context.MODE_PRIVATE)
            .edit().putString("apps", "not-json").commit()
        assertEquals(emptyList<InstalledApp>(), AppMetadataStore(context).load())
    }

    @Test
    fun saveReplacesPreviousSnapshot() {
        val store = AppMetadataStore(context)
        store.save(listOf(personalApp(name = "Old", packageName = "app.old")))
        store.save(listOf(personalApp(name = "New", packageName = "app.new")))
        val loaded = AppMetadataStore(context).load()
        assertEquals(listOf("New"), loaded.map { it.name })
    }

    @Test
    fun roundTripsWorkProfileAppWithSerialQuietModeAndLabels() {
        val workUser = workUserHandle(10)
        val app = workApp(name = "Calendar", packageName = "app.calendar", user = workUser)
            .copy(
                isQuietMode = false,
                displayBase = "Work Calendar",
                unprefixedName = "Calendar",
            )
        AppMetadataStore(
            context,
            serialForUser = { if (it == workUser) 42L else -1L },
        ).save(listOf(app))

        // Synchronous `load()` must skip work-profile entries without touching UserManager.
        val reader = AppMetadataStore(
            context,
            userForSerial = { error("load() must not call userForSerial on the main thread") },
            isQuietMode = { error("load() must not call isQuietMode on the main thread") },
        )
        assertEquals(emptyList<InstalledApp>(), reader.load())
        assertTrue(reader.hasCachedWorkApps)

        val loaded = AppMetadataStore(
            context,
            userForSerial = { if (it == 42L) workUser else null },
            isQuietMode = { false },
        ).loadWorkApps()
        assertEquals(1, loaded.size)
        val restored = loaded.single()
        assertEquals(workUser, restored.user)
        assertEquals(app.id, restored.id)
        assertTrue(restored.isWorkApp)
        assertEquals(false, restored.isQuietMode)
        assertEquals("Work Calendar", restored.displayBase)
        assertEquals("Calendar", restored.unprefixedName)
    }

    @Test
    fun liveQuietModeOverridesCachedQuietModeOnLoad() {
        val workUser = workUserHandle(10)
        val app = workApp(name = "Mail", packageName = "app.mail", user = workUser)
            .copy(isQuietMode = false)
        AppMetadataStore(
            context,
            serialForUser = { if (it == workUser) 42L else -1L },
        ).save(listOf(app))

        val loaded = AppMetadataStore(
            context,
            userForSerial = { if (it == 42L) workUser else null },
            isQuietMode = { true },
        ).loadWorkApps()
        assertTrue(loaded.single().isQuietMode)
    }

    @Test
    fun treatsWorkAppAsQuietWhenLiveQueryUnavailable() {
        val workUser = workUserHandle(10)
        val app = workApp(name = "Mail", packageName = "app.mail", user = workUser)
            .copy(isQuietMode = false)
        AppMetadataStore(
            context,
            serialForUser = { if (it == workUser) 42L else -1L },
        ).save(listOf(app))

        val loaded = AppMetadataStore(
            context,
            userForSerial = { if (it == 42L) workUser else null },
            isQuietMode = { null },
        ).loadWorkApps()
        assertTrue(loaded.single().isQuietMode)
    }

    @Test
    fun dropsWorkProfileAppWhenProfileNoLongerExists() {
        val workUser = workUserHandle(10)
        val personal = personalApp(name = "Browser", packageName = "app.browser")
        val work = workApp(name = "Mail", packageName = "app.mail", user = workUser)
        AppMetadataStore(
            context,
            serialForUser = { if (it == workUser) 42L else -1L },
        ).save(listOf(personal, work))

        val store = AppMetadataStore(
            context,
            userForSerial = { null },
            isQuietMode = { false },
        )
        assertEquals(listOf("Browser"), store.load().map { it.name })
        assertEquals(emptyList<InstalledApp>(), store.loadWorkApps())
    }

    @Test
    fun skipsWorkAppWhenSerialUnavailableOnSave() {
        val workUser = workUserHandle(10)
        val personal = personalApp(name = "Browser", packageName = "app.browser")
        val work = workApp(name = "Mail", packageName = "app.mail", user = workUser)
        AppMetadataStore(
            context,
            serialForUser = { -1L },
        ).save(listOf(personal, work))

        val store = AppMetadataStore(context)
        assertEquals(listOf("Browser"), store.load().map { it.name })
        assertEquals(emptyList<InstalledApp>(), store.loadWorkApps())
    }

    private fun workUserHandle(userId: Int): android.os.UserHandle {
        val parcel = android.os.Parcel.obtain()
        return try {
            parcel.writeInt(userId)
            parcel.setDataPosition(0)
            android.os.UserHandle.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun personalApp(name: String, packageName: String): InstalledApp {
        val component = ComponentName(packageName, "$packageName.LaunchActivity")
        return InstalledApp(
            name = name,
            packageName = packageName,
            launchIntent = Intent.makeMainActivity(component),
            user = Process.myUserHandle(),
            isWorkApp = false,
            launchWithLauncherApps = true,
            iconCacheToken = "1234",
        )
    }

    private fun workApp(name: String, packageName: String, user: android.os.UserHandle): InstalledApp {
        val component = ComponentName(packageName, "$packageName.LaunchActivity")
        return InstalledApp(
            name = name,
            packageName = packageName,
            launchIntent = Intent.makeMainActivity(component),
            user = user,
            isWorkApp = true,
            launchWithLauncherApps = true,
            iconCacheToken = "5678",
        )
    }
}
