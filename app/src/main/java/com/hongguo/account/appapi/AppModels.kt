// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.account.appapi

import com.hongguo.account.protocol.cleanUrl
import com.hongguo.account.protocol.objects
import com.hongguo.account.protocol.str
import com.hongguo.account.protocol.validIdentifier
import org.json.JSONArray
import org.json.JSONObject

/**
 * 搜索 / 榜单 / 筛选页共用的剧集卡片（字段对齐文档 §6.1 `video_data[]`、§13.2 榜单卡）。
 *
 * [rank] 只在榜单有意义（`recommend_info.rank`）；[heatText] 是官方热度文案（如「9632万热度」）。
 */
data class AppVideoCard(
    val seriesId: String,
    val vid: String,
    val title: String,
    val cover: String,
    val episodeCount: Int,
    val playCount: Long,
    val score: String,
    val durationMs: Long,
    val subTitle: String,
    val description: String,
    val heatText: String,
    val rank: Int,
    val tags: List<String>,
)

/** 卡片解析：搜索的异构 cell、榜单容器、筛选结果都复用这一套字段读取。 */
internal object AppCards {
    private val ID = Regex("[0-9]{1,30}")

    fun valid(id: String): Boolean = validIdentifier(id)

    /**
     * 取 cell 内的 `video_data[]`：cell 可能是容器（`cell_data[]` 里再包一层 `video_data[]`）。
     * 榜单与筛选都是「容器 cell → cell_data[] → video_data[]」两层结构（文档 §13.2/§13.4）。
     */
    fun rowsOfCell(cell: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        fun take(node: JSONObject) {
            node.optJSONArray("video_data")?.objects()?.let(out::addAll)
        }
        take(cell)
        cell.optJSONArray("cell_data")?.objects()?.forEach(::take)
        return out
    }

    fun ofCell(cell: JSONObject): List<AppVideoCard> = rowsOfCell(cell).mapNotNull(::parse)

    /** 一个 `video_data` 行 → 卡片；缺 `series_id` 或标题时丢弃（避免脏数据进列表）。 */
    fun parse(row: JSONObject): AppVideoCard? {
        val seriesId = row.str("series_id").ifBlank { row.str("book_id") }
        val title = displayTitle(row)
        if (!valid(seriesId) || title.isBlank()) return null
        return AppVideoCard(
            seriesId = seriesId,
            vid = row.str("vid").takeIf { it.matches(ID) }.orEmpty(),
            title = title,
            cover = cleanUrl(row.str("cover")),
            episodeCount = row.optInt("episode_cnt", 0),
            playCount = row.optLong("play_cnt", 0L),
            score = row.str("score"),
            durationMs = row.optLong("duration", 0L),
            subTitle = row.str("sub_title"),
            description = row.str("video_desc"),
            heatText = heatOf(row),
            rank = rankOf(row),
            tags = tagsOf(row),
        )
    }

    /**
     * 标题：搜索卡片带 `search_high_light.title`（含 `<em>` 高亮），直接用 `text` 原文；
     * 其余场景用 `title`。`rich_text` 会带 HTML 标签，不进纯文本列表。
     */
    private fun displayTitle(row: JSONObject): String {
        val plain = row.str("title").ifBlank { row.str("book_name") }.trim()
        if (plain.isNotEmpty()) return plain
        return row.optJSONObject("search_high_light")?.optJSONObject("title")?.str("text").orEmpty().trim()
    }

    /** 热度：榜单是 `rec_text_item.RecommendText`（文档 §13.2），搜索/筛选是顶层 `rec_text`。 */
    private fun heatOf(row: JSONObject): String =
        row.optJSONObject("rec_text_item")?.str("RecommendText").orEmpty().ifBlank { row.str("rec_text") }

    /** 排名：`recommend_info` 是 JSON 字符串，`rank` 为 `"1"`/`"2"`…（文档 §13.2）。 */
    private fun rankOf(row: JSONObject): Int {
        val raw = row.str("recommend_info")
        if (raw.isBlank()) return 0
        return runCatching { JSONObject(raw).optString("rank").toIntOrNull() ?: 0 }.getOrDefault(0)
    }

    /**
     * 标签：`sub_title_list[].content`（排除 `data_type=16` 的热度项）、
     * `category_schema[].name`、`secondary_info_list[].content`（评分/收藏）。
     */
    private fun tagsOf(row: JSONObject): List<String> {
        val tags = LinkedHashSet<String>()
        row.optJSONArray("sub_title_list")?.objects()?.forEach { sub ->
            sub.str("content").takeIf { it.isNotBlank() && sub.optInt("data_type", 0) != 16 }?.let(tags::add)
        }
        categoryNames(row.opt("category_schema")).forEach(tags::add)
        row.optJSONArray("secondary_info_list")?.objects()?.forEach { info ->
            info.str("content").takeIf(String::isNotBlank)?.let(tags::add)
        }
        return tags.toList().take(8)
    }

    /** `category_schema` 是 JSON 字符串数组：`[{"category_id":5967,"name":"玄幻"}]`。 */
    fun categoryNames(schema: Any?): List<String> {
        val text = when (schema) {
            is String -> schema
            is JSONArray -> schema.toString()
            else -> return emptyList()
        }
        if (text.isBlank()) return emptyList()
        return runCatching {
            JSONArray(text).objects().mapNotNull { it.str("name").takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }
}
