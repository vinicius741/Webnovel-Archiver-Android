package com.vinicius741.webnovelarchiver.feature.details

import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import com.vinicius741.webnovelarchiver.navigation.ScreenHost
import com.vinicius741.webnovelarchiver.ui.Space
import com.vinicius741.webnovelarchiver.ui.ThemeManager
import com.vinicius741.webnovelarchiver.ui.Type
import com.vinicius741.webnovelarchiver.ui.applyFormStyle
import com.vinicius741.webnovelarchiver.ui.dp
import com.vinicius741.webnovelarchiver.ui.makeText
import com.vinicius741.webnovelarchiver.ui.styledDialogField

/** Asks for a local novel's title, starting from [current], and hands the typed one to [onRename]. */
internal fun showRenameStoryDialog(
    host: ScreenHost,
    current: String,
    onRename: (String) -> Unit,
) {
    val app = host.app
    val input = host.styledDialogField(current, "Title", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
    // An inline line rather than EditText.setError, whose popup covers the dialog's buttons.
    val errorLine =
        makeText(app, "Enter a title", Type.BODY_SMALL, ThemeManager.colors.error).apply { visibility = View.GONE }
    val container =
        LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(app.dp(24), app.dp(Space.SM), app.dp(24), 0)
            addView(input)
            addView(errorLine)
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
        val title = input.text.toString()
        if (title.isBlank()) {
            errorLine.visibility = View.VISIBLE
        } else {
            dialog.dismiss()
            onRename(title)
        }
    }
}
