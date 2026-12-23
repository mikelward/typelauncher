package app.typelauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.hypot

class ManifestUnitTest {
    @Test
    fun mainActivity_manifestHasLauncherFlagsAndCalendarPermission() {
        val manifest = parseManifest()
        val application = manifest.getElementsByTagName("application").item(0)
        val activity = manifest.getElementsByTagName("activity").item(0)
        val queries = manifest.getElementsByTagName("queries").item(0).elementChildren()
        val queryIntents = queries.filter { it.nodeName == "intent" }
        val applicationAttrs = application.attributes
        val attrs = activity.attributes
        val permissions = manifest.getElementsByTagName("uses-permission")
        val names = (0 until permissions.length)
            .map { index -> permissions.item(index).attributes.getNamedItem("android:name").nodeValue }

        assertEquals("\${launcherIcon}", applicationAttrs.getNamedItem("android:icon").nodeValue)
        assertEquals("\${launcherRoundIcon}", applicationAttrs.getNamedItem("android:roundIcon").nodeValue)
        assertEquals("\${appLabel}", applicationAttrs.getNamedItem("android:label").nodeValue)
        assertEquals("true", attrs.getNamedItem("android:clearTaskOnLaunch").nodeValue)
        assertEquals("true", attrs.getNamedItem("android:excludeFromRecents").nodeValue)
        assertEquals("singleTask", attrs.getNamedItem("android:launchMode").nodeValue)
        // stateNotNeeded must be declared. AOSP reads it in one place,
        // ActivityRecord.handleAppDied, which force-removes an activity from
        // history when its process died holding no saved state unless the flag
        // is set. An activity holds no saved state precisely while it is
        // resumed and visible, so without the flag a launcher killed while on
        // screen loses its activity record and stays gone until started by
        // hand.
        //
        // The documented contract is wider than that one implementation: it
        // permits the system to skip onSaveInstanceState and pass onCreate a
        // null bundle, and an OEM framework may. So the flag is taken on the
        // trade, not on the assurance that the bundle always survives — an
        // icon-pick or widget-configure result in flight at the kill can be
        // dropped. Three things bound that. The exposure is one pick the user
        // repeats, not corrupted state. A skipping implementation would break
        // AOSP's own Launcher3, which declares this flag and keeps its pending
        // widget-add args in instance state — so one is unlikely to be
        // shipping. And in the case the flag actually changes, the bundle is
        // null either way; without the flag the activity is lost as well.
        //
        // That is what 50165c1b, which removed the flag to protect those
        // flows, weighed wrongly: it traded the launcher's survival for a
        // recovery that the same process death breaks regardless.
        assertEquals("true", attrs.getNamedItem("android:stateNotNeeded").nodeValue)
        assertEquals("stateAlwaysVisible|adjustResize", attrs.getNamedItem("android:windowSoftInputMode").nodeValue)
        // Two queried intents: launchable activities (the app list), and home
        // activities (so the home-resolution diagnostic can see the full
        // candidate list rather than a visibility-filtered one, which would
        // make another launcher indistinguishable from the system chooser).
        assertEquals(listOf("intent", "intent", "package", "package"), queries.map { it.nodeName })
        // Two queried packages: AICore, so Settings can offer AI sorting
        // without calling ML Kit before the user opts in, and Tellyport, so it
        // can offer "Open apps with Tellyport" and reach Tellyport's app list.
        assertEquals(
            listOf("com.google.android.aicore", "tv.tellyport"),
            queries.filter { it.nodeName == "package" }.map { it.attributes.getNamedItem("android:name").nodeValue },
        )
        assertEquals(
            listOf("android.intent.category.LAUNCHER", "android.intent.category.HOME"),
            queryIntents.map { intent ->
                val elements = intent.elementChildren()
                assertEquals("action", elements[0].nodeName)
                assertEquals(
                    "android.intent.action.MAIN",
                    elements[0].attributes.getNamedItem("android:name").nodeValue,
                )
                assertEquals("category", elements[1].nodeName)
                elements[1].attributes.getNamedItem("android:name").nodeValue
            },
        )
        assertTrue(names.contains("android.permission.READ_CALENDAR"))
        assertTrue(names.contains("tv.tellyport.permission.OPEN_APPS"))
    }

