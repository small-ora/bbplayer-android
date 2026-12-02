package com.bbplayer.android.data

import com.bbplayer.android.core.contracts.AppException
import com.bbplayer.android.core.model.AudioQuality
import com.bbplayer.android.core.model.AudioStream
import com.bbplayer.android.core.model.SearchPage
import com.bbplayer.android.core.model.Track
import com.bbplayer.android.core.model.VideoCollection
import com.bbplayer.android.core.model.VideoCollectionKind
import com.bbplayer.android.core.model.VideoKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** 一条可选的音频流（dash.audio / dolby / flac / durl 统一表示）。 */
internal data class AudioCandidate(
    val qualityId: Int,
    val url: String,
    val backupUrls: List<String> = emptyList(),
)

/** 选流规则：请求档位存在则用之，否则取 id 最大（最高）的可用档。 */
internal object AudioStreamSelector {
    fun select(candidates: List<AudioCandidate>, requestedQualityId: Int): AudioCandidate {
        require(candidates.isNotEmpty()) { "candidates must not be empty" }
        return candidates.firstOrNull { it.qualityId == requestedQualityId }
            ?: candidates.maxByOrNull { it.qualityId }
            ?: candidates.first()
    }
}

/**
 * B 站响应 → core 模型的纯函数映射（可单测，不依赖 Android / 网络）。
 * 所有字段读取都兼容 camelCase 与 snake_case 两种命名。
 */
internal object BiliMapper {

    private const val DEFAULT_MIME = "audio/mp4"

    // ---------------------------------------------------------------- 搜索

    fun searchPage(data: JsonObject, page: Int): SearchPage {
        val items = data.arrOrNull("result").toObjectList().mapNotNull(::searchItem)
        val totalPages = data.intOrNull("numPages", "num_pages")?.takeIf { it > 0 } ?: 0
        val hasMore = if (totalPages > 0) page < totalPages else items.size >= 20
        return SearchPage(items = items, page = page, hasMore = hasMore, totalPages = totalPages)
    }

    /** 搜索结果条目；过滤 `type == ketang`（课堂）与 bvid 为空的脏数据。 */
    fun searchItem(raw: JsonElement): Track? {
        val obj = raw as? JsonObject ?: return null
        if (obj.strOrNull("type") == "ketang") return null
        val bvid = obj.strOrNull("bvid")?.trim().orEmpty()
        if (bvid.isBlank()) return null
        return Track(
            bvid = bvid,
            cid = obj.longOrNull("cid") ?: 0L,
            title = HtmlText.clean(obj.strOrNull("title")),
            uploader = HtmlText.clean(obj.strOrNull("author")).ifBlank { "未知UP主" },
            uploaderMid = obj.longOrNull("mid") ?: 0L,
            coverUrl = normalizeImage(obj.strOrNull("pic")),
            durationMs = DurationParser.parseMs(obj.strOrNull("duration")),
            playCount = obj.longOrNull("play") ?: 0L,
            pubDateSec = obj.longOrNull("pubdate") ?: 0L,
        )
    }

    // ---------------------------------------------------------------- 详情

    /** `view` 接口 → 单个 Track（取第一 P）。 */
    fun viewTrack(view: JsonObject): Track {
        val pages = view.arrOrNull("pages").toObjectList()
        val firstPage = pages.firstOrNull()
        val durationSeconds = firstPage?.longOrNull("duration") ?: view.longOrNull("duration")
        return Track(
            bvid = view.strOrNull("bvid")?.trim().orEmpty(),
            cid = firstPage?.longOrNull("cid") ?: view.longOrNull("cid") ?: 0L,
            title = HtmlText.clean(view.strOrNull("title")),
            uploader = HtmlText.clean(view.objOrNull("owner")?.strOrNull("name")).ifBlank { "未知UP主" },
            uploaderMid = view.objOrNull("owner")?.longOrNull("mid") ?: 0L,
            coverUrl = normalizeImage(view.strOrNull("pic")),
            durationMs = DurationParser.secondsToMs(durationSeconds),
            playCount = view.objOrNull("stat")?.longOrNull("view") ?: 0L,
            pubDateSec = view.longOrNull("pubdate") ?: 0L,
        )
    }

