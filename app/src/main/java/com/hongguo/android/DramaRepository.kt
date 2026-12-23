package com.hongguo.android

import com.hongguo.account.appapi.AppDiscoveryClient
import com.hongguo.account.appapi.AppFilterPage
import com.hongguo.account.appapi.AppFilterRow
import com.hongguo.account.appapi.AppRankPage
import com.hongguo.account.appapi.AppSearchClient
import com.hongguo.account.appapi.AppSearchTab
import com.hongguo.account.appapi.AppVideoCard
import com.hongguo.account.protocol.RankBoard
import com.hongguo.account.protocol.RankEntry
import com.hongguo.account.protocol.RankPage
import com.hongguo.account.protocol.RelatedWork
import com.hongguo.account.protocol.UpcomingRankPage
import com.hongguo.account.protocol.WebsiteCatalogClient
import com.hongguo.account.protocol.RelatedWorksClient
import com.hongguo.account.protocol.WebSuggestion
import com.hongguo.api.core.Safeguards
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import com.hongguo.api.service.Client
import com.hongguo.api.service.AppSource
import com.hongguo.api.service.PlaybackDevice
import com.hongguo.api.service.PublicEpisodeSource
import com.hongguo.api.service.Stream
import com.hongguo.api.service.ProgressiveMedia
import com.hongguo.api.util.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

data class DramaCard(
    val id: String,
    val title: String,
    val cover: String,
    val episodeCount: Int,
    val summary: String,
    val firstEpisodeVid: String = "",
    val commentCount: Long = 0,
    /** 官方热度文案（如「5316万热度」），封面左下角徽章使用；无数据时为空。 */
    val heatText: String = "",
    /** 副信息（评分/收藏/上榜等），搜索结果标题下方一行展示；无数据时为空。 */
    val tagsText: String = "",
)

data class Episode(val id: String, val index: Int, val title: String, val commentCount: Long = 0)

/** Compact count formatter for vertical action rails (e.g. 856, 5.9万, 1.2亿); falls back to [fallback] when unavailable. */
internal fun formatRailCount(count: Long, fallback: String): String {
    if (count <= 0L) return fallback
    return when {
        count >= 100_000_000L -> {
            val tenths = (count + 5_000_000L) / 10_000_000L
            if (tenths % 10L == 0L) "${tenths / 10L}亿" else "${tenths / 10L}.${tenths % 10L}亿"
        }
        count >= 10_000L -> {
            val tenths = (count + 500L) / 1_000L
            if (tenths % 10L == 0L) "${tenths / 10L}万" else "${tenths / 10L}.${tenths % 10L}万"
        }
        else -> count.toString()
    }
}

/** One entry of the detail payload's celebrities list; upstream may omit any field. */
data class CastMember(
    val id: String,
    val name: String,
    val role: String,
    val avatar: String,
    val intro: String,
)

data class DramaDetail(
    val id: String,
    val title: String,
    val cover: String,
    val summary: String,
    val episodes: List<Episode>,
    /** Empty when the platform returns no cast data; the detail page hides the section then. */
    val cast: List<CastMember> = emptyList(),
    /** Official heat text from the detail payload, e.g. "红果热度值8480万". */
    val heatText: String = "",
    /** Numeric heat, shown when the text is absent. */
    val hotScore: Long = 0,
    /** Followers/favorites count from the detail payload. */
    val favorites: Long = 0,
    /** True for a running series, false for a completed series, null when unspecified. */
    val serializing: Boolean? = null,
    val updateFrequency: String = "",
)

data class DramaPage(
    val items: List<DramaCard>,
    val hasMore: Boolean,
    val nextOffset: Int,
    val retryNeeded: Boolean = false,
)
data class PreparedVideo(
    val episodeId: String,
    val path: String,
    val requestId: Long = 0,
    val session: ProgressiveMedia.Session? = null,
    val qualityLabel: String = "",
)

