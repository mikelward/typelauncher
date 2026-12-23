package app.typelauncher

import org.junit.Assert.assertEquals
import org.junit.Test

/** What a Settings switch does when Android grants, denies, or no longer prompts for a permission. */
class PermissionAskerTest {
    private val granted = mutableSetOf<String>()
    private val rationale = mutableSetOf<String>()
    private val remembered = mutableListOf<String>()
    private var settingsOpened = 0
    private val requested = mutableListOf<String>()
    private val turnedOn = mutableListOf<String>()
    private val switchedOn get() = turnedOn.count { it == SEARCH_CONTACTS }
    private val asker = newAsker()

    private fun newAsker() = PermissionAsker(
        openAppSettings = { settingsOpened++ },
        remember = { remembered += it },
        turnOn = { turnedOn += it },
    )

    private fun tap(permission: String = CONTACTS, switch: String = SEARCH_CONTACTS) =
        asker.ask(permission, switch, permission in granted, permission in rationale) { requested += permission }

    /** What MainActivity does on resume: check the permission, then report it. */
    private fun PermissionAsker.onResume() {
        val (permission, switch) = takeReturnFromSettings() ?: return
        onResult(switch, permission in granted)
    }

    @Test
    fun alreadyGrantedTurnsTheSwitchOnWithoutAsking() {
        asker.load(emptySet())
        granted += CONTACTS

        tap()

        assertEquals(1, switchedOn)
        assertEquals(emptyList<String>(), requested)
    }

    @Test
    fun theFirstTapAsksAndRemembersAsking() {
        asker.load(emptySet())

        tap()

        assertEquals(listOf(CONTACTS), requested)
        assertEquals(listOf(CONTACTS), remembered)
        assertEquals(0, settingsOpened)
    }

    @Test
    fun aGrantAtThePromptTurnsTheSwitchOn() {
        asker.onResult(SEARCH_CONTACTS, granted = true)
        assertEquals(1, switchedOn)

        asker.onResult(SEARCH_CONTACTS, granted = false)
        assertEquals(1, switchedOn)
    }

    @Test
    fun afterOneDenialItAsksAgain() {
        // Denied once: Android offers a rationale and will prompt again.
        asker.load(setOf(CONTACTS))
        rationale += CONTACTS

        tap()

        assertEquals(listOf(CONTACTS), requested)
        assertEquals(0, settingsOpened)
    }

    @Test
    fun whenAndroidWontPromptItOpensAppSettings() {
        // Denied twice: no rationale, and a request would be refused unseen.
        asker.load(setOf(CONTACTS))

        tap()

        assertEquals(1, settingsOpened)
        assertEquals(emptyList<String>(), requested)
        assertEquals(0, switchedOn)
    }

    @Test
    fun askedInThisSessionCountsBeforeTheStoredListReloads() {
        asker.load(emptySet())
        tap()
        // Denied twice at the prompt; the next tap goes to settings.
        tap()

        assertEquals(1, settingsOpened)
    }

    @Test
    fun beforeTheListLoadsATapAsksAsBefore() {
        tap()

        assertEquals(listOf(CONTACTS), requested)
        assertEquals(0, settingsOpened)
    }

    @Test
    fun allowingItInSettingsTurnsTheSwitchOnOnReturn() {
        asker.load(setOf(CONTACTS))
        tap()
        asker.onPause() // Settings opens.
        granted += CONTACTS
        asker.onResume()

        assertEquals(1, switchedOn)
        // Only once: a later resume doesn't turn it on again.
        asker.onPause()
        asker.onResume()
        assertEquals(1, switchedOn)
    }

    @Test
    fun comingBackWithoutAllowingItLeavesTheSwitchOff() {
        asker.load(setOf(CONTACTS))
        tap()
        asker.onPause()
        asker.onResume()
        assertEquals(0, switchedOn)

        // Nor does allowing it later, after the user has come back.
        granted += CONTACTS
        asker.onPause()
        asker.onResume()
        assertEquals(0, switchedOn)
    }

    @Test
    fun aResumeBeforeLeavingForSettingsDoesNotEndTheWait() {
        asker.load(setOf(CONTACTS))
        tap()
        asker.onResume()
        asker.onPause()
        granted += CONTACTS
        asker.onResume()

        assertEquals(1, switchedOn)
    }

    @Test
    fun anotherSwitchTappedMeanwhileReplacesTheWait() {
        asker.load(setOf(CONTACTS))
        tap()
        rationale += CAMERA
        tap(CAMERA, DIM_WHEN_IDLE)
        asker.onPause()
        granted += CONTACTS
        asker.onResume()

        assertEquals(0, switchedOn)
    }

    @Test
    fun aWaitSavedWithTheActivityTurnsTheSwitchOnAfterRecreation() {
        asker.load(setOf(CONTACTS))
        tap()
        asker.onPause() // Settings opens; the activity is then saved and destroyed.
        val (permission, switch) = asker.waitingState!!

        val recreated = newAsker()
        recreated.restoreWaiting(permission, switch)
        granted += CONTACTS
        recreated.onResume()

        assertEquals(listOf(SEARCH_CONTACTS), turnedOn)
    }

    @Test
    fun nothingIsSavedWhenNoSwitchIsWaiting() {
        asker.load(emptySet())
        tap()

        assertEquals(null, asker.waitingState)
    }

    private companion object {
        const val SEARCH_CONTACTS = "search_contacts"
        const val DIM_WHEN_IDLE = "dim_when_idle"
        const val CONTACTS = "android.permission.READ_CONTACTS"
        const val CAMERA = "android.permission.CAMERA"
    }
}
