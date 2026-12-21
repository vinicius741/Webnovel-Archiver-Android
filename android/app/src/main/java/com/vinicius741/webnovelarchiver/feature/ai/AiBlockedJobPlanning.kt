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

/** The run a blocked job repeats once the user picks another model. */
internal sealed interface AiRetry {
    data object Description : AiRetry

    /** [AiCoverJobKind.IMAGE] paints the prompt box again; the other kinds rewrite the prompt. */
    data class Cover(
        val kind: AiCoverJobKind,
    ) : AiRetry

    data object FindCharacters : AiRetry

    data class Portrait(
        val characterId: String,
    ) : AiRetry
}

/** A job a content filter refused, waiting on the story's AI tab for the user to try another model. */
internal data class AiBlockedJob(
    val storyId: String,
    val block: AiContentBlock,
    val retry: AiRetry,
)

/** Turns content-filter failures into retryable jobs and applies the replacement model. */
internal object AiBlockedJobPlanning {
    fun fromDescription(event: AiDescriptionJobEvent.Failed): AiBlockedJob? =
        event.contentBlock?.let { AiBlockedJob(event.storyId, it, AiRetry.Description) }

    /**
     * An image refusal repaints the prompt already written (a one-step job saved it before painting),
     * so the prompt call is not billed again. A text refusal repeats the job that wrote the prompt.
     */
    fun fromCover(event: AiCoverJobEvent.Failed): AiBlockedJob? {
        val block = event.contentBlock ?: return null
        val kind = if (block.role == AiModelRole.IMAGE) AiCoverJobKind.IMAGE else event.kind
        return AiBlockedJob(event.storyId, block, AiRetry.Cover(kind))
    }

    fun fromCharacter(event: CharacterJobEvent.Failed): AiBlockedJob? {
        val block = event.contentBlock ?: return null
        val retry =
            when (event.kind) {
                CharacterJobKind.FIND -> AiRetry.FindCharacters
                CharacterJobKind.PORTRAIT -> AiRetry.Portrait(event.characterId ?: return null)
            }
        return AiBlockedJob(event.storyId, block, retry)
    }

    fun title(job: AiBlockedJob): String =
        when (job.retry) {
            AiRetry.Description -> "Description blocked"
            is AiRetry.Cover -> "Cover blocked"
            AiRetry.FindCharacters -> "Character list blocked"
            is AiRetry.Portrait -> "Portrait blocked"
        }

    fun explanation(job: AiBlockedJob): String {
        val provider = job.block.provider?.let { "Its provider, $it," } ?: "Its provider"
        val flagged = if (job.block.role == AiModelRole.IMAGE) "the image prompt" else "text from this novel"
        val setting = if (job.block.role == AiModelRole.IMAGE) "cover image model" else "description model"
        return "${job.block.model} refused this request. $provider flagged $flagged under its content policy, " +
            "so the same model will refuse it again.\n\nPick another model to run it again with your OpenRouter credits. " +
            "It becomes your $setting for every novel."
    }

    /** The settings with [selection] as the model the block names; a text model keeps its reasoning level. */
    fun withModel(
        settings: AiSettings,
        role: AiModelRole,
        selection: AiModelSelection,
    ): AiSettings =
        when (role) {
            AiModelRole.IMAGE -> settings.copy(imageModel = selection.modelId)
            AiModelRole.TEXT ->
                settings.copy(
                    descriptionModel = selection.modelId,
                    reasoningEfforts =
                        selection.reasoningEffort?.let { settings.reasoningEfforts + (selection.modelId to it) }
                            ?: settings.reasoningEfforts,
                )
        }
}
