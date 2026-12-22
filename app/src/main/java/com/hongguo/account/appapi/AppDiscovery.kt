// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.account.appapi

import com.hongguo.account.protocol.AccountCredentials
import com.hongguo.account.protocol.AccountProtocolException
import com.hongguo.account.protocol.cleanUrl
import com.hongguo.account.protocol.objects
import com.hongguo.account.protocol.str
import com.hongguo.api.service.PlaybackDevice
import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * 榜单页的一个榜种（来自 `cell_selector.outer_row.items[]`）。
 *
 * 实测下发：年度榜 `annual_ranking`、全部 `all`、系列剧 `series_album`、
 * 漫剧 `comic_series_rank`、真人剧 `human`、AI 剧 `ai_playlet`、角色 `character`。
 * **榜种必须以下发为准**，不要硬编码。
 */
data class AppRankTab(
    val name: String,
    val id: String,
    val selected: Boolean,
    val selectedPic: String = "",
    val unselectedPic: String = "",
)

/**
 * 榜单页一页。
 *
 * [cellId]/[sessionId]/[rankVersion] 是翻页必需游标，三者缺一服务端会重发首屏。
 * [notice] 是榜单公告（`recommend_text`）。
 */
data class AppRankPage(
    val items: List<AppVideoCard>,
    val cellId: String,
    val rankVersion: Long,
    val sessionId: String,
    val nextOffset: Int,
    val hasMore: Boolean,
    val tabs: List<AppRankTab>,
    val notice: String,
)

/** 筛选面板的一个选项（`selector_item_id` 即 `select_items` 里的取值）。 */
data class AppFilterOption(val id: String, val name: String, val selected: Boolean)

/**
 * 筛选面板的一个维度。[type] 就是 `select_items` 的键名（文档 §13.4 核心结论），
 * 实测 10 个维度：genre / category_dim_art_style / category_dim_theme / category_dim_role /
 * category_dim_epoch / sort / content_type / update_status / gender / online_time。
 */
data class AppFilterRow(
    val type: String,
    val rowName: String,
    val selectionType: Int,
    val options: List<AppFilterOption>,
)

/** 筛选结果一页。 */
data class AppFilterPage(
    val items: List<AppVideoCard>,
    val nextOffset: Int,
    val hasMore: Boolean,
    val sessionId: String,
)

/**
 * 页面级接口（文档 §13.2 榜单 / §13.4 分类筛选）。
 *
 * 榜单：`plan/v?from=video_ranklist` 取首屏 → `cell/change/v` 翻页。
 * 筛选：同一 `landpage` 接口，`req_type=only_panel` 取面板、`only_content` 取内容。
 */
