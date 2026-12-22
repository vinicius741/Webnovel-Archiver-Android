package com.vinicius741.webnovelarchiver.source.network

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.VisibleForTesting
import com.vinicius741.webnovelarchiver.data.diagnostics.BypassEventCategory
import com.vinicius741.webnovelarchiver.data.diagnostics.BypassEventLog
import com.vinicius741.webnovelarchiver.platform.WebViewSafety
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Renders a Cloudflare-blocked request in a detached WebView and returns its content to OkHttp. A
 * cf_clearance cookie replayed through OkHttp's different network fingerprint can be re-challenged,
 * so the response WebView actually loaded is kept instead of retried. Interactive challenges still
 * fall through to [com.vinicius741.webnovelarchiver.feature.browser.CloudflareSolveActivity].
 *
 * Polling runs on its own timer, not WebView page callbacks: some device WebView builds omit
 * onPageStarted/onPageFinished for a detached WebView even though the document loads. Every poll
 * goes through [GuardedJavascript], so an unanswered script cannot end the polling.
 *
 * The WebView is never attached to a window, but it is laid out at the display's size: left
 * unmeasured it reports a 0×0 viewport, in which nothing on the page is ever visible.
 *
 * A host's WebView stays for the next request, then closes after [idleCloseMs] without one: its page's
 * scripts keep running, and keep using battery, for as long as it lives. The cookies outlive it.
 */
object CloudflareWebViewSolver {
    private data class BrowserSession(
        var webView: WebView? = null,
        /** Renders using [webView] now. Main thread only, like [idleClose]. */
        var rendering: Int = 0,
        var idleClose: Runnable? = null,
    )

    private val sessions = ConcurrentHashMap<String, BrowserSession>()

    /** One for every render: a handler can only cancel a delayed close it posted itself. */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Longer than the gaps between the chapters of one download run, so a run keeps its WebView. */
    @VisibleForTesting
    @Volatile
    internal var idleCloseMs = IDLE_CLOSE_MS

    /** How many hosts have a live WebView. Main thread only. */
    @VisibleForTesting
    internal fun openPages(): Int = sessions.values.count { it.webView != null }

