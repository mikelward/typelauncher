package app.typelauncher

import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import com.mikelward.androidlog.OFF_DEVICE_PLACEHOLDER
import com.mikelward.androidlog.formatLogMessage
import com.mikelward.androidlog.sensitive
import java.time.ZoneId
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LauncherDebugLogTest {
    private lateinit var previousZone: TimeZone

    @Before
    fun resetBuffer() {
        LauncherDebugLog.resetForTest()
        previousZone = TimeZone.getDefault()
    }

    @After
    fun restoreZone() {
        TimeZone.setDefault(previousZone)
    }

    @Test
    fun snapshotIsEmptyAfterReset() {
        assertEquals(emptyList<String>(), LauncherDebugLog.entriesForTest())
        assertEquals(emptyList<String>(), LauncherDebugLog.pinnedSnapshot())
    }

    @Test
    fun iconCacheStatsAreRecordedAsOneBufferedLine() {
        // Buffered, not logcat-only: this is the copy that reaches the file
        // behind the next report's "Previous run" section, which is the only
        // place a crashed run's cache behavior can still be read (Codex on PR
        // #689). The per-lookup counters that used to carry it are logcat-only
        // now, so if this line stopped being an `event` the fact would go with
        // it, silently.
        AppIconLoader.logCacheStats()

        val line = LauncherDebugLog.snapshot().single { it.contains("AppIconLoader cache stats") }
        assertTrue(line, line.contains("entries="))
        assertTrue(line, line.contains("bytes="))
        assertTrue(line, line.contains("hits="))
        assertTrue(line, line.contains("misses="))
    }

    @Test
    fun eventsAndWarningsAreCapturedInOrder() {
        LauncherDebugLog.event("first event")
        LauncherDebugLog.warning("a warning", IllegalStateException("boom"))
        LauncherDebugLog.event("third event")

        val snapshot = LauncherDebugLog.entriesForTest()
        assertEquals(3, snapshot.size)
        assertTrue(snapshot[0].contains(" D first event"))
        assertTrue(snapshot[1].contains(" W a warning"))
        assertTrue(snapshot[1].contains("IllegalStateException: boom"))
        assertTrue(snapshot[2].contains(" D third event"))
    }

    @Test
    fun traceLinesAreNotCapturedInTheBugReportBuffer() {
        LauncherDebugLog.event("kept event")
        LauncherDebugLog.trace("iconTile com.example sizePx=89 adaptive")
        LauncherDebugLog.trace("dynamicCalendarIcon: com.example resolved=true")

        // trace() is logcat-only: it must never reach the ring buffer the
        // bug report dumps, so the per-icon icon firehose can't evict the
        // lifecycle/state context that buffer exists to capture.
        val snapshot = LauncherDebugLog.entriesForTest()
        assertEquals(1, snapshot.size)
        assertTrue(snapshot[0].contains(" D kept event"))
    }

    // A launcher builds SENDTO intents straight from a contact's phone number
    // and email address, and every event() line is mirrored to Crashlytics as a
    // breadcrumb — so an un-redacted `data=` uploads somebody's contacts off the
    // device on the next crash. The scheme is the whole diagnostic value.
    @Test
    fun opaqueUriKeepsOnlyItsScheme() {
        assertEquals("smsto:\u2026", Uri.fromParts("smsto", "+15550100", null).redactedSummary())
        assertEquals("mailto:\u2026", Uri.fromParts("mailto", "alice@example.com", null).redactedSummary())
        assertEquals("tel:\u2026", Uri.fromParts("tel", "+15550100", null).redactedSummary())
    }

    // The authority goes too: it carries any userinfo, and a content authority
    // names an installed app.
    @Test
    fun hierarchicalUriKeepsOnlyItsScheme() {
        assertEquals(
            "content:\u2026",
            Uri.parse("content://com.android.contacts/contacts/lookup/1234").redactedSummary(),
        )
        assertEquals(
            "market:\u2026",
            Uri.parse("market://details?id=com.example.app").redactedSummary(),
        )
        val summary = Uri.parse("https://alice:secret@example.com/inbox").redactedSummary()
        assertEquals("https:\u2026", summary)
        assertTrue("credentials must never reach the log", !summary.contains("alice"))
    }

    @Test
    fun uriWithNothingToRedactIsReportedWhole() {
        assertEquals("null", (null as Uri?).redactedSummary())
        assertEquals("content:", Uri.parse("content:").redactedSummary())
    }

    @Test
    fun intentSummaryRedactsItsData() {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", "+15550100", null))

        val summary = intent.logSummary()

        assertTrue(summary.full.contains("data=smsto:\u2026"))
        assertTrue("the dialed number must never reach the log", !summary.full.contains("5550100"))
        assertTrue("nor the mirrored copy", !summary.mirrored.contains("5550100"))
    }


    // The component and package name the user's installed apps, so they stay on
    // the device; the action, flags and the data URI's scheme are what a failed
    // launch is diagnosed from and ride along.
    @Test
    fun intentSummaryWithholdsAppIdentityFromTheMirrorButKeepsTheAction() {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", "+15550100", null)).apply {
            `package` = "com.example.messages"
        }

        val summary = intent.logSummary()

        assertTrue(summary.full.contains("package=com.example.messages"))
        assertTrue("app identity must not reach Crashlytics", !summary.mirrored.contains("com.example.messages"))
        assertTrue("the action is the diagnostic value", summary.mirrored.contains("action=android.intent.action.SENDTO"))
        assertTrue(summary.mirrored.contains("data=smsto:\u2026"))
    }

    // MainActivity is exported, so a third-party app picks the action,
    // categories, extra keys and scheme on any intent it sends. Those are fixed
    // vocabulary only on intents the launcher builds itself.
    @Test
    fun aCallerChosenActionIsWithheldWhileAFrameworkOneIsKept() {
        val hostile = Intent("com.example.mail.ACTION_SECRET").apply {
            addCategory("com.example.mail.CATEGORY_SECRET")
            putExtra("com.example.mail.EXTRA_SECRET", 1)
        }

        val summary = hostile.logSummary()

        assertTrue("the on-device log keeps it", summary.full.contains("com.example.mail.ACTION_SECRET"))
        assertTrue("a caller-chosen action can name a package", !summary.mirrored.contains("com.example.mail"))
        // The shape survives even though the names do not.
        assertTrue(summary.mirrored.contains("$OFF_DEVICE_PLACEHOLDER=Integer"))

        val framework = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_HOME) }

        assertTrue(framework.logSummary().mirrored.contains("android.intent.action.MAIN"))
        assertTrue(framework.logSummary().mirrored.contains("android.intent.category.HOME"))
    }

    // A namespace-prefix test would wave this through: nothing stops a caller
    // naming its action under `android.`, so membership has to be exact.
    @Test
    fun aSpoofedFrameworkNamespaceIsStillWithheld() {
        val spoofed = Intent("android.alice@example.com").apply {
            addCategory("androidx.bob@example.com")
            putExtra("app.typelauncher.carol@example.com", 1)
        }

        val mirrored = spoofed.logSummary().mirrored

        assertTrue("a prefix is not a namespace claim", !mirrored.contains("alice@example.com"))
        assertTrue(!mirrored.contains("bob@example.com"))
        assertTrue(!mirrored.contains("carol@example.com"))
    }

    @Test
    fun aCustomSchemeIsWithheldWhileAStandardOneIsKept() {
        val custom = Intent(Intent.ACTION_VIEW, Uri.parse("com-example-mail://open"))
        assertTrue(!custom.logSummary().mirrored.contains("com-example-mail"))

        val standard = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/x"))
        assertTrue(standard.logSummary().mirrored.contains("data=https:"))
    }

    // This is a type-to-search launcher: keys pressed on the home screen are
    // the query, so a run of key codes in a crash report reconstructs what
    // someone typed.
    @Test
    fun keyEventSummaryWithholdsWhichKeyFromTheMirror() {
        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)

        val summary = event.logSummary()

        assertTrue(summary.full.contains("keyCode=${KeyEvent.KEYCODE_A}"))
        assertTrue("keystrokes are search history", !summary.mirrored.contains("keyCode=${KeyEvent.KEYCODE_A}"))
        assertTrue("timing still rides along", summary.mirrored.contains("repeat=0"))
    }

    // The trap this exists for: the key handlers log the key code *twice* —
    // once as a top-level argument and once inside the summary. Redacting only
    // the summary leaves the Int argument to sail through on the type rule, so
    // the breadcrumb sequence still reconstructs the query. Both have to be
    // withheld, and a future edit that unwraps either fails here.
    @Test
    fun theKeyCodeIsWithheldFromEveryArgumentNotJustTheSummary() {
        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)

        val line = formatLogMessage(
            "MainActivity.onKeyDown keyCode=%s event=%s",
            arrayOf(sensitive(KeyEvent.KEYCODE_A), event.debugSummary()),
            leavingDevice = true,
        )

        assertTrue(
            "a run of key codes reconstructs the user's query",
            !line.contains(KeyEvent.KEYCODE_A.toString()),
        )
    }

    // The logger renders a type it doesn't know as its class name, which R8 then
    // shortens: a release bug report read `startActivity intent=zq2`, saying
    // nothing about what was started.
    @Test
    fun aLoggedIntentIsReadableOnDeviceAndWithheldOffIt() {
        val call = "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse("content://com.android.contacts/data/4321"), call)
            .setPackage("com.whatsapp")

        fun line(leavingDevice: Boolean) =
            formatLogMessage("startActivity intent=%s", arrayOf(intent.debugSummary()), leavingDevice)

        val onDevice = line(leavingDevice = false)
        assertTrue(onDevice, onDevice.contains("action=android.intent.action.VIEW"))
        assertTrue(onDevice, onDevice.contains("package=com.whatsapp"))
        assertTrue(onDevice, onDevice.contains("type=$call"))
        assertTrue("the contact's row id stays out of the log", !onDevice.contains("4321"))
        assertEquals("startActivity intent=$OFF_DEVICE_PLACEHOLDER", line(leavingDevice = true))
        assertTrue("the MIME type names an app", !intent.logSummary().mirrored.contains("whatsapp"))
    }

    @Test
    fun timestampsAreIsoWithTheOffset() {
        // A fixed instant and an explicit zone: the format itself, with nothing
        // depending on when or where the test runs.
        assertEquals(
            "2023-11-15T09:13:20.000+11:00",
            formatLogTimestamp(1_700_000_000_000L, ZoneId.of("Australia/Sydney")),
        )
        // Rendered in the zone asked for, not in one baked in anywhere.
        assertEquals(
            "2023-11-14T17:13:20.000-05:00",
            formatLogTimestamp(1_700_000_000_000L, ZoneId.of("America/New_York")),
        )
    }
}
