package com.bbplayer.android.core.model

import kotlinx.serialization.Serializable

/**
 * 一个 B 站视频在「单集 / 合集」维度上的类别（搜索结果角标等轻量标注用）。
 *
 * 判定与 [VideoCollection] 一致：season 合集优先，其次多 P 视频，其余为单集。
 * 与 [VideoCollection] 不同，本类型不携带曲目列表，只需要一次 `/x/web-interface/view` 即可判定。
 */
@Serializable
enum class VideoKind {
    /** 普通单视频：1 P，且不属于多集合集（season）。 */
    SINGLE,

    /** 多 P 视频：同一 BV 下多个分 P（`view.pages[] > 1`）。 */
    MULTI_PAGE,

    /** B 站「合集」/ season（`view.ugc_season`，每集是独立 BV）。 */
    SEASON,
}
