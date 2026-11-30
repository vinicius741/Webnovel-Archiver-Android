package com.vinicius741.webnovelarchiver.feature.library

import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import com.vinicius741.webnovelarchiver.R
import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.StoryImportPhase
import com.vinicius741.webnovelarchiver.domain.story.StoryImportAction
import com.vinicius741.webnovelarchiver.domain.story.StoryImportPlanning
import com.vinicius741.webnovelarchiver.ui.Btn
import com.vinicius741.webnovelarchiver.ui.Space
import com.vinicius741.webnovelarchiver.ui.ThemeManager
import com.vinicius741.webnovelarchiver.ui.Type
import com.vinicius741.webnovelarchiver.ui.button
import com.vinicius741.webnovelarchiver.ui.card
import com.vinicius741.webnovelarchiver.ui.confirm
import com.vinicius741.webnovelarchiver.ui.dp
import com.vinicius741.webnovelarchiver.ui.dropUnusedBaselineAlignment
import com.vinicius741.webnovelarchiver.ui.flow
import com.vinicius741.webnovelarchiver.ui.makeProgress
import com.vinicius741.webnovelarchiver.ui.makeSmallSpinner
import com.vinicius741.webnovelarchiver.ui.makeText
import java.util.Date

/**
 * The imports in progress on Add story, one card each: the story (its link until the source names
 * it), the chapter-list page and chapters found against the source's totals, what it is doing now
 * (reading, waiting for the request limit, stopped by a check), and Pause, Resume or Retry, Verify,
 * and Remove. Rebuilt into [container] on every change; the form above it is left alone.
 */
internal fun StoryImportControls.bind(
    container: LinearLayout,
    imports: List<StoryImport>,
) {
    val app = container.context
    container.removeAllViews()
    if (imports.isEmpty()) {
        container.visibility = android.view.View.GONE
        return
    }
    container.visibility = android.view.View.VISIBLE
    container.addView(
        makeText(app, "Adding", Type.TITLE_SMALL, ThemeManager.colors.onSurface).apply {
            setPadding(app.dp(Space.XS), app.dp(Space.XL), app.dp(Space.XS), app.dp(Space.SM))
        },
    )
    imports.forEach { import -> container.storyImportCard(this, import) }
    // Rebuilt outside screen(), which does this for the rest of the form.
    container.dropUnusedBaselineAlignment()
}

private fun LinearLayout.storyImportCard(
    controls: StoryImportControls,
    import: StoryImport,
) {
    val colors = ThemeManager.colors
    val importCard =
        card {
            addView(
                makeText(context, import.title ?: import.url, Type.TITLE_MEDIUM, colors.onSurface).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val counts = StoryImportPlanning.countsLine(import)
            addView(
                makeText(
                    context,
                    listOfNotNull(import.sourceName, counts).joinToString(" · "),
                    Type.BODY_SMALL,
                    colors.onSurfaceVariant,
                ).apply { setPadding(0, context.dp(Space.XS), 0, 0) },
            )
            StoryImportPlanning.progress(import)?.let { fraction ->
                addView(
                    makeProgress(context, fraction).apply {
                        (layoutParams as LinearLayout.LayoutParams).topMargin = context.dp(Space.SM)
                    },
                )
            }
            addView(statusRow(import))
            flow(spacing = Space.SM) {
                StoryImportPlanning.actions(import).forEach { action ->
                    when (action) {
                        StoryImportAction.PAUSE ->
                            button("Pause", Btn.TONAL, R.drawable.wna_pause) { controls.imports.pause(import.id) }
                        StoryImportAction.RESUME ->
                            button(StoryImportPlanning.resumeLabel(import), Btn.TONAL, R.drawable.wna_play) {
                                controls.resume(import)
                            }
                        StoryImportAction.VERIFY ->
                            button("Verify access", Btn.FILLED, R.drawable.wna_shield) { controls.verify(import) }
                        StoryImportAction.REMOVE ->
                            button("Remove", Btn.TEXT) { controls.confirmRemove(import) }
                    }
                }
            }
        }
    addView(importCard)
}

private fun LinearLayout.statusRow(import: StoryImport): LinearLayout {
    val colors = ThemeManager.colors
    val problem = import.phase == StoryImportPhase.FAILED || import.phase == StoryImportPhase.NEEDS_VERIFICATION
    val clock = DateFormat.getTimeFormat(context)
    return LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams =
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(Space.SM)
            }
        if (import.phase == StoryImportPhase.RUNNING) {
            addView(
                makeSmallSpinner(context, STATUS_SPINNER_DP),
                LinearLayout.LayoutParams(context.dp(STATUS_SPINNER_DP), context.dp(STATUS_SPINNER_DP)).apply {
                    marginEnd =
                        context.dp(Space.SM)
                },
            )
        }
        addView(
            makeText(
                context,
                StoryImportPlanning.statusLine(import) { time -> clock.format(Date(time)) },
                Type.BODY_MEDIUM,
                if (problem) colors.error else colors.onSurface,
            ).apply {
                maxLines = STATUS_MAX_LINES
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
    }
}

private fun StoryImportControls.confirmRemove(import: StoryImport) {
    if (import.pagesRead <= 1) {
        imports.remove(import.id)
        return
    }
    host.confirm(
        "Stop adding ${import.title ?: "this story"}? The ${import.pagesRead} chapter-list pages read so far are discarded.",
        confirmLabel = "Remove",
    ) { imports.remove(import.id) }
}

private const val STATUS_SPINNER_DP = 16
private const val STATUS_MAX_LINES = 4