    @Test
    fun launcherIcon_manifestPlaceholdersBadgeTheDebugBuildType() {
        val buildFile = File("build.gradle.kts").readText()

        // One icon per build type, keyed on the build type and nothing else.
        // There used to be a third, a DEV badge for anything built outside CI,
        // so the machine that compiled an artifact decided how it was branded.
        assertTrue(buildFile.contains("val releaseLauncherIcon = \"@mipmap/ic_launcher\""))
        assertTrue(buildFile.contains("val debugLauncherIcon = \"@mipmap/ic_launcher_debug\""))
        assertFalse(buildFile.contains("releaseLauncherIcon = if (isCiBuild)"))
        assertFalse(buildFile.contains("debugLauncherIcon = if (isCiBuild)"))
        assertTrue(buildFile.contains("manifestPlaceholders[\"launcherIcon\"] = releaseLauncherIcon"))
        assertTrue(buildFile.contains("manifestPlaceholders[\"launcherIcon\"] = debugLauncherIcon"))
        assertTrue(buildFile.contains("manifestPlaceholders[\"launcherRoundIcon\"] = releaseLauncherRoundIcon"))
        assertTrue(buildFile.contains("manifestPlaceholders[\"launcherRoundIcon\"] = debugLauncherRoundIcon"))
    }

    @Test
    fun `appLabel names the debug build type`() {
        val buildFile = File("build.gradle.kts").readText()

        // The release build keeps the localized name; the debug build says
        // which build it is, so two co-installed copies are distinguishable in
        // the app list and the home-role picker. Keyed on the build type, not
        // on where it was compiled.
        assertTrue(buildFile.contains("val releaseAppLabel = \"@string/app_name\""))
        assertTrue(buildFile.contains("val debugAppLabel = \"Type Launcher Debug\""))
        assertFalse(buildFile.contains("releaseAppLabel = if (isCiBuild)"))
        assertFalse(buildFile.contains("debugAppLabel = if (isCiBuild)"))
        assertTrue(buildFile.contains("manifestPlaceholders[\"appLabel\"] = releaseAppLabel"))
        assertTrue(buildFile.contains("manifestPlaceholders[\"appLabel\"] = debugAppLabel"))
    }

    @Test
    fun `the debug build gets one application ID and never gets Firebase`() {
        val buildFile = File("build.gradle.kts").readText()

        // One suffix, every environment. It was `.debug` in CI and `.dev`
        // locally so the two could co-install, but CI has built no debug APK
        // since the build job moved to the release variant, so the split had
        // nothing left to distinguish.
        assertTrue(buildFile.contains("val debugApplicationIdSuffix = \".debug\""))
        assertTrue(buildFile.contains("applicationIdSuffix = debugApplicationIdSuffix"))
        assertTrue(buildFile.contains("val debugApplicationId = \"app.typelauncher\$debugApplicationIdSuffix\""))

        // The debug variant never gets Firebase, unconditionally. This used to
        // key on whether the debug applicationId was a registered client, which
        // made dormancy an accident of what a developer had not registered, and
        // exempted CI entirely -- where testDebugUnitTest runs the unit and
        // Robolectric suites against this very variant.
        assertTrue(buildFile.contains("\"processDebugGoogleServices\","))
        assertFalse(buildFile.contains("if (!isCiBuild && !firebaseConfig.contains("))
        // Disabling the task leaves its earlier output in place, which the
        // resource merge would package into the debug APK -- so the stale
        // directory is purged ahead of the merge.
        assertTrue(buildFile.contains("purgeDebugGoogleServicesResources"))
        assertTrue(buildFile.contains("dependsOn(purgeForeignFirebaseResources)"))
        // installAndRun uninstalls and launches by package name, so it has to
        // follow the suffix rather than hardcode one.
        assertTrue(buildFile.contains("applicationId.set(debugApplicationId)"))
        assertFalse(buildFile.contains("DEBUG_APPLICATION_ID"))
    }

    @Test
    fun `the badged labels stay out of the translation pipeline`() {
        // They are manifest literals, never string resources, so no locale ever
        // has to carry "Dev" / "Debug" and no MissingTranslation lint applies.
        val baseStrings = File("src/main/res/values/strings.xml").readText()

        assertTrue(baseStrings.contains("<string name=\"app_name\">Type Launcher</string>"))
        assertFalse(baseStrings.contains("Type Launcher Dev"))
        assertFalse(baseStrings.contains("Type Launcher Debug"))
    }

