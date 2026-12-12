package com.vinicius741.webnovelarchiver.feature.narration

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import com.vinicius741.webnovelarchiver.R
import com.vinicius741.webnovelarchiver.feature.details.ChapterSheets
import com.vinicius741.webnovelarchiver.narration.NarrationPlanning
import com.vinicius741.webnovelarchiver.navigation.ScreenHost
import com.vinicius741.webnovelarchiver.ui.Btn
import com.vinicius741.webnovelarchiver.ui.Spacing
import com.vinicius741.webnovelarchiver.ui.ThemeManager
import com.vinicius741.webnovelarchiver.ui.Type
import com.vinicius741.webnovelarchiver.ui.circularRipple
import com.vinicius741.webnovelarchiver.ui.dp
import com.vinicius741.webnovelarchiver.ui.makeButton
import com.vinicius741.webnovelarchiver.ui.makeText
import com.vinicius741.webnovelarchiver.ui.selectableRipple
import com.vinicius741.webnovelarchiver.ui.tintedIcon
import com.vinicius741.webnovelarchiver.ui.toast

/**
 * Clean-ups from the bookmarks and last listens (finished, on a break, already heard). One line
 * until it is opened; then the few that free the most, and the rest behind "Show all". Each has one
 * button, whose delete waits behind an Undo bar, and a close button that hides it and deletes nothing.
 */
