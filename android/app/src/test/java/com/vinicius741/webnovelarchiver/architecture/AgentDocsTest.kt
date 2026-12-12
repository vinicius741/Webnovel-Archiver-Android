package com.vinicius741.webnovelarchiver.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Keeps agent-facing text (AGENTS.md files, skills, docs) honest: every path and code symbol it names
 * exists, every index lists what it should, and instruction files stay within their size budgets.
 * Each check is skipped when the files it reads are absent.
 */
class AgentDocsTest {
    private val repo = File("../..").canonicalFile
    private val sources = File(repo, "android/app/src/main/java/com/vinicius741/webnovelarchiver")

    private fun rel(file: File): String = file.relativeTo(repo).invariantSeparatorsPath

    private val ignoredDirs = setOf(".git", "build", ".gradle", ".kotlin", "node_modules", "apk-output", "perf-runs", "simulation-runs")

    private fun repoFiles(): Sequence<File> =
        repo
            .walkTopDown()
            .onEnter { it.name !in ignoredDirs && !Files.isSymbolicLink(it.toPath()) }
            .filter(File::isFile)

    private fun agentsFiles(): List<File> = repoFiles().filter { it.name == "AGENTS.md" }.toList()

    private fun skillFiles(): List<File> =
        File(repo, ".agents/skills")
            .listFiles()
            .orEmpty()
            .map { File(it, "SKILL.md") }
            .filter(File::isFile)

    private fun docFiles(): List<File> =
        File(repo, "docs")
            .takeIf(File::isDirectory)
            ?.walkTopDown()
            ?.filter { it.isFile && it.extension == "md" }
            ?.toList()
            .orEmpty()

    /** Instruction text an agent loads or is told to read. */
    private fun instructionFiles(): List<File> = agentsFiles() + skillFiles() + listOf(File(repo, "README.md")).filter(File::isFile)

    @Test
    fun instructionFilesStayWithinBudget() {
        val over =
            (agentsFiles() + skillFiles()).mapNotNull { file ->
                val budget =
                    when {
                        file == File(repo, "AGENTS.md") -> ROOT_BUDGET
                        file == File(repo, "android/AGENTS.md") -> ANDROID_BUDGET
                        file.name == "SKILL.md" -> SKILL_BUDGET
                        else -> PACKAGE_BUDGET
                    }
                "${rel(file)}: ${file.length()} bytes (budget $budget)".takeIf { file.length() > budget }
            }
        assertTrue(
            "Instruction files over budget. Delete text that code, types or a check already say; keep judgment only:\n" +
                over.joinToString("\n"),
            over.isEmpty(),
        )
    }

    /** `path/like.this` and `dir/` tokens in backticks, and relative Markdown links. */
    private fun referencedPaths(text: String): List<String> {
        val ticks =
            Regex("`([^`\\s]+)`")
                .findAll(text)
                .map { it.groupValues[1].trimEnd('.', ',', ':', ';', ')') }
                .filter { token ->
                    '/' in token &&
                        PATH_LIKE.matches(token) &&
                        IGNORED_PATH_PREFIXES.none(token::startsWith) &&
                        !token.contains("..") &&
                        isRepoPath(token)
                }
        val links =
            Regex("""\]\(([^)\s#]+)(?:#[^)]*)?\)""")
                .findAll(text)
                .map { it.groupValues[1] }
                .filterNot { it.startsWith("http") || it.startsWith("mailto:") }
        return (ticks + links).toList()
    }

    private val packageDirs: Set<String> by lazy {
        sources
            .listFiles()
            .orEmpty()
            .filter(File::isDirectory)
            .map { it.name }
            .toSet()
    }

    /** Rooted at a repository or package directory, or naming a source or doc file; not a runtime or model path. */
    private fun isRepoPath(token: String): Boolean {
        val first = token.substringBefore('/')
        return first in REPO_ROOTS || first in packageDirs || CODE_EXTENSIONS.any { token.endsWith(it) }
    }

    /** A path into an optional text set (docs, skills, design, the domain `AGENTS.md` files) this checkout omits. */
    private fun inAbsentTextSet(path: String): Boolean =
        OPTIONAL_TEXT_SETS.any { (path.startsWith(it) || path == it.trimEnd('/')) && !File(repo, it).exists() } ||
            (path.endsWith("AGENTS.md") && path != "AGENTS.md" && !File(repo, "android/AGENTS.md").exists())