/** UI uses the on-device Java core directly; no localhost service is involved. */
class DramaRepository {
    suspend fun discover(
        feed: HomeFeed, offset: Int, seenIds: List<String>, historyIds: List<String> = emptyList(),
    ): DramaPage =
        runInterruptible(Dispatchers.IO) {
            val start = offset.coerceAtLeast(0)
            val seen = DiscoveryMapper.seenTail(seenIds)
            when (feed) {
                HomeFeed.RECOMMEND, HomeFeed.LIVE_ACTION -> {
                    val page = Client.browsePage(
                        "short_play",
                        mapOf("sort" to "hot_score", "limit" to DiscoveryMapper.PAGE_SIZE.toString()),
                        seen,
                        start,
                        historyIds,
                    )
                    DiscoveryMapper.page(page.items, page.hasMore, page.nextSkip, start, seen)
                }
                HomeFeed.GUESS -> throw IllegalStateException("猜你喜欢由账号推荐流分页加载")
                HomeFeed.COMIC -> {
                    val page = Client.rankPage("recommend", DiscoveryMapper.PAGE_SIZE, start, historyIds)
                    // HomeChannelPager filters against the preceding single-column cards. A whole
                    // overlapping rank page must keep its cursor so the caller can scan the next one.
                    DramaPage(DiscoveryMapper.cards(page.items), page.hasMore, page.nextOffset)
                }
            }
        }

    suspend fun filters(genre: String): List<FilterGroup> = runInterruptible(Dispatchers.IO) {
        // 文档 §13.4：维度与选项全部由 only_panel 下发，row.type 即 select_items 的键名，禁止硬编码词表。
        val app = guard { appDiscovery.filterPanel(filterScene(genre)).mapNotNull { it.toFilterGroup() } }
        if (!app.isNullOrEmpty()) {
            appFilterMode = true
            return@runInterruptible app
        }
        appFilterMode = false
        DiscoveryMapper.filterGroups(Client.filters(genre))
    }

    suspend fun browse(selection: BrowseSelection, offset: Int, seenIds: List<String>): DramaPage =
        runInterruptible(Dispatchers.IO) {
            val start = offset.coerceAtLeast(0)
            val seen = DiscoveryMapper.seenTail(seenIds)
            if (useAppFilter(selection)) {
                val page = guard { appFilterPage(selection, start, seen) }
                if (page != null) return@runInterruptible page
            }
            val page = Client.browsePage(selection.genre, DiscoveryMapper.options(selection), seen, start)
            DiscoveryMapper.page(page.items, page.hasMore, page.nextSkip, start, seen)
        }

    suspend fun calendarPage(
        genre: String, recent14: Boolean, offset: Int, seenIds: List<String>,
    ): DramaPage =
        runInterruptible(Dispatchers.IO) {
            val page = Client.calendarPage(genre, recent14, DiscoveryMapper.PAGE_SIZE, seenIds, offset)
            DramaPage(DiscoveryMapper.cards(page.items), page.hasMore, page.nextSkip, page.retryNeeded)
        }

    suspend fun search(query: String, offset: Int): DramaPage = runInterruptible(Dispatchers.IO) {
        // 文档 §6.1 search/tab/v：默认只取「剧集」tab（29），无需综合/视频/讨论等多 tab。
        // 翻页必须回传首屏的 search_id + passback，否则服务端重发首屏；offset=0 视为新搜索。
        val start = offset.coerceAtLeast(0)
        val cursor = synchronized(searchLock) { searchCursor }?.takeIf { start > 0 && it.query == query }
        val app = guard {
            appCatalog.search(
                keyword = query,
                tabType = AppSearchTab.SERIES.type,
                offset = start,
                searchId = cursor?.searchId.orEmpty(),
                passback = cursor?.passback.orEmpty(),
            )
        }
        if (app != null && app.items.isNotEmpty()) {
            synchronized(searchLock) {
                searchCursor = SearchCursor(
                    query = query,
                    tabType = AppSearchTab.SERIES.type,
                    searchId = app.searchId,
                    passback = app.passback,
                    nextOffset = app.nextOffset,
                )
            }
            return@runInterruptible DramaPage(
                items = app.items.map { it.toDramaCard() },
                hasMore = app.hasMore && app.nextOffset > start,
                nextOffset = app.nextOffset,
            )
        }
        val page = Client.searchPage(query, 20, offset)
        val cards = page.items.mapNotNull { raw ->
            val item = Json.optObj(raw) ?: return@mapNotNull null
            val id = Json.optStr(item["series_id"], "")
            if (id.isBlank()) return@mapNotNull null
            DramaCard(
                id = id,
                title = Json.optStr(item["title"], "未命名短剧"),
                cover = Json.optStr(item["cover"], ""),
                episodeCount = Json.optInt(item["episode_cnt"], 0),
                summary = Json.optStr(item["abstract"], ""),
            )
        }
        DramaPage(cards, page.hasMore, page.nextSkip)
    }