    internal fun render(
        context: Context,
        request: CloudflareWebViewRequest,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): CloudflareRenderOutcome {
        CloudflareSolverThreadGuard.requireBackgroundThread(
            Looper.myLooper() == Looper.getMainLooper(),
        )
        val latch = CountDownLatch(1)
        val renderedPage = AtomicReference<CloudflareRenderedPage?>(null)
        val requestClosed = AtomicBoolean(false)
        val failure = AtomicReference<CloudflareRenderFailure?>(null)
        // The poll budget races the await timeout; the last observed document state carries the reason either way.
        val lastPollNote = AtomicReference("no poll completed")
        val lastPollSawChallenge = AtomicBoolean(false)
        val javascript = GuardedJavascript(mainHandler)
        var contentWaitStartedAt = 0L
        val session = sessions.getOrPut(hostKey(request.url)) { BrowserSession() }
        val renderId = BypassEventLog.nextId("r")
        BypassEventLog.record(
            BypassEventCategory.CF,
            "render_start",
            hostKey(request.url),
            "renderId" to renderId,
            "method" to request.method,
        )

        fun finishWith(failed: CloudflareRenderFailure) {
            failure.compareAndSet(null, failed)
            latch.countDown()
        }

        mainHandler.post {
            session.rendering++
            session.idleClose?.let(mainHandler::removeCallbacks)
            val userAgent = request.userAgent.takeUnless { SourceUserAgent.keepsWebViewDefault(request.url) }
            val web = sessionWebView(context, session, userAgent.orEmpty())

            fun inspectPage(
                view: WebView,
                effectiveUrl: String,
                pollsRemaining: Int = MAX_DOM_POLLS,
            ) {
                if (requestClosed.get()) return
                val onLost = {
                    if (!requestClosed.get()) {
                        recordLostPoll(renderId, hostKey(request.url), pollsRemaining)
                        if (pollsRemaining > 0) {
                            inspectPage(view, view.url ?: effectiveUrl, pollsRemaining - 1)
                        } else {
                            finishWith(CloudflareRenderPollPlanning.failureOnTimeout(lastPollSawChallenge.get()))
                        }
                    }
                }
                javascript.evaluate(view, PAGE_STATE_SCRIPT, onLost) { json ->
                    if (requestClosed.get()) return@evaluate
                    val state = CloudflarePageStateDecoder.decode(json)
                    val documentUrl = state.documentUrl.ifBlank { effectiveUrl }
                    val isChallenge = SourceAccessBlockDetector.isChallengeHtml(state.html)
                    lastPollSawChallenge.set(
                        CloudflareRenderPollPlanning.challengeShowing(lastPollSawChallenge.get(), state, isChallenge),
                    )
                    lastPollNote.set(
                        "url=${state.documentUrl} readyState=${state.readyState} stale=${state.stale} " +
                            "challenge=$isChallenge htmlLen=${state.html.length}",
                    )
                    val isRequestedResource =
                        CloudflareRenderedPageValidator.matchesRequestedResource(request, documentUrl)
                    if (
                        CloudflareRenderPollPlanning.shouldStartContentWait(
                            state,
                            isChallenge,
                            isRequestedResource,
                            contentWaitStartedAt,
                        )
                    ) {
                        contentWaitStartedAt = android.os.SystemClock.elapsedRealtime()
                    }
                    val contentWaitExpired =
                        contentWaitStartedAt != 0L &&
                            android.os.SystemClock.elapsedRealtime() - contentWaitStartedAt >= CONTENT_WAIT_MILLIS
                    val decision =
                        CloudflareRenderPollPlanning.decide(
                            isStaleDocument = state.stale,
                            documentUrl = documentUrl,
                            readyState = state.readyState,
                            isChallenge = isChallenge,
                            isRequestedResource = isRequestedResource,
                            contentWaitExpired = contentWaitExpired,
                            isExpected = {
                                CloudflareRenderedPageValidator.isExpectedPage(request, documentUrl, state.html)
                            },
                        )
                    recordPoll(renderId, hostKey(request.url), pollsRemaining, state, isChallenge, isRequestedResource, decision)
                    when (decision) {
                        CloudflareRenderPollDecision.ACCEPT_PAGE ->
                            if (renderedPage.compareAndSet(null, CloudflareRenderedPage(state.html, documentUrl))) {
                                CloudflareCookies.flush()
                                latch.countDown()
                            }

                        CloudflareRenderPollDecision.KEEP_POLLING ->
                            if (pollsRemaining > 0) {
                                mainHandler.postDelayed(
                                    { inspectPage(view, view.url ?: effectiveUrl, pollsRemaining - 1) },
                                    DOM_POLL_INTERVAL_MILLIS,
                                )
                            } else {
                                finishWith(
                                    CloudflareRenderPollPlanning.failureAfterPolls(
                                        state,
                                        documentUrl,
                                        isChallenge,
                                        isRequestedResource,
                                        contentWaitExpired,
                                    ),
                                )
                            }

                        CloudflareRenderPollDecision.REJECT_PAGE ->
                            // Return the settled-but-unexpected page: the parser's selector check
                            // fails one job with a typed error instead of blocking the source.
                            finishWith(
                                CloudflareRenderFailure.PageContentUnexpected(
                                    CloudflareRenderedPage(state.html, documentUrl),
                                ),
                            )
                    }
                }
            }

            web.webViewClient = renderClient(session, request.usesBrowserFetch, ::finishWith)
            if (request.usesBrowserFetch) {
                CloudflareWebViewFormPost(
                    web = web,
                    request = request,
                    mainHandler = mainHandler,
                    isClosed = requestClosed::get,
                    onPage = { page ->
                        if (renderedPage.compareAndSet(null, page)) {
                            CloudflareCookies.flush()
                            latch.countDown()
                        }
                    },
                    onFailure = ::finishWith,
                    onPoll = { note, challenge ->
                        lastPollNote.set(note)
                        lastPollSawChallenge.set(challenge)
                    },
                    javascript = javascript,
                ).start()
                return@post
            }
            // The persistent session WebView still shows the previous request's page; mark it stale
            // before navigating (from the marker's own callback) so a fresh document is never marked.
            // Unanswered, the old page may be unmarked and this WebView is not responding: end the
            // render as a stall now, so the retry starts in a fresh WebView without the full wait.
            val onMarkerLost = { if (!requestClosed.get()) finishWith(CloudflareRenderFailure.TimedOut) }
            javascript.evaluate(web, STALE_MARKER_SCRIPT, onMarkerLost) {
                when {
                    requestClosed.get() -> Unit
                    request.method == "GET" -> {
                        web.loadUrl(request.url, request.headers)
                        // View.post queues work until attachment on Samsung; this WebView is deliberately detached, so use the main Looper.
                        mainHandler.post { inspectPage(web, request.url) }
                    }
                    else -> finishWith(CloudflareRenderFailure.UnsupportedMethod)
                }
            }
        }

        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        requestClosed.set(true)
        failure.compareAndSet(null, CloudflareRenderPollPlanning.failureOnTimeout(lastPollSawChallenge.get()))

        val outcome = completedOutcome(request, renderId, renderedPage, failure, lastPollNote)
        mainHandler.post {
            settleSession(session, discard = outcome is CloudflareRenderOutcome.Stalled)
            session.rendering--
            if (session.rendering == 0) closeWhenIdle(session)
        }
        return outcome
    }

