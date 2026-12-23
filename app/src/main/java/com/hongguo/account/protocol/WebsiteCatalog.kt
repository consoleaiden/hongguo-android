// SPDX-License-Identifier: GPL-3.0-only
// Rank boards and search suggestions adapted from tsukiyo-zero/hongguoTV kotlin-tv/core RankBrowser.kt, ComicRank.kt
// and ContentRepository.kt at f22bb3f (2026-11-03). Only the page's serialized data is read; no script runs.
package com.hongguo.account.protocol

import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

enum class RankBoard(val label: String, val route: String) {
    ALL("综合", "hot-drama"), REAL("真人剧", "hot-real-drama"), COMIC("漫剧", "hot-comic-drama"), AI("AI 剧", "hot-ai-drama");
    internal val loader get() = "rank_$route/page"
}

data class RankEntry(val series: Series, val rank: Int, val heat: String, val episodeCount: Int)
data class RankPage(val entries: List<RankEntry>, val page: Int, val totalPages: Int)

/**
 * 官网联想词（`/incent_resource/suggestion`）。
 *
 * [cover]/[seriesId] 非空表示这是可直达剧集的条目，UI 可展示封面与「季 · 分类 · 热度」副标题；
 * `word_type=common_query` 的条目只有标题，用作普通搜索词。
 */
