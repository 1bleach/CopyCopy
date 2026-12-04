package com.purecopy.reader.source.linovelib

import com.purecopy.reader.core.network.NetworkClientManager
import com.purecopy.reader.domain.model.AudienceType
import com.purecopy.reader.domain.model.ChapterGroupMeta
import com.purecopy.reader.domain.model.ChapterItem
import com.purecopy.reader.domain.model.ContentType
import com.purecopy.reader.domain.model.CopyUserProfile
import com.purecopy.reader.domain.model.FilterOptions
import com.purecopy.reader.domain.model.FilterParams
import com.purecopy.reader.domain.model.HomeFeed
import com.purecopy.reader.domain.model.HomeSection
import com.purecopy.reader.domain.model.MangaChapterContent
import com.purecopy.reader.domain.model.NovelBlock
import com.purecopy.reader.domain.model.NovelChapterContent
import com.purecopy.reader.domain.model.PagedResult
import com.purecopy.reader.domain.model.RankDateType
import com.purecopy.reader.domain.model.TagItem
import com.purecopy.reader.domain.model.WorkDetail
import com.purecopy.reader.domain.model.WorkSummary
import com.purecopy.reader.domain.source.ContentSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 哔哩轻小说（linovelib.com）在线源，只提供轻小说（NOVEL）能力。
 *
 * 站点反爬细节写死在这里，别顺手删：
 *  - 必须带完整桌面浏览器头（UA + Accept + Accept-Language + Referer），
 *    否则正文会被替换成「內容加載失敗！請刷新或更換瀏覽器」的半截版；
 *  - 同一 IP 短时间连发会 403，所以所有请求走 [requestLock] 串行 + [REQUEST_GAP_MS] 间隔；
 *  - 搜索要过图片验证码，这里直接返回空结果。
 */
