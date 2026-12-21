package com.vinicius741.webnovelarchiver.feature.ai

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import com.vinicius741.webnovelarchiver.R
import com.vinicius741.webnovelarchiver.ai.CoverStyle
import com.vinicius741.webnovelarchiver.ui.BottomSheetHandle
import com.vinicius741.webnovelarchiver.ui.Btn
import com.vinicius741.webnovelarchiver.ui.Spacing
import com.vinicius741.webnovelarchiver.ui.ThemeManager
import com.vinicius741.webnovelarchiver.ui.Type
import com.vinicius741.webnovelarchiver.ui.dp
import com.vinicius741.webnovelarchiver.ui.fullButton
import com.vinicius741.webnovelarchiver.ui.makeText
import com.vinicius741.webnovelarchiver.ui.roundCorners
import com.vinicius741.webnovelarchiver.ui.showBottomSheet
import com.vinicius741.webnovelarchiver.ui.strokeBg

internal fun LinearLayout.addCoverStylePicker(
    render: AiTabRender,
    busy: Boolean,
) {
    val model = render.model
    val (field, _) =
        context.makeSelectorField(R.drawable.wna_image, "Art style", render.state.coverStyle.label) {
            context.showCoverStyles(model)
        }
    field.isEnabled = !busy
    addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(Spacing.SM) })
}

private fun Context.showCoverStyles(model: AiControlsScreenModel) {
    val selected = model.state.value.coverStyle
    val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    lateinit var sheet: BottomSheetHandle

    fun choose(style: CoverStyle) = sheet.dismissThen { model.selectCoverStyle(style) }
    val columns = if (resources.configuration.screenWidthDp < 360) 2 else 3
    CoverStyle.entries.filter { it != CoverStyle.FREE }.chunked(columns).forEach { styles ->
        val row = LinearLayout(this).apply { isBaselineAligned = false }
        styles.forEach { style ->
            val tile = styleTile(style, style == selected).apply { setOnClickListener { choose(style) } }
            row.addView(tile, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(Spacing.SM) })
    }
    body.fullButton("No preset", if (selected == CoverStyle.FREE) Btn.FILLED else Btn.OUTLINED) { choose(CoverStyle.FREE) }
    sheet = showBottomSheet(this, "Art style", "Examples only. Your cover follows your prompt.", body)
}

private fun Context.styleTile(
    style: CoverStyle,
    selected: Boolean,
): LinearLayout {
    val colors = ThemeManager.colors
    val preview =
        when (style) {
            CoverStyle.PAINTERLY_ANIME -> R.drawable.cover_style_0
            CoverStyle.CINEMATIC_ANIME -> R.drawable.cover_style_1
            CoverStyle.VEILED_LIGHT -> R.drawable.cover_style_2
            CoverStyle.GRITTY_ANIME -> R.drawable.cover_style_3
            CoverStyle.PHOTO -> R.drawable.cover_style_4
            CoverStyle.NOUVEAU -> R.drawable.cover_style_5
            CoverStyle.FREE -> error("No preset has no preview")
        }
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val inset = dp(Spacing.SM)
        setPadding(inset, inset, inset, inset)
        isSelected = selected
        isFocusable = true
        contentDescription = style.label
        if (selected) background = strokeBg(colors.primaryContainer, dp(16).toFloat(), colors.primary, dp(2))
        addView(
            ImageView(context).apply {
                setImageResource(preview)
                adjustViewBounds = true
                roundCorners(10f)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        addView(
            makeText(context, style.label, Type.LABEL_MEDIUM, if (selected) colors.onPrimaryContainer else colors.onSurface).apply {
                gravity = Gravity.CENTER
                setPadding(0, inset, 0, 0)
            },
        )
    }
}
