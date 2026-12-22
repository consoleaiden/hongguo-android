// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.account.appapi

import com.hongguo.account.protocol.AccountCredentials
import com.hongguo.account.protocol.objects
import com.hongguo.account.protocol.str
import com.hongguo.api.service.PlaybackDevice
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/**
 * 搜索结果一页（文档 §6.1）。
 *
 * 翻页必须回传首屏的 [searchId] 与 [passback]，否则服务端会重发首屏。
 * 实测 `search_id` 形如 `####11@20261222152317772…`，前缀不固定，**只能原样透传**。
 */
data class AppSearchPage(
    val items: List<AppVideoCard>,
    val tabType: Int,
    val searchId: String,
    val nextOffset: Int,
    val hasMore: Boolean,
    val passback: String,
)

/** 搜索 tab 类型（文档 §6.1 枚举）。 */
enum class AppSearchTab(val type: Int, val label: String) {
    ALL(11, "综合"),
    SERIES(29, "剧集"),
    VIDEO(30, "视频"),
    TOPIC(31, "讨论"),
    NOVEL(1, "小说"),
    USER(27, "用户"),
    AUDIO(2, "听书"),
}

/**
 * 搜索接口（文档 §6）：联想 `search/cue/v` 与主搜索 `search/tab/v`。
 *
 * 两者都用 App 7.4.9.32 签名；未登录时 `user_is_login=0`，带登录态时服务端返回登录视角结果。
 */
class AppSearchClient internal constructor(
    http: OkHttpClient,
    hosts: List<HttpUrl>,
    identities: () -> PlaybackDevice.Identity? = PlaybackDevice::recommendation,
) {
    constructor(http: OkHttpClient) : this(http, AppApiClient.BUSINESS_HOSTS)

    private val api = AppApiClient(http, hosts, identities)
    fun cancelAll() = api.cancelAll()

    /**
     * §6.2 搜索联想 `GET /reading/bookapi/search/cue/v`。
     *
     * 实测该接口**单次只下发 3 条**候选（`data.text` 1 条 + `data_v1` 3 条，
     * 首条与 `data.text` 重复），并靠 `rotate_interval_ms`（9000ms）轮播换批；
     * `limit`/`cue_limit`/`word_count`/`num`/`size`/`count` 均无法让单次返回更多。
     *
     * 因此这里按轮播语义连取 [rounds] 批合并去重：第 2 批起递增 `refresh_ctr` 并回传
     * `sorter_cue_req_id`，实测可把候选从 3 条扩到 4~6 条。任一批失败即返回已拿到的结果。
     */
    fun searchCue(
        query: String,
        credentials: AccountCredentials? = null,
        limit: Int = 10,
        rounds: Int = CUE_ROUNDS,
    ): List<String> {
        val keyword = query.trim()
        if (keyword.isEmpty() || keyword.length > 80) return emptyList()
        val wanted = limit.coerceIn(1, 20)
        val words = LinkedHashSet<String>()
        var sorterReqId = ""
        for (round in 0 until rounds.coerceIn(1, 4)) {
            val params = linkedMapOf(
                "user_is_login" to if (credentials != null) "1" else "0",
                "search_source" to "1",
                "bookstore_tab" to "16",
                "query" to keyword,
                "limit" to wanted.toString(),
            )
            if (round > 0) {
                // 第 2 批起显式推进轮播，否则服务端会重复下发同一批。
                params["refresh_ctr"] = (round + 1).toString()
                if (sorterReqId.isNotBlank()) params["sorter_cue_req_id"] = sorterReqId
            }
            val root = try {
                api.get(PATH_SEARCH_CUE, params, credentials).requireOk()
            } catch (cancelled: java.io.InterruptedIOException) {
                throw cancelled
            } catch (_: Exception) {
                break
            }
            sorterReqId = root.optString("sorter_cue_req_id").ifBlank { sorterReqId }
            root.optJSONObject("data")?.str("text")?.trim()?.takeIf { it.isNotEmpty() }?.let(words::add)
            root.optJSONObject("data")?.optJSONArray("cue_words")?.let { array ->
                for (i in 0 until array.length()) {
                    array.opt(i)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(words::add)
                }
            }
            root.optJSONArray("data_v1")?.objects()?.forEach { row ->
                row.str("text").ifBlank { row.str("display_text") }.trim().takeIf { it.isNotEmpty() }?.let(words::add)
            }
            if (words.size >= wanted.coerceAtMost(CUE_SINGLE_BATCH)) break
        }
        return words.filter { it.length <= 80 }.take(wanted)
    }

    /**
     * §6.1 搜索主接口 `GET /reading/bookapi/search/tab/v`。
     *
     * `data[]` 是异构 cell（`show_type=369` 为剧集大卡），统一按 `video_data[]` 提取卡片。
     * 首屏 `count=0`（由服务端定数量），加载更多传期望条数。
     */
    fun search(
        keyword: String,
        tabType: Int = AppSearchTab.ALL.type,
        offset: Int = 0,
        count: Int = 0,
        searchId: String = "",
        passback: String = "",
        credentials: AccountCredentials? = null,
        userIsLogin: Boolean = credentials != null,
    ): AppSearchPage {
        val query = keyword.trim()
        if (query.isEmpty() || query.length > 80) {
            return AppSearchPage(emptyList(), tabType, searchId, offset, false, passback)
        }
        val params = linkedMapOf(
            "query" to query,
            "offset" to offset.coerceAtLeast(0).toString(),
            "count" to count.coerceAtLeast(0).toString(),
            "search_source" to "1",
            "bookshelf_search_plan" to "4",
            "tab_type" to tabType.toString(),
            "user_is_login" to if (userIsLogin) "1" else "0",
        )
        if (searchId.isNotBlank()) params["search_id"] = searchId
        if (passback.isNotBlank()) params["passback"] = passback

        val root = api.get(PATH_SEARCH_TAB, params, credentials).requireOk()
        val tabs = root.optJSONArray("search_tabs")?.objects().orEmpty()
        val tab = tabs.firstOrNull { it.optInt("tab_type", -1) == tabType }
            ?: tabs.firstOrNull()
            ?: return AppSearchPage(emptyList(), tabType, searchId, offset, false, passback)

        val cards = LinkedHashMap<String, AppVideoCard>()
        for (cell in tab.optJSONArray("data")?.objects().orEmpty()) {
            for (card in AppCards.ofCell(cell)) cards.putIfAbsent(card.seriesId, card)
        }
        return AppSearchPage(
            items = cards.values.toList(),
            tabType = tab.optInt("tab_type", tabType),
            searchId = tab.str("search_id").ifBlank { searchId },
            nextOffset = tab.optInt("next_offset", offset),
            hasMore = tab.optBoolean("has_more", false),
            passback = tab.str("passback").ifBlank { passback },
        )
    }

    private companion object {
        const val PATH_SEARCH_CUE = "/reading/bookapi/search/cue/v"
        const val PATH_SEARCH_TAB = "/reading/bookapi/search/tab/v"

        /** 联想接口单次固定 3 条（`data.text` 与 `data_v1[0]` 重复，去重后 3 条）。 */
        const val CUE_SINGLE_BATCH = 3

        /**
         * 服务端每 `rotate_interval_ms`（9000ms）才轮播一批，秒级重试通常拿回同一批。
         * 因此默认只 1 批；上限 2 批，仅在首批不足 3 条时补一次。
         */
        const val CUE_ROUNDS = 2
    }
}