    /** `view` 接口的 pages[] → 每 P 一个 Track（多 P 时补 `P2 分P标题` 用于展示）。 */
    fun videoPages(view: JsonObject): List<Track> {
        val pages = view.arrOrNull("pages").toObjectList()
        if (pages.isEmpty()) return emptyList()
        val base = viewTrack(view)
        val multiPage = pages.size > 1
        return pages.mapNotNull { page ->
            val cid = page.longOrNull("cid") ?: return@mapNotNull null
            val pageNo = page.intOrNull("page") ?: 0
            val part = HtmlText.clean(page.strOrNull("part"))
            val pageTitle = buildPageTitle(multiPage, pageNo, part, base.title)
            base.copy(
                cid = cid,
                pageTitle = pageTitle,
                coverUrl = normalizeImage(page.strOrNull("first_frame")).ifBlank { base.coverUrl },
                durationMs = DurationParser.secondsToMs(page.longOrNull("duration") ?: view.longOrNull("duration")),
            )
        }
    }

    private fun buildPageTitle(multiPage: Boolean, pageNo: Int, part: String, videoTitle: String): String {
        if (!multiPage) return ""
        if (part.isBlank() || part == videoTitle) return if (pageNo > 0) "P$pageNo" else ""
        return if (pageNo > 0) "P$pageNo $part" else part
    }

    // ------------------------------------------------------------ 视频合集

    /**
     * 轻量「视频类型」判定（纯函数，不发请求）：只读 `view` 内字段，供搜索结果角标等
     * 只需要类型、不需要曲目列表的场景使用。
     *
     * 判定顺序与 [videoCollection] **完全一致**（SPEC：两者都有时优先 season）：
     * 1. 存在 `ugc_season` 且（view 内有效 episodes 去空去重 > 1 或 `ep_count` 声明 > 1）→ [VideoKind.SEASON]。
     *    view 内的 episodes 可能被接口截断到 0/1 条，此时仍是 SEASON（由仓储兜底补全）；
     * 2. 否则有效 `pages[]` > 1 → [VideoKind.MULTI_PAGE]；
     * 3. 否则 [VideoKind.SINGLE]。
     *
     * pages 的计数复用 [videoPages] 的过滤规则（缺 `cid` 的脏分 P 不计入），
     * 从而保证 `videoKind(view) != SINGLE` 与 `videoCollection(view) != null` 恒等价
     * （角标判定与点击解析不会互相矛盾）。
     */
    fun videoKind(view: JsonObject): VideoKind {
        val season = view.objOrNull("ugc_season")
        // 截断到 0/1 集也要能识别：只要 ep_count 声明是多集合集，就判为 SEASON。
        if (season != null && (seasonTracks(season).size > 1 || seasonEpisodeCount(view) > 1)) {
            return VideoKind.SEASON
        }
        return if (videoPages(view).size > 1) VideoKind.MULTI_PAGE else VideoKind.SINGLE
    }

    /**
     * `view` 接口 → 可当作歌单播放的「合集」；普通单视频返回 null。
     *
     * 分支完全由 [videoKind] 决定（season 优先于多 P，保证与角标判定一致）：
     * - [VideoKind.SEASON]：`tracks` 为展平后的 episodes；view 内 episodes 可能被接口截断到
     *   0/1 条，此时仍返回 SEASON（`tracks` 可能不足 2 条），由仓储走 `seasons_archives_list`
     *   兜底分页补全；mapper 仅做解析，[VideoCollection.partial] 保持默认 false；
     * - [VideoKind.MULTI_PAGE]：每 P 一个 Track；
     * - [VideoKind.SINGLE]：null（由调用方按原有逻辑播放）。
     */
    fun videoCollection(view: JsonObject): VideoCollection? = when (videoKind(view)) {
        VideoKind.SINGLE -> null
        VideoKind.MULTI_PAGE -> multiPageCollection(view)
        VideoKind.SEASON -> seasonCollection(view)
    }

    /** season → SEASON 合集（[videoKind] 已保证 `ugc_season` 存在且判定为多集）。 */
    private fun seasonCollection(view: JsonObject): VideoCollection? {
        val season = view.objOrNull("ugc_season") ?: return null
        val tracks = seasonTracks(season)
        val ownerName = HtmlText.clean(view.objOrNull("owner")?.strOrNull("name"))
            .ifBlank { tracks.firstOrNull()?.uploader.orEmpty() }
        return VideoCollection(
            bvid = view.strOrNull("bvid")?.trim().orEmpty(),
            title = HtmlText.clean(season.strOrNull("title"))
                .ifBlank { HtmlText.clean(view.strOrNull("title")) },
            uploader = ownerName,
            coverUrl = normalizeImage(season.strOrNull("cover"))
                .ifBlank { normalizeImage(view.strOrNull("pic")) },
            kind = VideoCollectionKind.SEASON,
            tracks = tracks,
        )
    }

