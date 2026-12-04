package com.purecopy.reader.source

import com.purecopy.reader.core.datastore.AppPreferencesRepository
import com.purecopy.reader.domain.model.AudienceType
import com.purecopy.reader.domain.model.ChapterItem
import com.purecopy.reader.domain.model.ContentType
import com.purecopy.reader.domain.model.CopyUserProfile
import com.purecopy.reader.domain.model.FilterOptions
import com.purecopy.reader.domain.model.FilterParams
import com.purecopy.reader.domain.model.HomeFeed
import com.purecopy.reader.domain.model.MangaChapterContent
import com.purecopy.reader.domain.model.NovelChapterContent
import com.purecopy.reader.domain.model.PagedResult
import com.purecopy.reader.domain.model.RankDateType
import com.purecopy.reader.domain.model.WorkDetail
import com.purecopy.reader.domain.model.WorkSummary
import com.purecopy.reader.domain.source.ContentSource
import com.purecopy.reader.source.copymanga.CopyMangaSource
import com.purecopy.reader.source.linovelib.LinovelibNovelSource
import com.purecopy.reader.source.tuku.TukuMangaSource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 多源路由：把 UI 里所有 [ContentSource] 调用按「来源」分到具体实现上。
 *
 * 规则：
 *  - 漫画按设置里的 mangaSource 走（默认 copymanga，可切 tuku 图库漫画）；
 *  - 轻小说按设置里的 novelSource 走（默认 copymanga，可切 linovelib 哔哩轻小说）；
 *  - 已经打开的页面（详情/目录/正文）按 pathWord 前缀二次确认，避免设置切换瞬间串源；
 *  - 账号、云端书架永远走拷贝漫画（另外两个站点没有对应能力）。
 */
@Singleton
class ContentSourceRouter @Inject constructor(
    private val copyManga: CopyMangaSource,
    private val linovelib: LinovelibNovelSource,
    private val tuku: TukuMangaSource,
    private val prefs: AppPreferencesRepository,
) : ContentSource {
    override val sourceId: String = "router"
    override val displayName: String = "多源"

    private suspend fun novelSource(): ContentSource {
        val settings = prefs.current()
        return if (settings.novelSource == LinovelibNovelSource.SOURCE_ID) linovelib else copyManga
    }

    private suspend fun mangaSource(): ContentSource {
        val settings = prefs.current()
        return if (settings.mangaSource == TukuMangaSource.SOURCE_ID) tuku else copyManga
    }

    private fun sourceForPathWord(pathWord: String): ContentSource = when {
        pathWord.startsWith(LinovelibNovelSource.PATH_PREFIX) -> linovelib
        pathWord.startsWith(TukuMangaSource.PATH_PREFIX) -> tuku
        else -> copyManga
    }

    override suspend fun getHome(type: ContentType): HomeFeed =
        if (type == ContentType.NOVEL) novelSource().getHome(type) else mangaSource().getHome(type)

    override suspend fun getHomeSectionMore(
        sectionKey: String,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> =
        when {
            sectionKey.startsWith(LinovelibNovelSource.SOURCE_ID) ->
                linovelib.getHomeSectionMore(sectionKey, offset, limit)

            sectionKey.startsWith(TukuMangaSource.SOURCE_ID) ->
                tuku.getHomeSectionMore(sectionKey, offset, limit)

            else -> copyManga.getHomeSectionMore(sectionKey, offset, limit)
        }

    override suspend fun getFilterOptions(type: ContentType): FilterOptions =
        if (type == ContentType.NOVEL) novelSource().getFilterOptions(type) else mangaSource().getFilterOptions(type)

    override suspend fun filterWorks(
        type: ContentType,
        filter: FilterParams,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> =
        if (type == ContentType.NOVEL) {
            novelSource().filterWorks(type, filter, offset, limit)
        } else {
            mangaSource().filterWorks(type, filter, offset, limit)
        }

    override suspend fun getRanks(
        type: ContentType,
        dateType: RankDateType,
        audienceType: AudienceType,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> =
        if (type == ContentType.NOVEL) {
            novelSource().getRanks(type, dateType, audienceType, offset, limit)
        } else {
            mangaSource().getRanks(type, dateType, audienceType, offset, limit)
        }

    override suspend fun search(
        type: ContentType,
        keyword: String,
        offset: Int,
        limit: Int,
    ): PagedResult<WorkSummary> =
        if (type == ContentType.NOVEL) {
            novelSource().search(type, keyword, offset, limit)
        } else {
            mangaSource().search(type, keyword, offset, limit)
        }

    override suspend fun getWorkDetail(type: ContentType, pathWord: String): WorkDetail =
        sourceForPathWord(pathWord).getWorkDetail(type, pathWord)

    override suspend fun getChapters(
        type: ContentType,
        pathWord: String,
        groupPathWord: String,
    ): List<ChapterItem> = sourceForPathWord(pathWord).getChapters(type, pathWord, groupPathWord)

    override suspend fun getMangaChapterContent(pathWord: String, chapterId: String): MangaChapterContent {
        val source = sourceForPathWord(pathWord)
        return if (source === tuku) tuku.getMangaChapterContent(pathWord, chapterId)
        else copyManga.getMangaChapterContent(pathWord, chapterId)
    }

    override suspend fun getNovelChapterContent(pathWord: String, volumeId: String): NovelChapterContent =
        sourceForPathWord(pathWord).getNovelChapterContent(pathWord, volumeId)

    override suspend fun login(
        username: String,
        password: String,
        preferWebChannel: Boolean,
    ): CopyUserProfile = copyManga.login(username, password, preferWebChannel)

    override suspend fun verifyToken(token: String): CopyUserProfile = copyManga.verifyToken(token)

    override suspend fun fetchRemoteCollections(type: ContentType, token: String): List<WorkSummary> =
        copyManga.fetchRemoteCollections(type, token)
}
