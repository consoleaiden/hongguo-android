// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.account.appapi

import com.hongguo.api.service.AppSource
import com.hongguo.api.service.PlaybackDevice
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * 真实网络探测：接入前验证 APP_API_DELIVERY.md 中三块接口可用。
 *
 * 覆盖：
 * - §6.1 搜索主接口 `GET /reading/bookapi/search/tab/v`
 * - §6.2 搜索联想 `GET /reading/bookapi/search/cue/v`
 * - §13.2 榜单主接口 `GET /reading/bookapi/plan/v:version/?from=video_ranklist`
 * - §13.2 榜单翻页 `GET /reading/bookapi/bookmall/cell/change/v:version/`
 * - §13.4 筛选面板 `POST landpage` `req_type=only_panel`
 * - §13.4 筛选内容 `POST landpage` `req_type=only_content`
 *
 * 签名完全复用项目自身的 [AppSource.signApp] + [PlaybackDevice.recommendation]，
 * 不引入任何外部签名实现。断言按文档 §14.4 的校验规则：HTTP 200 + `code==0` + 关键字段非空。
 *
 * 需要真实网络，默认跳过（`-DrunLiveApiProbe=true` 时启用），避免污染常规单测。
 */
class LiveApiProbeTest {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Gradle 的 `-D` 只作用于 Gradle 进程本身，frok 出的测试 JVM 需读环境变量。 */
    private val live: Boolean = System.getenv("RUN_LIVE_API_PROBE") == "true" ||
        System.getProperty("runLiveApiProbe") == "true"

    private fun identity(): PlaybackDevice.Identity =
        PlaybackDevice.recommendation() ?: error("匿名设备身份注册失败")

    private fun signed(path: String, params: Map<String, String>, body: String?) =
        AppSource.signApp(
            HOST + path, identity(), params, body?.toByteArray(Charsets.UTF_8), null,
            System.currentTimeMillis(), VERSION_CODE, VERSION_NAME,
        )