    @Test
    fun launcherIcon_badgedResourcesShareOneScheme() {
        // The DEV and DEBUG badges are one scheme: same mark scale and lift, same
        // bar, same lettering group and baseline, same colors, same typeface and
        // cap height — only the word differs.
        listOf("local" to "DEV", "debug" to "DEBUG").forEach { (slug, word) ->
            val icon = File("src/main/res/mipmap-anydpi/ic_launcher_$slug.xml").readText()
            val roundIcon = File("src/main/res/mipmap-anydpi/ic_launcher_round_$slug.xml").readText()
            val foreground = File("src/main/res/drawable/ic_launcher_foreground_$slug.xml").readText()
            val monochrome = File("src/main/res/drawable/ic_launcher_monochrome_$slug.xml").readText()

            listOf(icon, roundIcon).forEach { adaptive ->
                assertTrue(adaptive.contains("@drawable/ic_launcher_background"))
                assertTrue(adaptive.contains("@drawable/ic_launcher_foreground_$slug"))
                assertTrue(adaptive.contains("@drawable/ic_launcher_monochrome_$slug"))
            }
            assertTrue(foreground.contains("reading \"$word\""))
            listOf(foreground, monochrome).forEach { drawable ->
                assertTrue(drawable.contains("android:scaleX=\"0.7\""))
                assertTrue(drawable.contains("android:translateY=\"-12\""))
                assertTrue(drawable.contains("android:scaleX=\"1.5\""))
                assertTrue(drawable.contains("android:translateY=\"68.5\""))
            }
            // The bar sits inside the safe zone (top at y64) rather than the
            // cropped bottom ring.
            assertTrue(foreground.contains("M0,64 H108 V108 H0 Z"))
            assertTrue(foreground.contains("#FFC107"))
            assertTrue(foreground.contains("#1A1A1A"))
            // The themed-icon tint would flatten a second opaque color, so the
            // monochrome badge punches the letters out of the bar instead.
            assertTrue(monochrome.contains("android:fillType=\"evenOdd\""))
        }
    }

    @Test
    fun launcherIcon_badgeLetteringStaysInsideTheSafeCircle() {
        // A badge the launcher crops is worse than no badge — the icon then just
        // looks like the real one — and the crop only shows on a device with a
        // circular mask, which no test here can render. So the geometry is
        // checked against the 66dp safe circle directly, in the resource where it
        // is authored. "DEBUG" is five letters in the bar that holds three, so
        // this is what bounds its cap height.
        val safeRadius = 33.0
        listOf(
            "ic_launcher_foreground_local.xml",
            "ic_launcher_foreground_debug.xml",
        ).forEach { file ->
            val lettering = letteringPaths(File("src/main/res/drawable/$file"), "#1A1A1A")

            assertTrue("no lettering found in $file", lettering.isNotEmpty())
            lettering.forEach { (transform, data) ->
                pathPoints(data).forEach { (localX, localY) ->
                    val x = transform.scaleX * localX + transform.translateX
                    val y = transform.scaleY * localY + transform.translateY
                    val reach = hypot(x - 54.0, y - 54.0)
                    assertTrue(
                        "$file lettering reaches ${reach.toInt()} of the " +
                            "${safeRadius.toInt()}-unit safe circle — a launcher mask will crop it",
                        reach <= safeRadius,
                    )
                }
            }
        }
    }

    @Test
    fun mainActivity_sourceUsesComposeMaterialThemeAndLifecycleState() {
        val mainActivitySource = File("src/main/java/app/typelauncher/MainActivity.kt").readText()
        val typeLauncherAppSource = File("src/main/java/app/typelauncher/ui/TypeLauncherApp.kt").readText()
        val homeScreenSource = File("src/main/java/app/typelauncher/ui/HomeScreen.kt").readText()
        val launcherFilterFieldSource = File("src/main/java/app/typelauncher/ui/LauncherFilterField.kt").readText()
        val themeSource = File("src/main/java/app/typelauncher/ui/TypeLauncherTheme.kt").readText()
        val viewModelSource = File("src/main/java/app/typelauncher/LauncherViewModel.kt").readText()

        assertTrue(mainActivitySource.contains("setContent"))
        assertTrue(themeSource.contains("MaterialTheme"))
        assertTrue(typeLauncherAppSource.contains("Scaffold"))
        assertTrue(homeScreenSource.contains("Card"))
        assertTrue(homeScreenSource.contains("LauncherFilterField"))
        assertTrue(launcherFilterFieldSource.contains("OutlinedTextField"))
        assertTrue(typeLauncherAppSource.contains("collectAsStateWithLifecycle"))
        assertTrue(viewModelSource.contains("ViewModel"))
        assertTrue(themeSource.contains("dynamicLightColorScheme"))
        // The agenda path routes through the organizer as loadAgendaEvents'
        // default `organize` parameter (a function reference, since the search
        // index passes forSearch through the same seam).
        assertTrue(viewModelSource.contains("AgendaEventOrganizer::forNow"))
        assertTrue(mainActivitySource.contains("onWindowFocusChanged"))
        assertTrue(mainActivitySource.contains("onTrimMemory"))
        assertTrue(typeLauncherAppSource.contains("LauncherDebugLog.event"))
        assertTrue(viewModelSource.contains("loadInstalledApps complete"))
    }

