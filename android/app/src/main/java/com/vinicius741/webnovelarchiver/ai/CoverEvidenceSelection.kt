package com.vinicius741.webnovelarchiver.ai

import com.vinicius741.webnovelarchiver.data.storage.ChapterEvidenceStore
import com.vinicius741.webnovelarchiver.domain.model.Story
import timber.log.Timber
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Automatic cover evidence: the decision-model scan, then useful chapters from every part of the
 * book ([CoverEvidencePlanning.chooseChapters]) and the appearance passages flagged anywhere in it.
 * The prompt writer reads the chapter positions and decides how old the lead looks.
 */
internal suspend fun ChapterEvidenceSelector.coverSelection(
    story: Story,
    apiKey: String,
    model: String,
    target: Int,
    evidenceStore: ChapterEvidenceStore,
    onProgress: (String) -> Unit,
): ChapterEvidencePlanning.Selection {
    val downloaded =
        story.chapters.indices
            .filter { story.chapters[it].downloaded }
            .map { it + 1 }
    val scan = scan(story, apiKey, model, target, CoverEvidencePlanning, onProgress, UUID.randomUUID().toString())
    check(scan.scored.any { it.assessment.useful }) { CoverEvidencePlanning.noEvidenceMessage }
    val chosen = CoverEvidencePlanning.chooseChapters(scan.scored, downloaded, target)
    // A display hint for the picker; losing it never fails a finished cover run.
    runCatching { evidenceStore.record(story.id, chosen.map { it.sample.chapter - 1 }) }
        .onFailure { Timber.w(it, "Could not persist automatic chapter selection") }
    Timber.d(
        "Cover evidence for %s: chapters %s; appearance passages %s",
        story.id,
        chosen.map { it.sample.chapter },
        scan.passages.map { "${it.chapter}.${it.index}@${(it.probability * 100).roundToInt()}%" },
    )
    return ChapterEvidencePlanning.Selection(read(story, chosen), scan.passages)
}
