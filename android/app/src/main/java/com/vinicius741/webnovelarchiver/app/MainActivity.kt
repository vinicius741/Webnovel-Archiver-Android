package com.vinicius741.webnovelarchiver.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.Choreographer
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.vinicius741.webnovelarchiver.BuildConfig
import com.vinicius741.webnovelarchiver.app.renderRouteDispatch
import com.vinicius741.webnovelarchiver.data.backup.FullBackupRestorePlanning
import com.vinicius741.webnovelarchiver.data.repository.AppRepository
import com.vinicius741.webnovelarchiver.data.repository.getTtsSession
import com.vinicius741.webnovelarchiver.domain.model.Story
import com.vinicius741.webnovelarchiver.domain.story.UpdatesPlanning
import com.vinicius741.webnovelarchiver.download.DownloadEngine
import com.vinicius741.webnovelarchiver.epub.EpubEngine
import com.vinicius741.webnovelarchiver.feature.ai.attachAiJobChip
import com.vinicius741.webnovelarchiver.feature.browser.ACTION_IMPORT_CURRENT_URL
import com.vinicius741.webnovelarchiver.feature.browser.SourceAccessRetryCoordinator
import com.vinicius741.webnovelarchiver.feature.browser.SourceCheckOutcomes
import com.vinicius741.webnovelarchiver.feature.browser.importFromBrowser
import com.vinicius741.webnovelarchiver.feature.cleanup.CleanupScreenStatePersistence
import com.vinicius741.webnovelarchiver.feature.library.LibraryScreenStatePersistence
import com.vinicius741.webnovelarchiver.feature.library.StoryImportControls
import com.vinicius741.webnovelarchiver.feature.library.showAddStory
import com.vinicius741.webnovelarchiver.feature.library.showLibrary
import com.vinicius741.webnovelarchiver.feature.player.TtsMiniPlayer
import com.vinicius741.webnovelarchiver.feature.settings.BackupExports
import com.vinicius741.webnovelarchiver.feature.settings.HostBackupExportHost
import com.vinicius741.webnovelarchiver.feature.settings.maybePromptForAppUpdate
import com.vinicius741.webnovelarchiver.feature.settings.refreshAppUpdate
import com.vinicius741.webnovelarchiver.feature.settings.refreshPatreonAccount
import com.vinicius741.webnovelarchiver.feature.settings.refreshSettingsHub
import com.vinicius741.webnovelarchiver.feature.settings.showDataBackup
import com.vinicius741.webnovelarchiver.feature.updates.HostUpdatesSyncHost
import com.vinicius741.webnovelarchiver.feature.updates.UpdatesSyncs
import com.vinicius741.webnovelarchiver.narration.NarrationForegroundService
import com.vinicius741.webnovelarchiver.navigation.AppNavigator
import com.vinicius741.webnovelarchiver.navigation.AppRoute
import com.vinicius741.webnovelarchiver.navigation.RouteViewMemory
import com.vinicius741.webnovelarchiver.navigation.ScreenBack
import com.vinicius741.webnovelarchiver.navigation.ScreenHost
import com.vinicius741.webnovelarchiver.navigation.ScreenModelStore
import com.vinicius741.webnovelarchiver.navigation.ShellBadgePlanning
import com.vinicius741.webnovelarchiver.navigation.ShellDestination
import com.vinicius741.webnovelarchiver.navigation.openDestination
import com.vinicius741.webnovelarchiver.navigation.runUiOperation
import com.vinicius741.webnovelarchiver.operations.StoryOperations
import com.vinicius741.webnovelarchiver.perf.PerfInstrumentation
import com.vinicius741.webnovelarchiver.perf.PerfRecorder
import com.vinicius741.webnovelarchiver.sync.StorySyncEngine
import com.vinicius741.webnovelarchiver.tts.TtsEngine
import com.vinicius741.webnovelarchiver.tts.TtsPlaybackError
import com.vinicius741.webnovelarchiver.tts.TtsPlaybackErrorKind
import com.vinicius741.webnovelarchiver.tts.TtsSessionPlanning
import com.vinicius741.webnovelarchiver.ui.AppShell
import com.vinicius741.webnovelarchiver.ui.FoldTracker
import com.vinicius741.webnovelarchiver.ui.ThemeManager
import com.vinicius741.webnovelarchiver.ui.alert
import com.vinicius741.webnovelarchiver.ui.captureScreenViewState
import com.vinicius741.webnovelarchiver.ui.launchWhileVisible
import com.vinicius741.webnovelarchiver.ui.systemBarBottom
import com.vinicius741.webnovelarchiver.ui.systemBarTop
import com.vinicius741.webnovelarchiver.ui.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vinicius741.webnovelarchiver.app.performNotificationPermissionAction as performNotificationPermissionActionExt
import com.vinicius741.webnovelarchiver.app.requestNotificationPermissionForDownload as requestNotificationPermissionForDownloadExt