    private fun resolves(
        path: String,
        from: File,
    ): Boolean {
        val bases =
            listOfNotNull(
                from.parentFile,
                repo,
                File(repo, "android"),
                File(repo, "android/app"),
                sources,
                File(repo, "scripts"),
                File(repo, "docs"),
                from.parentFile?.let { File(it, "..") },
            )
        val clean = path.removePrefix("./")
        val fromRepo =
            runCatching {
                File(from.parentFile, clean).canonicalFile.relativeTo(repo.canonicalFile).invariantSeparatorsPath
            }.getOrNull()
        if (listOfNotNull(clean, fromRepo).any(::inAbsentTextSet)) return true
        if (bases.any { File(it, clean).exists() || File(it, "$clean.kt").exists() }) return true
        if (sourceSuffixExists(clean) || sourceSuffixExists("$clean.kt")) return true
        // `dir/symbol`: a class or function inside a package directory.
        val symbol = clean.substringAfterLast('/')
        val dir = clean.substringBeforeLast('/', "")
        if (dir.isEmpty() || !Regex("""^[A-Za-z_]\w*$""").matches(symbol)) return false
        val dirs = bases.map { File(it, dir) }.filter(File::isDirectory) + sourceDirsEndingWith(dir)
        return dirs.any { d ->
            d.listFiles().orEmpty().any { it.extension == "kt" && Regex("""\b$symbol\b""").containsMatchIn(it.readText()) }
        }
    }

    private fun sourceDirsEndingWith(dir: String): List<File> =
        sources.walkTopDown().filter { it.isDirectory && it.invariantSeparatorsPath.endsWith("/$dir") }.toList()

    /** A path given relative to a package (`feature/downloads/QueueScreen.kt`) anywhere under the sources. */
    private fun sourceSuffixExists(path: String): Boolean =
        sources.walkTopDown().any { it.invariantSeparatorsPath.endsWith("/" + path.trimEnd('/')) }

    @Test
    fun referencedPathsExist() {
        val missing =
            (instructionFiles() + docFiles()).flatMap { file ->
                referencedPaths(file.readText()).filterNot { resolves(it, file) }.map { "${rel(file)}: $it" }
            }
        assertTrue(
            "These files name paths that do not exist. Fix or delete the reference:\n" + missing.joinToString("\n"),
            missing.isEmpty(),
        )
    }

    private val codeText: String by lazy {
        repoFiles()
            .filter { it.extension in setOf("kt", "kts", "gradle", "py", "sh", "yml", "pro", "xml", "toml", "properties") }
            .joinToString("\n") { it.readText() }
    }

    /** `CamelCase`, `Type.member` and `function()` tokens in backticks: code symbols the text claims exist. */
    private fun referencedSymbols(text: String): List<String> =
        Regex("`([^`\\s]+)`")
            .findAll(text)
            .map { it.groupValues[1].trimEnd('.', ',', ':', ';') }
            .mapNotNull { token ->
                val call = Regex("""^([a-z][A-Za-z0-9]+)\(.*\)$""").find(token)
                when {
                    call != null -> call.groupValues[1]
                    token.contains("Xxx") -> null
                    token.endsWith(".kt") -> token
                    Regex("""^[A-Z][a-z0-9]+[A-Z][A-Za-z0-9]*(\.[A-Za-z][A-Za-z0-9_]*)*$""").matches(token) -> token
                    else -> null
                }
            }.toList()

    private fun symbolExists(symbol: String): Boolean =
        if (symbol.endsWith(".kt")) {
            repoFiles().any { it.invariantSeparatorsPath.endsWith("/$symbol") }
        } else {
            symbol.split('.').all { part -> Regex("""\b${Regex.escape(part)}\b""").containsMatchIn(codeText) }
        }

    @Test
    fun referencedCodeSymbolsExist() {
        val missing =
            instructionFiles().flatMap { file ->
                referencedSymbols(
                    file.readText(),
                ).filterNot { it in SYMBOL_ALLOWLIST || symbolExists(it) }.distinct().map { "${rel(file)}: $it" }
            }
        assertTrue(
            "These files name code symbols that no longer exist. Fix or delete the reference:\n" + missing.joinToString("\n"),
            missing.isEmpty(),
        )
    }

