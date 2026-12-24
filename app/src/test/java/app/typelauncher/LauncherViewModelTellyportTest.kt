package app.typelauncher

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Settings → "Open apps with Tellyport": a tap on an app
 * Tellyport has a profile for goes to Tellyport, every other tap opens the app
 * as before, and a hand-off Tellyport can't take still opens the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LauncherViewModelTellyportTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    private val source = FakeTellyportSource(mappedPackages = setOf(STREAM))

    @After
    fun clearPrefs() {
        listOf("docked_apps", "dock_settings", "app_launch_stats", "widgets", "app_metadata", "hidden_apps", "renamed_apps")
            .forEach { name ->
                context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).edit().clear().commit()
            }
    }

    @Test
    fun settingShowsOnlyWithTellyportInstalled() {
        source.installed = false
        assertFalse(newViewModel().uiState.value.isTellyportInstalled)

        source.installed = true
        assertTrue(newViewModel().uiState.value.isTellyportInstalled)
    }

    @Test
    fun mappedAppOpensThroughTellyportWhenEnabled() {
        val viewModel = enabledViewModel()

        viewModel.launchApp(app(viewModel, STREAM))
        idle()

        assertEquals(listOf(STREAM), source.opened)
        assertNull("The app itself isn't started; Tellyport opens it", shadowOf(context).nextStartedActivity)
        assertEquals(listOf(STREAM), viewModel.uiState.value.recentApps.map { it.packageName })
    }

    @Test
    fun unmappedAppOpensDirectly() {
        val viewModel = enabledViewModel()

        viewModel.launchApp(app(viewModel, MAIL))
        idle()

        assertTrue(source.opened.isEmpty())
        assertEquals(MAIL, shadowOf(context).nextStartedActivity?.component?.packageName)
    }

    @Test
    fun mappedAppOpensDirectlyWhileDisabled() {
        seedApps()
        val viewModel = newViewModel()

        viewModel.launchApp(app(viewModel, STREAM))
        idle()

        assertTrue(source.opened.isEmpty())
        assertEquals(STREAM, shadowOf(context).nextStartedActivity?.component?.packageName)
    }

    @Test
    fun workAppOpensDirectly() {
        val viewModel = enabledViewModel(workPackages = setOf(STREAM))

        viewModel.launchApp(app(viewModel, STREAM))
        idle()

        assertTrue(source.opened.isEmpty())
        assertEquals(STREAM, shadowOf(context).nextStartedActivity?.component?.packageName)
    }

    @Test
    fun appOpensDirectlyWhenTellyportIsGone() {
        val viewModel = enabledViewModel()
        source.openFailure = ActivityNotFoundException("Tellyport is gone")

        viewModel.launchApp(app(viewModel, STREAM))
        idle()

        assertEquals(STREAM, shadowOf(context).nextStartedActivity?.component?.packageName)
        assertEquals(listOf(STREAM), viewModel.uiState.value.recentApps.map { it.packageName })
    }

    @Test
    fun appOpensDirectlyWhenTellyportRefuses() {
        val viewModel = enabledViewModel()
        source.openFailure = SecurityException("Permission revoked")

        viewModel.launchApp(app(viewModel, STREAM))
        idle()

        assertEquals(STREAM, shadowOf(context).nextStartedActivity?.component?.packageName)
    }

    @Test
    fun appGivenAProfileLaterOpensThroughTellyportOnceTellyportSaysSo() {
        source.mappedPackages = emptySet()
        val viewModel = enabledViewModel()

        source.mappedPackages = setOf(MAIL)
        source.observers.single().onChange(false)
        idle()
        viewModel.launchApp(app(viewModel, MAIL))
        idle()

        assertEquals(listOf(MAIL), source.opened)
    }

    @Test
    fun revokedPermissionTurnsTheSettingOffOnResume() {
        val viewModel = enabledViewModel()

        shadowOf(context).denyPermissions(Tellyport.PERMISSION)
        viewModel.refreshPermissionDrivenUi()
        idle()

        assertFalse(viewModel.uiState.value.isTellyportEnabled)
        assertTrue(source.observers.isEmpty())
        viewModel.launchApp(app(viewModel, STREAM))
        idle()
        assertTrue(source.opened.isEmpty())
    }

    @Test
    fun settingsOffersTheSettingWhileTellyportIsInstalledAndItIsOff() {
        source.installed = false
        assertFalse(isTellyportCardVisible(newViewModel().uiState.value))

        source.installed = true
        assertTrue(isTellyportCardVisible(newViewModel().uiState.value))
    }

    @Test
    fun theOfferGoesOnceTheSettingIsOn() {
        val viewModel = enabledViewModel()

        assertFalse(isTellyportCardVisible(viewModel.uiState.value))
    }

    @Test
    fun notNowHidesTheOfferForGood() {
        newViewModel().dismissTellyportCard()

        val reopened = newViewModel()
        assertFalse(isTellyportCardVisible(reopened.uiState.value))
        assertFalse("The setting itself stays off", reopened.uiState.value.isTellyportEnabled)
    }

    private fun enabledViewModel(workPackages: Set<String> = emptySet()): LauncherViewModel {
        seedApps()
        shadowOf(context).grantPermissions(Tellyport.PERMISSION)
        val viewModel = newViewModel(workPackages)
        viewModel.setTellyportEnabled(true)
        idle()
        return viewModel
    }

    private fun newViewModel(workPackages: Set<String> = emptySet()): LauncherViewModel = LauncherViewModel(
        app = context,
        workPackages = workPackages,
        ioDispatcher = Dispatchers.Unconfined,
        launchDispatcher = Dispatchers.Unconfined,
        tellyportSource = source,
    ).also { idle() }

    private fun app(viewModel: LauncherViewModel, packageName: String) =
        viewModel.uiState.value.filteredApps.single { it.packageName == packageName }

    private fun seedApps() {
        seedApp("Mail", MAIL)
        seedApp("Stream", STREAM)
    }

    private fun seedApp(label: String, packageName: String) {
        val resolveInfo = ResolveInfo().apply {
            nonLocalizedLabel = label
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
                name = "$packageName.LaunchActivity"
            }
        }
        @Suppress("DEPRECATION")
        shadowOf(context.packageManager).addResolveInfoForIntent(launcherIntent, resolveInfo)
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private companion object {
        const val MAIL = "com.example.mail"
        const val STREAM = "com.example.stream"
    }
}
