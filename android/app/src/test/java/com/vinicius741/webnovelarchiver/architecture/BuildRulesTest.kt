package com.vinicius741.webnovelarchiver.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Build, packaging and release invariants that only a minified release or a phone install would otherwise reveal. */
class BuildRulesTest {
    private val buildGradle = File("build.gradle").readText()
    private val proguard = File("proguard-rules.pro").readText()
    private val sources = File("src/main/java/com/vinicius741/webnovelarchiver")
    private val pkg = "com.vinicius741.webnovelarchiver"

    private fun kotlinFiles(): Sequence<File> = sources.walkTopDown().filter { it.isFile && it.extension == "kt" }

    private fun relative(file: File): String = file.relativeTo(sources).invariantSeparatorsPath

    /** The release and beta workflows read these two literal lines with exactly these patterns. */
    @Test
    fun versionLinesStayParseableByTheReleaseWorkflows() {
        val names = Regex("""versionName '([A-Za-z0-9][A-Za-z0-9._-]*)'""").findAll(buildGradle).toList()
        val codes = Regex("""versionCode (\d+)""").findAll(buildGradle).toList()
        assertEquals("app/build.gradle needs exactly one literal versionName 'x.y.z' line", 1, names.size)
        assertEquals("app/build.gradle needs exactly one literal versionCode N line", 1, codes.size)
        val workflows = File("../../.github/workflows")
        if (workflows.isDirectory) {
            listOf("android-release.yml", "android-beta.yml").map { File(workflows, it) }.filter(File::isFile).forEach { workflow ->
                assertTrue(
                    "${workflow.name} no longer parses versionName with the pattern this test checks",
                    workflow.readText().contains("""versionName '([A-Za-z0-9][A-Za-z0-9._-]*)'"""),
                )
            }
        }
    }

    /** An APK with native code cannot install on a phone matching none of its ABIs. */
    @Test
    fun everyBuildTypeShipsBothPhoneAbis() {
        assertTrue(Regex("""def phoneAbis = \['arm64-v8a', 'armeabi-v7a']""").containsMatchIn(buildGradle))
        assertTrue(Regex("""def emulatorAbis = phoneAbis \+ \['x86_64']""").containsMatchIn(buildGradle))
        val buildTypes = Regex("""\n {8}(\w+) \{""").findAll(buildGradle.substringAfter("buildTypes {").substringBefore("\n    }\n"))
        val names = buildTypes.map { it.groupValues[1] }.toList()
        assertEquals(listOf("debug", "instrumentation", "release", "beta"), names)
        val abiLines =
            Regex(
                """ndk \{ abiFilters\(\*(phoneAbis|emulatorAbis)\) }""",
            ).findAll(buildGradle).map { it.groupValues[1] }.toList()
        assertEquals(
            "each build type sets its ABIs from phoneAbis/emulatorAbis",
            listOf("emulatorAbis", "emulatorAbis", "phoneAbis", "phoneAbis"),
            abiLines,
        )
    }

    /** sherpa-onnx's JNI reads Kotlin fields by name; R8 must not rename them. */
    @Test
    fun sherpaOnnxKeepsItsFields() {
        assertTrue(proguard.contains("-keep class com.k2fsa.sherpa.onnx.** { *; }"))
    }

    @Test
    fun noXmlLayoutsComposeOrDiFramework() {
        val layouts =
            File(
                "src",
            ).walkTopDown().filter { it.isDirectory && it.name.startsWith("layout") && it.parentFile.name == "res" }.toList()
        assertTrue("UI is built programmatically; remove XML layouts: $layouts", layouts.isEmpty())
        // Only what ships: the release runtime classpath (Compose's annotation artifact arrives transitively, and
        // AGP's test platform brings Dagger; neither is the app using Compose or a DI framework).
        val shipped =
            File("gradle.lockfile")
                .readLines()
                .filter { it.substringAfter('=').split(',').contains("releaseRuntimeClasspath") }
                .map { it.substringBefore('=') }
        val forbidden =
            Regex(
                """^(androidx\.compose\.(ui|foundation|material\d?|animation):|androidx\.activity:activity-compose|com\.google\.dagger:|io\.insert-koin:)""",
            )
        val found =
            shipped.filter { forbidden.containsMatchIn(it) } +
                listOf("org.jetbrains.kotlin.plugin.compose").filter { buildGradle.contains(it) }
        assertTrue("Compose and DI frameworks need an explicit architectural decision: $found", found.isEmpty())
    }