    private fun get(path: String, params: Map<String, String>): JSONObject {
        val signed = signed(path, params, null)
        val builder = Request.Builder().url(signed.url)
        signed.headers.forEach { (name, value) -> builder.header(name, value) }
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "HTTP ${response.code} $path" }
            // 文档 §14.3：缺签名/鉴权时 App 端返回 200 + 空 body（静默拦截）。
            check(text.isNotBlank()) { "响应为空（签名或鉴权被静默拦截）$path" }
            return JSONObject(text)
        }
    }

    private fun postJson(path: String, params: Map<String, String>, body: String): JSONObject {
        val signed = signed(path, params, body)
        val builder = Request.Builder().url(signed.url)
        signed.headers.forEach { (name, value) -> builder.header(name, value) }
        builder.header("Content-Type", "application/json; charset=utf-8")
        builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "HTTP ${response.code} $path" }
            check(text.isNotBlank()) { "响应为空（签名或鉴权被静默拦截）$path" }
            return JSONObject(text)
        }
    }

    // ==================== §6 搜索 ====================

    @Test
    fun searchTabReturnsTabsAndCards() {
        if (!live) return
        val json = get("/reading/bookapi/search/tab/v", linkedMapOf(
            "query" to "魔神人生",
            "offset" to "0",
            "count" to "0",
            "search_source" to "1",
            "bookshelf_search_plan" to "4",
            "tab_type" to "11",
        ))
        assertEquals("业务码必须为 0", 0, json.optInt("code", -1))
        val tabs = json.optJSONArray("search_tabs") ?: error("缺少 search_tabs")
        assertTrue("search_tabs 至少 1 个 tab", tabs.length() >= 1)
        val tab = tabs.optJSONObject(0) ?: error("tab 为空")
        val cells = tab.optJSONArray("data") ?: error("tab.data 缺失")
        val cards = ArrayList<JSONObject>()
        for (i in 0 until cells.length()) {
            val cell = cells.optJSONObject(i) ?: continue
            val videos = cell.optJSONArray("video_data") ?: continue
            for (j in 0 until videos.length()) videos.optJSONObject(j)?.let(cards::add)
        }
        assertTrue("搜索结果应含剧集卡片", cards.isNotEmpty())
        val first = cards.first()
        assertTrue("series_id 必须存在", first.optString("series_id").isNotBlank())
        assertTrue("title 必须存在", first.optString("title").isNotBlank())
        println(
            "[搜索] tab_type=${tab.optInt("tab_type")} title=${tab.optString("title")} " +
                "cards=${cards.size} next_offset=${tab.optInt("next_offset")} " +
                "has_more=${tab.optBoolean("has_more")} search_id=${tab.optString("search_id").take(24)}…",
        )
        println("[搜索] #1 ${first.optString("title")} | ${first.optInt("episode_cnt")}集 | " +
            "评分${first.optString("score")} | ${first.optString("rec_text")} | series_id=${first.optString("series_id")}")
    }

    @Test
    fun searchCueReturnsSuggestions() {
        if (!live) return
        val json = get("/reading/bookapi/search/cue/v", linkedMapOf(
            "user_is_login" to "0",
            "search_source" to "1",
            "bookstore_tab" to "16",
            "query" to "魔神",
            "limit" to "10",
        ))
        assertEquals(0, json.optInt("code", -1))
        val words = LinkedHashSet<String>()
        json.optJSONObject("data")?.optString("text")?.trim()?.takeIf { it.isNotEmpty() }?.let(words::add)
        json.optJSONArray("data_v1")?.let { array ->
            for (i in 0 until array.length()) {
                val row = array.optJSONObject(i) ?: continue
                row.optString("text").trim().takeIf { it.isNotEmpty() }?.let(words::add)
            }
        }
        assertTrue("联想词非空", words.isNotEmpty())
        println("[联想] ${words.size} 条: ${words.take(5).joinToString(" / ")}")
    }

    // ==================== §13.2 榜单 ====================

    @Test
    fun rankPlanReturnsRankedCards() {
        if (!live) return
        val json = get("/reading/bookapi/plan/v:version/", rankParams("ranklist_hot_play_sc"))
        assertEquals(0, json.optInt("code", -1))
        val cells = json.optJSONArray("data") ?: error("data 缺失")
        val container = cells.optJSONObject(0) ?: error("榜单容器缺失")
        val cellId = container.optString("cell_id")
        val rankVersion = container.optLong("rank_version")
        val sessionId = container.optString("session_id")
        val nextOffset = container.optInt("next_offset")
        val cards = collectCards(container)
        assertTrue("榜单卡片非空", cards.isNotEmpty())
        assertTrue("cell_id 必须下发（翻页依赖）", cellId.isNotBlank())
        assertTrue("rank_version 必须下发", rankVersion > 0)
        val tabs = container.optJSONObject("cell_selector")?.optJSONObject("outer_row")
            ?.optJSONArray("items")
        val names = ArrayList<String>()
        if (tabs != null) for (i in 0 until tabs.length()) {
            tabs.optJSONObject(i)?.let { names.add(it.optString("show_name") + "(" + it.optString("selector_item_id") + ")") }
        }
        println("[榜单] cell_id=$cellId rank_version=$rankVersion next=$nextOffset " +
            "has_more=${container.optBoolean("has_more")} session=${sessionId.take(16)}…")
        println("[榜单] 榜种: ${names.joinToString(" | ")}")
        cards.take(3).forEachIndexed { index, card ->
            println("[榜单] #${index + 1} ${card.optString("title")} | " +
                "rank=${rankOf(card)} | ${heatOf(card)} | ${card.optInt("episode_cnt")}集 | 评分${card.optString("score")}")
        }
    }

    @Test
    fun rankCellChangePagesForward() {
        if (!live) return
        val first = get("/reading/bookapi/plan/v:version/", rankParams("ranklist_hot_play_sc"))
        val container = first.optJSONArray("data")?.optJSONObject(0) ?: error("榜单容器缺失")
        val cellId = container.optString("cell_id")
        val nextOffset = container.optInt("next_offset")
        if (cellId.isBlank() || nextOffset <= 0) {
            println("[榜单翻页] 首屏无下一页游标，跳过")
            return
        }
        val json = get("/reading/bookapi/bookmall/cell/change/v:version/", linkedMapOf(
            "tab_type" to "26",
            "cell_id" to cellId,
            "cell_sub_id" to "0",
            "offset" to nextOffset.toString(),
            "selected_items" to "ranklist_hot_play_sc",
            "sub_selected_items" to "ranklist_hot_play_sc",
            "rank_version" to container.optLong("rank_version").toString(),
            "session_id" to container.optString("session_id"),
            "unlimited_selector_change_type" to "1",
            "change_type" to "0",
            "client_req_type" to "2",
            "client_template" to "2",
            "category_id" to "0",
            "gender" to "2",
            "filter_ids" to collectCards(container).joinToString(",") { it.optString("series_id") },
        ))
        assertEquals(0, json.optInt("code", -1))
        val data = json.optJSONObject("data") ?: error("data 缺失")
        val view = data.optJSONObject("cell_view") ?: data
        val cards = collectCards(view)
        assertTrue("翻页卡片非空", cards.isNotEmpty())
        println("[榜单翻页] offset=$nextOffset → ${cards.size} 条, " +
            "next=${data.optInt("next_offset")} has_more=${data.optBoolean("has_more")}")
        cards.take(2).forEach { println("[榜单翻页] ${it.optString("title")} rank=${rankOf(it)}") }
    }

    // ==================== §13.4 筛选 ====================

    @Test
    fun filterPanelReturnsDynamicRows() {
        if (!live) return
        val json = postJson(
            "/reading/distribution/category/landpage/v:version/", emptyMap(),
            """{"req_scene":"comic_series","need_selector_panel":false,"req_type":"only_panel"}""",
        )
        assertEquals(0, json.optInt("code", -1))
        val rows = json.optJSONObject("data")?.optJSONArray("selector_rows") ?: error("selector_rows 缺失")
        assertTrue("维度行非空", rows.length() >= 9)
        var optionCount = 0
        val keys = ArrayList<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val type = row.optString("type")
            val items = row.optJSONArray("items")
            val size = items?.length() ?: 0
            optionCount += size
            keys.add("$type(${row.optString("row_name")}/$size)")
        }
        assertTrue("选项总数应达 100+", optionCount >= 100)
        assertTrue("genre 维度必须存在", keys.any { it.startsWith("genre") })
        println("[筛选面板] ${rows.length()} 维度 / $optionCount 选项")
        println("[筛选面板] ${keys.joinToString(" | ")}")
    }

    @Test
    fun filterContentReturnsCards() {
        if (!live) return
        val json = postJson(
            "/reading/distribution/category/landpage/v:version/", emptyMap(),
            """{"filter_ids":"","req_scene":"default","offset":0,"need_selector_panel":false,"limit":18,""" +
                """"select_items":{"genre":[],"category_dim_theme":[],"category_dim_role":[],""" +
                """"category_dim_epoch":[],"sort":["hot_score"],"content_type":[],"update_status":[],""" +
                """"gender":[],"online_time":[]},"session_id":"","req_type":"only_content","client_req_type":3}""",
        )
        assertEquals(0, json.optInt("code", -1))
        val data = json.optJSONObject("data") ?: error("data 缺失")
        val videos = data.optJSONArray("video_data") ?: error("video_data 缺失")
        assertTrue("筛选结果非空", videos.length() > 0)
        val first = videos.optJSONObject(0) ?: error("首项为空")
        assertTrue("series_id 必须存在", first.optString("series_id").isNotBlank())
        println("[筛选内容] ${videos.length()} 条 next=${data.optInt("next_offset")} " +
            "has_more=${data.optBoolean("has_more")}")
        println("[筛选内容] #1 ${first.optString("title")} | ${first.optString("sub_title")} | " +
            "评分${first.optString("score")}")
    }

    @Test
    fun filterDefaultReturnsCards() {
        if (!live) return
        val json = postJson(
            "/reading/distribution/category/landpage/v:version/",
            linkedMapOf("offset" to "0", "limit" to "12", "client_req_type" to "3", "req_type" to "only_content"),
            "{}",
        )
        assertEquals(0, json.optInt("code", -1))
        val data = json.optJSONObject("data") ?: error("data 缺失")
        val videos = data.optJSONArray("video_data") ?: error("video_data 缺失")
        assertTrue("默认列表非空", videos.length() > 0)
        println("[筛选默认] ${videos.length()} 条 next=${data.optInt("next_offset")}")
    }

    // ==================== 工具 ====================

    private fun rankParams(selected: String) = linkedMapOf(
        "scene" to "10",
        "from" to "video_ranklist",
        "bookstore_tab_type" to "26",
        "selected_items" to selected,
        "sub_selected_items" to selected,
        "offset" to "0",
        "limit" to "0",
        "category_id" to "0",
        "user_is_login" to "0",
        "bookstore_tab" to "0",
        "search_middle_page_version" to "0",
        "new_search_middle_page" to "false",
        "query_history_removed" to "false",
        "hot_word_exchange" to "false",
        "pad_column_detail" to "0",
        "device_level" to "3",
        "gender" to "2",
        "session_uuid" to java.util.UUID.randomUUID().toString().lowercase(),
    )

    /** 榜单/分类都是「容器 cell → cell_data[] → video_data[]」两层结构。 */
    private fun collectCards(container: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        fun take(node: JSONObject) {
            node.optJSONArray("video_data")?.let { array ->
                for (i in 0 until array.length()) array.optJSONObject(i)?.let(out::add)
            }
        }
        take(container)
        container.optJSONArray("cell_data")?.let { array ->
            for (i in 0 until array.length()) array.optJSONObject(i)?.let(::take)
        }
        return out
    }

    /** 排名在 `recommend_info` JSON 字符串的 `rank` 字段（文档 §13.2）。 */
    private fun rankOf(card: JSONObject): String {
        val raw = card.optString("recommend_info")
        if (raw.isBlank()) return "-"
        return runCatching { JSONObject(raw).optString("rank", "-") }.getOrDefault("-")
    }

    /** 热度在 `rec_text_item.RecommendText`（文档 §13.2）。 */
    private fun heatOf(card: JSONObject): String =
        card.optJSONObject("rec_text_item")?.optString("RecommendText").orEmpty()
            .ifBlank { card.optString("rec_text") }

    private companion object {
        const val HOST = "https://api5-normal-sinfonlinea.fqnovel.com"
        const val VERSION_CODE = "74932"
        const val VERSION_NAME = "7.4.9.32"
    }
}
