package com.bbplayer.android.ui.screens.search

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import com.bbplayer.android.core.model.Track
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 搜索页的「会话状态」：从播放页 / 合集页返回时需要原样恢复的部分。
 *
 * 只包含可观察的结果（关键词、结果列表、滚动位置由列表自身保存、已解析角标），
 * 瞬时态（loading / error / 行内解析中）不进这里，仍由 `remember` 持有。
 */
@Serializable
internal data class SearchUiState(
    /** 输入框里的原始文本。 */
    val query: String = "",
    /** 最近一次提交（真正触发搜索）的关键词。 */
    val submittedQuery: String = "",
    /** 已提交关键词对应的结果列表。 */
    val results: List<Track> = emptyList(),
    /** 搜索请求序号：每次提交 +1；恢复态用它判断是否还需重新搜索。 */
    val requestId: Int = 0,
    /** 已完成的最新请求序号；等于 [requestId] 时说明恢复态无需重搜。 */
    val completedRequestId: Int = -1,
    /**
     * 已知的视频类型角标：key = bvid，value = true 表示「合集」。
     *
     * 显式记录 false（单集 / 未知）同样有意义：表示该 bvid 已解析过，不必重复请求。
     */
    val knownCollections: Map<String, Boolean> = emptyMap(),
)

/**
 * 把 [SearchUiState] 序列化成 JSON 字符串存入 Bundle。
 *
 * 恢复失败（旧版本数据 / 损坏 JSON / 字段不兼容）返回 null，让 `rememberSaveable` 回落到
 * 初始状态，而不是崩溃。
 */
internal object SearchUiStateSaver : Saver<SearchUiState, String> {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun SaverScope.save(value: SearchUiState): String =
        json.encodeToString(SearchUiState.serializer(), value)

    override fun restore(value: String): SearchUiState? =
        runCatching { json.decodeFromString(SearchUiState.serializer(), value) }.getOrNull()
}
