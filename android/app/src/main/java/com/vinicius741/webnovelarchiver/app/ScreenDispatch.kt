package com.vinicius741.webnovelarchiver.app

import com.vinicius741.webnovelarchiver.feature.ai.showAiControls
import com.vinicius741.webnovelarchiver.feature.cleanup.showCleanupRules
import com.vinicius741.webnovelarchiver.feature.details.showChapterSelection
import com.vinicius741.webnovelarchiver.feature.details.showDetails
import com.vinicius741.webnovelarchiver.feature.details.showTrends
import com.vinicius741.webnovelarchiver.feature.downloads.showQueue
import com.vinicius741.webnovelarchiver.feature.library.showAddStory
import com.vinicius741.webnovelarchiver.feature.library.showAuthorNovels
import com.vinicius741.webnovelarchiver.feature.library.showLibrary
import com.vinicius741.webnovelarchiver.feature.library.showLocalLibrary
import com.vinicius741.webnovelarchiver.feature.narration.showNarration
import com.vinicius741.webnovelarchiver.feature.player.showPlayer
import com.vinicius741.webnovelarchiver.feature.reader.showReader
import com.vinicius741.webnovelarchiver.feature.settings.showAiSettings
import com.vinicius741.webnovelarchiver.feature.settings.showAppUpdate
import com.vinicius741.webnovelarchiver.feature.settings.showDataBackup
import com.vinicius741.webnovelarchiver.feature.settings.showDownloadSettings
import com.vinicius741.webnovelarchiver.feature.settings.showPatreonAccount
import com.vinicius741.webnovelarchiver.feature.settings.showSettings
import com.vinicius741.webnovelarchiver.feature.settings.showTabs
import com.vinicius741.webnovelarchiver.feature.settings.showTtsSettings
import com.vinicius741.webnovelarchiver.feature.trending.showTrending
import com.vinicius741.webnovelarchiver.feature.updates.showUpdates
import com.vinicius741.webnovelarchiver.navigation.AppRoute
import com.vinicius741.webnovelarchiver.navigation.ScreenHost

/**
 * Maps an [AppRoute] to its `showXxx()` renderer. Pure delegation — reads no host state — so it
 * lives apart from [MainActivity]'s lifecycle wiring. [MainActivity.renderRoute] is a one-line
 * delegate to this extension. The `when` is exhaustive (no `else`), so a new route does not
 * compile until it has a renderer.
 */
internal fun ScreenHost.renderRouteDispatch(route: AppRoute) {
    when (route) {
        AppRoute.Library -> showLibrary()
        AppRoute.AddStory -> showAddStory()
        AppRoute.LocalLibrary -> showLocalLibrary(this)
        AppRoute.Queue -> showQueue()
        AppRoute.Updates -> showUpdates()
        AppRoute.Trending -> showTrending(this)
        AppRoute.Player -> showPlayer()
        AppRoute.Narration -> showNarration()
        AppRoute.Settings -> showSettings()
        AppRoute.DownloadSettings -> showDownloadSettings()
        AppRoute.TtsSettings -> showTtsSettings()
        AppRoute.AiSettings -> showAiSettings()
        AppRoute.Tabs -> showTabs()
        AppRoute.CleanupRules -> showCleanupRules()
        AppRoute.DataBackup -> showDataBackup()
        AppRoute.AppUpdate -> showAppUpdate()
        is AppRoute.PatreonAccount -> showPatreonAccount(route.storyId)
        AppRoute.Working -> showLibrary()
        is AppRoute.Details, is AppRoute.ChapterSelection, is AppRoute.Trends, is AppRoute.AiControls,
        is AppRoute.AuthorNovels, is AppRoute.Reader,
        -> renderStoryRouteDispatch(route)
    }
}

/** Per-novel routes, split out so [renderRouteDispatch] stays under detekt's complexity budget. */
private fun ScreenHost.renderStoryRouteDispatch(route: AppRoute) {
    when (route) {
        is AppRoute.Details -> showDetails(route.storyId, route.chapters)
        is AppRoute.ChapterSelection -> showChapterSelection(route.storyId, route.selectedChapterIds)
        is AppRoute.Trends -> showTrends(route.storyId, route.focus)
        is AppRoute.AiControls -> showAiControls(route.storyId)
        is AppRoute.AuthorNovels -> showAuthorNovels(route.storyId)
        is AppRoute.Reader -> showReader(route.storyId, route.chapterId)
        else -> showLibrary()
    }
}
