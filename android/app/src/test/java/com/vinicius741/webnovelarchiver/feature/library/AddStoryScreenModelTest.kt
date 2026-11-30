package com.vinicius741.webnovelarchiver.feature.library

import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.domain.model.Tab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddStoryScreenModelTest {
    private var tabs = listOf(Tab(id = "b", name = "Later", order = 1), Tab(id = "a", name = "First", order = 0))
    private var libraryTab: String? = "b"

    private fun model() = AddStoryScreenModel({ tabs }, { libraryTab }, scope = CoroutineScope(Job()))

    @Test
    fun newStoriesGoToTheLibrarysTabElseTheFirstTabUntilOneIsPicked() {
        val model = model()
        assertEquals(
            listOf("a", "b"),
            model.state.value.tabs
                .map(Tab::id),
        )
        assertEquals("b", model.state.value.tabId)

        libraryTab = "__all__"
        assertEquals("All is not a real tab: the first one", "a", model.refresh().tabId)

        model.chooseTab(null)
        libraryTab = "b"
        assertNull("a pick (Unassigned) sticks across renders", model.refresh().tabId)

        tabs = emptyList()
        assertNull(model().state.value.tabId)
    }

    @Test
    fun theDraftSurvivesRendersAndStartingAnImportClearsIt() {
        val model = model()
        model.setUrl("https://www.royalroad.com/fiction/1")
        assertEquals("https://www.royalroad.com/fiction/1", model.refresh().url)

        model.importStarted()
        assertEquals("the field is free for the next link", "", model.state.value.url)
    }

    @Test
    fun theImportsInProgressFollowTheBackgroundList() {
        val imports = MutableStateFlow(emptyList<StoryImport>())
        val model = AddStoryScreenModel({ tabs }, { libraryTab }, imports, CoroutineScope(Dispatchers.Unconfined))
        assertTrue(
            model.state.value.imports
                .isEmpty(),
        )

        val running = StoryImport(id = "ranobes_1", url = "u", sourceId = "ranobes", sourceName = "Ranobes")
        imports.value = listOf(running)
        assertEquals(listOf(running), model.state.value.imports)
    }

    @Test
    fun aNewModelStartsEmpty() {
        model().setUrl("https://example.test")

        assertEquals("", model().state.value.url)
    }
}
