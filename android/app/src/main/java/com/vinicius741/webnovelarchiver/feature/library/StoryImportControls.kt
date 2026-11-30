package com.vinicius741.webnovelarchiver.feature.library

import com.vinicius741.webnovelarchiver.domain.model.StoryImport
import com.vinicius741.webnovelarchiver.feature.browser.CloudflareSolveActivity
import com.vinicius741.webnovelarchiver.feature.browser.SourceAccessRetryCoordinator
import com.vinicius741.webnovelarchiver.feature.browser.showSourceAccessBlockedDialog
import com.vinicius741.webnovelarchiver.feature.details.showDetails
import com.vinicius741.webnovelarchiver.feature.story.handleManualSyncDownloads
import com.vinicius741.webnovelarchiver.navigation.AppRoute
import com.vinicius741.webnovelarchiver.navigation.ScreenHost
import com.vinicius741.webnovelarchiver.operations.StoryImportEvent
import com.vinicius741.webnovelarchiver.operations.StoryImportStart
import com.vinicius741.webnovelarchiver.operations.StoryImports
import com.vinicius741.webnovelarchiver.ui.toast

/**
 * What Add story, the browser's Import novel and the activity do with background imports
 * ([StoryImports]): start, resume, verify a source check, and present how one ended. A small class
 * on the host rather than more `ScreenHost` extensions (the old screen pattern only shrinks).
 */
internal class StoryImportControls(
    val host: ScreenHost,
) {
    val imports: StoryImports get() = host.operations.imports

    private val app get() = host.app
    private val navigator get() = host.navigator

    private fun toast(message: String) = host.toast(message)

    private fun requestNotificationPermissionForDownload() = host.requestNotificationPermissionForDownload()

    private fun showDetails(id: String) = host.showDetails(id)

    private fun handleManualSyncDownloads(
        story: com.vinicius741.webnovelarchiver.domain.model.Story,
        plan: com.vinicius741.webnovelarchiver.operations.SyncDownloadPlan,
    ) = host.handleManualSyncDownloads(story, plan)

    private fun showSourceAccessBlockedDialog(
        url: String,
        retry: () -> Unit,
    ) = host.showSourceAccessBlockedDialog(url, retry)

    /**
     * Starts importing [url] in the background and returns whether it was taken. The import shows on Add
     * story with its progress, and the service starts here, while the app is in front.
     */
    fun start(
        url: String,
        tabId: String?,
    ): Boolean {
        if (url.isBlank()) {
            toast("Enter a URL")
            return false
        }
        requestNotificationPermissionForDownload()
        return when (val started = imports.start(url, tabId)) {
            StoryImportStart.Unsupported -> {
                toast("That link is not a story on a supported site")
                false
            }
            is StoryImportStart.AlreadyImporting -> {
                toast("Already adding ${started.import.title ?: "this story"}")
                true
            }
            is StoryImportStart.Started -> true
        }
    }

    fun resume(import: StoryImport) {
        // Resuming starts the run, and the run starts the service (StoryImports.onActive).
        imports.resume(import.id)
    }

    /**
     * Opens the in-app browser on the import's page to pass the source's check; once it passes and the
     * app returns, the import resumes from the page it stopped on.
     */
    fun verify(import: StoryImport) {
        val token = SourceAccessRetryCoordinator.arm { resume(import) }
        CloudflareSolveActivity.launch(app, import.url, token)
    }

    /** How an import ended, while the app is on screen. Away from it, a notification says it instead. */
    fun present(event: StoryImportEvent) {
        val name = event.import.title ?: "the story"
        val onAddStory = navigator.current == AppRoute.AddStory
        when (event) {
            is StoryImportEvent.Added ->
                if (onAddStory && imports.imports.value.isEmpty()) {
                    // The form gives way to the story it added, as a single fetch always did: Back goes to the Library.
                    navigator.replace(AppRoute.Details(event.import.id))
                    showDetails(event.import.id)
                    handleManualSyncDownloads(event.result.story, event.result.downloads)
                } else {
                    toast("Added $name")
                }
            is StoryImportEvent.NeedsVerification ->
                if (onAddStory) {
                    showSourceAccessBlockedDialog(event.import.url) { resume(event.import) }
                } else {
                    toast("${event.import.sourceName} wants a check. Open Add story to continue $name.")
                }
            is StoryImportEvent.Failed -> toast(event.import.error ?: "Adding $name failed")
        }
    }
}
