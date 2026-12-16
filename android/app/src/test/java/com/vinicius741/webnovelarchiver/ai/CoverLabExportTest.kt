package com.vinicius741.webnovelarchiver.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.vinicius741.webnovelarchiver.cleanup.HtmlCleanup
import com.vinicius741.webnovelarchiver.data.backup.FullBackupManifestReader
import com.vinicius741.webnovelarchiver.data.backup.FullBackupManifestValidation
import com.vinicius741.webnovelarchiver.data.storage.ChapterEvidenceStore
import com.vinicius741.webnovelarchiver.data.storage.SharedGson
import com.vinicius741.webnovelarchiver.domain.model.AiSettings
import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.Story
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * Not a test: the export step of the local Cover Lab (`tools/cover-lab/`). It runs the app's own
 * cover-evidence scan and prompt builder on novels from a full backup and writes what the prompt
 * writer would receive, so the lab compares writers and image models on the app's exact input.
 *
 * Skipped unless the lab sets `COVER_LAB_REQUEST` to a request file.
 * The automatic mode bills decision-model calls (cached in the lab's data folder); manual mode is free.
 */
class CoverLabExportTest {
    @Test
    fun exportCoverPromptContexts() {
        val requestFile = requestFile()
        assumeTrue("No Cover Lab export request", requestFile?.isFile == true)
        val request = JsonParser.parseString(requestFile!!.readText()).asJsonObject
        val outDir = File(request.get("outDir").asString).apply { mkdirs() }
        val storyIds = request.getAsJsonArray("storyIds").map { it.asString }
        val mode = request.get("mode")?.asString ?: "auto"
        val manualChapters = request.getAsJsonObject("chapters")
        val decisionModel = request.get("decisionModel")?.asString ?: AiSettings.DEFAULT_DECISION_MODEL
        val target = request.get("evidenceChapters")?.asInt ?: AiSettings.DEFAULT_COVER_EVIDENCE_CHAPTERS
        val apiKey by lazy { File(request.get("keyFile").asString).readText().trim() }

        ZipFile(File(request.get("backup").asString)).use { zip ->
            val raw =
                zip
                    .getInputStream(
                        zip.getEntry("manifest.json"),
                    ).use { FullBackupManifestReader.read(SharedGson.plain, it, Long.MAX_VALUE) }
            val manifest = FullBackupManifestValidation.parseValidated(raw)
            val paths = manifest.chapterFiles.associate { (it.storyId to it.chapterId) to it.path }
            val readChapter: suspend (Chapter) -> String? = { chapter ->
                val owner = manifest.library.first { story -> story.chapters.any { it === chapter } }
                paths[owner.id to chapter.id]?.let { path -> zip.getEntry(path) }?.let { entry ->
                    zip.getInputStream(entry).use { it.readBytes().decodeToString() }
                }
            }
            val evidenceStore = ChapterEvidenceStore(File(request.get("cacheDir").asString).apply { mkdirs() })
            val selector = ChapterEvidenceSelector(readChapter, {}, DecisionClient(OpenRouterClient()), evidenceStore)
            for (id in storyIds) {
                val story = manifest.library.firstOrNull { it.id == id } ?: error("Story $id is not in the backup")
                val result =
                    runCatching {
                        runBlocking {
                            val selection =
                                if (mode == "manual") {
                                    val numbers = manualChapters?.getAsJsonArray(id)?.map { it.asInt }
                                    manualSelection(story, numbers, readChapter)
                                } else {
                                    selector.coverSelection(story, apiKey, decisionModel, target, evidenceStore) { println("[$id] $it") }
                                }
                            export(story, selection, mode)
                        }
                    }.getOrElse { error ->
                        JsonObject().apply {
                            addProperty("storyId", id)
                            addProperty(
                                "error",
                                error.message ?: error.toString(),
                            )
                        }
                    }
                File(outDir, "$id.json").writeText(SharedGson.pretty.toJson(result))
                println("[$id] exported ${if (result.has("error")) "with error: ${result.get("error").asString}" else "ok"}")
            }
        }
    }

    /** Chapters given as 1-based numbers, else the first ten downloaded ones; no appearance passages, like the app's manual path. */
    private suspend fun manualSelection(
        story: Story,
        numbers: List<Int>?,
        readChapter: suspend (Chapter) -> String?,
    ): ChapterEvidencePlanning.Selection {
        val indices =
            numbers?.map { it - 1 } ?: story.chapters.indices
                .filter { story.chapters[it].downloaded }
                .take(10)
        val texts =
            indices.mapNotNull { index ->
                val chapter = story.chapters.getOrNull(index) ?: return@mapNotNull null
                val html = readChapter(chapter) ?: return@mapNotNull null
                AiDescriptionPlanning.ChapterText(
                    index + 1,
                    chapter.title,
                    AiDescriptionPlanning.capChapterText(HtmlCleanup.htmlToFormattedText(html)),
                )
            }
        return ChapterEvidencePlanning.Selection(texts, emptyList())
    }

    private fun export(
        story: Story,
        selection: ChapterEvidencePlanning.Selection,
        mode: String,
    ): JsonObject {
        val design = AiCoverPlanning.CoverDesign(TITLE_LAYOUT, COMPOSITION)
        val styles = JsonObject()
        var sourceData: String? = null
        var systemPrompt = ""
        for (style in CoverStyle.entries) {
            val messages =
                AiCoverPlanning.buildPromptMessages(
                    story,
                    selection.chapters,
                    selection.passages,
                    design = design,
                    earlierPassages = selection.earlierPassages,
                    phase = selection.phase,
                    style = style,
                )
            systemPrompt = messages.first().content
            val user = messages.last().content
            val split = user.lastIndexOf("\n\nDESIGN_DIRECTION\n")
            sourceData = user.substring(0, split)
            styles.add(
                style.name,
                JsonObject().apply {
                    addProperty("label", style.label)
                    addProperty("userTail", user.substring(split))
                    addProperty("imagePrefix", style.applyTo(SCENE).substringBefore(SCENE))
                },
            )
        }
        return JsonObject().apply {
            addProperty("storyId", story.id)
            addProperty("title", story.title)
            addProperty("author", story.author)
            addProperty("mode", mode)
            addProperty("exportedAt", System.currentTimeMillis())
            add("chapters", JsonArray().apply { selection.chapters.forEach { add(it.number) } })
            addProperty("appearancePassages", selection.passages.size)
            addProperty("earlierAppearancePassages", selection.earlierPassages.size)
            addProperty("phase", selection.phase?.label)
            addProperty("systemPrompt", systemPrompt)
            addProperty("sourceData", sourceData)
            addProperty("titleLayoutPlaceholder", TITLE_LAYOUT)
            addProperty("compositionPlaceholder", COMPOSITION)
            add("titleLayouts", JsonArray().apply { AiCoverPlanning.TITLE_LAYOUTS.forEach { add(it) } })
            add("compositions", JsonArray().apply { AiCoverPlanning.COMPOSITIONS.forEach { add(it) } })
            add("styles", styles)
            addProperty("maxPromptChars", AiCoverPlanning.MAX_PROMPT_CHARS)
        }
    }

    // Only the lab sets this, so an ordinary test run never makes billed calls, even with a stale request file on disk.
    private fun requestFile(): File? = System.getenv("COVER_LAB_REQUEST")?.takeIf { it.isNotBlank() }?.let(::File)

    private companion object {
        const val TITLE_LAYOUT = "<<TITLE_LAYOUT>>"
        const val COMPOSITION = "<<COMPOSITION>>"
        const val SCENE = "<<SCENE>>"
    }
}
