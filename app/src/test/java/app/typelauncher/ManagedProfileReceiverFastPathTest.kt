package app.typelauncher

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.Looper
import android.os.Parcel
import android.os.UserHandle
import androidx.test.core.app.ApplicationProvider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies the `managedProfileReceiver` fast-path: `ACTION_MANAGED_PROFILE_UNAVAILABLE`,
 * `ACTION_MANAGED_PROFILE_AVAILABLE`, and `ACTION_MANAGED_PROFILE_UNLOCKED` immediately flip
 * `isQuietMode` and `isWorkProfileActive` before `scheduleReload`'s IO load finishes, and
 * honor `Intent.EXTRA_USER` scoping when present.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ManagedProfileReceiverFastPathTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    @After
    fun clearPrefs() {
        listOf("docked_apps", "work_docked_apps", "dock_settings", "app_launch_stats", "app_metadata")
            .forEach { name ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
    }

    @Test
    fun broadcastsImmediatelyFlipWorkProfileStateBeforeReloadFinishes() {
        val io = GateableDispatcher()
        seedApp(label = "Mail", packageName = "app.mail")
        val viewModel = LauncherViewModel(
            app = ApplicationProvider.getApplicationContext(),
            workPackages = emptySet(),
            ioDispatcher = io,
        )
        idle()
        assertTrue(viewModel.uiState.value.isFreshAppLoadComplete)

        val workUser = workUserHandle(10)
        viewModel.addWorkProfileCopyForTest("app.mail", workUser)
        assertTrue(viewModel.uiState.value.isWorkProfileActive)
        assertTrue(viewModel.uiState.value.filteredApps.any { it.isWorkApp })

        // Hold back IO so `scheduleReload` cannot complete yet; any state change
        // observed below must come from the receiver's synchronous fast-path.
        io.hold = true

        context.sendBroadcast(Intent(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE))
        idle()
        assertFalse(
            "UNAVAILABLE must hide the work profile before the async reload finishes",
            viewModel.uiState.value.isWorkProfileActive,
        )
        assertFalse(viewModel.uiState.value.filteredApps.any { it.isWorkApp })

        context.sendBroadcast(Intent(Intent.ACTION_MANAGED_PROFILE_AVAILABLE))
        idle()
        assertTrue(
            "AVAILABLE must reactivate the work profile before the async reload finishes",
            viewModel.uiState.value.isWorkProfileActive,
        )
        assertTrue(viewModel.uiState.value.filteredApps.any { it.isWorkApp })

        context.sendBroadcast(Intent(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE))
        idle()
        assertFalse(viewModel.uiState.value.isWorkProfileActive)

        context.sendBroadcast(Intent(Intent.ACTION_MANAGED_PROFILE_UNLOCKED))
        idle()
        assertTrue(
            "UNLOCKED must reactivate the work profile before the async reload finishes",
            viewModel.uiState.value.isWorkProfileActive,
        )
        assertTrue(viewModel.uiState.value.filteredApps.any { it.isWorkApp })
    }

    @Test
    fun extraUserScopesFastPathToMatchingProfile() {
        val io = GateableDispatcher()
        seedApp(label = "Mail", packageName = "app.mail")
        val viewModel = LauncherViewModel(
            app = ApplicationProvider.getApplicationContext(),
            workPackages = emptySet(),
            ioDispatcher = io,
        )
        idle()

        val workUser = workUserHandle(10)
        val otherUser = workUserHandle(99)
        viewModel.addWorkProfileCopyForTest("app.mail", workUser)
        assertTrue(viewModel.uiState.value.isWorkProfileActive)

        io.hold = true

        context.sendBroadcast(
            Intent(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE).putExtra(Intent.EXTRA_USER, otherUser),
        )
        idle()
        assertTrue(
            "Broadcast for another user must not pause this work profile",
            viewModel.uiState.value.isWorkProfileActive,
        )

        context.sendBroadcast(
            Intent(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE).putExtra(Intent.EXTRA_USER, workUser),
        )
        idle()
        assertFalse(
            "Broadcast for the matching user must pause this work profile immediately",
            viewModel.uiState.value.isWorkProfileActive,
        )

        context.sendBroadcast(
            Intent(Intent.ACTION_MANAGED_PROFILE_AVAILABLE).putExtra(Intent.EXTRA_USER, otherUser),
        )
        idle()
        assertFalse(
            "AVAILABLE for another user must not unpause this work profile",
            viewModel.uiState.value.isWorkProfileActive,
        )

        context.sendBroadcast(
            Intent(Intent.ACTION_MANAGED_PROFILE_AVAILABLE).putExtra(Intent.EXTRA_USER, workUser),
        )
        idle()
        assertTrue(
            "AVAILABLE for the matching user must unpause this work profile immediately",
            viewModel.uiState.value.isWorkProfileActive,
        )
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

    private fun workUserHandle(userId: Int): UserHandle {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeInt(userId)
            parcel.setDataPosition(0)
            UserHandle.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs tasks immediately while `hold == false`, and queues them when `hold == true`. */
    private class GateableDispatcher : CoroutineDispatcher() {
        var hold = false
        private val pending = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (hold) {
                pending.addLast(block)
            } else {
                block.run()
            }
        }
    }
}
