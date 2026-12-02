package com.bbplayer.android.ui.screens.search

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bbplayer.android.core.contracts.toUserMessage
import com.bbplayer.android.core.input.SearchInput
import com.bbplayer.android.core.input.parseSearchInput
import com.bbplayer.android.core.model.Track
import com.bbplayer.android.core.model.VideoKind
import com.bbplayer.android.di.LocalAppGraph
import com.bbplayer.android.ui.components.EmptyState
import com.bbplayer.android.ui.components.ErrorState
import com.bbplayer.android.ui.components.LargeTitle
import com.bbplayer.android.ui.components.LoadingState
import com.bbplayer.android.ui.components.SaltPill
import com.bbplayer.android.ui.components.SearchField
import com.bbplayer.android.ui.components.SkeletonTrackList
import com.bbplayer.android.ui.components.TrackRow
import com.bbplayer.android.ui.theme.BbIconSize
import com.bbplayer.android.ui.theme.BbSpacing
import com.bbplayer.android.ui.theme.BbType
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 结果行角标预请求的「可见行」防抖时长。
 *
 * 只有停留可见（行进入组合且 400ms 内没有被滚走）的行才真正请求 `/x/web-interface/view`：
 * 快速滚动时行滚出组合 → 对应 `LaunchedEffect` 被取消 → 取消发生在 [delay] 阶段，请求不会发出。
 * 目的：减少登录态下每个被组合过的行都真实打一次 view 的请求量，降低 412 风控风险。
 */
private const val KIND_PREFETCH_DEBOUNCE_MS = 400L