    private val publicHttp by lazy { OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build() }
    private val relatedClient by lazy { RelatedWorksClient(publicHttp) }
    private val websiteClient by lazy { WebsiteCatalogClient(publicHttp) }
    /** App 7.4.9.32 搜索接口（APP_API_DELIVERY.md §6）。 */
    private val appCatalog by lazy { AppSearchClient(publicHttp) }
    /** App 7.4.9.32 榜单 / 筛选接口（APP_API_DELIVERY.md §13.2 / §13.4）。 */
    private val appDiscovery by lazy { AppDiscoveryClient(publicHttp) }

    /** 最近一次筛选面板是否成功取自 App `only_panel`（决定 browse 走 App 还是旧接口）。 */
    @Volatile private var appFilterMode = false

    /** 搜索翻页游标：App `search/tab/v` 翻页必须回传 `search_id` + `passback`。 */
    private data class SearchCursor(
        val query: String,
        val tabType: Int,
        val searchId: String,
        val passback: String,
        val nextOffset: Int,
    )
    private val searchLock = Any()
    @Volatile private var searchCursor: SearchCursor? = null

    /** 榜单 App 翻页游标：`cell_id`+`session_id`+`rank_version` 缺一服务端会重发首屏。 */
    private data class RankCursor(
        val board: RankBoard,
        val page: Int,
        val cellId: String,
        val rankVersion: Long,
        val sessionId: String,
        val nextOffset: Int,
        val selected: String,
    )
    private val rankLock = Any()
    @Volatile private var rankCursor: RankCursor? = null

    /**
     * 榜单页（文档 §13.2）：优先 App `plan/v?from=video_ranklist` + `cell/change/v` 翻页，
     * 任何环节失败都回退官网 [WebsiteCatalogClient.rank]，保证榜单不会因为新通道失效而空白。
     */
    suspend fun rank(board: RankBoard, page: Int): RankPage = runInterruptible(Dispatchers.IO) {
        val safePage = page.coerceAtLeast(1)
        val result = guard {
            if (safePage <= 1) {
                val selected = rankSelection(board)
                appDiscovery.rank(selected, selected).also { reply ->
                    synchronized(rankLock) {
                        rankCursor = RankCursor(board, 1, reply.cellId, reply.rankVersion,
                            reply.sessionId, reply.nextOffset, selected)
                    }
                }
            } else {
                val cursor = synchronized(rankLock) { rankCursor }?.takeIf {
                    it.board == board && it.page == safePage - 1 && it.cellId.isNotBlank()
                } ?: return@guard null
                appDiscovery.rankCellChange(
                    cellId = cursor.cellId, offset = cursor.nextOffset, sessionId = cursor.sessionId,
                    rankVersion = cursor.rankVersion, selected = cursor.selected,
                ).also { reply ->
                    synchronized(rankLock) {
                        rankCursor = cursor.copy(
                            page = safePage,
                            cellId = reply.cellId.ifBlank { cursor.cellId },
                            rankVersion = reply.rankVersion.takeIf { it > 0 } ?: cursor.rankVersion,
                            sessionId = reply.sessionId.ifBlank { cursor.sessionId },
                            nextOffset = maxOf(reply.nextOffset, cursor.nextOffset),
                        )
                    }
                }
            }
        }
        if (result == null || result.items.isEmpty()) websiteClient.rank(board, safePage)
        else appRankPage(result, safePage)
    }

    // ==================== App 接口映射与兜底 ====================

