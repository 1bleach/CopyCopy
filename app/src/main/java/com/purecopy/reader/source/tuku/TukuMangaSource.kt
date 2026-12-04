package com.purecopy.reader.source.tuku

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
import com.purecopy.reader.domain.model.MangaPage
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
import org.jsoup.nodes.Element
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 图库漫画（tuku.cc）在线源，只提供漫画（MANGA）能力。
 *
 * 站点细节写死在这里，别顺手删：
 *  - 页面全是服务端渲染的 HTML，不用 JS；但章节正文图挂在 image*.tuku.cc，
 *    带 `?cid=&key=` 参数且**必须带 Referer**，否则 403（见 [NetworkClientManager] 里的 tuku 拦截器）。
 *  - 章节页 `div.content img[data-original]` 就是整话图片，免费话给全量，会员话只给 17P「试看」。
 *  - 搜索走 JS 异步接口，这里直接返回空结果。
 *  - 同一 IP 连发会限流，所有请求走 [requestLock] 串行 + [REQUEST_GAP_MS] 间隔。
 */
@Singleton
class TukuMangaSource @Inject constructor(
    private val clientManager: NetworkClientManager,
) : ContentSource {
    override val sourceId: String = SOURCE_ID
    override val displayName: String = "图库漫画"

    private val requestLock = Mutex()
    private val lastRequestAt = AtomicLong(0L)

    override suspend fun getHome(type: ContentType): HomeFeed = withContext(Dispatchers.IO) {
        requireManga(type)
        val doc = Jsoup.parse(fetch("$BASE/"))
        // 首页自带「最近更新」；再补一个人气榜，首页不至于只有一张列表。
        val rankDoc = runCatching { Jsoup.parse(fetch("$BASE/rank/")) }.getOrNull()
        val sections = buildList {
            add(HomeSection(key = SECTION_LATEST, title = "最近更新", items = parseCards(doc, "div.home-update-wrap div.swiper-card-item")))
            rankDoc?.let {
                add(HomeSection(key = SECTION_RANK, title = "人气榜", items = parseCards(it, "div.top-card").take(24)))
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
        val pageUrl = when (sectionKey) {
            SECTION_LATEST -> "$BASE/update/"
            SECTION_RANK -> "$BASE/rank/"
            else -> return@withContext PagedResult(items = emptyList(), total = 0, offset = offset, limit = limit)
        }
        val doc = Jsoup.parse(fetch(pageUrl))
        val all = parseCards(doc, CARD_SELECTOR)
        val items = all.drop(offset).take(limit.coerceAtLeast(1))
        PagedResult(items = items, total = all.size, offset = offset, limit = limit)
    }

    override suspend fun getFilterOptions(type: ContentType): FilterOptions = withContext(Dispatchers.IO) {
        requireManga(type)
        val doc = Jsoup.parse(fetch("$BASE/comics/"))
        val themes = doc.select("a[href^=/comics-tag]")
            .mapNotNull { a ->
                val href = a.attr("href")
                val pathWord = TAG_HREF_RE.find(href)?.value ?: return@mapNotNull null
                val name = a.text().trim()
                if (name.isBlank()) null else TagItem(name = name, pathWord = pathWord)
            }
            .distinctBy { it.pathWord }
        FilterOptions(themes = themes)
    }

    override suspend fun filterWorks(
        type: ContentType,
        filter: FilterParams,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> = withContext(Dispatchers.IO) {
        requireManga(type)
        val theme = filter.theme.trim()
        val pageUrl = when {
            theme.isBlank() -> "$BASE/comics/"
            theme.startsWith("comics-tag") -> "$BASE/$theme/"
            else -> "$BASE/comics-tag${theme.filter { it.isDigit() }}/"
        }
        val doc = Jsoup.parse(fetch(pageUrl))
        val all = parseCards(doc, CARD_SELECTOR)
        val items = all.drop(offset).take(limit.coerceAtLeast(1))
        PagedResult(items = items, total = all.size, offset = offset, limit = limit)
    }

    override suspend fun getRanks(
        type: ContentType,
        dateType: RankDateType,
        audienceType: AudienceType,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> = withContext(Dispatchers.IO) {
        requireManga(type)
        // 站点只有一个「人气榜」，日/周/月/总榜都返回同一份列表，交给 UI 自己选。
        val all = parseCards(Jsoup.parse(fetch("$BASE/rank/")), "div.top-card")
        val items = all.drop(offset).take(limit.coerceAtLeast(1))
        PagedResult(items = items, total = all.size, offset = offset, limit = limit)
    }

    override suspend fun search(
        type: ContentType,
        keyword: String,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> {
        requireManga(type)
        // 搜索是 JS 异步接口，HTML 里拿不到结果，直接空。
        return PagedResult(items = emptyList(), total = 0, offset = offset, limit = limit)
    }

    override suspend fun getWorkDetail(type: ContentType, pathWord: String): WorkDetail = withContext(Dispatchers.IO) {
        requireManga(type)
        val mangaId = mangaIdFromPathWord(pathWord)
        val doc = Jsoup.parse(fetch("$BASE/manga-$mangaId/"))
        val info = doc.selectFirst("div.manga-info-wrap")
        val authors = info?.selectFirst("p a[href*=search]")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val status = info?.select("p")
            ?.firstOrNull { it.text().contains("状态：") }
            ?.text()?.trim()?.removePrefix("状态：")?.trim().orEmpty()
        val themes = doc.select("div.manga-text-cord h2 a[href^=/comics-tag]")
            .map { a ->
                val pathWord2 = TAG_HREF_RE.find(a.attr("href"))?.value.orEmpty()
                TagItem(name = a.text().trim(), pathWord = pathWord2)
            }
            .filter { it.name.isNotBlank() }
        val cover = doc.selectFirst("div.manga-info-card img[src], a.manga-cover img")
            ?.attr("src").orEmpty().let(::absolute)
        val brief = doc.selectFirst("div.manga-text-cord p.multi-ellipsis")?.text()?.trim().orEmpty()
        val latestChapterUrl = doc.selectFirst("a[href^=/chapter]")?.attr("href").orEmpty()
        WorkDetail(
            sourceId = sourceId,
            contentType = ContentType.MANGA,
            pathWord = prefix(mangaId),
            title = doc.selectFirst("div.manga-info-wrap h1")?.text()?.trim()
                ?.ifBlank { doc.selectFirst("h1")?.text()?.trim().orEmpty() }
                .orEmpty(),
            cover = cover,
            brief = brief,
            authors = listOfNotNull(authors?.let { TagItem(name = it, pathWord = "") }),
            themes = themes,
            statusDisplay = status,
            lastChapterName = doc.select("a.text-markedness").firstOrNull()?.text()?.trim(),
            lastChapterId = chapterIdFromHref(latestChapterUrl),
            groups = listOf(ChapterGroupMeta(pathWord = "default", name = "目录")),
        )
    }

    override suspend fun getChapters(
        type: ContentType,
        pathWord: String,
        groupPathWord: String,
    ): List<ChapterItem> = withContext(Dispatchers.IO) {
        requireManga(type)
        val mangaId = mangaIdFromPathWord(pathWord)
        val doc = Jsoup.parse(fetch("$BASE/manga-$mangaId/"))
        val raw = doc.select("div.manga-chapter-wrap a.manga-chapter-item").mapNotNull { a ->
            val cid = chapterIdFromHref(a.attr("href")) ?: return@mapNotNull null
            val text = a.text().trim()
            val name = a.selectFirst("p.title-text span")?.text()?.trim()
                ?.ifBlank { text }
                ?: text
            val pageCount = PAGE_COUNT_RE.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            ChapterItem(id = cid, name = name, size = pageCount, groupPathWord = "default")
        }.distinctBy { it.id }
        raw.mapIndexed { index, item ->
            item.copy(
                index = index,
                prevId = raw.getOrNull(index - 1)?.id,
                nextId = raw.getOrNull(index + 1)?.id,
            )
        }
    }

    override suspend fun getMangaChapterContent(
        pathWord: String,
        chapterId: String,
    ): MangaChapterContent = withContext(Dispatchers.IO) {
        val cid = chapterId.trim().trimEnd('/').removePrefix("/chapter")
        if (cid.isBlank() || !cid.matches(DIGITS_RE)) {
            throw IOException("图库漫画：无效的章节号 $chapterId")
        }
        val html = fetch("$BASE/chapter$cid/")
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("title")?.text()?.trim().orEmpty()
            .substringBefore("--").substringBefore("-在线漫画").trim()
        val pages = doc.select("div.content img[data-original], div.content img[srcset], div.content img[src]")
            .mapNotNull { img ->
                val url = img.attr("data-original").ifBlank { img.attr("src") }
                if (url.isBlank() || url.contains("assets/images")) null else absolute(url)
            }
            .distinct()
            .mapIndexed { index, url -> MangaPage(index = index, imageUrl = url) }
        // 上一话/下一话：章节页底部导航是文字「上一话 / 下一话」的链接。
        val navLinks = doc.select("a[href^=/chapter]")
        val prev = navLinks.firstOrNull { it.text().contains("上一话") }
            ?.let { chapterIdFromHref(it.attr("href")) }
        val next = navLinks.firstOrNull { it.text().contains("下一话") }
            ?.let { chapterIdFromHref(it.attr("href")) }
        MangaChapterContent(
            chapterId = cid,
            chapterName = title,
            prevChapterId = prev,
            nextChapterId = next,
            isLongStrip = pages.isNotEmpty(),
            pages = pages,
        )
    }

    // ------------------------------------------------------------------
    // 小说 / 账号能力本站在 App 里不提供
    // ------------------------------------------------------------------

    override suspend fun getNovelChapterContent(pathWord: String, volumeId: String): NovelChapterContent =
        throw UnsupportedOperationException("图库漫画是漫画站，没有轻小说章节")

    override suspend fun login(
        username: String,
        password: String,
        preferWebChannel: Boolean,
    ): CopyUserProfile = throw UnsupportedOperationException("图库漫画暂不支持账号登录")

    override suspend fun verifyToken(token: String): CopyUserProfile =
        throw UnsupportedOperationException("图库漫画暂不支持账号登录")

    override suspend fun fetchRemoteCollections(type: ContentType, token: String): List<WorkSummary> =
        throw UnsupportedOperationException("图库漫画暂不支持云端书架")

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
                        throw IOException("图库漫画请求失败 (HTTP ${resp.code})")
                    }
                    resp.body?.string() ?: throw IOException("图库漫画响应为空")
                }
            } finally {
                lastRequestAt.set(System.currentTimeMillis())
            }
        }
    }

    /** 首页轮播：`a.swiper-item` + 大横幅图。 */
    private fun parseBanners(doc: Document): List<WorkSummary> =
        doc.select("div#swiper1 a.swiper-item").mapNotNull { a ->
            val mangaId = mangaIdFromHref(a.attr("href")) ?: return@mapNotNull null
            val img = a.selectFirst("img")
            WorkSummary(
                sourceId = sourceId,
                contentType = ContentType.MANGA,
                pathWord = prefix(mangaId),
                title = a.attr("title").ifBlank { a.selectFirst("p.banner-footer")?.text().orEmpty() },
                cover = absolute(img?.attr("data-original").orEmpty().ifBlank { img?.attr("src").orEmpty() }),
            )
        }.distinctBy { it.pathWord }.take(8)

    /**
     * 通用卡片解析：首页「最近更新」、/update/、/comics-tag{n}/、/rank/ 都是同一套卡片结构
     * （书页链接 + 封面 + 最新章节），只是容器 class 不同。
     */
    private fun parseCards(doc: Document, selector: String): List<WorkSummary> =
        doc.select(selector).mapNotNull { card ->
            val nameEl = card.selectFirst("a.card-item-title") ?: return@mapNotNull null
            val mangaId = mangaIdFromHref(nameEl.attr("href")) ?: return@mapNotNull null
            val img = card.selectFirst("img[data-original]") ?: card.selectFirst("img[src]")
            val latest = card.selectFirst("a.text-markedness, a.text-markedness-min")
            WorkSummary(
                sourceId = sourceId,
                contentType = ContentType.MANGA,
                pathWord = prefix(mangaId),
                title = nameEl.attr("title").ifBlank { nameEl.text().trim() },
                cover = absolute(
                    img?.attr("data-original").orEmpty().ifBlank { img?.attr("src").orEmpty() },
                ),
                updatedAt = card.selectFirst("p.card-item-chapter")?.text()?.trim().orEmpty(),
                lastChapterName = latest?.text()?.trim(),
                lastChapterId = latest?.let { chapterIdFromHref(it.attr("href")) },
            )
        }.distinctBy { it.pathWord }

    private fun requireManga(type: ContentType) {
        if (type != ContentType.MANGA) {
            throw UnsupportedOperationException("图库漫画只有漫画，没有轻小说")
        }
    }

    private fun prefix(mangaId: String): String = PATH_PREFIX + mangaId

    private fun mangaIdFromPathWord(pathWord: String): String {
        val id = pathWord.trim().removePrefix(PATH_PREFIX).substringBefore("/").substringBefore("?").trim()
        if (!id.matches(DIGITS_RE)) throw IOException("图库漫画：无效的漫画号 $pathWord")
        return id
    }

    private fun mangaIdFromHref(href: String?): String? {
        if (href.isNullOrBlank()) return null
        return BOOK_HREF_RE.find(href)?.groupValues?.getOrNull(1)
    }

    private fun chapterIdFromHref(href: String?): String? {
        if (href.isNullOrBlank()) return null
        return CHAPTER_HREF_RE.find(href)?.groupValues?.getOrNull(1)
    }

    private fun absolute(raw: String?): String {
        val url = raw?.trim().orEmpty()
        if (url.isBlank()) return ""
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        return if (url.startsWith("/")) BASE + url else "$BASE/$url"
    }

    companion object {
        const val SOURCE_ID = "tuku"
        const val PATH_PREFIX = "tuku:"
        const val SECTION_LATEST = "tuku_latest"
        const val SECTION_RANK = "tuku_rank"

        private const val BASE = "https://www.tuku.cc"
        private const val REQUEST_GAP_MS = 600L

        /** 卡片容器（/update/ 与首页「最近更新」都是这个 class；/comics 列表页同）。 */
        private const val CARD_SELECTOR = "div.swiper-card-item"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val DIGITS_RE = Regex("""\d+""")
        private val BOOK_HREF_RE = Regex("""/manga-(\d+)/""")
        private val CHAPTER_HREF_RE = Regex("""/chapter(\d+)/""")
        private val TAG_HREF_RE = Regex("""/comics-tag\d+/""")
        private val PAGE_COUNT_RE = Regex("""\((\d+)p\)""")
    }
}