    /** The host's persistent WebView, created on first use, stopped and given [userAgent] unless blank. */
    private fun sessionWebView(
        context: Context,
        session: BrowserSession,
        userAgent: String,
    ): WebView {
        val web =
            session.webView
                ?: WebView(context).also { created ->
                    WebViewSafety.applyBrowserSettings(created)
                    layOutAtDisplaySize(created)
                    session.webView = created
                }
        web.stopLoading()
        // Blank for a source that keeps the WebView's own string: the setting stays at its default.
        if (userAgent.isNotBlank()) web.settings.userAgentString = userAgent
        return web
    }

    /** A stalled WebView is discarded: whatever left it unresponsive stays with it, and the retry gets a new one. */
    private fun settleSession(
        session: BrowserSession,
        discard: Boolean,
    ) {
        if (discard) {
            session.webView?.let(WebViewSafety::destroy)
            session.webView = null
        } else {
            session.webView?.stopLoading()
        }
    }

    private fun closeWhenIdle(session: BrowserSession) {
        if (session.webView == null) return
        val close =
            Runnable {
                session.webView?.let(WebViewSafety::destroy)
                session.webView = null
            }
        session.idleClose = close
        mainHandler.postDelayed(close, idleCloseMs)
    }

    private fun layOutAtDisplaySize(web: WebView) {
        val metrics = web.resources.displayMetrics
        web.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
        )
        web.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
    }

    private fun renderClient(
        session: BrowserSession,
        isBrowserFetch: Boolean,
        finishWith: (CloudflareRenderFailure) -> Unit,
    ): WebViewClient =
        object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                finishWith(CloudflareRenderFailure.RenderProcessGone)
                // A gone renderer leaves the WebView unusable; destroy it so a clean
                // replacement can be created, instead of only dropping the session reference.
                view?.let(WebViewSafety::destroy)
                session.webView = null
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                failingRequest: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (failingRequest?.isForMainFrame == true) {
                    finishWith(CloudflareRenderFailure.MainFrameTransportError)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                failingRequest: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (
                    failingRequest?.isForMainFrame == true &&
                    !isBrowserFetch &&
                    errorResponse?.statusCode !in setOf(403, 429, 503)
                ) {
                    finishWith(
                        CloudflareRenderFailure.MainFrameHttpError(errorResponse?.statusCode ?: 500),
                    )
                }
            }
        }

    private fun completedOutcome(
        request: CloudflareWebViewRequest,
        renderId: String,
        renderedPage: AtomicReference<CloudflareRenderedPage?>,
        failure: AtomicReference<CloudflareRenderFailure?>,
        lastPollNote: AtomicReference<String>,
    ): CloudflareRenderOutcome {
        val outcome =
            renderedPage.get()?.let(CloudflareRenderOutcome::Rendered)
                ?: CloudflareRenderOutcomePlanning.outcome(failure.get())
        val failed = failure.get() ?: CloudflareRenderFailure.TimedOut
        val outcomeName =
            when (outcome) {
                is CloudflareRenderOutcome.Rendered -> "rendered"
                is CloudflareRenderOutcome.PageContentUnexpected -> "page_content_unexpected"
                is CloudflareRenderOutcome.OriginHttpError -> "origin_http_${outcome.statusCode}"
                CloudflareRenderOutcome.TransportError -> "transport_error"
                is CloudflareRenderOutcome.Stalled -> "stalled:${failed.note}"
                is CloudflareRenderOutcome.NeedsManualVerification -> "needs_manual:${failed.note}"
            }
        BypassEventLog.record(
            BypassEventCategory.CF,
            "render_finished",
            hostKey(request.url),
            "renderId" to renderId,
            "outcome" to outcomeName,
        )
        if (outcome !is CloudflareRenderOutcome.Rendered) {
            val reason =
                if (failed is CloudflareRenderFailure.MainFrameHttpError) {
                    "main_frame_http_${failed.statusCode}"
                } else {
                    failed.note
                }
            Timber.w(
                "Cloudflare WebView render gave up: url=%s note=%s lastPoll=[%s]",
                request.url,
                reason,
                lastPollNote.get(),
            )
        }
        return outcome
    }

    private fun recordPoll(
        renderId: String,
        host: String,
        pollsRemaining: Int,
        state: CloudflarePageState,
        isChallenge: Boolean,
        isRequestedResource: Boolean,
        decision: CloudflareRenderPollDecision,
    ) {
        BypassEventLog.record(
            BypassEventCategory.CF,
            "render_poll",
            host,
            "renderId" to renderId,
            "pollN" to (MAX_DOM_POLLS - pollsRemaining),
            "readyState" to state.readyState,
            "stale" to state.stale,
            "challenge" to isChallenge,
            "resource" to isRequestedResource,
            "decision" to decision.name.substringBefore("_").lowercase(),
        )
    }

    private fun recordLostPoll(
        renderId: String,
        host: String,
        pollsRemaining: Int,
    ) {
        BypassEventLog.record(
            BypassEventCategory.CF,
            "render_poll_lost",
            host,
            "renderId" to renderId,
            "pollN" to (MAX_DOM_POLLS - pollsRemaining),
        )
    }

    /** Destroys renderer processes; CookieManager/WebStorage reset is owned by Settings. */
    fun destroySessions() {
        val existing = sessions.values.toList()
        sessions.clear()
        val destroy = {
            existing.forEach { session ->
                session.webView?.let(WebViewSafety::destroy)
                session.webView = null
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroy()
        } else {
            mainHandler.post(destroy)
        }
    }

    private fun hostKey(url: String): String =
        runCatching {
            java.net
                .URI(url)
                .host
                .orEmpty()
                .lowercase()
                .removePrefix("www.")
        }.getOrDefault(url)

    private const val STALE_MARKER_SCRIPT = "window.__wnaRenderStale=true"

    private const val PAGE_STATE_SCRIPT =
        "(function(){try{return JSON.stringify({documentUrl:location.href,readyState:document.readyState," +
            "stale:window.__wnaRenderStale===true," +
            "html:document.documentElement?document.documentElement.outerHTML:''})}" +
            "catch(e){return '{\"documentUrl\":\"\",\"readyState\":\"\",\"stale\":false,\"html\":\"\"}'}})()"

    private const val DEFAULT_TIMEOUT_MS = 20_000L
    private const val IDLE_CLOSE_MS = 2 * 60_000L
    private const val DOM_POLL_INTERVAL_MILLIS = 500L
    private const val CONTENT_WAIT_MILLIS = 2_000L
    private const val MAX_DOM_POLLS = 40
}

/** Pure guard kept separately so the main-thread fail-fast behavior has a JVM test. */
internal object CloudflareSolverThreadGuard {
    fun requireBackgroundThread(isMainThread: Boolean) {
        check(!isMainThread) {
            "The hidden Cloudflare WebView solver cannot block the main thread"
        }
    }
}
