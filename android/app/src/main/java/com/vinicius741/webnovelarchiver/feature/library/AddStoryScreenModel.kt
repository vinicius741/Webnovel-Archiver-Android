package com.vinicius741.webnovelarchiver.feature.library

import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.Tab
import com.vinicius741.webnovelarchiver.navigation.ScreenModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class AddStoryUiState(
    /** Tabs in display order. */
    val tabs: List<Tab>,
    /** The tab the story is saved to; null is Unassigned. */
    val tabId: String?,
    /** The URL draft. */
    val url: String,
    /** Imports not yet added, oldest first: running, waiting, paused, or stopped by a source check. */
    val imports: List<StoryImport> = emptyList(),
)

/**
 * The Add Story form (`AppRoute.AddStory`): the URL draft, the "Save to tab" pick, and the imports
 * in progress, which run in the background ([com.vinicius741.webnovelarchiver.operations.StoryImports])
 * and outlive this screen. It lives while Add Story is in the history, so a fold, a source browser
 * opened from it, or Back to it keeps the draft, and opening it anew starts empty.
 */
internal class AddStoryScreenModel(
    private val tabs: () -> List<Tab>,
    /** The Library's saved tab, which new stories go to by default. */
    private val libraryTabId: () -> String?,
    private val imports: StateFlow<List<StoryImport>> = MutableStateFlow(emptyList()),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) : ScreenModel(scope) {
    private var url = ""
    private var tabId: String? = null
    private var tabChosen = false
    private val mutableState = MutableStateFlow(compute())

    val state: StateFlow<AddStoryUiState> = mutableState.asStateFlow()

    init {
        scope.launch { imports.collect { refresh() } }
    }

    /** Recomputes the state (the tabs may have changed) and returns it. */
    fun refresh(): AddStoryUiState = compute().also { mutableState.value = it }

    fun setUrl(text: String) {
        url = text
        refresh()
    }

    fun chooseTab(id: String?) {
        tabId = id
        tabChosen = true
        refresh()
    }

    /** The draft became an import: the field is free for the next link. */
    fun importStarted() {
        url = ""
        refresh()
    }

    private fun compute(): AddStoryUiState {
        val tabs = tabs().sortedBy { it.order }
        // Until a pick, new stories go to the Library's current tab when it is a real tab, else the first tab.
        if (!tabChosen) {
            val current = libraryTabId()
            tabId = tabs.firstOrNull { it.id == current }?.id ?: tabs.firstOrNull()?.id
        }
        return AddStoryUiState(tabs, tabId, url, imports.value)
    }
}