    /** App 通道尽力而为：网络/格式/业务错误一律视为不可用，交由调用方回退旧路径。 */
    private inline fun <T> guard(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (interrupted: java.io.InterruptedIOException) {
        if (Thread.currentThread().isInterrupted) throw interrupted
        null
    } catch (_: Exception) {
        null
    }

    /**
     * 榜单页 → [RankPage]。榜单翻页游标是「页」而不是偏移量，
     * 因此 `hasMore` 为真时把总页数报成 `current + 1`，界面的「下一页」按钮据此继续请求。
     */
    private fun appRankPage(page: AppRankPage, current: Int): RankPage {
        val entries = page.items.mapIndexed { index, card ->
            RankEntry(
                series = com.hongguo.account.protocol.Series(
                    id = card.seriesId,
                    title = card.title.ifBlank { "未命名短剧" },
                    cover = card.cover,
                    description = card.description.ifBlank { card.subTitle },
                    badge = card.heatText.ifBlank { if (card.episodeCount > 0) "全 ${card.episodeCount} 集" else "" },
                    tags = card.tags.joinToString(" · "),
                ),
                rank = card.rank.takeIf { it > 0 } ?: (index + 1),
                heat = card.heatText,
                episodeCount = card.episodeCount,
            )
        }
        val total = if (page.hasMore && entries.isNotEmpty()) current + 1 else current
        return RankPage(entries, current, total)
    }

    /** 筛选场景：漫剧 / AI 剧与默认列表的维度数量不同（§13.4：ai_series 少「画风」）。 */
    private fun filterScene(genre: String): String = when (genre) {
        "comic_series" -> "comic_series"
        "ai_series" -> "ai_series"
        else -> "default"
    }

    /** `row.type` → 界面筛选组；首项补「全部」表示不限（空 id）。 */
    private fun AppFilterRow.toFilterGroup(): FilterGroup? {
        if (type.isBlank()) return null
        val opts = ArrayList<FilterOption>(options.size + 1)
        opts.add(FilterOption("", "全部"))
        options.forEach { option ->
            val id = option.id.trim()
            val name = option.name.trim()
            if (name.isEmpty()) return@forEach
            // 「不限」「全部」这类选项等价于空 id，避免把哨兵值当真实筛选条件传给服务端。
            val unlimited = id.isEmpty() || name == "不限" || name.startsWith("全部") || id.equals("all", true)
            val normalized = if (unlimited) "" else id
            if (opts.none { it.id == normalized }) opts.add(FilterOption(normalized, name))
        }
        if (opts.size <= 1) return null
        return FilterGroup(type, rowName.ifBlank { type }, opts)
    }

    /** App 面板维度就绪、或选择里含 App 专属维度时，browse 走 `only_content`。 */
    private fun useAppFilter(selection: BrowseSelection): Boolean {
        if (appFilterMode) return true
        val appKeys = setOf("genre", "category_dim_art_style", "category_dim_theme", "category_dim_role",
            "category_dim_epoch", "content_type", "update_status", "online_time", "sort")
        return selection.options.keys.any { it in appKeys }
    }

    /** 文档 §13.4 `only_content`：`select_items` 的键直接用 `row.type`，空值视为不限。 */
    private fun appFilterPage(selection: BrowseSelection, offset: Int, seen: List<String>): DramaPage? {
        val picked = selection.options.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
        val select = LinkedHashMap<String, List<String>>()
        for ((key, value) in picked) {
            val values = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (values.isNotEmpty()) select[key] = values
        }
        val genre = picked["genre"] ?: selection.genre
        if (genre.isNotBlank() && select["genre"] == null) select["genre"] = listOf(genre)
        val page: AppFilterPage = appDiscovery.filterContent(
            selectItems = select, offset = offset, limit = DiscoveryMapper.PAGE_SIZE,
            filterIds = seen, reqScene = filterScene(genre),
        )
        if (page.items.isEmpty()) return null
        val seenSet = seen.toHashSet()
        val fresh = page.items.map { it.toDramaCard() }.filterNot { it.id in seenSet }
        val cursor = maxOf(page.nextOffset, offset)
        return DramaPage(fresh, page.hasMore && fresh.isNotEmpty() && cursor > offset, cursor)
    }

    private fun AppVideoCard.toDramaCard(): DramaCard = DramaCard(
        id = seriesId,
        title = title.ifBlank { "未命名短剧" },
        cover = cover,
        episodeCount = episodeCount,
        summary = description.ifBlank { subTitle },
        firstEpisodeVid = vid.trim().takeIf { it.matches(Regex("[0-9]{1,30}")) }.orEmpty(),
        heatText = heatText,
        // 标签行优先用副信息（评分/收藏/上榜），退化为副标题。
        tagsText = tags.take(2).joinToString(" · ").ifBlank { subTitle },
    )

    /** 榜单类型：`ALL` 走默认热播榜；其余用实测下发的 selector_item_id。 */
    private fun rankSelection(board: RankBoard): String = when (board) {
        RankBoard.ALL -> AppDiscoveryClient.RANK_HOT
        RankBoard.REAL -> "human"
        RankBoard.COMIC -> "comic_series_rank"
        RankBoard.AI -> "ai_playlet"
    }

    internal suspend fun calendarUpcoming(page: Int): UpcomingRankPage =
        runInterruptible(Dispatchers.IO) { websiteClient.upcomingRank(page) }

    suspend fun actorRank(board: ActorRankBoard, cursor: ActorRankCursor?): ActorRankPage = runInterruptible(Dispatchers.IO) {
        ActorRankCatalog.page(board, cursor)
    }

    /** 搜索联想优先走 App §6.2 `search/cue/v`，为空或失败时回退官网建议接口。 */
    suspend fun suggestions(query: String): List<String> = runInterruptible(Dispatchers.IO) {
        val app = guard { appCatalog.searchCue(query) }.orEmpty()
        if (app.isNotEmpty()) app else websiteClient.suggestions(query)
    }

    /**
     * 富联想词：官网 `/incent_resource/suggestion`（实测 10 条，含封面/热度/分类/集数）。
     *
     * 该接口无需签名即可用，直接返回可渲染的富条目；失败时返回空列表由界面隐藏联想区。
     */
    suspend fun richSuggestions(query: String): List<WebSuggestion> = runInterruptible(Dispatchers.IO) {
        guard { websiteClient.richSuggestions(query) }.orEmpty()
    }

    suspend fun related(id: String): List<RelatedWork> = runInterruptible(Dispatchers.IO) { relatedClient.related(id) }

    /** 待上线作品的预计上线文案；查不到时为空。 */
    suspend fun upcomingRelease(work: RelatedWork): String = runInterruptible(Dispatchers.IO) {
        val release = Client.upcomingRelease(work.series.id, work.series.title) ?: return@runInterruptible ""
        releaseLabel(Json.optStr(release["text"], ""), Json.optLong(release["publish_at"], 0))
    }

    suspend fun details(card: DramaCard): DramaDetail = runInterruptible(Dispatchers.IO) {
        detail(card, Client.getEpisodes(card.id))
    }

    /** A successful catalogue can omit unreleased series. Transport failures must reach reminder checks. */
    internal suspend fun freshDetailsBatch(cards: List<DramaCard>): Map<String, DramaDetail> =
        runInterruptible(Dispatchers.IO) {
            val response = Client.refreshEpisodesBatch(cards.map { it.id })
            buildMap {
                for (card in cards) {
                    val result = response[card.id] ?: continue
                    put(card.id, detail(card, result))
                }
            }
        }

    /** Refresh only the supplied series. Callers keep their local snapshot for missing IDs. */
    suspend fun refreshedDetails(cards: List<DramaCard>): Map<String, DramaDetail> {
        val validId = Regex("[0-9]{1,30}")
        val requests = cards.filter { validId.matches(it.id) }.distinctBy { it.id }
        val updated = linkedMapOf<String, DramaDetail>()
        for (batch in requests.chunked(Client.EPISODE_BATCH_SIZE)) {
            currentCoroutineContext().ensureActive()
            try {
                updated.putAll(freshDetailsBatch(batch))
            } catch (error: Safeguards.ApiError) {
                if (error !is Safeguards.UpstreamResponseError) break
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
            }
        }
        return updated
    }

    private fun detail(card: DramaCard, result: Map<String, Any>): DramaDetail {
        val meta = Json.optObj(result["meta"]) ?: emptyMap<String, Any>()
        val episodes = Json.optArr(result["episodes"]).mapNotNull { raw ->
            val item = Json.optObj(raw) ?: return@mapNotNull null
            val id = Json.optStr(item["vid"], "")
            if (id.isBlank()) return@mapNotNull null
            Episode(
                id = id,
                index = Json.optInt(item["index"], 0),
                title = Json.optStr(item["title"], ""),
                commentCount = Json.optLong(item["comment_count"], 0L),
            )
        }.sortedBy { it.index }
        if (episodes.isEmpty()) throw IOException("EMPTY_EPISODES")
        // Client normalizes celebrity rows to Chinese keys (演员/角色/头像/简介); upstream rows
        // carry the English names, so both spellings are accepted here.
        val cast = Json.optArr(meta["celebrities"]).mapNotNull { raw ->
            val item = Json.optObj(raw) ?: return@mapNotNull null
            val name = Json.optStr(item["nickname"], "").ifBlank { Json.optStr(item["演员"], "") }.trim()
            if (name.isBlank()) return@mapNotNull null
            CastMember(
                id = Json.optStr(item["celebrity_id"], name),
                name = name,
                role = Json.optStr(item["role_name"], "").ifBlank { Json.optStr(item["角色"], "") }.trim(),
                avatar = cleanUrl(Json.optStr(item["avatar"], "").ifBlank { Json.optStr(item["头像"], "") }),
                intro = Json.optStr(item["intro"], "").ifBlank { Json.optStr(item["简介"], "") }.replace(Regex("<[^>]+>"), "").trim(),
            )
        }
        return DramaDetail(
            id = card.id,
            title = Json.optStr(meta["title"], card.title),
            cover = Json.optStr(meta["cover"], card.cover),
            summary = Json.optStr(meta["abstract"], card.summary),
            episodes = episodes,
            cast = cast,
            heatText = Json.optStr(meta["heat_text"], "").trim(),
            hotScore = Json.optLong(meta["hot_score"], 0),
            favorites = Json.optLong(meta["followed_cnt"], 0),
            serializing = when (meta["status"]) {
                "连载中" -> true
                "完结" -> false
                else -> null
            },
            updateFrequency = Json.optStr(meta["update_frequency"], ""),
        )
    }

    /** Detail payloads escape separators; covers keep working after unescaping them. */
    private fun cleanUrl(value: String) = value.replace("\\/", "/").replace("\\u002F", "/").replace("&amp;", "&")

    suspend fun prepare(episode: Episode, seriesId: String, allowFallback: Boolean = true, quality: String = "",
                        progress: (String, Long, Long) -> Unit): PreparedVideo {
        val context = currentCoroutineContext()
        var allocated: ProgressiveMedia.Session? = null
        var handedOff = false
        try {
            val result = runInterruptible(Dispatchers.IO) {
                Stream.cachedPath(episode.id, quality)?.let { return@runInterruptible PreparedVideo(episode.id, it) }
                var opening = true
                val listener = object : Stream.Progress {
                    override fun update(stage: String, done: Long, total: Long) { progress(stage, done, total) }
                    override fun isCancelled(): Boolean = Thread.currentThread().isInterrupted || (opening && !context.isActive)
                }
                listener.update("resolving", 0, -1)
                val track = try {
                    AppSource.fetch(episode.id, quality, seriesId)
                } catch (failure: Exception) {
                    context.ensureActive()
                    if (quality.isEmpty() && failure !is CancellationException && !listener.isCancelled()) {
                        Stream.cachedLegacyAutomaticPath(episode.id)?.let { return@runInterruptible PreparedVideo(episode.id, it) }
                    }
                    throw failure
                }
                context.ensureActive()
                val qualityLabel = track.definition.orEmpty().takeUnless { it == "?" }.orEmpty()
                track.publicDurationSeconds?.let { duration ->
                    Stream.cachedPath(episode.id, quality, duration)?.let { return@runInterruptible PreparedVideo(episode.id, it, qualityLabel = qualityLabel) }
                }
                try {
                    allocated = ProgressiveMedia.open(track, listener)
                    opening = false
                    PreparedVideo(episode.id, "", session = allocated, qualityLabel = qualityLabel)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (unsupported: ProgressiveMedia.UnsupportedException) {
                    if (!allowFallback) throw unsupported
                    progress("compatibility", 0, -1)
                    val path = Stream.prepare(episode.id, quality, track, object : Stream.Progress {
                        override fun update(stage: String, done: Long, total: Long) { if (context.isActive) progress(stage, done, total) }
                        override fun isCancelled(): Boolean = !context.isActive || Thread.currentThread().isInterrupted
                    })
                    PreparedVideo(episode.id, path, qualityLabel = qualityLabel)
                }
            }
            handedOff = true
            return result
        } finally {
            if (!handedOff) allocated?.close()
        }
    }

    internal suspend fun prepareOfflineSource(episode: Episode, seriesId: String, quality: String, target: File,
                                              progress: (String, Long, Long) -> Unit) {
        val context = currentCoroutineContext()
        runInterruptible(Dispatchers.IO) {
            val listener = object : Stream.Progress {
                override fun update(stage: String, done: Long, total: Long) = progress(stage, done, total)
                override fun isCancelled(): Boolean = !context.isActive || Thread.currentThread().isInterrupted
            }
            if (Stream.copyCachedForDownload(episode.id, quality, null, target.toPath(), listener)) return@runInterruptible
            listener.update("resolving", 0, -1)
            val track = AppSource.fetch(episode.id, quality, seriesId)
            context.ensureActive()
            if (track.publicDurationSeconds == null ||
                !Stream.copyCachedForDownload(episode.id, quality, track.publicDurationSeconds, target.toPath(), listener)) {
                Stream.prepareForDownload(track, target.toPath(), listener)
            }
        }
    }

    suspend fun warmNext(video: PreparedVideo, onReader: (ProgressiveMedia.Reader?) -> Unit = {}) =
        warmRecommendation(video, 0L, onReader)

    /** Read a bounded range starting at the sync sample for the saved position, or at the start for a new episode. */
    internal suspend fun warmRecommendation(video: PreparedVideo, positionMs: Long, onReader: (ProgressiveMedia.Reader?) -> Unit) {
        val session = video.session ?: return
        runInterruptible(Dispatchers.IO) {
            session.newReader().use { reader ->
                onReader(reader)
                try {
                    val buffer = ByteArray(64 * 1024)
                    var position = previewWarmOffset(session, positionMs)
                    val limit = minOf(session.length(), position + 512L * 1024)
                    while (position < limit && !Thread.currentThread().isInterrupted) {
                        val count = reader.read(position, buffer, 0, minOf(buffer.size.toLong(), limit - position).toInt())
                        if (count <= 0) break
                        position += count
                    }
                } finally { onReader(null) }
            }
        }
    }
}

/** Never expose provider response bodies, signed URLs or device identifiers in UI. */
fun readableFailure(error: Throwable, action: String): String {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    val hint = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
    chain.firstNotNullOfOrNull { it as? NoNewRecommendationsException }?.let {
        return "推荐接口暂未返回新作品（最近已去重 ${it.remembered} 部），可稍后刷新，或切换其他分类继续发现。"
    }
    if (chain.any { it is PublicEpisodeSource.GuestUnavailableException }) {
        return "播放服务暂未返回本集片源，官网备用线路也无法提供完整视频。请稍后重试。"
    }
    chain.filterIsInstance<PublicEpisodeSource.GuestPlaybackException>().firstOrNull()?.message?.let { return it }
    chain.firstNotNullOfOrNull { it as? AppSource.PlaybackRejectedException }?.let {
        return it.message ?: "播放服务拒绝请求，请稍后重试。"
    }
    if (chain.any { it is AppSource.EmptyPlaybackResponseException }) {
        return "播放服务连续返回空响应，请稍后重试或选择其他集。"
    }
    val registration = chain.filterIsInstance<PlaybackDevice.RegistrationException>().firstOrNull()?.message
    return when {
        chain.any { it is UnknownHostException } -> "网络连接不可用，请检查网络后重试。"
        chain.any { it is SocketTimeoutException } -> "连接超时，请稍后重试。"
        chain.any { it is SSLException } -> "安全连接失败，请检查网络和设备时间。"
        registration != null -> registration
        hint.contains("no space") || hint.contains("enospc") -> "设备存储空间不足，请清理空间后重试。"
        hint.contains("上游未返回数据") -> "内容服务暂未返回数据，请稍后重试。"
        hint.contains("empty_episodes") -> "暂时没有获取到可播放剧集，请稍后重试。"
        hint.contains("风控") || hint.contains("risk") || hint.contains("429") -> "片源服务暂时限制访问，请稍后重试。"
        hint.contains("bytevc2") -> "该集目前只有本机无法解码的 ByteVC2 片源，重试也无法播放，请选择其他集或稍后再试。"
        hint.contains("官网片源时长与完整分集不符") -> "官网返回的视频时长与本集不符，请选择其他集或稍后重试。"
        hint.contains("无直链") || hint.contains("video_model") || hint.contains("片源") -> "该集片源暂时不可用，可重试或选择其他集。"
        hint.contains("解密") || hint.contains("cenc") || hint.contains("decrypt") ||
            hint.contains("封装") || hint.contains("媒体校验") || hint.contains("密钥格式") ||
            hint.contains("媒体索引") || hint.contains("媒体样本") -> "该集媒体格式暂不支持，可重试或选择其他集。"
        else -> "${action}失败，请检查网络后重试。"
    }
}