    /** 多 P view → MULTI_PAGE 合集（[videoKind] 已保证有效 pages > 1）。 */
    private fun multiPageCollection(view: JsonObject): VideoCollection {
        val pages = videoPages(view)
        val base = viewTrack(view)
        return VideoCollection(
            bvid = base.bvid,
            title = base.title,
            uploader = base.uploader,
            coverUrl = base.coverUrl,
            kind = VideoCollectionKind.MULTI_PAGE,
            tracks = pages,
        )
    }

    /**
     * season 的真实集数，供仓储判断是否需要走 `seasons_archives_list` 兜底分页：
     * - `ugc_season.ep_count` > 0 时优先使用（接口声明的真实集数）；
     * - 缺失/非正时回退为 sections[].episodes[] 中**非空且按 bvid 去重**的有效条目数
     *   （与 [seasonTracks] 的过滤规则一致，避免 raw 含重复/空 bvid 时 target 永远不可达）。
     */
    fun seasonEpisodeCount(view: JsonObject): Int {
        val season = view.objOrNull("ugc_season") ?: return 0
        val declared = season.intOrNull("ep_count", "epCount")
        if (declared != null && declared > 0) return declared
        return season.arrOrNull("sections").toObjectList()
            .asSequence()
            .flatMap { it.arrOrNull("episodes").toObjectList().asSequence() }
            .mapNotNull { episode -> episode.strOrNull("bvid")?.trim()?.takeIf { it.isNotBlank() } }
            .distinct()
            .count()
    }

    /** 各 section 的 episodes[] 展平 → Track；丢弃 bvid 为空 / 重复的条目。 */
    private fun seasonTracks(season: JsonObject): List<Track> {
        val seen = HashSet<String>()
        return season.arrOrNull("sections").toObjectList()
            .flatMap { it.arrOrNull("episodes").toObjectList() }
            .mapNotNull(::seasonEpisodeTrack)
            .filter { seen.add(it.bvid) }
    }

    /** season 单个 episode → Track（episode 自身字段 + `arc{}` 详情）。 */
    private fun seasonEpisodeTrack(episode: JsonObject): Track? {
        val bvid = episode.strOrNull("bvid")?.trim().orEmpty()
        if (bvid.isBlank()) return null
        val arc = episode.objOrNull("arc")
        val author = arc?.objOrNull("author")
        return Track(
            bvid = bvid,
            cid = episode.longOrNull("cid") ?: arc?.longOrNull("cid") ?: 0L,
            title = HtmlText.clean(episode.strOrNull("title"))
                .ifBlank { HtmlText.clean(arc?.strOrNull("title")) },
            uploader = HtmlText.clean(author?.strOrNull("name")),
            uploaderMid = author?.longOrNull("mid") ?: 0L,
            coverUrl = normalizeImage(arc?.strOrNull("pic")),
            durationMs = DurationParser.secondsToMs(arc?.longOrNull("duration")),
            playCount = arc?.objOrNull("stat")?.longOrNull("view") ?: 0L,
            pubDateSec = arc?.longOrNull("pubdate") ?: 0L,
        )
    }

    // ------------------------------------------------------- 排行 / 相关列表

    /** `ranking/v2` 的 list[] 与 `archive/related` 的 data[] 结构一致。 */
    fun videoList(items: JsonArray?): List<Track> = items.toObjectList().mapNotNull { obj ->
        val bvid = obj.strOrNull("bvid")?.trim().orEmpty()
        if (bvid.isBlank()) return@mapNotNull null
        Track(
            bvid = bvid,
            cid = obj.longOrNull("cid") ?: 0L,
            title = HtmlText.clean(obj.strOrNull("title")),
            uploader = HtmlText.clean(obj.objOrNull("owner")?.strOrNull("name")).ifBlank { "未知UP主" },
            uploaderMid = obj.objOrNull("owner")?.longOrNull("mid") ?: 0L,
            coverUrl = normalizeImage(obj.strOrNull("pic")),
            durationMs = DurationParser.secondsToMs(obj.longOrNull("duration")),
            playCount = obj.objOrNull("stat")?.longOrNull("view") ?: 0L,
            pubDateSec = obj.longOrNull("pubdate") ?: 0L,
        )
    }

    // ---------------------------------------------------------------- 音频流

