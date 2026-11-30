package com.vinicius741.webnovelarchiver.source

import com.vinicius741.webnovelarchiver.domain.model.ChapterInfo
import com.vinicius741.webnovelarchiver.domain.model.NovelMetadata
import com.vinicius741.webnovelarchiver.domain.model.SavedChapterListPage
import com.vinicius741.webnovelarchiver.domain.model.SourceMetricKind
import com.vinicius741.webnovelarchiver.source.network.NetworkClient
import com.vinicius741.webnovelarchiver.source.network.NetworkParseException
import com.vinicius741.webnovelarchiver.source.network.SourceAccessBlockedException
import com.vinicius741.webnovelarchiver.source.network.SourceChapterListIncompleteException
import com.vinicius741.webnovelarchiver.source.network.SourceNetworkPolicy
import java.net.URI

/**
 * Ranobes (ranobes.net), a DataLife Engine site. The novel page carries the metadata and the newest
 * chapters; the complete table of contents is paginated, about 25 chapters per page, so an update
 * check reads one page and only a full sync walks them all.
 *
 * The site moved from ranobes.top, which still serves the same catalog. A link on the former address
 * belongs to this source: it names the same novel, and every request is made to ranobes.net, which
 * stays the first host because the network coordinator names a source's first host in its events.
 *
 * The site locks a device out for about an hour once it reads too fast: 94 requests in 12 minutes
 * tripped it. The request budget stays well under that. The lockout answers the app with a 403
 * "Too many requests" page, or with a 503 and a one-minute Retry-After that it repeats for as long
 * as the lockout lasts, while the same page still opens in a browser on the same connection. Either
 * blocks the whole source, as a Cloudflare challenge does, until the user opens it in the browser.
 *
 * The site's image captcha issues a pass cookie bound to the User-Agent that answered it, and the
 * site's service worker makes every page navigation itself. A WebView applies an assigned
 * User-Agent to the page but not to its service workers, so with the rewritten Chrome string the
 * pass never matched the navigation after it and the captcha came back forever. The source keeps
 * the WebView's own string everywhere, so the page, the service worker and OkHttp all send one.
 */
object RanobesProvider : SourceProvider {
    private const val ID_PREFIX = "ranobes_"

    /** 25 chapters a page: room for 10,000 chapters, and a bound on one full sync's requests. */
    private const val MAX_TOC_PAGES = 400

    /** Chapters on a full table-of-contents page. */
    private const val TOC_PAGE_SIZE = 25

    override val descriptor =
        SourceDescriptor(
            id = "ranobes",
            displayName = "Ranobes",
            browseUrl = "https://ranobes.net",
            hosts = setOf("ranobes.net", "ranobes.top"),
            capabilities = SourceCapabilities(latestChapterSync = true),
            networkPolicy =
                SourceNetworkPolicy(
                    minimumRequestGapMillis = 3_000L,
                    maximumAttempts = 2,
                    retryableStatusCodes = setOf(429, 503),
                    accessLimitStatusCodes = setOf(403, 503),
                    requestWindowMillis = 15L * 60L * 1_000L,
                    maximumRequestsPerWindow = 75,
                ),
            userAgentMode = SourceUserAgentMode.WEBVIEW,
            featuredMetrics =
                listOf(
                    SourceMetricKind.READERS,
                    SourceMetricKind.TOTAL_VIEWS,
                    SourceMetricKind.BOOKMARKS,
                ),
        )

    /** A chapter link names its novel too, so pasting one imports the novel. */
    override fun classifyUrl(url: String): SourceUrlKind? = RanobesAddress.parse(url)?.let { SourceUrlKind.STORY }

    override fun normalizeStoryUrl(url: String): String = RanobesAddress.parse(url)?.storyUrl ?: url.trim()

    override fun getStoryId(url: String): String =
        RanobesAddress.parse(url)?.let { "$ID_PREFIX${it.novelId}" } ?: error("Ranobes novel URL was not recognized")

    override fun getChapterId(url: String): String? = RanobesAddress.parse(url)?.chapterId?.let { "$ID_PREFIX$it" }