internal class SuggestionsPanel(
    private val host: ScreenHost,
    private val model: ListenScreenModel,
    private val suggestions: List<ListenSuggestion>,
    private val onDismiss: (ListenSuggestion) -> Unit,
) {
    private val context = host.app
    private val colors = ThemeManager.colors
    private val chevron = ImageView(context)
    private val header = header()
    private val rows = suggestions.map(::row)
    private val showAll =
        makeText(context, "Show all ${suggestions.size}", Type.LABEL_LARGE, colors.primary).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(TOUCH_DP)
            background = selectableRipple(colors.primary)
            setOnClickListener { model.showAllSuggestions() }
        }

    val view: LinearLayout =
        makeListGroup(context).apply {
            visibility = if (suggestions.isEmpty()) View.GONE else View.VISIBLE
            addView(header)
            rows.forEach { addView(it) }
            addView(showAll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = context.dp(Spacing.LG)
        }

    fun bind(state: SuggestionsUi) {
        val shown =
            when {
                !state.open -> 0
                state.showAll -> rows.size
                else -> ListenSuggestionPlanning.SHOWN_AT_FIRST
            }
        rows.forEachIndexed { index, row -> row.visibility = if (index < shown) View.VISIBLE else View.GONE }
        showAll.visibility = if (state.open && shown < rows.size) View.VISIBLE else View.GONE
        chevron.setImageDrawable(
            context.tintedIcon(if (state.open) R.drawable.wna_chevron_up else R.drawable.wna_chevron_down, colors.onSurfaceVariant),
        )
        ViewCompat.setStateDescription(header, if (state.open) "Expanded" else "Collapsed")
    }

    private fun header(): View {
        val frees = NarrationPlanning.formatBytes(suggestions.sumOf { it.bytes })
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(TOUCH_DP)
            setPadding(context.dp(Spacing.LG), 0, context.dp(Spacing.MD), 0)
            background = selectableRipple(colors.onSurface)
            addView(
                makeText(context, "Suggestions", Type.TITLE_SMALL, colors.onSurface),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                makeText(context, "${suggestions.size} · frees $frees", Type.BODY_SMALL, colors.onSurfaceVariant),
                LinearLayout
                    .LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = context.dp(Spacing.SM) },
            )
            addView(chevron, LinearLayout.LayoutParams(context.dp(ICON_DP), context.dp(ICON_DP)))
            setOnClickListener { model.toggleSuggestions() }
        }
    }

    private fun row(suggestion: ListenSuggestion): View {
        val (icon, tint) =
            when (suggestion.kind) {
                ListenSuggestion.Kind.FINISHED -> R.drawable.wna_check_circle to colors.tertiary
                ListenSuggestion.Kind.ON_BREAK -> R.drawable.wna_pause to colors.secondary
                ListenSuggestion.Kind.HEARD -> R.drawable.wna_bookmark to colors.bookmark
            }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(Spacing.LG), context.dp(Spacing.XS), context.dp(Spacing.XS), context.dp(Spacing.MD + 2))
            addView(
                ImageView(context).apply { setImageDrawable(context.tintedIcon(icon, tint)) },
                LinearLayout.LayoutParams(context.dp(ICON_DP), context.dp(ICON_DP)).apply {
                    marginEnd = context.dp(Spacing.MD + 2)
                    topMargin = context.dp(Spacing.MD)
                },
            )
            addView(
                texts(suggestion),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = context.dp(Spacing.SM + 2) },
            )
            addView(closeButton(suggestion), LinearLayout.LayoutParams(context.dp(TOUCH_DP), context.dp(TOUCH_DP)))
        }
    }

    private fun texts(suggestion: ListenSuggestion): View {
        val bytes = NarrationPlanning.formatBytes(suggestion.bytes)
        val title = ListenSuggestionPlanning.titles(suggestion.titles)
        val (heading, supporting, action) =
            when (suggestion.kind) {
                ListenSuggestion.Kind.FINISHED ->
                    Triple("$title is finished", "Bookmark on the last chapter · frees $bytes", "Delete all its audio")
                ListenSuggestion.Kind.ON_BREAK ->
                    Triple(
                        "$title: no listening for ${suggestion.idleDays} days",
                        "Keep the next ${ListenSuggestionPlanning.KEEP_ON_BREAK} from your bookmark, delete the rest · frees $bytes",
                        "Put on a break",
                    )
                ListenSuggestion.Kind.HEARD ->
                    Triple("Audio you already heard", "Before the bookmark in $title · frees $bytes", "Clear heard audio")
            }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(makeText(context, heading, Type.TITLE_SMALL, colors.onSurface))
            addView(
                makeText(context, supporting, Type.BODY_SMALL, colors.onSurfaceVariant).apply { setPadding(0, context.dp(2), 0, 0) },
            )
            addView(
                actionButton(suggestion, action),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(BUTTON_DP)).apply {
                    topMargin = context.dp(Spacing.SM + 2)
                },
            )
        }
    }

    private fun actionButton(
        suggestion: ListenSuggestion,
        action: String,
    ): View =
        makeButton(context, action, if (suggestion.kind == ListenSuggestion.Kind.FINISHED) Btn.ERROR else Btn.SURFACE) {}.apply {
            setOnClickListener { button ->
                // Once per row; the screen rebuilds when the delete lands.
                button.isEnabled = false
                button.alpha = DISABLED_ALPHA
                val now = model.suggestionNow(suggestion)
                if (now == null) {
                    host.toast("Nothing to clean up there any more")
                } else {
                    ChapterSheets(host).deleteWithUndo(
                        now.chapters,
                        "Deleting audio of ${NarrationScreenPlanning.chapters(now.chapterCount)} · " +
                            NarrationPlanning.formatBytes(now.bytes),
                    )
                }
            }
            minHeight = context.dp(BUTTON_DP)
            minimumHeight = context.dp(BUTTON_DP)
            setPadding(context.dp(Spacing.LG), 0, context.dp(Spacing.LG), 0)
        }

    private fun closeButton(suggestion: ListenSuggestion): View =
        ImageView(context).apply {
            setImageDrawable(context.tintedIcon(R.drawable.wna_close, colors.onSurfaceVariant))
            scaleType = ImageView.ScaleType.CENTER
            background = circularRipple(colors.onSurface)
            contentDescription = "Hide this suggestion"
            setOnClickListener { onDismiss(suggestion) }
        }

    private companion object {
        const val TOUCH_DP = 48
        const val BUTTON_DP = 36
        const val ICON_DP = 24
        const val DISABLED_ALPHA = 0.45f
    }
}
