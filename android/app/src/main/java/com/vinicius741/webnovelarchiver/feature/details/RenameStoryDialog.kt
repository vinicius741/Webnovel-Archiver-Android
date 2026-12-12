package com.vinicius741.webnovelarchiver.feature.details

import android.app.AlertDialog
import android.text.InputType
import android.widget.LinearLayout
import com.vinicius741.webnovelarchiver.data.diagnostics.ActivityCategory
import com.vinicius741.webnovelarchiver.data.diagnostics.ActivityLog
import com.vinicius741.webnovelarchiver.domain.model.Story
import com.vinicius741.webnovelarchiver.navigation.ScreenHost
import com.vinicius741.webnovelarchiver.ui.Space
import com.vinicius741.webnovelarchiver.ui.applyFormStyle
import com.vinicius741.webnovelarchiver.ui.dp
import com.vinicius741.webnovelarchiver.ui.styledDialogField
import kotlinx.coroutines.launch

/** Renames a local novel whose file gave it a wrong title. Rescanning the folder keeps the new name. */
internal fun ScreenHost.showRenameStoryDialog(story: Story) {
    val input = styledDialogField(story.title, "Title", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
    val container =
        LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(Space.SM), dp(24), 0)
            addView(input)
        }
    val dialog =
        AlertDialog
            .Builder(app)
            .setTitle("Rename novel")
            .setView(container)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
    dialog.show()
    dialog.applyFormStyle()
    input.requestFocus()
    input.selectAll()
    // Set after show so a blank title keeps the dialog open.
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val title = input.text.toString().trim()
        when {
            title.isEmpty() -> input.error = "Enter a title"
            title == story.title -> dialog.dismiss()
            else -> {
                dialog.dismiss()
                scope.launch {
                    repository.renameStory(story.id, title) ?: return@launch
                    ActivityLog.record(ActivityCategory.LIBRARY, "story_renamed", "storyId" to story.id, "title" to title)
                    showStoryScreen(story.id)
                }
            }
        }
    }
}
