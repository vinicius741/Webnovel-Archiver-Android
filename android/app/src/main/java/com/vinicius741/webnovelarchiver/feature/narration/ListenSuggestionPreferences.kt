package com.vinicius741.webnovelarchiver.feature.narration

import android.content.Context
import androidx.core.content.edit

/** The Suggestions panel's state on this device: not library data, so it is not in backups. */
internal class ListenSuggestionPreferences(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences("listen_suggestions", Context.MODE_PRIVATE)

    var open: Boolean
        get() = prefs.getBoolean(KEY_OPEN, false)
        set(value) = prefs.edit { putBoolean(KEY_OPEN, value) }

    var dismissals: SuggestionDismissals
        get() =
            SuggestionDismissals(
                stories =
                    prefs.all.entries
                        .filter { it.key.startsWith(STORY_PREFIX) }
                        .associate { it.key.removePrefix(STORY_PREFIX) to it.value.toString() },
                heardHiddenUntil = prefs.getLong(KEY_HEARD_HIDDEN_UNTIL, 0L),
            )
        set(value) {
            val old = prefs.all.keys.filter { it.startsWith(STORY_PREFIX) }
            prefs.edit {
                old.forEach { remove(it) }
                value.stories.forEach { (storyId, marker) -> putString(STORY_PREFIX + storyId, marker) }
                putLong(KEY_HEARD_HIDDEN_UNTIL, value.heardHiddenUntil)
            }
        }

    private companion object {
        const val KEY_OPEN = "open"
        const val KEY_HEARD_HIDDEN_UNTIL = "heard_hidden_until"
        const val STORY_PREFIX = "story:"
    }
}