@Singleton
class LinovelibNovelSource @Inject constructor(
    private val clientManager: NetworkClientManager,
) : ContentSource {
    override val sourceId: String = SOURCE_ID
    override val displayName: String = "哔哩轻小说"

    private val requestLock = Mutex()
    private val lastRequestAt = AtomicLong(0L)

    override suspend fun getHome(type: ContentType): HomeFeed = withContext(Dispatchers.IO) {
        requireNovel(type)
        val doc = Jsoup.parse(fetch("$BASE/"))
        // 首页本身带「强推榜」和「最近更新」；再补两个榜单页，一共四个区块，内容明显变多。
        // 榜单页被限流/改版就跳过，不影响首页主体。
        val monthVisit = runCatching { Jsoup.parse(fetch("$BASE/top/monthvisit/1.html")) }.getOrNull()
        val goodnum = runCatching { Jsoup.parse(fetch("$BASE/top/goodnum/1.html")) }.getOrNull()
        val sections = buildList {
            add(HomeSection(key = SECTION_HOT, title = "强推榜", items = parseTabLists(doc)))
            add(HomeSection(key = SECTION_LATEST, title = "最近更新", items = parseLatestBooks(doc)))
            monthVisit?.let {
                add(HomeSection(key = SECTION_MONTH_VISIT, title = "月点击榜", items = parseRankPage(it)))
            }
            goodnum?.let {
                add(HomeSection(key = SECTION_GOODNUM, title = "收藏榜", items = parseRankPage(it)))
            }
        }.filter { it.items.isNotEmpty() }
        HomeFeed(
            banners = parseBanners(doc),
            sections = sections,
        )
    }

    override suspend fun getHomeSectionMore(
        sectionKey: String,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> = withContext(Dispatchers.IO) {
        val rankPath = SECTION_RANK_PATHS[sectionKey]
            ?: return@withContext PagedResult(items = emptyList(), total = 0, offset = offset, limit = limit)
        fetchRankPage(rankPath, offset, limit)
    }

    override suspend fun getFilterOptions(type: ContentType): FilterOptions {
        requireNovel(type)
        return FilterOptions()
    }

    override suspend fun filterWorks(
        type: ContentType,
        filter: FilterParams,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> {
        requireNovel(type)
        return PagedResult(items = emptyList(), total = 0, offset = offset, limit = limit)
    }

    override suspend fun getRanks(
        type: ContentType,
        dateType: RankDateType,
        audienceType: AudienceType,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> {
        requireNovel(type)
        // 本站没有男女频之分，audienceType 忽略；日榜用「最近更新」顶上。
        val rankPath = when (dateType) {
            RankDateType.DAY -> "lastupdate"
            RankDateType.WEEK -> "weekvisit"
            RankDateType.MONTH -> "monthvisit"
            RankDateType.TOTAL -> "goodnum"
        }
        return withContext(Dispatchers.IO) {
            fetchRankPage(rankPath, offset, limit)
        }
    }

    override suspend fun search(
        type: ContentType,
        keyword: String,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> {
        requireNovel(type)
        // 搜索需要图片验证码（/checkcode.php），没法自动过，直接空结果。
        return PagedResult(items = emptyList(), total = 0, offset = offset, limit = limit)
    }

    override suspend fun getWorkDetail(type: ContentType, pathWord: String): WorkDetail = withContext(Dispatchers.IO) {
        requireNovel(type)
        val bookId = bookIdFromPathWord(pathWord)
        val doc = Jsoup.parse(fetch("$BASE/novel/$bookId.html"))
        val latestChapterUrl = og(doc, "latest_chapter_url")
        WorkDetail(
            sourceId = sourceId,
            contentType = ContentType.NOVEL,
            pathWord = prefix(bookId),
            title = doc.selectFirst("h1")?.text()?.trim()
                ?.ifBlank { null }
                ?: og(doc, "book_name").ifBlank { og(doc, "title") },
            cover = absolute(og(doc, "image")),
            brief = og(doc, "description")
                .ifBlank { doc.selectFirst("div.book-summary")?.text()?.trim().orEmpty() },
            authors = listOfNotNull(
                og(doc, "author").takeIf { it.isNotBlank() }?.let { TagItem(name = it, pathWord = "") },
            ),
            themes = og(doc, "category")
                .split(' ', '　', ',', '，')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .map { TagItem(name = it, pathWord = "") },
            statusDisplay = og(doc, "status"),
            updatedAt = og(doc, "update_time"),
            lastChapterName = og(doc, "latest_chapter_name").takeIf { it.isNotBlank() },
            lastChapterId = chapterIdFromHref(latestChapterUrl),
            groups = listOf(ChapterGroupMeta(pathWord = "default", name = "目录")),
        )
    }

    override suspend fun getChapters(
        type: ContentType,
        pathWord: String,
        groupPathWord: String,
    ): List<ChapterItem> = withContext(Dispatchers.IO) {
        requireNovel(type)
        val bookId = bookIdFromPathWord(pathWord)
        val doc = Jsoup.parse(fetch("$BASE/novel/$bookId/catalog"))
        val volumes = doc.select("div.volume")
        val links = if (volumes.isNotEmpty()) {
            volumes.flatMap { volume -> volume.select("ul.chapter-list li a") }
        } else {
            // 结构兜底：任何指向本书章节的链接
            doc.select("a[href*=/novel/$bookId/]").filter { chapterIdFromHref(it.attr("href")) != null }
        }
        val chapters = links.mapNotNull { a ->
            val cid = chapterIdFromHref(a.attr("href")) ?: return@mapNotNull null
            val name = a.text().trim()
            if (name.isBlank()) null else ChapterItem(id = cid, name = name, groupPathWord = "default")
        }.distinctBy { it.id }
            .mapIndexed { index, item -> item.copy(index = index) }
        chapters.mapIndexed { index, item ->
            item.copy(
                prevId = chapters.getOrNull(index - 1)?.id,
                nextId = chapters.getOrNull(index + 1)?.id,
            )
        }
    }

    override suspend fun getNovelChapterContent(
        pathWord: String,
        volumeId: String,
    ): NovelChapterContent = withContext(Dispatchers.IO) {
        val bookId = bookIdFromPathWord(pathWord)
        val chapterId = volumeId.trim()
        if (chapterId.isBlank() || chapterId == "default" || chapterId == "catalog") {
            throw IOException("哔哩轻小说：没有指定章节")
        }
        val html = fetch("$BASE/novel/$bookId/$chapterId.html")
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { og(doc, "title") }
        val body = doc.getElementById("TextContent")
            ?: doc.getElementById("acontent")
            ?: throw IOException("哔哩轻小说：这一章没有正文")
        val blocks = mutableListOf<NovelBlock>()
        var charOffset = 0
        body.children().forEach { child ->
            when (child.tagName()) {
                "p", "div" -> {
                    val img = child.selectFirst("img")
                    val text = child.text().trim()
                    if (img != null && text.isBlank()) {
                        val src = img.attr("src").ifBlank { img.attr("data-src") }
                        if (src.isNotBlank()) {
                            blocks += NovelBlock.Illustration(imageUrl = absolute(src), charOffset = charOffset)
                        }
                    } else if (text.isNotBlank()) {
                        blocks += NovelBlock.Paragraph(text = text, charOffset = charOffset)
                        charOffset += text.length
                    }
                }

                "img" -> {
                    val src = child.attr("src").ifBlank { child.attr("data-src") }
                    if (src.isNotBlank()) {
                        blocks += NovelBlock.Illustration(imageUrl = absolute(src), charOffset = charOffset)
                    }
                }

                "h2", "h3", "h4" -> {
                    val text = child.text().trim()
                    if (text.isNotBlank()) blocks += NovelBlock.Heading(title = text, sectionIndex = -1)
                }

                else -> {
                    val text = child.text().trim()
                    if (text.isNotBlank()) {
                        blocks += NovelBlock.Paragraph(text = text, charOffset = charOffset)
                        charOffset += text.length
                    }
                }
            }
        }
        if (blocks.isEmpty()) {
            val fallback = body.text().trim()
            if (fallback.isNotBlank()) blocks += NovelBlock.Paragraph(text = fallback, charOffset = 0)
        }
        NovelChapterContent(
            volumeId = chapterId,
            volumeName = title,
            prevVolumeId = PREV_PAGE_RE.find(html)?.groupValues?.getOrNull(1)?.let(::chapterIdFromHref),
            nextVolumeId = NEXT_PAGE_RE.find(html)?.groupValues?.getOrNull(1)?.let(::chapterIdFromHref),
            blocks = blocks,
            isLocked = html.contains("內容加載失敗"),
        )
    }

    // ------------------------------------------------------------------
    // 下面的能力本站在 App 里不提供
    // ------------------------------------------------------------------

    override suspend fun getMangaChapterContent(pathWord: String, chapterId: String): MangaChapterContent =
        throw UnsupportedOperationException("哔哩轻小说是小说站，没有漫画章节")

    override suspend fun login(
        username: String,
        password: String,
        preferWebChannel: Boolean,
    ): CopyUserProfile = throw UnsupportedOperationException("哔哩轻小说暂不支持账号登录")

    override suspend fun verifyToken(token: String): CopyUserProfile =
        throw UnsupportedOperationException("哔哩轻小说暂不支持账号登录")

    override suspend fun fetchRemoteCollections(type: ContentType, token: String): List<WorkSummary> =
        throw UnsupportedOperationException("哔哩轻小说暂不支持云端书架")

    // ------------------------------------------------------------------
    // 网络与解析工具
    // ------------------------------------------------------------------

    private suspend fun fetch(url: String): String = withContext(Dispatchers.IO) {
        requestLock.withLock {
            val since = System.currentTimeMillis() - lastRequestAt.get()
            if (since < REQUEST_GAP_MS) delay(REQUEST_GAP_MS - since)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                )
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .header("Referer", "$BASE/")
                .build()
            try {
                clientManager.webClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("哔哩轻小说请求失败 (HTTP ${resp.code})")
                    }
                    resp.body?.string() ?: throw IOException("哔哩轻小说响应为空")
                }
            } finally {
                lastRequestAt.set(System.currentTimeMillis())
            }
        }
    }

    private fun parseBanners(doc: Document): List<WorkSummary> =
        doc.select("#index_tpic_binfo .index_tpic_info").mapNotNull { info ->
            val titleEl = info.selectFirst("h3 a.title") ?: return@mapNotNull null
            val href = titleEl.attr("href")
            val bookId = bookIdFromHref(href) ?: return@mapNotNull null
            val cover = doc.selectFirst("#index_tpic_big a[href=\"$href\"] img")
            WorkSummary(
                sourceId = sourceId,
                contentType = ContentType.NOVEL,
                pathWord = prefix(bookId),
                title = titleEl.text().trim(),
                cover = absolute(cover?.attr("src").orEmpty().ifBlank { cover?.attr("data-original").orEmpty() }),
                brief = info.selectFirst("p.info a")?.attr("title")
                    ?.ifBlank { null }
                    ?: info.selectFirst("p.info a")?.text()?.trim().orEmpty(),
                authors = listOfNotNull(
                    info.selectFirst("div.author a")?.text()?.trim()?.takeIf { it.isNotBlank() },
                ),
                lastChapterName = info.selectFirst("p.chapter a")?.text()?.trim(),
                statusDisplay = info.selectFirst("div.cate")?.text()?.trim().orEmpty(),
            )
        }.distinctBy { it.pathWord }

    private fun parseLatestBooks(doc: Document): List<WorkSummary> =
        doc.select("div.mind-book").mapNotNull { card ->
            val nameEl = card.selectFirst(".book-info .bookname a")
                ?: card.selectFirst(".bookname a")
                ?: return@mapNotNull null
            val bookId = bookIdFromHref(nameEl.attr("href")) ?: return@mapNotNull null
            val img = card.selectFirst(".imgbox img")
            WorkSummary(
                sourceId = sourceId,
                contentType = ContentType.NOVEL,
                pathWord = prefix(bookId),
                title = nameEl.text().trim(),
                cover = absolute(
                    img?.attr("data-original").orEmpty().ifBlank { img?.attr("src").orEmpty() },
                ),
                brief = card.selectFirst("p.info a")?.text()?.trim().orEmpty(),
                authors = listOfNotNull(
                    card.selectFirst(".author a")?.text()?.trim()?.takeIf { it.isNotBlank() },
                ),
                statusDisplay = card.selectFirst(".updatenum")?.text()?.trim().orEmpty(),
            )
        }.distinctBy { it.pathWord }.take(24)

    /** 首页「强推榜」区块：第一条带封面和作者，其余是纯文字条目。 */
    private fun parseTabLists(doc: Document): List<WorkSummary> {
        val tab = doc.selectFirst("div.tab-lists") ?: return emptyList()
        return tab.select("div.lists ul li").mapNotNull { li ->
            val nameEl = li.selectFirst("a.title") ?: li.selectFirst("a[href*=/novel/]")
                ?: return@mapNotNull null
            val bookId = bookIdFromHref(nameEl.attr("href")) ?: return@mapNotNull null
            val img = li.selectFirst("div.imgbox img")
            WorkSummary(
                sourceId = sourceId,
                contentType = ContentType.NOVEL,
                pathWord = prefix(bookId),
                title = nameEl.text().trim(),
                cover = absolute(
                    img?.attr("data-original").orEmpty().ifBlank { img?.attr("src").orEmpty() },
                ),
                authors = listOfNotNull(
                    (li.selectFirst("a.author") ?: li.selectFirst("a.author2"))
                        ?.text()?.trim()?.takeIf { it.isNotBlank() },
                ),
                statusDisplay = li.selectFirst("a.cate")?.text()?.trim().orEmpty(),
            )
        }.distinctBy { it.pathWord }.take(12)
    }

    /** /top/{rank}/{page}.html 的榜单条目（比首页模板多了封面、分类、最新章节）。 */
    private fun parseRankPage(doc: Document): List<WorkSummary> =
        doc.select("div.rank_d_list").mapNotNull { item ->
            val nameEl = item.selectFirst("div.rank_d_b_name a") ?: return@mapNotNull null
            val bookId = bookIdFromHref(nameEl.attr("href")) ?: return@mapNotNull null
            val img = item.selectFirst("div.rank_d_book_img img")
            val cateLinks = item.select("div.rank_d_b_cate a")
            WorkSummary(
                sourceId = sourceId,
                contentType = ContentType.NOVEL,
                pathWord = prefix(bookId),
                title = nameEl.text().trim(),
                cover = absolute(
                    img?.attr("data-original").orEmpty().ifBlank { img?.attr("src").orEmpty() },
                ),
                authors = listOfNotNull(
                    cateLinks.getOrNull(0)?.text()?.trim()?.takeIf { it.isNotBlank() },
                ),
                statusDisplay = cateLinks.getOrNull(1)?.text()?.trim().orEmpty(),
                lastChapterName = item.selectFirst("div.rank_d_b_last a")?.text()?.trim(),
            )
        }.distinctBy { it.pathWord }

    /**
     * 按榜单页翻页。站点每页固定 [PER_PAGE] 本，而 App 的「查看更多」按 [limit] 增量请求，
     * 所以先算出页码，再把多出来的那截裁掉，保证 offset 对齐页面起点、不会重复或跳页。
     * 最后一页（page 184，约 5514 本）之后返回空列表，列表页会自然显示「没有更多」。
     */
    private suspend fun fetchRankPage(
        rankPath: String,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> {
        val page = offset / PER_PAGE + 1
        val pageItems = parseRankPage(Jsoup.parse(fetch("$BASE/top/$rankPath/$page.html")))
        val skip = offset % PER_PAGE
        val items = pageItems.drop(skip).take(limit.coerceAtLeast(1))
        val hasNext = pageItems.size >= PER_PAGE
        return PagedResult(
            items = items,
            total = if (hasNext) offset + items.size + 1 else offset + items.size,
            offset = offset,
            limit = limit,
        )
    }

    private fun og(doc: Document, name: String): String =
        doc.selectFirst("meta[property=\"og:novel:$name\"]")?.attr("content")?.trim().orEmpty()

    private fun requireNovel(type: ContentType) {
        if (type != ContentType.NOVEL) {
            throw UnsupportedOperationException("哔哩轻小说只有轻小说，没有漫画")
        }
    }

    private fun prefix(bookId: String): String = PATH_PREFIX + bookId

    private fun bookIdFromPathWord(pathWord: String): String {
        val id = pathWord.trim().removePrefix(PATH_PREFIX).substringBefore("/").substringBefore("?").trim()
        if (!id.matches(DIGITS_RE)) throw IOException("哔哩轻小说：无效的书号 $pathWord")
        return id
    }

    private fun bookIdFromHref(href: String?): String? {
        if (href.isNullOrBlank()) return null
        return BOOK_HREF_RE.find(href)?.groupValues?.getOrNull(1)
    }

    private fun chapterIdFromHref(href: String?): String? {
        if (href.isNullOrBlank()) return null
        return CHAPTER_HREF_RE.find(href)?.groupValues?.getOrNull(2)
    }

    private fun absolute(raw: String?): String {
        var url = raw?.trim().orEmpty()
        if (url.isBlank()) return ""
        // 站点偶尔给 bilinovel.net 的图片域名，那个域名直接 403，统一换回主站
        url = url.replace("https://www.bilinovel.net", BASE).replace("http://www.bilinovel.net", BASE)
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        return if (url.startsWith("/")) BASE + url else "$BASE/$url"
    }

    companion object {
        const val SOURCE_ID = "linovelib"
        const val PATH_PREFIX = "linovelib:"
        const val SECTION_LATEST = "linovelib_latest"
        const val SECTION_HOT = "linovelib_hot"
        const val SECTION_MONTH_VISIT = "linovelib_month_visit"
        const val SECTION_GOODNUM = "linovelib_goodnum"

        /** 首页区块 → 榜单页路径（`/top/{rank}/{page}.html`），不在表里的区块不支持「查看更多」。 */
        private val SECTION_RANK_PATHS = mapOf(
            SECTION_LATEST to "postdate",      // 「最近更新」的查看更多 = 全站书目，按入库时间倒序
            SECTION_MONTH_VISIT to "monthvisit",
            SECTION_GOODNUM to "goodnum",
        )

        private const val BASE = "https://www.linovelib.com"
        private const val REQUEST_GAP_MS = 600L

        /** 榜单页固定每页 30 本。 */
        private const val PER_PAGE = 30
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val DIGITS_RE = Regex("""\d+""")
        private val BOOK_HREF_RE = Regex("""/novel/(\d+)\.html""")
        private val CHAPTER_HREF_RE = Regex("""/novel/(\d+)/(\d+)\.html""")
        private val PREV_PAGE_RE = Regex("""var\s+prevpage\s*=\s*"([^"]+)"""")
        private val NEXT_PAGE_RE = Regex("""var\s+nextpage\s*=\s*"([^"]+)"""")
    }
}
