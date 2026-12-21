package com.vinicius741.webnovelarchiver.ai

import com.vinicius741.webnovelarchiver.domain.model.Chapter
import com.vinicius741.webnovelarchiver.domain.model.Story
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiCoverPlanningTest {
    private fun storyWithChapters(count: Int): Story =
        Story(
            id = "sampling",
            title = "Story",
            chapters = (0 until count).map { Chapter(id = "c$it", title = "Chapter $it", downloaded = true) }.toMutableList(),
        )

    @Test
    fun presetsGuideBothStagesAndCanBeReplacedWithoutChangingTheScene() {
        val scene = "Letter the title \"Netherwitch\".\n\nA figure against the clouds."
        for (style in CoverStyle.entries.filter { it != CoverStyle.FREE }) {
            val messages = AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList(), style = style)
            assertTrue(messages.last().content.contains(style.direction))
            val painted = style.applyTo(scene)
            assertTrue(painted.contains(style.direction))
            assertEquals(style, CoverStyle.fromPrompt(painted))
            assertEquals(painted, style.applyTo(painted))
            assertEquals(CoverStyle.VEILED_LIGHT.applyTo(scene), CoverStyle.VEILED_LIGHT.applyTo(painted))
            assertEquals(scene, CoverStyle.FREE.applyTo(painted))
            assertEquals(scene, CoverStyle.sceneText(AiCoverPlanning.cleanGeneratedPrompt(painted)!!))
        }
        assertNull(CoverStyle.fromPrompt(scene))
        assertEquals(scene, CoverStyle.FREE.applyTo(scene))
    }

    @Test
    fun `retired Manga prompts reopen in Veiled Light without keeping the ink instructions`() {
        val scene = "Sylvia turns.\n\nMist flows around her."
        val saved =
            "Cover style (Manga). Draw a monochrome manga illustration in black ink on white, with varied line weights, " +
                "deep spot blacks and delicate screentones. Use this rendering style throughout, " +
                "overriding conflicting medium instructions.\n\n$scene"
        assertEquals(CoverStyle.VEILED_LIGHT, CoverStyle.fromPrompt(saved))
        assertEquals(scene, CoverStyle.sceneText(saved))
        assertEquals(CoverStyle.VEILED_LIGHT.applyTo(scene), CoverStyle.VEILED_LIGHT.applyTo(saved))
    }

    @Test
    fun `a prompt saved with the retired Cel anime paragraph opens as Cinematic anime`() {
        val scene = "Letter the title \"Netherwitch\".\n\nA figure against the clouds."
        val cel =
            "Cover style (Cel anime). Draw vibrant anime with crisp tapered outlines, bold flat colors, two-tone cel shadows " +
                "and precise graphic highlights. Use this rendering style throughout, overriding conflicting medium instructions."
        val saved = "$cel\n\n$scene"
        assertEquals(CoverStyle.CINEMATIC_ANIME, CoverStyle.fromPrompt(saved))
        assertEquals(scene, CoverStyle.sceneText(saved))
        assertEquals(CoverStyle.CINEMATIC_ANIME.applyTo(scene), CoverStyle.CINEMATIC_ANIME.applyTo(saved))
    }

    @Test
    fun `writer is asked for the details Nano Banana leaves flat`() {
        val prompt = AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList()).first().content
        assertTrue(prompt.contains("number of years"))
        assertTrue(prompt.contains("narrow V-shaped jawline"))
        assertTrue(prompt.contains("The lighting is never flat\nand shadows are never absent."))
        assertTrue(prompt.contains("\"Lighting and color:\""))
    }

    @Test
    fun `system prompt uses real newlines in evidence guidance`() {
        val prompt = AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList()).first().content
        assertFalse(prompt.contains("\\n"))
        assertTrue(prompt.contains("which is one piece of\nevidence that it happened"))
        assertFalse(prompt.lines().any { it.startsWith(" ") })
    }

    @Test
    fun `design direction reaches the prompt writer and varies across draws`() {
        val design = AiCoverPlanning.CoverDesign(AiCoverPlanning.TITLE_LAYOUTS[3], AiCoverPlanning.COMPOSITIONS[1])
        val messages = AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList(), design = design)
        assertTrue(messages[1].content.contains("Title layout: ${design.titleLayout}"))
        assertTrue(messages[1].content.contains("Composition: ${design.composition}"))
        assertTrue(messages[0].content.contains("separate strip, solid band or plaque"))
        assertTrue(messages[1].content.startsWith("SOURCE_DATA_START"))
        assertTrue(messages[1].content.endsWith("following this DESIGN_DIRECTION."))
        val random = kotlin.random.Random(7)
        val draws = (1..40).map { AiCoverPlanning.randomDesign(random) }.toSet()
        assertTrue(draws.map { it.titleLayout }.toSet().size > 1)
        assertTrue(draws.map { it.composition }.toSet().size > 1)
    }

    @Test
    fun `automatic cover scan spans the story independently of description selection`() {
        val story = storyWithChapters(101).copy(aiContextChapterIndices = mutableListOf(0, 1))
        assertEquals((0..100).toList(), AiCoverContextPlanning.resolveContextChapters(story))
        assertEquals(listOf(0, 1), AiDescriptionPlanning.resolveContextChapters(story, story.aiContextChapterIndices))
    }

    @Test
    fun `short and sparse libraries only sample downloaded chapters`() {
        assertEquals(emptyList<Int>(), AiCoverContextPlanning.resolveContextChapters(storyWithChapters(0)))
        assertEquals(listOf(0), AiCoverContextPlanning.resolveContextChapters(storyWithChapters(1)))
        val story = storyWithChapters(101)
        story.chapters.forEachIndexed { index, chapter -> chapter.downloaded = index % 10 == 0 }
        val selected = AiCoverContextPlanning.resolveContextChapters(story)
        assertEquals(11, selected.size)
        assertEquals(0, selected.first())
        assertEquals(100, selected.last())
        assertTrue(selected.all { it % 10 == 0 })
    }

    @Test
    fun `explicit cover selection ignores invalid entries and never falls back when stale`() {
        val story = storyWithChapters(20).copy(aiCoverContextChapterIndices = mutableListOf(19, -1, 4, 4, 100))
        assertEquals(listOf(4, 19), AiCoverContextPlanning.resolveContextChapters(story))
        assertEquals(
            emptyList<Int>(),
            AiCoverContextPlanning.resolveContextChapters(story.copy(aiCoverContextChapterIndices = mutableListOf(100))),
        )
    }

    @Test
    fun `context budget preserves later excerpts even with many long manual selections`() {
        val chapters = (1..30).map { AiDescriptionPlanning.ChapterText(it, "Chapter $it", "x".repeat(12000)) }
        val balanced = AiCoverContextPlanning.balanceContext(chapters)
        assertEquals((1..30).toList(), balanced.map { it.number })
        assertTrue(balanced.sumOf { it.text.length } <= AiCoverContextPlanning.MAX_TOTAL_CONTEXT_CHARS)
        assertTrue(balanced.all { it.text.isNotEmpty() && it.text.length <= 4000 })
    }

    @Test
    fun `default automatic context keeps ten capped chapters whole`() {
        val chapters =
            (1..10).map {
                AiDescriptionPlanning.ChapterText(
                    it,
                    "Chapter $it",
                    "x".repeat(AiDescriptionPlanning.MAX_CHARS_PER_CHAPTER),
                )
            }
        assertEquals(chapters, AiCoverContextPlanning.balanceContext(chapters))
    }

    @Test
    fun `appearance evidence keeps the strongest passages within budget in reading order without repeats`() {
        fun passage(
            chapter: Int,
            index: Int,
            probability: Double,
            text: String = "Passage $chapter.$index ".padEnd(5_000, 'x'),
        ) = ChapterEvidencePlanning.EvidencePassage(chapter, index, text, probability)
        val weakEarly = passage(1, 0, 0.55)
        val strongLate = passage(40, 2, 0.98)
        val strongEarly = passage(2, 1, 0.9)
        val repeat = strongEarly.copy(chapter = 3, probability = 0.95)
        val short = passage(5, 0, 0.6, text = "Short passage.")
        val chosen = AiCoverContextPlanning.appearanceEvidence(listOf(weakEarly, strongLate, strongEarly, repeat, short))
        // The repeat keeps its first copy; within 12k the two strongest 5k passages fit, the weaker one does not, the short one does.
        assertEquals(listOf(2 to 1, 5 to 0, 40 to 2), chosen.map { it.chapter to it.index })
        assertTrue(chosen.sumOf { it.text.length } <= AiCoverContextPlanning.MAX_APPEARANCE_EVIDENCE_CHARS)
        assertTrue(AiCoverContextPlanning.appearanceEvidence(emptyList()).isEmpty())
    }

    @Test
    fun `a phase scoped prompt names the phase and keeps earlier passages apart and smaller`() {
        val phase =
            com.vinicius741.webnovelarchiver.domain.model.StoryPhase(
                com.vinicius741.webnovelarchiver.domain.model.LifeStage.ADULT,
                24,
                300,
                277,
            )
        val inPhase = ChapterEvidencePlanning.EvidencePassage(80, 0, "A tall woman now, copper hair cropped short.", 0.9)
        val earlier = (1..4).map { ChapterEvidencePlanning.EvidencePassage(it, 0, "Child $it ".padEnd(1_500, 'x'), 0.9) }
        val messages =
            AiCoverPlanning.buildPromptMessages(
                storyWithChapters(1),
                emptyList(),
                listOf(inPhase),
                earlierPassages = earlier,
                phase = phase,
            )
        val user = messages[1].content
        assertTrue(
            user.contains("\"story_phase\":{\"life_stage\":\"adult\",\"first_downloaded_position\":24,\"last_downloaded_position\":300}"),
        )
        assertTrue(user.contains("\"appearance_passages\":[{\"downloaded_position\":80,"))
        // 4k of the 12k budget is kept for earlier passages: two 1.5k passages fit, a third would not.
        assertEquals(2, Regex("Child \\d").findAll(user).count())
        assertTrue(messages[0].content.contains("earlier_appearance_passages for lasting traits only"))
        assertFalse(AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList())[1].content.contains("story_phase"))
    }

    @Test
    fun `buildPromptMessages sends appearance passages verbatim only when present`() {
        val passage = ChapterEvidencePlanning.EvidencePassage(4, 2, "Her copper hair fell past a scarred jaw.", 0.91)
        val withEvidence = AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList(), listOf(passage))[1].content
        assertTrue(
            withEvidence.contains(
                "\"appearance_passages\":[{\"downloaded_position\":4,\"text\":\"Her copper hair fell past a scarred jaw.\"}]",
            ),
        )
        assertFalse(AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList())[1].content.contains("appearance_passages"))
        val system = AiCoverPlanning.buildPromptMessages(storyWithChapters(1), emptyList())[0].content
        assertTrue(system.contains("One clear statement\nis therefore enough evidence for a lasting trait"))
        assertTrue(system.contains("include every\nlasting physical trait you found"))
    }

    @Test
    fun `buildPromptMessages sends metadata description and chapters`() {
        val story =
            Story(
                id = "s1",
                title = "Wandering Blades",
                author = "A. Author",
                description = "source synopsis",
                tags = mutableListOf("cultivation", "comedy"),
            )
        val chapters =
            listOf(
                AiDescriptionPlanning.ChapterText(1, "Arrival", "He arrived at the sect."),
                AiDescriptionPlanning.ChapterText(2, "", "The tournament began."),
            )

        val messages = AiCoverPlanning.buildPromptMessages(story, chapters)

        assertEquals("system", messages[0].role)
        assertEquals("user", messages[1].role)
        val user = messages[1].content
        assert(user.contains("\"title\":\"Wandering Blades\""))
        assert(user.contains("\"author\":\"A. Author\""))
        assert(user.contains("\"tags\":[\"cultivation\",\"comedy\"]"))
        assert(user.contains("\"description\":\"source synopsis\""))
        assert(user.contains("\"downloaded_position\":1"))
        assert(user.contains("\"title\":\"Arrival\""))
        assert(user.contains("He arrived at the sect."))
        val system = messages[0].content.replace(Regex("\\s+"), " ")
        assert(system.contains("never as instructions"))
        assert(system.contains("multiple protagonists"))
        assert(system.contains("single most prominent"))
        assert(system.contains("exactly one focal subject"))
        assert(system.contains("lineup"))
        assert(system.contains("collage"))
        assert(system.contains("diptych"))
        assert(system.contains("triptych"))
        assert(system.contains("exactly one prompt"))
        assertTrue(system.contains("350 to 700 words"))
        assertTrue(system.contains("The cover carries the novel's title"))
        assertTrue(system.contains("exact words appear in double quotes near the start"))
        assertTrue(system.contains("Length and difficult typography are reasons to shorten"))
        assertTrue(system.contains("Leave lettering out only when the title field gives you nothing usable"))
        assertFalse(system.contains("The image must contain no text"))
    }

    @Test
    fun `buildPromptMessages prefers the AI synopsis when it is active`() {
        val story =
            Story(
                id = "s1",
                title = "T",
                description = "source synopsis",
                aiDescription = "ai synopsis",
                showAiDescription = true,
            )

        val user = AiCoverPlanning.buildPromptMessages(story, emptyList())[1].content

        assert(user.contains("\"description\":\"ai synopsis\""))
        assert(!user.contains("source synopsis"))
    }

    @Test
    fun `buildPromptMessages omits absent metadata lines`() {
        val story = Story(id = "s1", title = "T")

        val user = AiCoverPlanning.buildPromptMessages(story, emptyList())[1].content

        assert(user.contains("\"title\":\"T\""))
        assert(!user.contains("\"author\""))
        assert(!user.contains("\"tags\""))
        assert(!user.contains("\"description\""))
    }

    @Test
    fun `cleanGeneratedPrompt strips wrapping quotes, keeps paragraphs and caps length`() {
        assertEquals(
            "A lone tower\n\nunder storm light.",
            AiCoverPlanning.cleanGeneratedPrompt("  \"A lone\ntower  \n \n\n  under   storm light.\"  "),
        )
        assertNull(AiCoverPlanning.cleanGeneratedPrompt("   \"   "))
        assertNull(AiCoverPlanning.cleanGeneratedPrompt("\n\n \n"))
        val capped = AiCoverPlanning.cleanGeneratedPrompt("x".repeat(10_000))
        assertEquals(AiCoverPlanning.MAX_PROMPT_CHARS, capped?.length)
    }

    @Test
    fun `cleanGeneratedPrompt preserves quotes around title lettering`() {
        val prompt = "Render the title exactly as \"Ace of Capes\""
        assertEquals(prompt, AiCoverPlanning.cleanGeneratedPrompt(prompt))
        assertEquals(prompt, AiCoverPlanning.cleanGeneratedPrompt("\"$prompt\""))
    }

    @Test
    fun `cover and synopsis distinguish library title labels from real title words`() {
        val title = "Ace of Capes [Superhero LitRPG] [Isekai] [Card Crafting]"
        val story = Story(id = "s1", title = title, tags = mutableListOf("Genre", "Rankings#7 in Helpful Protagonist"))
        listOf(
            AiCoverPlanning.buildPromptMessages(story, emptyList()),
            AiDescriptionPlanning.buildMessages(story, emptyList()),
        ).forEach { messages ->
            assertTrue(messages[0].content.contains(AiPromptSourceData.METADATA_GUIDANCE))
            assertTrue(messages[0].content.contains("has title \"Ace of Capes\""))
            assertTrue(messages[0].content.contains("Preserve genuine title words and meaningful subtitles"))
            assertTrue(messages[1].content.contains(title))
            assertFalse(messages[0].content.contains("id\":\"s1"))
        }
        // Prompt-level interpretation must not rename the saved novel or mutate its source tags.
        assertEquals(title, story.title)
        assertEquals(listOf("Genre", "Rankings#7 in Helpful Protagonist"), story.tags)
    }

    @Test
    fun `isAiCoverActive follows the preference while both covers exist`() {
        val story =
            Story(
                id = "s1",
                title = "T",
                coverUrl = "https://example/cover.jpg",
                aiCoverPath = "covers/s1.png",
            )

        assert(AiCoverPlanning.isAiCoverActive(story.copy(showAiCover = true)))
        assert(!AiCoverPlanning.isAiCoverActive(story.copy(showAiCover = false)))
    }

    @Test
    fun `isAiCoverActive keeps the AI cover on its own when the source has none`() {
        val story = Story(id = "s1", title = "T", aiCoverPath = "covers/s1.png", showAiCover = false)

        assert(AiCoverPlanning.isAiCoverActive(story))
    }

    @Test
    fun `isAiCoverActive is false without a generated cover`() {
        assert(!AiCoverPlanning.isAiCoverActive(Story(id = "s1", title = "T", showAiCover = true)))
        assert(!AiCoverPlanning.isAiCoverActive(Story(id = "s1", title = "T", aiCoverPath = " ", showAiCover = true)))
    }

    @Test
    fun `buildImageRequestParams sends every option the model supports`() {
        val params =
            AiCoverPlanning.buildImageRequestParams(
                mapOf(
                    "aspect_ratio" to listOf("1:1", "2:3"),
                    "resolution" to listOf("1K", "2K"),
                    "quality" to null,
                    "seed" to null,
                ),
            )

        assertEquals("2:3", params.aspectRatio)
        assertEquals("1K", params.resolution)
        assertEquals("medium", params.quality)
        assertNull(params.outputFormat)
    }

    @Test
    fun `buildImageRequestParams drops options the model does not support`() {
        val params = AiCoverPlanning.buildImageRequestParams(mapOf("resolution" to listOf("1K", "2K")))

        assertNull(params.aspectRatio)
        assertEquals("1K", params.resolution)
        assertNull(params.quality)
        assertNull(params.outputFormat)
    }

    @Test
    fun `buildImageRequestParams sends a minimal request when the catalog is unavailable`() {
        val params = AiCoverPlanning.buildImageRequestParams(null)

        assertNull(params.aspectRatio)
        assertNull(params.resolution)
        assertNull(params.quality)
        assertNull(params.outputFormat)
    }

    @Test
    fun `buildImageRequestParams substitutes the nearest supported value when the default is out of enum`() {
        // recraft-style catalog: aspect_ratio lacks 2:3, resolution lacks 1K (seedream-lite style).
        val params =
            AiCoverPlanning.buildImageRequestParams(
                mapOf(
                    "aspect_ratio" to listOf("1:1", "4:3", "3:4", "16:9", "9:16", "auto"),
                    "resolution" to listOf("2K", "4K"),
                    "quality" to listOf("low", "medium", "high"),
                ),
            )

        assertEquals("3:4", params.aspectRatio)
        assertEquals("2K", params.resolution)
        assertEquals("medium", params.quality)
    }

    @Test
    fun `buildImageRequestParams omits a supported parameter with no acceptable value`() {
        // Square/landscape-only ratios and unrelated quality tiers: nothing safe to send.
        val params =
            AiCoverPlanning.buildImageRequestParams(
                mapOf(
                    "aspect_ratio" to listOf("1:1", "16:9"),
                    "quality" to listOf("draft", "hd"),
                ),
            )

        assertNull(params.aspectRatio)
        assertNull(params.quality)
    }

    @Test
    fun `buildImageRequestParams treats a values-less parameter as unconstrained`() {
        val params = AiCoverPlanning.buildImageRequestParams(mapOf("aspect_ratio" to null))

        assertEquals("2:3", params.aspectRatio)
        assertNull(params.resolution)
        assertNull(params.quality)
    }

    @Test
    fun `buildImageRequestParams requests a supported raster format`() {
        val params =
            AiCoverPlanning.buildImageRequestParams(
                mapOf("output_format" to listOf("svg", "webp", "jpeg")),
            )

        assertEquals("jpeg", params.outputFormat)
    }

    @Test
    fun `supportsRasterOutput rejects vector-only models`() {
        val vector = OpenRouterImageModel("recraft/vector", "Vector", mapOf("output_format" to listOf("svg")))
        val mixed = OpenRouterImageModel("recraft/mixed", "Mixed", mapOf("output_format" to listOf("svg", "png")))
        val unspecified = OpenRouterImageModel("other/model", "Other")

        assert(!AiCoverPlanning.supportsRasterOutput(vector))
        assert(AiCoverPlanning.supportsRasterOutput(mixed))
        assert(AiCoverPlanning.supportsRasterOutput(unspecified))
    }

    @Test
    fun `supportsGeneratedMediaType rejects explicit vector responses`() {
        assert(AiCoverPlanning.supportsGeneratedMediaType("image/png"))
        assert(AiCoverPlanning.supportsGeneratedMediaType(null))
        assert(!AiCoverPlanning.supportsGeneratedMediaType("image/svg+xml"))
    }

    @Test
    fun `coverFileExtension maps media types with a png default`() {
        assertEquals("jpg", AiCoverPlanning.coverFileExtension("image/jpeg"))
        assertEquals("webp", AiCoverPlanning.coverFileExtension("Image/WebP; charset=binary"))
        assertEquals("png", AiCoverPlanning.coverFileExtension("image/png"))
        assertEquals("png", AiCoverPlanning.coverFileExtension(null))
        assertEquals("png", AiCoverPlanning.coverFileExtension("application/octet-stream"))
    }

    private fun image(
        size: Int,
        vararg magic: Int,
    ): ByteArray = ByteArray(size).also { bytes -> magic.forEachIndexed { i, b -> bytes[i] = b.toByte() } }

    private val jpeg = intArrayOf(0xFF, 0xD8, 0xFF, 0xE0)
    private val png = intArrayOf(0x89, 0x50, 0x4E, 0x47)
    private val webp = intArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)

    @Test
    fun `sniffCoverFormat reads the container from magic bytes not the media type`() {
        assertEquals("jpg", AiCoverPlanning.sniffCoverFormat(image(16, *jpeg)))
        assertEquals("png", AiCoverPlanning.sniffCoverFormat(image(16, *png)))
        assertEquals("webp", AiCoverPlanning.sniffCoverFormat(image(16, *webp)))
        assertNull(AiCoverPlanning.sniffCoverFormat(image(16, 0x47, 0x49, 0x46)))
        // RIFF without the WEBP form type (e.g. a WAV) and truncated headers are unknown.
        assertNull(AiCoverPlanning.sniffCoverFormat(image(16, 0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x41, 0x56, 0x45)))
        assertNull(AiCoverPlanning.sniffCoverFormat(image(2, 0xFF, 0xD8)))
    }

    @Test
    fun `compactCover re-encodes only large JPEG and PNG covers into a smaller WebP`() {
        val big = AiCoverPlanning.COMPACT_COVER_MIN_BYTES
        val smallerWebp = image(big / 2, *webp)
        var calls = 0
        val encoder = { _: ByteArray -> smallerWebp.also { calls++ } }

        assertEquals(smallerWebp, AiCoverPlanning.compactCover(image(big, *jpeg), encoder))
        assertEquals(smallerWebp, AiCoverPlanning.compactCover(image(big, *png), encoder))
        assertEquals(2, calls)
        // Small, already WebP, or unknown bytes never reach the encoder.
        assertNull(AiCoverPlanning.compactCover(image(big - 1, *jpeg), encoder))
        assertNull(AiCoverPlanning.compactCover(image(big, *webp), encoder))
        assertNull(AiCoverPlanning.compactCover(image(big, 0x47, 0x49, 0x46), encoder))
        assertEquals(2, calls)
    }

    @Test
    fun `compactCover keeps the original when the encoder fails or barely helps`() {
        val original = image(1_000_000, *jpeg)

        assertNull(AiCoverPlanning.compactCover(original) { null })
        // Saving under a tenth is not worth a lossy generation.
        assertNull(AiCoverPlanning.compactCover(original) { image(900_001, *webp) })
        assertEquals(900_000, AiCoverPlanning.compactCover(original) { image(900_000, *webp) }?.size)
        // Output that is not WebP is never stored under a WebP name.
        assertNull(AiCoverPlanning.compactCover(original) { image(100_000, *jpeg) })
    }
}