class AppDiscoveryClient internal constructor(
    http: OkHttpClient,
    hosts: List<HttpUrl>,
    identities: () -> PlaybackDevice.Identity? = PlaybackDevice::recommendation,
) {
    constructor(http: OkHttpClient) : this(http, AppApiClient.BUSINESS_HOSTS)

    private val api = AppApiClient(http, hosts, identities)
    fun cancelAll() = api.cancelAll()

    // ==================== §13.2 榜单页 ====================

    /**
     * 榜单首屏 `GET /reading/bookapi/plan/v:version/`。
     *
     * `from=video_ranklist` 是榜单页标识，缺它会退化成普通推荐流（文档 §13.2）。
     * 默认 [selected] 为热播榜 `ranklist_hot_play_sc`。
     */
    fun rank(
        selected: String = RANK_HOT,
        subSelected: String = selected,
        credentials: AccountCredentials? = null,
    ): AppRankPage {
        val params = linkedMapOf(
            "scene" to "10",
            "from" to "video_ranklist",
            "bookstore_tab_type" to "26",
            "selected_items" to selected,
            "sub_selected_items" to subSelected,
            "offset" to "0",
            "limit" to "0",
            "category_id" to "0",
            "user_is_login" to if (credentials != null) "1" else "0",
            "bookstore_tab" to "0",
            "search_middle_page_version" to "0",
            "new_search_middle_page" to "false",
            "query_history_removed" to "false",
            "hot_word_exchange" to "false",
            "pad_column_detail" to "0",
            "device_level" to "3",
            "gender" to "2",
            "session_uuid" to UUID.randomUUID().toString().lowercase(),
        )
        val root = api.get(PATH_PLAN, params, credentials).requireOk()
        val container = root.arrData().objects().firstOrNull()
            ?: throw AccountProtocolException("榜单数据缺失，请稍后重试")
        return parseRank(container)
    }

    /**
     * 榜单翻页 `GET /reading/bookapi/bookmall/cell/change/v:version/`。
     *
     * [changeType]：`1` 加载更多 / `2` 切榜（文档 §13.2）。
     * [filterIds] 传已下发剧集 ID，服务端据此去重。
     */
    fun rankCellChange(
        cellId: String,
        offset: Int,
        sessionId: String,
        rankVersion: Long,
        selected: String = RANK_HOT,
        subSelected: String = selected,
        changeType: Int = 1,
        filterIds: List<String> = emptyList(),
        credentials: AccountCredentials? = null,
    ): AppRankPage {
        val params = linkedMapOf(
            "tab_type" to "26",
            "cell_id" to cellId,
            "cell_sub_id" to "0",
            "offset" to offset.coerceAtLeast(0).toString(),
            "selected_items" to selected,
            "sub_selected_items" to subSelected,
            "rank_version" to rankVersion.toString(),
            "session_id" to sessionId,
            "unlimited_selector_change_type" to changeType.toString(),
            "change_type" to "0",
            "client_req_type" to "2",
            "client_template" to "2",
            "category_id" to "0",
            "gender" to "2",
            "filter_ids" to filterIds.joinToString(","),
        )
        val root = api.get(PATH_CELL_CHANGE, params, credentials).requireOk()
        val data = root.objData()
        // 翻页把列表放在 `cell_view` 里，游标在外层 data 上。
        val view = data.optJSONObject("cell_view") ?: data
        val parsed = parseRank(view)
        return parsed.copy(
            nextOffset = data.optInt("next_offset", parsed.nextOffset).takeIf { it > 0 } ?: parsed.nextOffset,
            hasMore = data.optBoolean("has_more", parsed.hasMore),
            sessionId = data.str("session_id").ifBlank { parsed.sessionId },
            rankVersion = data.optLong("rank_version", 0L).takeIf { it > 0 } ?: parsed.rankVersion,
        )
    }

    // ==================== §13.4 分类筛选页 ====================

    /**
     * 取筛选面板 `POST landpage` `req_type=only_panel`。
     *
     * [reqScene]：`comic_series`（漫剧，10 维度）/ `ai_series`（AI 剧，9 维度）/ `default`。
     * 维度与选项全部由服务端下发（实测 10 维度 164 选项），客户端只用 `row.type` 组装请求。
     */
    fun filterPanel(reqScene: String = "comic_series", credentials: AccountCredentials? = null): List<AppFilterRow> {
        val body = JSONObject()
            .put("req_scene", reqScene)
            .put("need_selector_panel", false)
            .put("req_type", "only_panel")
        val data = api.postJson(PATH_LANDPAGE, body, emptyMap(), credentials).requireOk().objData()
        return data.optJSONArray("selector_rows")?.objects().orEmpty().mapNotNull { row ->
            val type = row.str("type")
            if (type.isBlank()) return@mapNotNull null
            val options = row.optJSONArray("items")?.objects().orEmpty().mapNotNull { item ->
                val id = item.str("selector_item_id")
                val name = item.str("show_name")
                if (id.isBlank() && name.isBlank()) null
                else AppFilterOption(id, name, item.optBoolean("is_selected", false))
            }
            AppFilterRow(type, row.str("row_name"), row.optInt("selection_type", 0), options)
        }
    }

    /**
     * 应用筛选取内容 `POST landpage` `req_type=only_content`。
     *
     * [selectItems] 的键必须是 [filterPanel] 下发的 `row.type`，值为 `selector_item_id` 数组；
     * 空数组 = 不限（可整体省略该 key）。翻页时 `offset` 传上次的 [AppFilterPage.nextOffset]。
     */
    fun filterContent(
        selectItems: Map<String, List<String>>,
        offset: Int = 0,
        limit: Int = 18,
        filterIds: List<String> = emptyList(),
        reqScene: String = "default",
        sessionId: String = "",
        credentials: AccountCredentials? = null,
    ): AppFilterPage {
        val select = JSONObject()
        for ((key, values) in selectItems) {
            if (key.isBlank()) continue
            val picked = values.filter(String::isNotBlank)
            if (picked.isEmpty()) continue
            select.put(key, JSONArray().apply { picked.forEach(::put) })
        }
        val body = JSONObject()
            .put("filter_ids", filterIds.joinToString(","))
            .put("req_scene", reqScene)
            .put("offset", offset.coerceAtLeast(0))
            .put("need_selector_panel", false)
            .put("limit", limit.coerceIn(1, 60))
            .put("select_items", select)
            .put("session_id", sessionId)
            .put("req_type", "only_content")
            .put("client_req_type", 3)
        return parseFilterPage(api.postJson(PATH_LANDPAGE, body, emptyMap(), credentials).requireOk(), offset)
    }

    /** 筛选页默认列表（无筛选条件）：`body={}`，分页参数走 query（文档 §13.4(3)）。 */
    fun filterDefault(
        offset: Int = 0,
        limit: Int = 12,
        credentials: AccountCredentials? = null,
    ): AppFilterPage {
        val params = linkedMapOf(
            "offset" to offset.coerceAtLeast(0).toString(),
            "limit" to limit.coerceIn(1, 60).toString(),
            "client_req_type" to "3",
            "req_type" to "only_content",
        )
        return parseFilterPage(
            api.postJson(PATH_LANDPAGE, JSONObject(), params, credentials).requireOk(), offset,
        )
    }

    // ==================== 解析 ====================

    private fun parseRank(container: JSONObject): AppRankPage {
        val data = container.optJSONObject("data") ?: container
        val tabs = (data.optJSONObject("cell_selector") ?: container.optJSONObject("cell_selector"))
            ?.optJSONObject("outer_row")?.optJSONArray("items")?.objects().orEmpty().map { row ->
                val pic = row.optJSONObject("pic_info")
                AppRankTab(
                    name = row.str("show_name"),
                    id = row.str("selector_item_id"),
                    selected = row.optBoolean("is_selected", false),
                    selectedPic = cleanUrl(pic?.str("selected_pic_url").orEmpty()),
                    unselectedPic = cleanUrl(pic?.str("unselected_pic_url").orEmpty()),
                )
            }
        val cards = LinkedHashMap<String, AppVideoCard>()
        for (cell in container.optJSONArray("cell_data")?.objects().orEmpty()) {
            for (card in AppCards.ofCell(cell)) cards.putIfAbsent(card.seriesId, card)
        }
        for (card in AppCards.ofCell(container)) cards.putIfAbsent(card.seriesId, card)
        return AppRankPage(
            items = cards.values.toList(),
            // 文档与实测都用数字 `cell_id`（如 7470092475068071998），翻页原样回传。
            cellId = container.str("cell_id").ifBlank { data.str("cell_id") },
            rankVersion = container.optLong("rank_version", data.optLong("rank_version", 0L)),
            sessionId = container.str("session_id").ifBlank { data.str("session_id") },
            nextOffset = container.optInt("next_offset", data.optInt("next_offset", 0)),
            hasMore = container.optBoolean("has_more", data.optBoolean("has_more", false)),
            tabs = tabs,
            notice = container.str("recommend_text"),
        )
    }

    private fun parseFilterPage(root: JSONObject, offset: Int): AppFilterPage {
        val data = root.objData()
        val cards = LinkedHashMap<String, AppVideoCard>()
        for (row in data.optJSONArray("video_data")?.objects().orEmpty()) {
            AppCards.parse(row)?.let { cards.putIfAbsent(it.seriesId, it) }
        }
        for (cell in data.optJSONArray("cell_data")?.objects().orEmpty()) {
            for (card in AppCards.ofCell(cell)) cards.putIfAbsent(card.seriesId, card)
        }
        return AppFilterPage(
            items = cards.values.toList(),
            nextOffset = data.optInt("next_offset", offset),
            hasMore = data.optBoolean("has_more", false),
            sessionId = data.str("session_id"),
        )
    }

    companion object {
        /** 默认榜（热播榜）；其它榜种以响应 `cell_selector` 下发为准。 */
        const val RANK_HOT = "ranklist_hot_play_sc"

        private const val PATH_PLAN = "/reading/bookapi/plan/v:version/"
        private const val PATH_CELL_CHANGE = "/reading/bookapi/bookmall/cell/change/v:version/"
        private const val PATH_LANDPAGE = "/reading/distribution/category/landpage/v:version/"
    }
}
