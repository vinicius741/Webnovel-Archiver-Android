package com.vinicius741.webnovelarchiver.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Source and config scans for rules that used to live only in AGENTS.md prose. */
class GuardrailsTest {
    private val root = File("src/main/java/com/vinicius741/webnovelarchiver")

    private fun kotlinFiles(dir: String = "."): List<File> =
        File(root, dir).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun relative(file: File): String = file.relativeTo(root).invariantSeparatorsPath

    private fun codeLines(file: File): List<String> =
        file
            .readLines()
            .map { it.substringBefore("//") }
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }

    /** Covers are shown whole. Only the blurred backdrop behind a cover may crop. */
    @Test
    fun onlyTheBlurredBackdropCrops() {
        val offenders =
            kotlinFiles().filter { file -> codeLines(file).any { "CENTER_CROP" in it } }.map(::relative) -
                setOf("ui/BlurredBackdropView.kt")
        assertTrue("Covers are shown whole (FIT_CENTER), never CENTER_CROP: $offenders", offenders.isEmpty())
    }

    /**
     * NetworkClient carries the source-site machinery (Cloudflare interception, per-host pacing and
     * circuit breakers). OpenRouter and GitHub calls must not trip a novel site's breaker or wait in its queue.
     */
    @Test
    fun aiAndUpdateClientsStayOffTheSourceNetworkStack() {
        val offenders =
            (kotlinFiles("ai") + kotlinFiles("appupdate"))
                .filter { file -> codeLines(file).any { Regex("""\bNetworkClient\b""").containsMatchIn(it) } }
                .map(::relative)
        assertTrue("ai/ and appupdate/ use a plain OkHttp client, not source.network.NetworkClient: $offenders", offenders.isEmpty())
    }

    /** Self-updates go through the system installer from the browser download; Play Protect flags silent installers. */
    @Test
    fun noSilentSelfUpdate() {
        val manifests = File("src").walkTopDown().filter { it.name == "AndroidManifest.xml" }.toList()
        val permissions =
            manifests.filter { manifest ->
                val text = manifest.readText()
                "REQUEST_INSTALL_PACKAGES" in text || "UPDATE_PACKAGES_WITHOUT_USER_ACTION" in text
            }
        assertTrue("Do not request install permissions: $permissions", permissions.isEmpty())
        val installers = kotlinFiles().filter { file -> codeLines(file).any { "PackageInstaller" in it } }.map(::relative)
        assertTrue("Do not self-install with PackageInstaller: $installers", installers.isEmpty())
    }

    /** New detekt findings get fixed, not baselined; the file-shape rules stay off on purpose. */
    @Test
    fun detektBaselineOnlyShrinksAndShapeRulesStayOff() {
        val entries = Regex("<ID>").findAll(File("detekt-baseline.xml").readText()).count()
        assertTrue(
            "detekt-baseline.xml grew to $entries entries (baseline $DETEKT_BASELINE). Fix the finding instead.",
            entries <= DETEKT_BASELINE,
        )
        assertEquals(
            "detekt-baseline.xml shrank to $entries. Lower DETEKT_BASELINE in GuardrailsTest to $entries.",
            DETEKT_BASELINE,
            entries,
        )
        val config = File("detekt.yml").readText()
        listOf("TooManyFunctions", "LongParameterList", "ThrowsCount", "SpreadOperator", "MatchingDeclarationName").forEach { rule ->
            assertTrue(
                "$rule must stay inactive in detekt.yml (file shape is not a quality signal here; do not suppress it either)",
                Regex("""\n\s+$rule:\s*\n\s+active: false""").containsMatchIn(config),
            )
        }
    }

    /** Threads share one checkout; two concurrent compiles into app/build corrupt Kotlin's outputs. */
    @Test
    fun gradleWrapperKeepsTheBuildLock() {
        val wrapper = File("../gradlew").readText()
        assertTrue(
            "android/gradlew lost its flock build lock (re-add it after regenerating the wrapper)",
            "flock -n 9" in wrapper && "flock 9" in wrapper,
        )
    }

    /**
     * PendingIntents that differ only in extras are the same PendingIntent, so two notifications
     * sharing a request code open whichever route was set last.
     */
    @Test
    fun notificationRequestCodesAreUnique() {
        val call =
            Regex(
                """(?:openAppPendingIntent\(\s*|PendingIntent\.get(?:Activity|Service|Broadcast|ForegroundService)\(\s*[\w.@]+,\s*)(\w+)""",
            )
        val named = Regex("""\brequestCode\s*=\s*(\d{1,9})\b""")
        val constant = Regex("""const val (\w*REQUEST_CODE\w*)\s*=\s*(\d{1,9})\b""")
        val origins = mutableMapOf<Int, MutableSet<String>>()
        kotlinFiles().forEach { file ->
            val text = file.readText()
            val consts =
                Regex("""const val (\w+)\s*=\s*(\d{1,9})\b""").findAll(text).associate {
                    it.groupValues[1] to
                        it.groupValues[2].toInt()
                }

            fun add(
                value: Int,
                origin: String,
            ) = origins.getOrPut(value) { mutableSetOf() }.add("${relative(file)}:$origin")
            call.findAll(text).forEach { match ->
                val arg = match.groupValues[1]
                arg.toIntOrNull()?.let { add(it, "literal@${text.substring(0, match.range.first).count { c -> c == '\n' } + 1}") }
                consts[arg]?.let { add(it, arg) }
            }
            named.findAll(text).forEach {
                add(
                    it.groupValues[1].toInt(),
                    "requestCode@${text.substring(0, it.range.first).count { c ->
                        c == '\n'
                    } + 1}",
                )
            }
            constant.findAll(text).forEach { add(it.groupValues[2].toInt(), it.groupValues[1]) }
        }
        val clashes = origins.filterValues { it.size > 1 }
        assertTrue("found only ${origins.size} request codes; the scan no longer matches the code", origins.size >= 8)
        assertTrue("PendingIntent request codes must be unique app-wide:\n" + clashes.entries.joinToString("\n"), clashes.isEmpty())
    }

    private companion object {
        const val DETEKT_BASELINE = 11
    }
}