    /**
     * The lettering paths of a badge foreground, each paired with the transform
     * of the group holding it — both badges author their glyphs inside a
     * 1.5x-scaled group, so that has to be applied before measuring reach.
     */
    private fun letteringPaths(source: File, letterColor: String): List<Pair<GroupTransform, String>> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(source)
        val paths = document.getElementsByTagName("path")
        return (0 until paths.length)
            .map { paths.item(it) as Element }
            .filter { it.getAttribute("android:fillColor") == letterColor }
            .map { path ->
                val parent = path.parentNode as Element
                val transform = if (parent.tagName == "group") {
                    GroupTransform(
                        parent.getAttribute("android:scaleX").toDoubleOrNull() ?: 1.0,
                        parent.getAttribute("android:scaleY").toDoubleOrNull() ?: 1.0,
                        parent.getAttribute("android:translateX").toDoubleOrNull() ?: 0.0,
                        parent.getAttribute("android:translateY").toDoubleOrNull() ?: 0.0,
                    )
                } else {
                    GroupTransform(1.0, 1.0, 0.0, 0.0)
                }
                transform to path.getAttribute("android:pathData")
            }
    }

    /**
     * Every on- and off-curve coordinate in [data]. For a quadratic or cubic
     * segment the control points bound the drawn curve from outside, so a point
     * set inside the safe circle proves the ink is too.
     */
    private fun pathPoints(data: String): List<Pair<Double, Double>> {
        val points = mutableListOf<Pair<Double, Double>>()
        var x = 0.0
        var y = 0.0
        Regex("[A-Za-z][^A-Za-z]*").findAll(data).forEach { segment ->
            val command = segment.value.first()
            val numbers = Regex("-?\\d+(?:\\.\\d+)?").findAll(segment.value)
                .map { it.value.toDouble() }
                .toList()
            require(command.isUpperCase()) { "relative command '$command' is not handled" }
            when (command) {
                'Z' -> Unit
                'H' -> numbers.forEach { x = it; points += x to y }
                'V' -> numbers.forEach { y = it; points += x to y }
                else -> numbers.chunked(2).forEach { pair ->
                    x = pair[0]
                    y = pair[1]
                    points += x to y
                }
            }
        }
        return points
    }

    private data class GroupTransform(
        val scaleX: Double,
        val scaleY: Double,
        val translateX: Double,
        val translateY: Double,
    )

    @Test
    fun `every Firebase SDK is switched off in the manifest`() {
        // Firebase auto-initializes from a `ContentProvider` before
        // `Application.onCreate`, so an SDK with no manifest default decides
        // for itself whether to collect — and can record and upload before the
        // asynchronous consent read has even happened. The runtime setters are
        // what turn collection on; these are what stop it starting.
        //
        // Analytics landed without its default and nothing here caught it
        // (Codex, PR #702). A hard-coded set does not fix that, which is the
        // second half of the same finding: a set written when there were two
        // SDKs would not have failed when the third arrived, because nothing
        // ties the list to what the build actually depends on. So the expected
        // switches are **derived from the declared Firebase dependencies** —
        // add one to `app/build.gradle.kts` and this test demands to know its
        // switch, rather than quietly continuing to check the old three.
        //
        // The name mapping stays explicit because it is not mechanical
        // (`firebase-perf` guards `firebase_performance_collection_enabled`),
        // but an unmapped dependency fails here instead of passing silently.
        val switchFor = mapOf(
            "analytics" to "firebase_analytics_collection_enabled",
            "crashlytics" to "firebase_crashlytics_collection_enabled",
            "perf" to "firebase_performance_collection_enabled",
        )
        val declared = File("build.gradle.kts").readLines()
            // Commented-out lines are not dependencies, and failing on one
            // would send the next reader looking for a manifest switch that
            // nothing needs.
            .filterNot { it.trimStart().startsWith("//") }
            .flatMap { line ->
                Regex("""libs\.firebase\.([a-zA-Z]+)""").findAll(line).map { it.groupValues[1] }
            }
            .filter { it != "bom" }
            .toSet()
        assertTrue(
            "no Firebase dependencies found — the parse broke, not the build",
            declared.isNotEmpty(),
        )
        assertEquals(
            "a Firebase SDK is declared with no known collection switch: add it to " +
                "switchFor and give it a manifest default",
            emptySet<String>(),
            declared - switchFor.keys,
        )
        val expected = declared.map { switchFor.getValue(it) }.toSet()
        val application = parseManifest().getElementsByTagName("application").item(0)
        val metaData = application.elementChildren()
            .filter { it.tagName == "meta-data" }
            .associate {
                it.getAttribute("android:name") to it.getAttribute("android:value")
            }

        assertEquals(
            "every Firebase collection switch must be declared and default off",
            expected.associateWith { "false" },
            metaData.filterKeys { it in expected },
        )
        // The advertising ID is a separate switch from collection, and its
        // absence would not show up above.
        assertEquals(
            "false",
            metaData["google_analytics_adid_collection_enabled"],
        )
    }

    private fun parseManifest() = DocumentBuilderFactory.newInstance()
        .newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

    private fun Node.elementChildren(): List<Element> = (0 until childNodes.length)
        .map { childNodes.item(it) }
        .filterIsInstance<Element>()
}