    override fun parseMetadata(html: String): NovelMetadata = parseRanobesMetadata(html)

    override fun parseChapterContent(html: String): String = ranobesChapterContent(html)

    override suspend fun getChapterList(
        html: String,
        url: String,
        network: NetworkClient,
        progress: (String) -> Unit,
    ): List<ChapterInfo> {
        val novelId = ranobesNovelId(url)
        // An import keeps the pages it read, so a walk cut short by a pause, a source check or the
        // app closing resumes after the last page it saved instead of spending the request budget
        // on the same pages again. Page 1 is kept too: its counts are the snapshot the later pages
        // are checked against, and a chapter published since only pushes chapters to later pages,
        // where the seam filter below drops the repeat.
        val checkpoint = ChapterListCheckpoint.current()
        val first =
            checkpoint?.saved(1)?.let(::RanobesTocPage) ?: run {
                progress("Fetching chapter list page 1...")
                fetchTocPage(novelId, page = 1, network, checkpoint)
            }
        // The declared page count is authoritative: stopping at a cap would hand back a short list,
        // which a full sync would treat as the author having deleted every chapter it never saw.
        if (first.pageCount > MAX_TOC_PAGES) {
            throw SourceChapterListIncompleteException(
                "Ranobes chapter list spans ${first.pageCount} pages, above the $MAX_TOC_PAGES-page fetch limit",
            )
        }
        val chapters = first.chapters.toMutableList()
        val seen = chapters.mapNotNull { it.id }.toMutableSet()
        checkpoint?.pages(1, first.pageCount, chapters.size, first.totalCount)
        var pageCount = first.pageCount
        var previous = first
        var page = 2
        while (page <= pageCount) {
            val saved = checkpoint?.saved(page)
            val next =
                saved?.let(::RanobesTocPage) ?: run {
                    progress("Fetching chapter list page $page of $pageCount · ${chapterCountLabel(chapters.size)} found...")
                    fetchTocPage(novelId, page, network, checkpoint)
                }
            checkListUnchangedBetween(previous, next, checkpoint)
            // A chapter published while the pages are being read shifts the page boundary, so the
            // chapter at the seam arrives twice. A list that grew onto a new last page is read to its end.
            next.chapters.filter { it.id?.let(seen::add) == true }.forEach(chapters::add)
            pageCount = maxOf(pageCount, next.pageCount).coerceAtMost(MAX_TOC_PAGES)
            // Saved pages replay at once: report where the walk stands, not each page it skips past.
            if (saved == null || checkpoint?.saved(page + 1) == null) checkpoint?.pages(page, pageCount, chapters.size, first.totalCount)
            previous = next
            page += 1
        }
        if (chapters.size < first.totalCount) {
            // The saved pages no longer add up (a chapter was deleted between them): the next attempt reads afresh.
            checkpoint?.discard()
            throw SourceChapterListIncompleteException(
                "Ranobes lists ${first.totalCount} chapters but only ${chapters.size} could be read",
            )
        }
        if (chapters.isEmpty()) throw NetworkParseException("Ranobes lists no chapters for this novel")
        progress("${chapterCountLabel(chapters.size)} found")
        // The site lists newest first; the app reads a story from its first chapter.
        return chapters.asReversed().mapIndexed { index, chapter -> chapter.copy(chapterNumber = index + 1) }
    }

    /**
     * Pages read at different times (an import resumed hours later) sit on a list that may have
     * changed between them. Chapters published in between push older chapters onto later pages:
     * under a page's worth they only repeat at the seam, but a page's worth or more would leave
     * chapters no page holds, and a deleted chapter pulls one past the seam unread. Either way the
     * saved pages are dropped and the list fails, so the next attempt reads it afresh.
     */
    private suspend fun checkListUnchangedBetween(
        previous: RanobesTocPage,
        next: RanobesTocPage,
        checkpoint: ChapterListCheckpoint?,
    ) {
        val grown = next.totalCount - previous.totalCount
        if (grown < TOC_PAGE_SIZE && grown >= 0) return
        checkpoint?.discard()
        throw SourceChapterListIncompleteException(
            "Ranobes chapter list changed between page ${previous.pageNumber} and page ${next.pageNumber}; it will be read again",
        )
    }