/**
 * App entry point: lifecycle and wiring only — engines, the root [frame], backup launchers.
 * Screen rendering, navigation, and actions live in the ScreenHost extension files.
 */
class MainActivity :
    AppCompatActivity(),
    ScreenHost {
    override val app: AppCompatActivity get() = this

    /** UI scope wrapping [lifecycleScope] so screen-launched coroutines are cancelled on destroy. */
    override val scope: CoroutineScope by lazy { CoroutineScope(lifecycleScope.coroutineContext) }
    override lateinit var repository: AppRepository
    override lateinit var syncEngine: StorySyncEngine
    override lateinit var downloadEngine: DownloadEngine
    override lateinit var epubEngine: EpubEngine
    override lateinit var ttsEngine: TtsEngine
    override lateinit var frame: FrameLayout
    override lateinit var shell: AppShell
    override var activeStory: Story? = null
    override val operations = StoryOperations()
    override val screenModels = ScreenModelStore()
    override val navigator = AppNavigator()
    override val routeMemory: RouteViewMemory = RouteViewMemory()
    override val backupExports: BackupExports by lazy { BackupExports(HostBackupExportHost(this), scope) }
    override val updatesSyncs: UpdatesSyncs by lazy { UpdatesSyncs(HostUpdatesSyncHost(this), operations, scope) }

    /** Re-render the screen currently on [frame]; set by each screen so config changes can reflow it. */
    override var rerender: (() -> Unit)? = null
    override var onScreenBuilt: (() -> Unit)? = null

    /** Created in [onCreate] once engines/storage are up. */
    override lateinit var foldTracker: FoldTracker
    private var uiReady = false

    /** Whether the activity is resumed, kept even before the container exists. */
    private var resumed = false

    /** The imports from Add story, once the container is built; told whether the app is on screen. */
    private var visibleImports: com.vinicius741.webnovelarchiver.operations.StoryImports? = null

    private var restoredNavigation = false

    /**
     * True once [onNewIntent] replaced the launch intent before the UI was ready. A notification tap
     * into a process-killed task recreates the activity with its saved stack and the original
     * launch intent, then hands the tap over as a pending new intent, so it lands here, not as
     * the launch intent.
     */
    private var intentArrivedBeforeUiReady = false

    /**
     * Always registered, enabled only while the screen handles Back (see [refreshBackCallback]);
     * disabled otherwise so the OS predictive back-to-home applies.
     */
    private val backCallback =
        object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (screenBack?.handle() == true) {
                    refreshBackCallback()
                    return
                }
                // The screen's state changed since the callback was enabled: let Android leave the app.
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                refreshBackCallback()
            }
        }

    override val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (uiReady) refreshSettingsHub()
        }

    override var screenBack: ScreenBack? = null
        set(value) {
            field = value
            refreshBackCallback()
        }

    override fun refreshBackCallback() {
        backCallback.isEnabled = screenBack?.handlesBack == true
    }

    override val importFullBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            runUiOperation(
                "import full backup",
                onExpectedError = { error ->
                    toast(error.message ?: "Restore failed")
                    showDataBackup()
                },
            ) {
                val outcome = repository.importFullBackupUri(uri)
                toast(outcome)
                // R12: restore failures return a message string, not an exception. Most carry
                // RESTORE_FAILED_PREFIX; verify-stage ("Restore verify failed: …") and missing-input
                // returns don't, so only restoreSummary's "Restored …" counts as success.
                if (outcome.startsWith(FullBackupRestorePlanning.RESTORE_FAILED_PREFIX) || !outcome.startsWith("Restored")) {
                    showDataBackup()
                } else {
                    showLibrary()
                }
            }
        }

    override fun startActivityForResult(
        intent: android.content.Intent,
        requestCode: Int,
        options: Bundle?,
    ) {
        if (DevEnvironment.blocksExternalIntent(intent)) {
            android.widget.Toast
                .makeText(this, "External browsing is disabled in simulation", android.widget.Toast.LENGTH_SHORT)
                .show()
            return
        }
        super.startActivityForResult(intent, requestCode, options)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoredNavigation = restoreNavigationState(savedInstanceState)
        startPerfSessionIfRequested()
        // Screens render into `frame`; the app shell around it docks the TTS mini player and the
        // navigation bar below it (or the rail beside it on the inner screen) across rebuilds.
        frame = FrameLayout(this)
        shell =
            AppShell(
                context = this,
                frame = frame,
                systemBarBottom = { systemBarBottom() },
                systemBarTop = { systemBarTop() },
                onDestination = ::onDestinationTapped,
                onAddStory = { if (uiReady) showAddStory() },
            )
        val root = shell.overlayHost
        setContentView(shell.root)
        holdSplashScreenUntilFirstContent { uiReady }
        onBackPressedDispatcher.addCallback(this, backCallback)
        scope.launch {
            val startup =
                runCatching {
                    showStartupLoading()
                    val container = (application as WebnovelArchiverApp).awaitContainer()
                    repository = container.repository
                    syncEngine = container.syncEngine
                    epubEngine = container.epubEngine
                    // Control/enqueue handle only; the service owns the process loop.
                    downloadEngine =
                        DownloadEngine(
                            repository,
                            container.network,
                            container.downloadPacer,
                            ownsProcessLoop = false,
                            time = container.time,
                        )
                    ttsEngine = container.ttsEngine
                    ttsEngine.addErrorListener(audioNotGeneratedListener)
                    val miniPlayer = TtsMiniPlayer(this@MainActivity)
                    onScreenBuilt = miniPlayer::onRouteRendered
                    miniPlayer.attach(shell.miniSlot)
                    attachAiJobChip(root)
                    attachAiJobBridges()
                    operations.imports = container.storyImports
                    container.awaitRepositoryReady()
                    attachShellBadges(container.narration)
                    initializeUiAfterRepositoryReady()
                    attachStoryImportBridge(container.storyImports)
                    ttsEngine.restorePausedSession()
                    container.simulation?.attachIndicator(root)
                    container.simulation?.onUiReady(this@MainActivity, container)
                }
            startup.onFailure(::showStartupFailure)
        }
    }

    /**
     * How an import from Add story ended, shown while the app is on screen (away, a notification says
     * it and it is shown on return). Attached once the UI is ready, so an outcome held while away can
     * open a screen. The events go out only while the imports are told the app is visible: subscribe
     * first, then say so.
     */
    private fun attachStoryImportBridge(imports: com.vinicius741.webnovelarchiver.operations.StoryImports) {
        val controls = StoryImportControls(this)
        scope.launch {
            imports.events.collect { event ->
                // Paused between the emit and here (a check's browser, Home): keep it for the return.
                if (resumed && !isFinishing) controls.present(event) else imports.holdForReturn(event)
            }
        }
        visibleImports = imports
        imports.appVisible = resumed
    }

    /** Initializes storage-backed UI state only after migration and repository hydration finish. */
    private suspend fun initializeUiAfterRepositoryReady() {
        // Before startup-state resolution so dev targets and TTS resume see the restored library.
        val devRestoreAttempted =
            if (BuildConfig.DEBUG) {
                maybeRestoreFullBackupForDev()
            } else {
                false
            }
        val startupState =
            run {
                val resumeTarget =
                    TtsSessionPlanning.readerResumeTarget(repository.getTtsSession()) { storyId ->
                        repository.story(storyId)
                    }
                val devTarget =
                    if (BuildConfig.DEBUG) {
                        DevLaunchPlanning.resolve(
                            screenName = intent.getStringExtra(DevLaunchPlanning.EXTRA_DEV_START_SCREEN),
                            storyOverride = intent.getStringExtra(DevLaunchPlanning.EXTRA_DEV_START_STORY),
                            chapterOverride = intent.getStringExtra(DevLaunchPlanning.EXTRA_DEV_START_CHAPTER),
                            libraryProvider = repository::library,
                        )
                    } else {
                        null
                    }
                InitialStartupState(
                    resumeTarget = resumeTarget,
                    devTarget = devTarget,
                )
            }
        applyWindowTheme()
        if (BuildConfig.DEBUG &&
            (
                devRestoreAttempted ||
                    DevLibraryReportPlanning.requested(intent.getStringExtra(DevLibraryReportPlanning.EXTRA_DEV_LIBRARY_REPORT))
            )
        ) {
            writeDevLibraryReport()
        }
        // All configChanges are declared in the manifest, so fold/unfold/rotation never recreates
        // the activity — observe the fold sensor and re-render for the layout to adapt.
        foldTracker = FoldTracker(this, scope)
        scope.launch {
            foldTracker.isFoldingFeature.collect { runOnUiThread { rerender?.invoke() } }
        }
        uiReady = true
        recordUiReadyForPerf()
        routeInitialIntent(intent, startupState)
        maybePromptForAppUpdate()
    }

    private fun routeInitialIntent(
        intent: Intent,
        startupState: InitialStartupState,
    ) {
        val route =
            StartupPlanning.initialRoute(
                devTarget = startupState.devTarget,
                browserImportUrl = browserImportUrl(intent),
                notificationRoute = intent.openRoute(),
                restoredNavigation = restoredNavigation,
                intentArrivedBeforeUiReady = intentArrivedBeforeUiReady,
                readerResumeTarget = startupState.resumeTarget?.let { AppRoute.Reader(it.storyId, it.chapterId) },
            )
        when (route) {
            is StartupPlanning.InitialRoute.Dev -> openDeepRoute(route.route)
            is StartupPlanning.InitialRoute.BrowserImport -> {
                showLibrary()
                importFromBrowser(route.url)
            }
            is StartupPlanning.InitialRoute.OnRestoredStack -> renderRoute(route.route)
            is StartupPlanning.InitialRoute.Deep -> openDeepRoute(route.route)
            StartupPlanning.InitialRoute.Restored -> renderRoute(navigator.current)
            StartupPlanning.InitialRoute.Library -> showLibrary()
        }
    }

    /** Opens a cold-start target on top of its parents, so Back walks up to the Library instead of out. */
    private fun openDeepRoute(route: AppRoute) {
        navigator.resetTo(route)
        renderRoute(route)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!uiReady) {
            // routeInitialIntent picks this intent up once startup finishes.
            intentArrivedBeforeUiReady = true
            return
        }
        browserImportUrl(intent)?.let { url ->
            showLibrary()
            importFromBrowser(url)
            return
        }
        // A notification tap opens its screen on top of the current one, so Back returns there.
        intent.openRoute()?.let(::renderRoute)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // Null until the container is built; the bridge then copies [resumed].
        visibleImports?.appVisible = true
        SourceAccessRetryCoordinator.consumeReadyRetry()?.invoke()
        SourceCheckOutcomes.returnedToApp(DevEnvironment.active?.time?.nowMillis() ?: System.currentTimeMillis())
        // Returning from Android's notification settings: refresh the Settings row.
        if (uiReady) refreshSettingsHub()
        // Returning from Firefox: refresh which setup steps are done.
        if (uiReady) refreshPatreonAccount()
        // Returning from the browser: refresh the "checked" time and state.
        if (uiReady && navigator.current == AppRoute.AppUpdate) refreshAppUpdate()
        if (uiReady) maybePromptForAppUpdate()
        // Queued audio starts generating whenever the app is in front, even if a background start was refused.
        if (uiReady) appContainer.narration.let { if (it.hasRunnableWork()) NarrationForegroundService.start(this) }
    }

    override fun onPause() {
        resumed = false
        visibleImports?.appVisible = false
        super.onPause()
    }

    /**
     * Play reached a chapter whose audio is not generated (mini-player, Now Playing, a restored
     * session): say so. The engine has already queued it first.
     */
    private val audioNotGeneratedListener: (TtsPlaybackError) -> Unit = { error ->
        if (error.kind == TtsPlaybackErrorKind.AudioNotGenerated) {
            runOnUiThread {
                if (!uiReady || isFinishing) return@runOnUiThread
                toast(getString(com.vinicius741.webnovelarchiver.R.string.tts_error_audio_not_generated))
            }
        }
    }

    override fun onUserInteraction() {
        recordInteractionForPerf()
        super.onUserInteraction()
    }

    override fun onDestroy() {
        finishPerfSession()
        screenModels.clear()
        // Destroy lingering reader WebViews so they can't leak the activity reference.
        com.vinicius741.webnovelarchiver.platform.WebViewSafety
            .disposeAll(frame)
        // The engine is process-wide: drop only this activity's listener. The reader's stops with its page.
        if (::ttsEngine.isInitialized) ttsEngine.removeErrorListener(audioNotGeneratedListener)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        captureScreenViewState()
        outState.putStringArrayList(STATE_ROUTE_STACK, ArrayList(navigator.encodedStack()))
        routeMemory.save(outState)
        LibraryScreenStatePersistence.save(screenModels, outState)
        CleanupScreenStatePersistence.save(screenModels, outState)
        super.onSaveInstanceState(outState)
    }

    override fun renderRoute(route: AppRoute) = renderRouteDispatch(route)

    private fun restoreNavigationState(state: Bundle?): Boolean {
        state ?: return false
        // Library view memory restores even when the route stack can't: the root Library screen uses it too.
        LibraryScreenStatePersistence.restore(screenModels, state)
        CleanupScreenStatePersistence.restore(screenModels, state)
        val stack = state.getStringArrayList(STATE_ROUTE_STACK) ?: return false
        if (!navigator.restore(stack)) return false
        if (navigator.current == AppRoute.Working) {
            navigator.reset()
            return false
        }
        routeMemory.restore(state)
        return true
    }

    /**
     * The manifest declares all configChanges, so Android never recreates this activity on
     * rotate/fold/theme change — re-render so the responsive layout reflows immediately.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        shell.onConfigurationChanged()
        rerender?.invoke()
    }

    /**
     * Keeps the navigation badges current: novels whose next chapter may be out (Updates), novels
     * with chapters waiting to download (Downloads), and a dot while audio generates (Listen).
     */
    private fun attachShellBadges(narration: com.vinicius741.webnovelarchiver.narration.NarrationCoordinator) {
        scope.launchWhileVisible(this, Dispatchers.Main.immediate) {
            repository.downloadState.collect { snapshot ->
                shell.setBadge(ShellDestination.DOWNLOADS, ShellBadgePlanning.downloadsBadge(snapshot.queue))
            }
        }
        // Badges follow only while the app is visible: the flows replay on return, and planning the
        // Updates overview on every download tick in the background would cost battery for nothing.
        // Forecasting every novel is too slow for the main thread on each download tick, so the
        // Updates overview is planned in the background when the library changes. The Updates
        // screen reuses that plan, so opening it skips the forecast.
        scope.launchWhileVisible(this, Dispatchers.Main.immediate) {
            val cache = updatesSyncs.overviewCache
            repository.downloadState.collectLatest { snapshot ->
                val now = System.currentTimeMillis()
                // A fresh plan is shown again, not skipped: a plan interrupted by a newer snapshot
                // is kept by the cache without ever having reached the badge.
                val overview =
                    cache.fresh(snapshot.library, now)
                        ?: withContext(Dispatchers.Default) { cache.plan(snapshot.library, now) }
                shell.setBadge(ShellDestination.UPDATES, overview.count(UpdatesPlanning.Section.MAY_BE_OUT))
            }
        }
        scope.launchWhileVisible(this, Dispatchers.Main.immediate) {
            narration.progress.collect { progress -> shell.setBadge(ShellDestination.LISTEN, null, dot = progress != null) }
        }
    }

    /** A destination tapped while the previous tap's screen has not been built yet. */
    private var pendingDestination: ShellDestination? = null

    /**
     * A navigation bar / rail tap: start that destination's history over the Library root. The tapped
     * item is selected first and that frame drawn before the screen builds, so the tap answers at
     * once even when the destination takes a moment to build. Taps in that gap retarget it.
     */
    private fun onDestinationTapped(destination: ShellDestination) {
        if (!uiReady) return
        val alreadyPending = pendingDestination != null
        pendingDestination = destination
        shell.preselect(destination)
        if (alreadyPending) return
        Choreographer.getInstance().postFrameCallback {
            // Posted from the frame callback, so it runs after this frame's traversal has drawn the selection.
            frame.post {
                val target = pendingDestination ?: return@post
                pendingDestination = null
                if (!isDestroyed) openDestination(target)
            }
        }
    }

    private fun applyWindowTheme() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = ThemeManager.colors.background
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false
    }

    override fun performNotificationPermissionAction() {
        performNotificationPermissionActionExt()
    }

    override fun requestNotificationPermissionForDownload() {
        requestNotificationPermissionForDownloadExt()
    }

    private fun browserImportUrl(intent: Intent?): String? =
        intent
            ?.dataString
            ?.takeIf { intent.action == ACTION_IMPORT_CURRENT_URL }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private data class InitialStartupState(
        val resumeTarget: TtsSessionPlanning.ReaderResumeTarget?,
        val devTarget: AppRoute?,
    )

    private companion object {
        const val STATE_ROUTE_STACK = "navigation.route_stack"
    }
}

internal fun MainActivity.startPerfSessionIfRequested() {
    if (BuildConfig.DEBUG) PerfRecorder.maybeStartFromIntent(this, intent)
}

internal fun MainActivity.recordUiReadyForPerf() {
    if (BuildConfig.DEBUG) PerfInstrumentation.recordUiReady()
}

internal fun MainActivity.recordInteractionForPerf() {
    if (BuildConfig.DEBUG) PerfRecorder.recordInteraction()
}

internal fun MainActivity.finishPerfSession() {
    if (BuildConfig.DEBUG) PerfRecorder.onActivityDestroyed()
}
