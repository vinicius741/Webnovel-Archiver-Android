package com.vinicius741.webnovelarchiver.feature.ai

import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.vinicius741.webnovelarchiver.R
import com.vinicius741.webnovelarchiver.ai.AiModelRole
import com.vinicius741.webnovelarchiver.ai.AiModelSelection
import com.vinicius741.webnovelarchiver.navigation.ScreenHost
import com.vinicius741.webnovelarchiver.ui.Btn
import com.vinicius741.webnovelarchiver.ui.Space
import com.vinicius741.webnovelarchiver.ui.ThemeManager
import com.vinicius741.webnovelarchiver.ui.Type
import com.vinicius741.webnovelarchiver.ui.disableButton
import com.vinicius741.webnovelarchiver.ui.dp
import com.vinicius741.webnovelarchiver.ui.fullButton
import com.vinicius741.webnovelarchiver.ui.text

/**
 * Explains a content-filter refusal and offers to rerun the job with another model, picked from the
 * same catalog as AI Settings. Try again stays off until a different model is picked: the refused
 * model would refuse the same text again.
 */
internal fun showBlockedJobDialog(
    host: ScreenHost,
    model: AiControlsScreenModel,
    job: AiBlockedJob,
) = with(host) {
    val colors = ThemeManager.colors
    val image = job.block.role == AiModelRole.IMAGE
    val (dialog, content) = makeAiCoverDialog(AiBlockedJobPlanning.title(job))
    content.text(AiBlockedJobPlanning.explanation(job), Type.BODY_MEDIUM, colors.onSurfaceVariant).apply {
        setLineSpacing(dp(Space.XS).toFloat(), 1f)
    }
    var selection: AiModelSelection? = null
    var retry: Button? = null
    var shownModel: TextView? = null
    val onPicked: (AiModelSelection) -> Unit = { picked ->
        selection = picked.takeUnless { it.modelId == job.block.model }
        shownModel?.text = picked.modelId
        retry?.let { button ->
            button.isEnabled = selection != null
            button.alpha = if (button.isEnabled) 1f else DISABLED_ALPHA
        }
    }
    val (field, valueView, _) =
        app.makeSelectorField(
            iconRes = R.drawable.wna_auto_awesome,
            label = if (image) "Cover image model" else "Description model",
            value = job.block.model,
        ) {
            val current = selection?.modelId ?: job.block.model
            if (image) showAiImageModelPicker(current) { onPicked(AiModelSelection(it)) } else showAiModelPicker(current, onPicked)
        }
    shownModel = valueView
    content.addView(
        field,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(Space.LG)
        },
    )
    retry =
        content
            .fullButton("Try again", Btn.FILLED, R.drawable.wna_replay) {
                val picked = selection ?: return@fullButton
                dialog.dismiss()
                model.retryBlocked(job, picked)
            }.also(::disableButton)
    content.fullButton("Not now", Btn.TEXT, topMarginDp = 0) { dialog.dismiss() }
    dialog.show()
}

/** Matches [disableButton]'s fade. */
private const val DISABLED_ALPHA = 0.4f