    @Test
    fun packageInstructionsAreIndexed() {
        val index = File(repo, "android/AGENTS.md").takeIf(File::isFile) ?: return
        val packageFiles =
            agentsFiles()
                .filter { it.startsWith(sources) }
                .map { it.parentFile.relativeTo(sources).invariantSeparatorsPath + "/" }
                .toSet()
        val listed =
            Regex("""^\|\s*`([\w/]+/)`""", RegexOption.MULTILINE)
                .findAll(index.readText())
                .map { it.groupValues[1] }
                .filter { File(sources, it).isDirectory || it in packageFiles }
                .toSet()
        assertEquals("android/AGENTS.md's package table must list exactly the packages that have an AGENTS.md", packageFiles, listed)
    }

    @Test
    fun docsIndexListsEveryDocument() {
        val docs = File(repo, "docs")
        val index = File(docs, "README.md").takeIf(File::isFile) ?: return
        val text = index.readText()
        val documents =
            docs
                .walkTopDown()
                .filter { it.isFile && it.extension in setOf("md", "html") && it != index }
                .map { it.relativeTo(docs).invariantSeparatorsPath }
                .toSet()
        val unlisted = documents.filterNot { doc -> text.contains("`${doc.substringAfterLast('/')}`") || text.contains("($doc)") }
        assertTrue("docs/README.md does not list: $unlisted", unlisted.isEmpty())
    }

    @Test
    fun skillsAreLoadableByEveryAgent() {
        val skills = File(repo, ".agents/skills").takeIf(File::isDirectory) ?: return
        val link = File(repo, ".claude/skills").toPath()
        assertTrue(
            ".claude/skills must be a symlink to ../.agents/skills",
            Files.isSymbolicLink(link) && Files.readSymbolicLink(link).toString() == "../.agents/skills",
        )
        skills.listFiles().orEmpty().filter(File::isDirectory).forEach { dir ->
            val skill = File(dir, "SKILL.md")
            assertTrue("${rel(dir)} has no SKILL.md", skill.isFile)
            val header = skill.readText().substringAfter("---\n").substringBefore("\n---")
            assertTrue("${rel(skill)}: front matter name must be ${dir.name}", header.lines().any { it.trim() == "name: ${dir.name}" })
            val description =
                header.lines().dropWhile { !it.startsWith("description:") }.let { lines ->
                    (lines.take(1) + lines.drop(1).takeWhile { it.startsWith(" ") }).joinToString(" ").removePrefix("description:")
                }
            assertTrue(
                "${rel(skill)}: front matter needs a description",
                description
                    .trim()
                    .trimStart('>', '|')
                    .trim()
                    .length > 40,
            )
        }
    }

    @Test
    fun readmePackageMapCoversEveryPackage() {
        val readme = File(repo, "README.md").takeIf(File::isFile)?.readText() ?: return
        val map = readme.substringAfter("### Code layout", "").takeIf { it.isNotEmpty() } ?: return
        val packages =
            sources
                .listFiles()
                .orEmpty()
                .filter(File::isDirectory)
                .map { it.name + "/" }
        val missing = packages.filterNot { map.contains("`$it`") }
        assertTrue("README.md's code layout table does not mention: $missing", missing.isEmpty())
    }

    private companion object {
        const val ROOT_BUDGET = 4_000L
        const val ANDROID_BUDGET = 8_000L
        const val PACKAGE_BUDGET = 4_000L
        const val SKILL_BUDGET = 7_000L

        val PATH_LIKE = Regex("""^[A-Za-z0-9_.@-]+(/[A-Za-z0-9_.@-]+)*/?$""")

        /** Device, home and URL paths, which are not repository files. */
        val IGNORED_PATH_PREFIXES =
            listOf(
                "/",
                "~",
                "http",
                "com.",
                "android.",
                "androidx.",
                "org.",
                "files/",
                "cache/",
                "filesDir/",
                "cacheDir/",
                "sdcard/",
                "storage/",
                "origin/",
                "releases/",
                "android/app/build/",
                "android/local.properties",
            )

        val OPTIONAL_TEXT_SETS = listOf("docs/", ".agents/", ".claude/skills/", "design/")

        val REPO_ROOTS = setOf("android", "docs", "scripts", ".agents", ".claude", ".github", "design", "app", "config", "src")
        val CODE_EXTENSIONS = listOf(".kt", ".py", ".sh", ".gradle", ".md", ".yml", ".pro", ".html")

        /** Library and platform symbols named in prose; they live outside this repository. */
        val SYMBOL_ALLOWLIST =
            setOf(
                "ListAdapter",
                "DiffUtil",
                "StateFlow",
                "MediaSession",
                "WebView",
                "ExoPlayer",
                "OkHttp",
                "Jsoup",
                "GitHub",
                "OpenRouter",
                "PackageInstaller",
            )
    }
}
