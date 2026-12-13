package com.vinicius741.webnovelarchiver.app

import android.app.Application
import android.content.Context
import android.os.StrictMode
import android.webkit.CookieManager
import com.vinicius741.webnovelarchiver.BuildConfig
import com.vinicius741.webnovelarchiver.data.diagnostics.ActivityLog
import com.vinicius741.webnovelarchiver.data.diagnostics.ActivityLogTree
import com.vinicius741.webnovelarchiver.data.diagnostics.LocalDiagnosticTree
import com.vinicius741.webnovelarchiver.notification.AppNotificationChannels
import com.vinicius741.webnovelarchiver.source.SourceRegistry
import com.vinicius741.webnovelarchiver.source.network.SourceUserAgent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import timber.log.Timber

/**
 * Process-wide [AppContainer] so the activity and download/TTS services share one storage,
 * network client, and engines — duplicate engines would race on the same JSON files.
 */
class WebnovelArchiverApp : Application() {
    private lateinit var containerSetup: Deferred<AppContainer>

    @Volatile private var readyContainer: AppContainer? = null

    val container: AppContainer
        get() = readyContainer ?: runBlocking { awaitContainer() }

    suspend fun awaitContainer(): AppContainer = readyContainer ?: containerSetup.await()

    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        DevEnvironment.requested = DevEnvironmentFactory.requested(this)
        if (DevEnvironment.requested) {
            // Choose the profile before Coil, reader WebViews, UA resolution, or CookieManager.
            if (android.os.Build.VERSION.SDK_INT >= 28) android.webkit.WebView.setDataDirectorySuffix("offline_simulation")
            coil3.SingletonImageLoader.setSafe { imageContext ->
                coil3.ImageLoader
                    .Builder(imageContext)
                    .diskCache(null)
                    .components {
                        add(
                            coil3.network.okhttp.OkHttpNetworkFetcherFactory(callFactory = {
                                checkNotNull(DevEnvironment.active) { "Simulation is not ready" }.aiClient()
                            }),
                        )
                    }.build()
            }
        }
        if (Timber.treeCount == 0) {
            if (BuildConfig.DEBUG) {
                Timber.plant(Timber.DebugTree())
            } else {
                Timber.plant(ReleaseLogTree())
            }
        }
        Timber.plant(LocalDiagnosticTree())
        startActivityLog()
        Timber.plant(ActivityLogTree())
        if (BuildConfig.DEBUG) enableDebugStrictMode()
        // Must exist before Settings opens system controls; creation is idempotent and does not
        // trigger the Android 13 runtime permission prompt.
        AppNotificationChannels.ensureCreated(this)
        // WebSettings.getDefaultUserAgent lazy-loads the WebView provider; calling it synchronously
        // caused a startup ANR. resolveAsync posts the read; the fallback UA is safe since no
        // OkHttp request fires before the user navigates somewhere.
        if (!DevEnvironment.requested) SourceUserAgent.resolveAsync(this)
        // Restore recovery and storage construction can touch thousands of files after an
        // interrupted restore. Keep them off the launch thread before the first activity paints.
        containerSetup =
            startupScope.async {
                val simulation = DevEnvironmentFactory.create(this@WebnovelArchiverApp)
                DevEnvironment.active = simulation
                AppContainer(simulation?.storageContext ?: this@WebnovelArchiverApp, simulation)
                    .apply { init() }
                    .also { readyContainer = it }
            }
        // CookieManager.getInstance() also lazy-loads the WebView provider; defer seeding to the
        // background. OkHttp's cookie jar reads CookieManager lazily per request, so seeds land in time.
        if (!DevEnvironment.requested) startupScope.launch { enableAndSeedCookies() }
    }

    /**
     * The activity log lives in the real app files dir (never the dev simulation's), outside the
     * `webnovel_archiver` root that Clear Local Storage and a full restore replace.
     */
    private fun startActivityLog() {
        ActivityLog.init(
            logDirectory = java.io.File(filesDir, "activity_logs"),
            version =
                ActivityLog.AppVersion(
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE.toLong(),
                    buildType = BuildConfig.BUILD_TYPE,
                    sdkInt = android.os.Build.VERSION.SDK_INT,
                    device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                    pid = android.os.Process.myPid(),
                ),
        )
    }

    private fun enableDebugStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy
                .Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy
                .Builder()
                .detectLeakedClosableObjects()
                .penaltyLog()
                .build(),
        )
    }

    private fun enableAndSeedCookies() {
        runCatching {
            // OkHttp's cookie jar and the in-app WebViews all funnel through CookieManager.
            CookieManager.getInstance().setAcceptCookie(true)
            SourceRegistry
                .all()
                .flatMap { it.descriptor.cookieSeeds }
                .forEach { seed -> cm().setCookie(seed.url, seed.value) }
            cm().flush()
        }
    }

    private fun cm() = CookieManager.getInstance()
}

/** Release-only tree: WARN+ only, so diagnostics survive in shipped builds without DEBUG/INFO noise. */
private class ReleaseLogTree : Timber.Tree() {
    override fun isLoggable(
        tag: String?,
        priority: Int,
    ): Boolean = priority >= android.util.Log.WARN

    override fun log(
        priority: Int,
        tag: String?,
        message: String,
        t: Throwable?,
    ) {
        if (t != null) {
            android.util.Log.println(priority, tag, "$message\n${android.util.Log.getStackTraceString(t)}")
        } else {
            android.util.Log.println(priority, tag, message)
        }
    }
}

internal val Context.readerDocuments get() = appContainer.readerDocuments

val Context.appContainer: AppContainer
    get() = (applicationContext as WebnovelArchiverApp).container