    /**
     * Gson reads persisted documents by reflection. In the minified release, R8 renames fields and drops
     * generic signatures of any class without a keep rule, so every type Gson reads must be kept.
     * Checks the classes named in Gson read calls; field types reached from them are covered by the
     * package-wide rules (domain.model.**).
     */
    @Test
    fun everyGsonReadTypeHasAKeepRule() {
        val read =
            Regex(
                """(?:fromJson|readJson|normalize)\s*(?:<[^>]*>)?\s*\([^()]*?(?:\([^()]*\)[^()]*?)*,\s*([A-Z]\w*(?:\.[A-Z]\w*)*)::class\.java""",
            )
        val typeToken = Regex("""TypeToken<([^()]*?)>\(\)""")
        val missing = mutableListOf<String>()
        val checked = mutableSetOf<String>()
        kotlinFiles().forEach { file ->
            val text = file.readText()
            val names =
                read.findAll(text).map { it.groupValues[1] } +
                    typeToken.findAll(text).flatMap { token -> Regex("""\b[A-Z]\w*""").findAll(token.groupValues[1]).map { it.value } }
            names
                .filterNot { it in PLATFORM_TYPES || it.length == 1 }
                .toSet()
                .forEach { name ->
                    val fqn = resolve(name, file, text) ?: return@forEach
                    checked += fqn
                    if (!kept(fqn)) missing += "${relative(file)}: $name ($fqn)"
                }
        }
        assertTrue("the scan found only ${checked.size} Gson read types; its patterns no longer match the code", checked.size >= 15)
        assertTrue(
            "Add a keep rule (<init>(...); <fields>;) in app/proguard-rules.pro for:\n" + missing.joinToString("\n"),
            missing.isEmpty(),
        )
    }

    /** The fully qualified (binary, `$` for nested) name of an app class, or null for library types. */
    private fun resolve(
        name: String,
        file: File,
        text: String,
    ): String? {
        val outer = name.substringBefore('.')
        val nested = name.substringAfter('.', "").replace('.', '$')
        val imported = Regex("""^import ($pkg\.[\w.]*\.$outer)$""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
        val base =
            imported
                ?: declaringClass(outer, text)
                ?: samePackage(outer, file)
                ?: return null
        return if (nested.isEmpty()) base else "$base$$nested"
    }

    /** A class declared in [text], nested inside its enclosing top-level class when it is not top level. */
    private fun declaringClass(
        name: String,
        text: String,
    ): String? {
        val declaration =
            Regex("""^(\s*)(?:[\w ]*\s)?(?:class|interface|object) $name\b""", RegexOption.MULTILINE).find(text) ?: return null
        val packageName = Regex("""^package ([\w.]+)""", RegexOption.MULTILINE).find(text)!!.groupValues[1]
        if (declaration.groupValues[1].isEmpty()) return "$packageName.$name"
        val before = text.substring(0, declaration.range.first)
        val enclosing =
            Regex("""^(?:[\w ]*\s)?(?:class|interface|object) (\w+)""", RegexOption.MULTILINE).findAll(before).lastOrNull() ?: return null
        return "$packageName.${enclosing.groupValues[1]}$$name"
    }

    private fun samePackage(
        name: String,
        file: File,
    ): String? {
        val dir = file.parentFile
        val declared =
            dir
                .listFiles()
                .orEmpty()
                .filter {
                    it.extension == "kt"
                }.any {
                    Regex(
                        """^(?:[\w ]*\s)?(?:class|interface|object) $name\b""",
                        RegexOption.MULTILINE,
                    ).containsMatchIn(it.readText())
                }
        if (!declared) return null
        return pkg + "." + dir.relativeTo(sources).invariantSeparatorsPath.replace('/', '.') + "." + name
    }

    private fun kept(fqn: String): Boolean =
        Regex("""-keep(?:classmembers)? (?:public )?(?:class|enum) ([\w.$*]+)""").findAll(proguard).any { rule ->
            val pattern = rule.groupValues[1]
            when {
                pattern.endsWith(".**") -> fqn.startsWith(pattern.removeSuffix("**"))
                pattern.endsWith(".*") ->
                    fqn.startsWith(pattern.removeSuffix("*")) &&
                        !fqn.removePrefix(pattern.removeSuffix("*")).contains('.')
                else -> fqn == pattern
            }
        }

    private companion object {
        val PLATFORM_TYPES =
            setOf(
                "String",
                "Int",
                "Long",
                "Double",
                "Float",
                "Boolean",
                "Any",
                "List",
                "MutableList",
                "Map",
                "MutableMap",
                "Set",
                "MutableSet",
                "JsonElement",
                "JsonObject",
                "JsonArray",
                "T",
            )
    }
}