data class WebSuggestion(
    val title: String,
    val wordType: String = "",
    val cover: String = "",
    val seriesId: String = "",
    val categories: List<String> = emptyList(),
    val heatText: String = "",
    val episodeText: String = "",
) {
    /** 是否有可渲染的封面（官方 App 只给前几条带图条目显示封面）。 */
    val hasArtwork: Boolean get() = cover.isNotBlank()

    /** 副标题：`第5季 · 玄幻 · 5316万热度`，缺项自动省略。 */
    val subtitle: String
        get() = listOfNotNull(seasonLabel(), categories.firstOrNull(), heatText.ifBlank { null })
            .joinToString(" · ")

    /** 从剧名里抽出「第N季」，中文数字统一成阿拉伯数字（与官方展示一致）。 */
    private fun seasonLabel(): String? {
        val match = SEASON.find(title) ?: return null
        val raw = match.groupValues[1]
        val number = raw.toIntOrNull() ?: chineseNumber(raw)
        return if (number != null) "第${number}季" else null
    }

    private fun chineseNumber(text: String): Int? {
        val digits = mapOf('零' to 0, '一' to 1, '二' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (text.isEmpty()) return null
        if ('十' !in text) {
            return text.fold(0) { acc, ch -> acc * 10 + (digits[ch] ?: return null) }
        }
        val parts = text.split('十')
        val tens = if (parts[0].isEmpty()) 1 else digits[parts[0].last()] ?: return null
        val ones = if (parts.size > 1 && parts[1].isNotEmpty()) digits[parts[1].last()] ?: return null else 0
        return tens * 10 + ones
    }

    private companion object {
        val SEASON = Regex("第([一二三四五六七八九十\\d]{1,3})季")
    }
}

internal data class UpcomingRankEntry(
    val series: Series,
    val rank: Int,
    val expectedPublishText: String,
    val subscribeText: String,
)

internal data class UpcomingRankPage(val entries: List<UpcomingRankEntry>, val page: Int, val totalPages: Int)

private const val UPCOMING_ROUTE = "subscribe-drama"

/** Public website data. Anonymous: no account cookie is ever sent here and redirects are not followed. */
class WebsiteCatalogClient internal constructor(http: OkHttpClient, private val base: HttpUrl) {
    constructor(http: OkHttpClient) : this(http, WebLogin.BASE.toHttpUrl())
    private val transport = ProtocolTransport(http)
    private val webId = UUID.randomUUID().toString()

    fun rank(board: RankBoard, page: Int): RankPage =
        transport.execute(rankRequest(board.route, page)) { WebsiteCatalog.parseRank(cloudResponse(it), board, page) }

    internal fun upcomingRank(page: Int): UpcomingRankPage =
        transport.execute(rankRequest(UPCOMING_ROUTE, page)) { WebsiteCatalog.parseUpcomingRank(cloudResponse(it), page) }

    fun suggestions(query: String): List<String> {
        val clean = query.trim()
        if (clean.isEmpty() || clean.length > 80) return emptyList()
        val url = base.resolve("/incent_resource/suggestion")!!.newBuilder().addQueryParameter("app_id", "8662")
            .addQueryParameter("web_id", webId).addQueryParameter("query", clean).build()
        return transport.execute(request(url, "application/json")) { WebsiteCatalog.parseSuggestions(parseObject(cloudResponse(it))) }
    }

    /**
     * 富联想：同一个官网接口，保留封面/热度/分类/集数/`series_id`。
     * 实测单次 10 条（Arm 无需签名，`/api/search/suggestion` 才要 a_bogus 且已不可用）。
     */
    fun richSuggestions(query: String, limit: Int = 10): List<WebSuggestion> {
        val clean = query.trim()
        if (clean.isEmpty() || clean.length > 80) return emptyList()
        val url = base.resolve("/incent_resource/suggestion")!!.newBuilder().addQueryParameter("app_id", "8662")
            .addQueryParameter("web_id", webId).addQueryParameter("query", clean).build()
        return transport.execute(request(url, "application/json")) {
            WebsiteCatalog.parseRichSuggestions(parseObject(cloudResponse(it)), limit)
        }
    }

    private fun request(url: HttpUrl, accept: String) = Request.Builder().url(url)
        .header("User-Agent", WebLogin.USER_AGENT).header("Accept", accept).build()

    private fun rankRequest(route: String, page: Int): Request {
        require(page in 1..100) { "榜单页码无效" }
        // The site answers ?page=1 with a redirect to the bare address, and redirects are not followed here.
        val url = base.resolve("/rank/$route")!!.newBuilder().apply {
            if (page > 1) addQueryParameter("page", page.toString())
        }.build()
        return request(url, "text/html,*/*")
    }
}

internal object WebsiteCatalog {
    private const val ROUTER_DATA = "_ROUTER_DATA = "
    private val ARGUMENTS = listOf(Regex("data-fn-args='([^']*)'"), Regex("data-fn-args=\"([^\"]*)\""))

    fun parseRank(html: String, board: RankBoard, page: Int): RankPage {
        val (rows, total) = rankRows(rankContent(html, board.loader), page)
        val entries = rows.mapNotNull { row ->
            val id = row.str("seriesId").ifEmpty { row.str("id") }
            val title = row.str("title")
            if (!id.matches(Regex("[0-9]{1,30}")) || title.isBlank()) return@mapNotNull null
            val count = row.optInt("episodeCount", row.optJSONArray("episodeVids")?.length() ?: 0).coerceAtLeast(0)
            RankEntry(Series(id, title, cleanUrl(row.str("cover")), row.str("description"),
                if (count > 0) "全 $count 集" else row.str("heatText")), row.optInt("rank").coerceAtLeast(0), row.str("heatText"), count)
        }.distinctBy { it.series.id }
        return RankPage(entries, page, total)
    }

    fun parseUpcomingRank(html: String, page: Int): UpcomingRankPage {
        val (rows, total) = rankRows(rankContent(html, "rank_$UPCOMING_ROUTE/page"), page)
        val entries = rows.mapNotNull { row ->
            val id = row.str("seriesId").ifEmpty { row.str("id") }
            val title = row.str("title")
            if (!row.optBoolean("reservationOnly") || !validIdentifier(id) || title.isBlank()) return@mapNotNull null
            val tags = row.optJSONArray("tags")?.let { source ->
                (0 until source.length()).mapNotNull { (source.opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }
                    .take(3).joinToString(" · ")
            }.orEmpty()
            UpcomingRankEntry(
                series = Series(id, title, cleanUrl(row.str("cover")), tags = tags),
                rank = row.optInt("rank").coerceAtLeast(0),
                expectedPublishText = row.str("expectedPublishText"),
                subscribeText = row.str("subscribeText"),
            )
        }.distinctBy { it.series.id }
        return UpcomingRankPage(entries, page, total)
    }

    private fun rankContent(html: String, loader: String): JSONObject {
        inlineRankContent(html, loader)?.let { return it }
        for (pattern in ARGUMENTS) for (match in pattern.findAll(html)) {
            val args = try { JSONArray(decodeEntities(match.groupValues[1])) } catch (_: Exception) { continue }
            if (args.optString(0) != loader || args.optString(1) != "content") continue
            val payload = when (val raw = args.opt(2)) {
                is JSONObject -> raw
                is String -> try { JSONObject(raw) } catch (_: Exception) { continue }
                else -> continue
            }
            return payload
        }
        throw AccountProtocolException("榜单格式已变化")
    }

    /** Since 2026-11-11 the site renders the whole loader result inline as `_ROUTER_DATA = {...}`
     *  (loaderData["rank_<route>/page"].content); the streamed data-fn-args payload is gone. */
    private fun inlineRankContent(html: String, loader: String): JSONObject? {
        var at = html.indexOf(ROUTER_DATA)
        while (at >= 0) {
            val root = try { JSONTokener(html.substring(at + ROUTER_DATA.length)).nextValue() as? JSONObject } catch (_: Exception) { null }
            root?.optJSONObject("loaderData")?.optJSONObject(loader)?.optJSONObject("content")?.let { return it }
            at = html.indexOf(ROUTER_DATA, at + ROUTER_DATA.length)
        }
        return null
    }

    private fun rankRows(payload: JSONObject, page: Int): Pair<List<JSONObject>, Int> {
        if (!payload.optBoolean("isSuccess")) throw AccountProtocolException("榜单暂不可用")
        val rows = payload.optJSONArray("rankList") ?: throw AccountProtocolException("榜单格式已变化")
        val paging = payload.optJSONObject("pagination") ?: throw AccountProtocolException("榜单分页信息缺失")
        val total = paging.optInt("totalPages", 0)
        if (total < 1 || paging.optInt("pageNum", page) != page) throw AccountProtocolException("榜单分页信息异常")
        return rows.objects() to minOf(total, 100)
    }

    fun parseSuggestions(root: JSONObject): List<String> =
        root.optJSONArray("suggest_list")?.objects().orEmpty().map { row ->
            row.str("name").ifBlank { row.optJSONArray("display_words")?.optString(0).orEmpty() }.trim()
        }.filter { it.isNotBlank() && it.length <= 80 }.distinct().take(8)

    /**
     * 富联想词：官网 `/incent_resource/suggestion` 的完整解析。
     *
     * 实测单次返回 10 条，其中 `word_type=short_play_name` 的条目带 `video_data`
     * （封面 / 热度 / 分类 / 集数 / series_id），`word_type=common_query` 只有纯文字。
     * 因此可以在联想列表里给出「封面 + 剧名 + 季·分类·热度」的富卡片，而非纯文字。
     */
    fun parseRichSuggestions(root: JSONObject, limit: Int = 10): List<WebSuggestion> =
        root.optJSONArray("suggest_list")?.objects().orEmpty().mapNotNull { row ->
            val title = row.str("name")
                .ifBlank { row.optJSONArray("display_words")?.optString(0).orEmpty() }
                .trim()
            if (title.isBlank() || title.length > 80) return@mapNotNull null
            val video = row.optJSONObject("video_data") ?: JSONObject()
            WebSuggestion(
                title = title,
                wordType = row.str("word_type"),
                cover = cleanUrl(
                    video.str("cover").ifBlank {
                        video.str("thumb_url").ifBlank { video.str("series_cover") }
                    },
                ),
                seriesId = video.str("series_id").ifBlank { row.str("keyword") }.takeIf { it.matches(Regex("[0-9]{1,30}")) }.orEmpty(),
                categories = video.optJSONArray("category_list")?.objects().orEmpty()
                    .mapNotNull { it.str("name").takeIf(String::isNotBlank) },
                heatText = video.optJSONObject("hot_score_data")?.str("text")
                    .orEmpty()
                    .ifBlank { video.str("hot_score_text") },
                episodeText = video.str("episode_right_text")
                    .ifBlank { video.optInt("episode_cnt", 0).takeIf { it > 0 }?.let { "全${it}集" }.orEmpty() },
            )
        }.distinctBy { it.title }.take(limit)

    private fun decodeEntities(value: String) = value.replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
