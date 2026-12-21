package com.vinicius741.webnovelarchiver.feature.ai

import com.vinicius741.webnovelarchiver.ai.AiContentBlock
import com.vinicius741.webnovelarchiver.ai.AiCoverJobEvent
import com.vinicius741.webnovelarchiver.ai.AiCoverJobKind
import com.vinicius741.webnovelarchiver.ai.AiDescriptionJobEvent
import com.vinicius741.webnovelarchiver.ai.AiModelRole
import com.vinicius741.webnovelarchiver.ai.AiModelSelection
import com.vinicius741.webnovelarchiver.ai.CharacterJobEvent
import com.vinicius741.webnovelarchiver.ai.CharacterJobKind
import com.vinicius741.webnovelarchiver.domain.model.AiSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiBlockedJobPlanningTest {
    private val text = AiContentBlock("openai/gpt-x", "Azure", AiModelRole.TEXT)
    private val image = AiContentBlock("img/model", null, AiModelRole.IMAGE)

    @Test
    fun `only content blocks become retryable jobs`() {
        assertNull(AiBlockedJobPlanning.fromDescription(AiDescriptionJobEvent.Failed("s", "Rate limit")))
        assertEquals(
            AiBlockedJob("s", text, AiRetry.Description),
            AiBlockedJobPlanning.fromDescription(AiDescriptionJobEvent.Failed("s", "blocked", text)),
        )
    }

    @Test
    fun `a cover refused at the image stage repaints instead of rewriting the prompt`() {
        val oneStep = AiCoverJobEvent.Failed("s", AiCoverJobKind.ONE_STEP, "blocked", "a prompt", image)
        assertEquals(AiRetry.Cover(AiCoverJobKind.IMAGE), AiBlockedJobPlanning.fromCover(oneStep)?.retry)

        val promptStage = AiCoverJobEvent.Failed("s", AiCoverJobKind.ONE_STEP, "blocked", contentBlock = text)
        assertEquals(AiRetry.Cover(AiCoverJobKind.ONE_STEP), AiBlockedJobPlanning.fromCover(promptStage)?.retry)

        val promptOnly = AiCoverJobEvent.Failed("s", AiCoverJobKind.PROMPT, "blocked", contentBlock = text)
        assertEquals(AiRetry.Cover(AiCoverJobKind.PROMPT), AiBlockedJobPlanning.fromCover(promptOnly)?.retry)
    }

    @Test
    fun `character jobs retry the same character`() {
        val portrait = CharacterJobEvent.Failed("s", CharacterJobKind.PORTRAIT, "c7", "blocked", image)
        assertEquals(AiRetry.Portrait("c7"), AiBlockedJobPlanning.fromCharacter(portrait)?.retry)
        val find = CharacterJobEvent.Failed("s", CharacterJobKind.FIND, null, "blocked", text)
        assertEquals(AiRetry.FindCharacters, AiBlockedJobPlanning.fromCharacter(find)?.retry)
    }

    @Test
    fun `the picked model replaces the refused one in its own setting`() {
        val settings = AiSettings(descriptionModel = "openai/gpt-x", imageModel = "img/model")

        val textSaved = AiBlockedJobPlanning.withModel(settings, AiModelRole.TEXT, AiModelSelection("google/gemini", "high"))
        assertEquals("google/gemini", textSaved.descriptionModel)
        assertEquals("high", textSaved.reasoningEfforts["google/gemini"])
        assertEquals("img/model", textSaved.imageModel)

        val imageSaved = AiBlockedJobPlanning.withModel(settings, AiModelRole.IMAGE, AiModelSelection("img/other"))
        assertEquals("img/other", imageSaved.imageModel)
        assertEquals("openai/gpt-x", imageSaved.descriptionModel)
    }

    @Test
    fun `the explanation names the model, the provider and what was flagged`() {
        val explanation = AiBlockedJobPlanning.explanation(AiBlockedJob("s", text, AiRetry.Description))
        assertTrue(explanation, "openai/gpt-x" in explanation && "Azure" in explanation && "text from this novel" in explanation)
        assertTrue("description model" in explanation)
    }
}