    /**
     * `playurl` 接口 → AudioStream。
     *
     * - [preferHighQuality] = true（已登录且用户开启高音质）：`dash.flac.audio` →
     *   `dash.dolby.audio` → 常规 AAC 最高档 → durl（老视频）；
     * - false（未登录 / 未开启）：保持 v4 行为，只在 `dash.audio` 里取请求档位或最高 AAC；
     *   不会因为服务端返回了 flac/dolby 就擅自升级档位。
     *
     * 返回的 `qualityId` 始终是**实际选中的档位**（30251/30250/30280…）。
     */
    fun audioStream(
        data: JsonObject,
        requestedQualityId: Int,
        preferHighQuality: Boolean = false,
    ): AudioStream {
        val dash = data.objOrNull("dash")
        val loudness = data.objOrNull("volume")?.doubleOrNull("measured_i", "measuredI")
        val aac = dash?.arrOrNull("audio").toObjectList().mapNotNull { audioCandidate(it) }
        // 关闭高音质：按请求档位，不存在时取最高 AAC（与 v4 行为一致）。
        val aacChosen = aac.takeIf { it.isNotEmpty() }
            ?.let { AudioStreamSelector.select(it, requestedQualityId) }
        // 开启高音质：无损优先；无损不可用时也必须回退到「最高 AAC」而不是用户请求的低档。
        val highestAac = aac.maxByOrNull { it.qualityId }
        val chosen = if (preferHighQuality) {
            flacCandidates(dash).firstOrNull()
                ?: dolbyCandidates(dash).firstOrNull()
                ?: highestAac
        } else {
            // 保持 v4 行为：仅当服务端没有任何普通 AAC 时才回退 dolby/flac（老视频兼容）。
            aacChosen
                ?: dolbyCandidates(dash).firstOrNull()
                ?: flacCandidates(dash).firstOrNull()
        }

        if (chosen != null) {
            return AudioStream(
                url = chosen.url,
                backupUrls = chosen.backupUrls,
                qualityId = chosen.qualityId,
                mimeType = DEFAULT_MIME,
                measuredLoudnessDb = loudness,
            )
        }
        // 老视频没有 dash，只有整段 flv/mp4 的 durl。
        val durl = data.arrOrNull("durl").toObjectList().firstOrNull()
            ?: throw AppException("未找到可用音频流，视频可能已被删除或限制播放", retryable = false)
        val url = durl.strOrNull("url", "baseUrl", "base_url")?.takeIf { it.isNotBlank() }
            ?: throw AppException("未找到可用音频流，视频可能已被删除或限制播放", retryable = false)
        return AudioStream(
            url = url,
            backupUrls = durl.stringList("backup_url", "backupUrl"),
            qualityId = requestedQualityId,
            mimeType = DEFAULT_MIME,
            measuredLoudnessDb = loudness,
        )
    }

    /** `dash.flac.audio`（对象或数组）→ 无损候选；缺 id 时按 30251 标注。 */
    private fun flacCandidates(dash: JsonObject?): List<AudioCandidate> =
        candidatesOf(dash?.objOrNull("flac")?.get("audio"), AudioQuality.HI_RES.id)

    /** `dash.dolby.audio`（对象或数组）→ 杜比候选；缺 id 时按 30250 标注。 */
    private fun dolbyCandidates(dash: JsonObject?): List<AudioCandidate> =
        candidatesOf(dash?.objOrNull("dolby")?.get("audio"), AudioQuality.DOLBY.id)

    private fun candidatesOf(element: JsonElement?, fallbackQualityId: Int): List<AudioCandidate> =
        when (element) {
            is JsonObject -> listOfNotNull(audioCandidate(element, fallbackQualityId))
            is JsonArray -> element.toObjectList().mapNotNull { audioCandidate(it, fallbackQualityId) }
            else -> emptyList()
        }

    private fun audioCandidate(obj: JsonObject, fallbackQualityId: Int? = null): AudioCandidate? {
        val url = obj.strOrNull("baseUrl", "base_url", "url")?.takeIf { it.isNotBlank() } ?: return null
        return AudioCandidate(
            qualityId = obj.intOrNull("id")?.takeIf { it > 0 } ?: fallbackQualityId ?: 0,
            url = url,
            backupUrls = obj.stringList("backupUrl", "backup_url"),
        )
    }

    // ---------------------------------------------------------------- 工具

    /** 封面地址补全协议：`//i0.hdslb.com/...` → `https://...`，http 升级为 https。 */
    fun normalizeImage(raw: String?): String {
        val text = raw?.trim().orEmpty()
        return when {
            text.isEmpty() -> ""
            text.startsWith("//") -> "https:$text"
            text.startsWith("http://") -> "https://${text.removePrefix("http://")}"
            else -> text
        }
    }
}