@Composable
fun SearchScreen(
    onOpenPlayer: () -> Unit,
    onPlayTrack: (List<Track>, Int) -> Unit,
    onOpenVideoCollection: (String) -> Unit,
) {
    val graph = LocalAppGraph.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val historyStore = remember { SearchHistoryStore(context) }

    // 会话状态：关键词 / 结果 / 请求序号 / 已解析角标 —— 从播放页或合集页返回时原样恢复，
    // 不再回到「搜索前」的空状态（Saver 走 JSON，恢复失败自动回落到初始值）。
    var searchState by rememberSaveable(stateSaver = SearchUiStateSaver) {
        mutableStateOf(SearchUiState())
    }
    // 瞬时状态：返回时不应重新出现，因此保持 remember（不参与恢复）。
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf(historyStore.load()) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var hotKeywords by remember { mutableStateOf<List<String>>(emptyList()) }
    // 正在解析合集的曲目 key（行内 loading + 防重复点击/重复导航）。
    var resolvingKey by remember { mutableStateOf<String?>(null) }
    // 进程内 in-flight 的角标解析：同一 bvid 只请求一次。
    val pendingKindRequests = remember { mutableSetOf<String>() }

    // 显式持有列表状态：返回搜索页时恢复原滚动位置。
    val listState = rememberLazyListState()

    val query = searchState.query
    val submittedQuery = searchState.submittedQuery
    val results = searchState.results
    val requestId = searchState.requestId
    val completedRequestId = searchState.completedRequestId
    val knownCollections = searchState.knownCollections

    LaunchedEffect(Unit) {
        graph.discoverRepository.hotKeywords().onSuccess { hotKeywords = it }
    }
    LaunchedEffect(query) {
        if (query.isBlank()) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(320)
        graph.discoverRepository.suggestions(query).onSuccess { suggestions = it }
    }
    val playback by graph.playbackController.state.collectAsStateWithLifecycle(initialValue = com.bbplayer.android.core.model.PlaybackState())

    fun submit(text: String) {
        val q = text.trim()
        if (q.isEmpty()) return
        searchState = searchState.copy(
            submittedQuery = q,
            // 每次提交都换序号：即便关键词相同也会重新搜索。
            requestId = searchState.requestId + 1,
        )
        history = historyStore.add(q)
        loading = true
        error = null
    }

    /** 搜索成功：替换结果、记录已完成的请求序号，并清掉已不在结果里的角标键。 */
    fun applyResults(items: List<Track>, request: Int) {
        val bvids = items.mapTo(HashSet()) { it.bvid }
        searchState = searchState.copy(
            results = items,
            completedRequestId = request,
            knownCollections = searchState.knownCollections.filterKeys { it in bvids },
        )
        loading = false
        error = null
    }

    LaunchedEffect(submittedQuery, requestId) {
        if (submittedQuery.isEmpty()) return@LaunchedEffect
        // 恢复态：该请求已完成过，直接复用已保存的结果 —— 不重搜、不闪骨架。
        // 只有「上次请求被中断」（completedRequestId != requestId）才会真正重搜。
        if (completedRequestId == requestId) return@LaunchedEffect
        loading = true
        error = null
        // 关键词 → 列表搜索（返回全部结果）；BV / AV / b23.tv / 完整链接 → 解析为视频（含分 P）。
        // 之前所有输入都先走 resolveInput，而它对关键词只取首条视频，导致「搜什么都只有一条」。
        when (val input = parseSearchInput(submittedQuery)) {
            is SearchInput.KeywordQuery -> {
                // 关键词：走列表搜索，返回全部结果。
                graph.musicRepository.search(input.query)
                    .onSuccess { applyResults(it.items, requestId) }
                    .onFailure { error = it.toUserMessage(); loading = false }
            }
            is SearchInput.DirectVideo -> {
                // 直接视频引用：解析该视频（含分 P）；解析失败再回退到关键词搜索。
                val direct = graph.musicRepository.resolveInput(input.raw)
                if (direct.isSuccess && direct.getOrNull()?.isNotEmpty() == true) {
                    applyResults(direct.getOrThrow(), requestId)
                } else {
                    graph.musicRepository.search(input.raw)
                        .onSuccess { applyResults(it.items, requestId) }
                        .onFailure { error = it.toUserMessage(); loading = false }
                }
            }
        }
    }

    /** 为某一结果行解析视频类型并写角标；失败静默（该行无角标，不影响列表与点击）。 */
    fun ensureVideoKind(bvid: String) {
        if (bvid.isBlank()) return
        if (searchState.knownCollections.containsKey(bvid)) return
        if (!pendingKindRequests.add(bvid)) return
        // 交给 scope.launch：行滚出屏幕导致 LaunchedEffect 取消时，已发出的请求不被取消。
        scope.launch {
            try {
                graph.musicRepository.getVideoKind(bvid).onSuccess { kind ->
                    searchState = searchState.copy(
                        knownCollections = searchState.knownCollections +
                            (bvid to (kind != null && kind != VideoKind.SINGLE)),
                    )
                }
            } finally {
                pendingKindRequests.remove(bvid)
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
        state = listState,
        contentPadding = PaddingValues(bottom = 140.dp),
    ) {
        item { LargeTitle("搜索") }
        item {
            SearchField(
                value = query,
                onValueChange = { searchState = searchState.copy(query = it) },
                onSearch = { submit(it) },
            )
        }
        if (query.isNotBlank() && suggestions.isNotEmpty() && query != submittedQuery) {
            item {
                Column(Modifier.padding(horizontal = SaltTheme.dimens.padding, vertical = BbSpacing.Sm)) {
                    suggestions.take(8).forEach { suggestion ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    searchState = searchState.copy(query = suggestion)
                                    submit(suggestion)
                                }
                                .padding(vertical = BbSpacing.Md),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.Icon(
                                Icons.Rounded.Search,
                                null,
                                tint = SaltTheme.colors.subText,
                                modifier = Modifier.size(BbIconSize.Sm),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = suggestion,
                                color = SaltTheme.colors.text,
                                style = BbType.Body,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        if (submittedQuery.isEmpty()) {
            if (hotKeywords.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(
                            start = SaltTheme.dimens.padding,
                            end = SaltTheme.dimens.padding,
                            top = BbSpacing.Xl,
                            bottom = BbSpacing.Sm,
                        ),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("B 站热搜", style = BbType.Section, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    }
                }
                item {
                    androidx.compose.foundation.lazy.LazyRow(
                        contentPadding = PaddingValues(horizontal = SaltTheme.dimens.padding),
                        horizontalArrangement = Arrangement.spacedBy(BbSpacing.Sm),
                    ) {
                        items(count = hotKeywords.size, key = { "hot_$it" }) { index ->
                            SaltPill(text = hotKeywords[index], onClick = {
                                searchState = searchState.copy(query = hotKeywords[index])
                                submit(hotKeywords[index])
                            })
                        }
                    }
                }
            }
            if (history.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(
                            start = SaltTheme.dimens.padding,
                            end = SaltTheme.dimens.padding,
                            top = BbSpacing.Xl,
                            bottom = BbSpacing.Sm,
                        ),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("最近搜索", style = BbType.Section, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                        Text(
                            "清空",
                            color = SaltTheme.colors.subText,
                            style = BbType.Label,
                            modifier = Modifier.padding(BbSpacing.Xs).clickable {
                                historyStore.clear()
                                history = emptyList()
                            },
                        )
                    }
                }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = SaltTheme.dimens.padding),
                        horizontalArrangement = Arrangement.spacedBy(BbSpacing.Sm),
                    ) {
                        history.take(6).forEach { h ->
                            SaltPill(text = h, onClick = {
                                searchState = searchState.copy(query = h)
                                submit(h)
                            })
                        }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxSize().padding(top = BbSpacing.Section)) {
                    EmptyState(
                        title = "搜索你喜欢的音乐",
                        subtitle = "支持关键词、BV 号、av 号、b23.tv 短链与视频链接",
                        icon = Icons.Rounded.History,
                    )
                }
            }
        } else {
            when {
                loading -> item { SkeletonTrackList(rows = 6) }
                error != null -> item { ErrorState(message = error!!, onRetry = { submit(submittedQuery) }) }
                results.isEmpty() -> item { EmptyState(title = "没有找到相关结果", subtitle = "换个关键词试试") }
                else -> items(count = results.size, key = { idx -> results[idx].key }) { idx ->
                    val track = results[idx]
                    val resolving = resolvingKey == track.key
                    // 只对停留可见的行预请求：先等 KIND_PREFETCH_DEBOUNCE_MS，滚动离开时协程取消 → 不请求。
                    // 已 known 的行直接返回，不白等 400ms。
                    LaunchedEffect(track.bvid) {
                        if (searchState.knownCollections.containsKey(track.bvid)) return@LaunchedEffect
                        delay(KIND_PREFETCH_DEBOUNCE_MS)
                        ensureVideoKind(track.bvid)
                    }
                    TrackRow(
                        track = track,
                        isCurrent = playback.track?.key == track.key,
                        badge = if (knownCollections[track.bvid] == true) "合集" else null,
                        onClick = {
                            // 一次只解析一条：快速连点不重复发请求、不重复导航/播放。
                            // 注意：不消费角标结果跳过这里 —— 点击语义保持与角标功能之前完全一致。
                            if (resolvingKey == null) {
                                resolvingKey = track.key
                                val snapshot = results
                                scope.launch {
                                    try {
                                        graph.musicRepository.getVideoCollection(track.bvid)
                                            .onSuccess { collection ->
                                                if (collection != null && collection.isCollection) {
                                                    onOpenVideoCollection(collection.bvid)
                                                } else {
                                                    // 单视频：保持旧行为，直接播放该单曲。
                                                    onPlayTrack(snapshot, idx)
                                                }
                                            }
                                            .onFailure {
                                                // 解析失败不阻塞：提示后回退为播放该单曲。
                                                Toast.makeText(
                                                    context,
                                                    "合集解析失败，已按单曲播放",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                                onPlayTrack(snapshot, idx)
                                            }
                                    } finally {
                                        resolvingKey = null
                                    }
                                }
                            }
                        },
                        trailing = if (resolving) {
                            {
                                Box(
                                    Modifier.size(48.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }
}

/** Tiny persisted recent-search list (kept local to the search screen). */
class SearchHistoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("search_history", Context.MODE_PRIVATE)

    fun load(): List<String> = prefs.getString(KEY, "")?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()

    fun add(query: String): List<String> {
        val updated = (listOf(query) + load().filterNot { it == query }).take(12)
        prefs.edit().putString(KEY, updated.joinToString("\n")).apply()
        return updated
    }

    fun clear() = prefs.edit().remove(KEY).apply()

    private companion object {
        const val KEY = "items"
    }
}