    /** Fetches one table-of-contents page and, during an import, saves it before moving on. */
    private suspend fun fetchTocPage(
        novelId: String,
        page: Int,
        network: NetworkClient,
        checkpoint: ChapterListCheckpoint?,
    ): RanobesTocPage {
        val url = if (page == 1) "$baseUrl/chapters/$novelId/" else "$baseUrl/chapters/$novelId/page/$page/"
        val toc = ranobesTocPage(network.fetch(url, requestGate = checkpoint?.requestGate), novelId, page)
        checkpoint?.save(SavedChapterListPage(page, toc.pageCount, toc.totalCount, toc.chapters))
        return toc
    }

    override suspend fun getLatestChapterList(
        html: String,
        url: String,
        network: NetworkClient,
        progress: (String) -> Unit,
    ): List<ChapterInfo> {
        val novelId = ranobesNovelId(url)
        // The novel page already lists the newest chapters, with relative dates; the first
        // table-of-contents page holds the same ones with exact dates.
        val listed = parseRanobesLatestChapters(html, novelId)
        progress("Checking latest chapters...")
        return try {
            ranobesTocPage(network.fetch("$baseUrl/chapters/$novelId/"), novelId, page = 1).chapters.asReversed().ifEmpty { listed }
        } catch (_: SourceAccessBlockedException) {
            listed
        }
    }

    private fun ranobesNovelId(url: String): String =
        RanobesAddress.parse(url)?.novelId ?: throw NetworkParseException("Ranobes novel URL was not recognized")

    /** One table-of-contents page, refused unless it is the page that was asked for. */
    private fun ranobesTocPage(
        html: String,
        novelId: String,
        page: Int,
    ): RanobesTocPage {
        val toc = parseRanobesTocPage(html, novelId)
        if (toc.pageNumber != page) {
            throw NetworkParseException("Ranobes served chapter list page ${toc.pageNumber} instead of $page")
        }
        return toc
    }

    private fun chapterCountLabel(count: Int): String = "$count ${if (count == 1) "chapter" else "chapters"}"
}

/**
 * The novel, and the chapter when it is one, that a Ranobes URL addresses. The novel page is
 * `/novels/<id>-<slug>.html`, which the site also serves from its root, and a chapter is
 * `/<slug>-<id>/<chapter-id>.html`.
 */
internal class RanobesAddress(
    val novelId: String,
    private val slug: String,
    val chapterId: String?,
) {
    /** The novel page. The site redirects any other slug of [novelId] to this page. */
    val storyUrl: String get() = "${RanobesProvider.baseUrl}/novels/$novelId-$slug.html"

    /** The chapter page, or null when the address is the novel's. */
    val chapterUrl: String? get() = chapterId?.let { "${RanobesProvider.baseUrl}/$slug-$novelId/$it.html" }

    companion object {
        // Ids never start with a zero, so one novel cannot get two story ids.
        private val STORY_PATH = Regex("""^/(?:novels/)?([1-9]\d*)-([^/]+?)\.html/?$""", RegexOption.IGNORE_CASE)
        private val CHAPTER_PATH = Regex("""^/([^/]+)-([1-9]\d*)/([1-9]\d*)\.html/?$""", RegexOption.IGNORE_CASE)

        fun parse(url: String): RanobesAddress? {
            // The raw path keeps a percent-encoded slug encoded, so the URLs rebuilt from it stay valid.
            val path = runCatching { URI(url).rawPath?.takeIf { it.startsWith('/') } }.getOrNull() ?: return null
            STORY_PATH.matchEntire(path)?.let { return RanobesAddress(it.groupValues[1], it.groupValues[2], null) }
            CHAPTER_PATH.matchEntire(path)?.let {
                return RanobesAddress(it.groupValues[2], it.groupValues[1], it.groupValues[3])
            }
            return null
        }
    }
}
