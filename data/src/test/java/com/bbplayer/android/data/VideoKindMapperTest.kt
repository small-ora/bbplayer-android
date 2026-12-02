package com.bbplayer.android.data

import com.bbplayer.android.core.contracts.AppException
import com.bbplayer.android.core.model.VideoKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 轻量「视频类型」判定（[BiliMapper.videoKind]）与仓储 `getVideoKind` 的纯 JVM 单测。
 *
 * 覆盖：
 * - 三态映射（SINGLE / MULTI_PAGE / SEASON）、season 优先于多 P；
 * - season 截断场景：`ep_count > 1` 但 view 内只有 1 集仍判 SEASON（不做兜底分页）；
 * - 脏数据：空 pages、缺 cid 的分 P、season 内空/重复 bvid；
 * - [BiliMapper.videoKind] 与 [BiliMapper.videoCollection] 判定恒等价（角标与点击解析不矛盾）；
 * - 仓储正常 / 失败 / 空 bvid 不发请求。
 *
 * 不联网：仓储通过 [BiliMusicApi] 假实现注入。
 */
class VideoKindMapperTest {

    // ------------------------------------------------------------ fixtures

    private val multiPageView = json(
        """
        {
          "bvid": "BV1multip",
          "title": "多 P 歌单",
          "owner": {"mid": 1, "name": "UP"},
          "pages": [
            {"cid": 111, "page": 1, "part": "第一首", "duration": 60},
            {"cid": 222, "page": 2, "part": "第二首", "duration": 70}
          ]
        }
        """.trimIndent(),
    )

    private val singlePageView = json(
        """
        {
          "bvid": "BV1single",
          "title": "单曲",
          "owner": {"mid": 1, "name": "UP"},
          "pages": [{"cid": 9, "page": 1, "part": "单曲", "duration": 180}]
        }
        """.trimIndent(),
    )

    /** 脏数据：raw 有两个 pages，但第二条缺 cid，映射后有效分 P 只有 1 条。 */
    private val dirtyPagesView = json(
        """
        {
          "bvid": "BV1dirty",
          "title": "脏 pages",
          "pages": [
            {"cid": 1, "page": 1, "part": "有效"},
            {"page": 2, "part": "缺 cid"}
          ]
        }
        """.trimIndent(),
    )

    /** season 合集：两个 section、含空 bvid 与重复 bvid；同时带多 P pages 用于验证 season 优先。 */
    private val seasonView = json(
        """
        {
          "bvid": "BV1season",
          "title": "第一集",
          "pic": "//i0.hdslb.com/ep.jpg",
          "owner": {"mid": 946974, "name": "影视飓风"},
          "ugc_season": {
            "id": 2046621,
            "title": "样片日记",
            "cover": "//i0.hdslb.com/season.jpg",
            "ep_count": 3,
            "sections": [
              {
                "episodes": [
                  {"bvid": "BV1e1", "cid": 11, "title": "第一集"},
                  {"bvid": "", "cid": 99, "title": "空 bvid 脏数据"},
                  {"bvid": "BV1e1", "cid": 12, "title": "重复集"}
                ]
              },
              {
                "episodes": [
                  {"bvid": "BV1e2", "cid": 21, "title": "第二集"}
                ]
              }
            ]
          },
          "pages": [
            {"cid": 1, "page": 1, "part": "P1"},
            {"cid": 2, "page": 2, "part": "P2"}
          ]
        }
        """.trimIndent(),
    )

    /** season 被接口截断：view 内只有 1 集，但 `ep_count` 声明 5 集。 */
    private val truncatedSeasonView = json(
        """
        {
          "bvid": "BV1truncated",
          "title": "第一集",
          "owner": {"mid": 946974, "name": "影视飓风"},
          "ugc_season": {
            "id": 2046621,
            "title": "样片日记",
            "ep_count": 5,
            "sections": [
              {"episodes": [{"bvid": "BV1t1", "cid": 21, "title": "第一集"}]}
            ]
          }
        }
        """.trimIndent(),
    )

    /** `ep_count` 用 camelCase 写法声明 2 集，view 内只有 1 集。 */
    private val camelCaseCountSeasonView = json(
        """
        {
          "bvid": "BV1camel",
          "ugc_season": {
            "epCount": 2,
            "sections": [{"episodes": [{"bvid": "BV1c1", "cid": 1, "title": "唯一集"}]}]
          }
        }
        """.trimIndent(),
    )

    /** season 只有 1 集且没有集数声明 → 不算合集，回退按 pages 判定（此处多 P）。 */
    private val singleEpisodeSeasonWithMultiPageView = json(
        """
        {
          "bvid": "BV1s1p",
          "ugc_season": {
            "sections": [{"episodes": [{"bvid": "BV1only", "cid": 1, "title": "唯一集"}]}]
          },
          "pages": [
            {"cid": 1, "page": 1, "part": "P1"},
            {"cid": 2, "page": 2, "part": "P2"}
          ]
        }
        """.trimIndent(),
    )

    /** season 只有 1 集、无集数声明、也没有 pages → 单集。 */
    private val singleEpisodeSeasonView = json(
        """
        {
          "bvid": "BV1s1s",
          "ugc_season": {
            "sections": [{"episodes": [{"bvid": "BV1only", "cid": 1, "title": "唯一集"}]}]
          }
        }
        """.trimIndent(),
    )

    /** season 内有效去重集数只有 1（空 bvid / 重复 bvid 均不计）。 */
    private val dedupedSingleSeasonView = json(
        """
        {
          "bvid": "BV1dup",
          "ugc_season": {
            "sections": [
              {"episodes": [{"bvid": "BV1a"}, {"bvid": ""}, {"bvid": "BV1a"}]}
            ]
          }
        }
        """.trimIndent(),
    )

    // ------------------------------------------------------- 三态映射

    @Test
    fun `多 P 视频判定为 MULTI_PAGE`() {
        assertEquals(VideoKind.MULTI_PAGE, BiliMapper.videoKind(multiPageView))
    }

    @Test
    fun `单 P 视频判定为 SINGLE`() {
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(singlePageView))
    }

    @Test
    fun `season 合集判定为 SEASON 且优先于多 P`() {
        assertEquals(VideoKind.SEASON, BiliMapper.videoKind(seasonView))
    }

    @Test
    fun `season 声明集数大于 1 但 view 内仅 1 集仍判定为 SEASON`() {
        assertEquals(VideoKind.SEASON, BiliMapper.videoKind(truncatedSeasonView))
    }

    @Test
    fun `ep_count 的 camelCase 写法同样生效`() {
        assertEquals(VideoKind.SEASON, BiliMapper.videoKind(camelCaseCountSeasonView))
    }

    @Test
    fun `season 仅 1 集且无集数声明时回退按 pages 判定`() {
        assertEquals(VideoKind.MULTI_PAGE, BiliMapper.videoKind(singleEpisodeSeasonWithMultiPageView))
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(singleEpisodeSeasonView))
    }

    // ------------------------------------------------------------ 脏数据

    @Test
    fun `空 pages 与完全缺字段的脏数据判定为 SINGLE`() {
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(json("""{"bvid":"BV1empty","pages":[]}""")))
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(json("""{"bvid":"BV1x","title":"x"}""")))
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(json("""{}""")))
    }

    @Test
    fun `缺 cid 的脏分 P 不计入多 P 判定`() {
        // raw pages.size == 2，但有效 page 只有 1 条 → 与 videoCollection 一致按单集处理。
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(dirtyPagesView))
        assertNull(BiliMapper.videoCollection(dirtyPagesView))
    }

    @Test
    fun `season 内空 bvid 与重复 bvid 不计入集数`() {
        // 有效去重集数 = {BV1a} = 1，且无 ep_count → 不算合集。
        assertEquals(VideoKind.SINGLE, BiliMapper.videoKind(dedupedSingleSeasonView))
        assertNull(BiliMapper.videoCollection(dedupedSingleSeasonView))
    }

    // ------------------------------------------- videoKind / videoCollection 等价

    @Test
    fun `videoKind 与 videoCollection 判定恒等价`() {
        val fixtures = listOf(
            "multiPage" to multiPageView,
            "singlePage" to singlePageView,
            "dirtyPages" to dirtyPagesView,
            "emptyPages" to json("""{"bvid":"BV1empty","pages":[]}"""),
            "season" to seasonView,
            "truncatedSeason" to truncatedSeasonView,
            "camelCaseCountSeason" to camelCaseCountSeasonView,
            "singleEpisodeSeasonWithMultiPage" to singleEpisodeSeasonWithMultiPageView,
            "singleEpisodeSeason" to singleEpisodeSeasonView,
            "dedupedSingleSeason" to dedupedSingleSeasonView,
        )
        fixtures.forEach { (name, view) ->
            val kind = BiliMapper.videoKind(view)
            val collection = BiliMapper.videoCollection(view)
            assertEquals(
                "$name: kind=$kind 与 videoCollection=$collection 不一致",
                kind != VideoKind.SINGLE,
                collection != null,
            )
        }
    }

    // ---------------------------------------------------------- 仓储实现

    @Test
    fun `仓储对多 P 视频返回 MULTI_PAGE 且只请求一次 view`() = runBlocking {
        val api = FakeContentApi(
            onGet = { path, params ->
                assertEquals("/x/web-interface/view", path)
                assertEquals("BV1multip", params["bvid"])
                multiPageView
            },
        )
        val result = repo(api).getVideoKind("  BV1multip  ").getOrThrow()
        assertEquals(VideoKind.MULTI_PAGE, result)
        assertEquals(1, api.gets.size)
    }

    @Test
    fun `仓储对单 P 视频返回 SINGLE 而不是 null`() = runBlocking {
        val api = FakeContentApi(onGet = { _, _ -> singlePageView })
        assertEquals(VideoKind.SINGLE, repo(api).getVideoKind("BV1single").getOrThrow())
        assertEquals(1, api.gets.size)
    }

    @Test
    fun `仓储对 season 截断场景返回 SEASON 且不做兜底分页`() = runBlocking {
        val api = FakeContentApi(
            onGet = { path, _ ->
                if (path == "/x/web-interface/view") {
                    truncatedSeasonView
                } else {
                    error("getVideoKind 不应触发兜底分页：$path")
                }
            },
        )
        assertEquals(VideoKind.SEASON, repo(api).getVideoKind("BV1truncated").getOrThrow())
        // 只有 view 一次请求，没有 seasons_archives_list。
        assertEquals(listOf("/x/web-interface/view"), api.gets.map { it.path })
    }

    @Test
    fun `仓储对空 view 脏数据返回 SINGLE 而非失败`() = runBlocking {
        val api = FakeContentApi(onGet = { _, _ -> JsonObject(emptyMap()) })
        assertEquals(VideoKind.SINGLE, repo(api).getVideoKind("BV1dirty").getOrThrow())
        assertEquals(1, api.gets.size)
    }

    @Test
    fun `view 请求失败时 getVideoKind 传播为 Result failure`() = runBlocking {
        val api = FakeContentApi(
            onGet = { _, _ -> throw AppException("B站接口错误（code=-404）", retryable = false) },
        )
        val error = failure(repo(api).getVideoKind("BV1missing"))
        assertEquals("B站接口错误（code=-404）", error.userMessage)
        assertEquals(1, api.gets.size)
    }

    @Test
    fun `空 bvid 时 getVideoKind 直接失败且不发请求`() = runBlocking {
        val api = FakeContentApi()
        val error = failure(repo(api).getVideoKind("   "))
        assertEquals("视频ID不能为空", error.userMessage)
        assertTrue(api.gets.isEmpty())
    }

    // ------------------------------------------------ 进程内记忆（登录态压量）

    @Test
    fun `getVideoKind 对同一 bvid 进程内记忆只请求一次 view`() = runBlocking {
        val api = FakeContentApi(onGet = { _, _ -> multiPageView })
        val repository = repo(api)
        val first = repository.getVideoKind("BV1multip").getOrThrow()
        val second = repository.getVideoKind("BV1multip").getOrThrow()
        assertEquals(VideoKind.MULTI_PAGE, first)
        assertEquals(first, second)
        assertEquals(1, api.gets.size)
    }

    @Test
    fun `进程内记忆的 key 使用 trim 后的 bvid`() = runBlocking {
        val api = FakeContentApi(
            onGet = { _, params ->
                assertEquals("BV1trim", params["bvid"])
                multiPageView
            },
        )
        val repository = repo(api)
        assertEquals(VideoKind.MULTI_PAGE, repository.getVideoKind("  BV1trim  ").getOrThrow())
        assertEquals(VideoKind.MULTI_PAGE, repository.getVideoKind("BV1trim").getOrThrow())
        assertEquals(1, api.gets.size)
    }

    @Test
    fun `getVideoKind 失败不写入进程内记忆且可重试`() = runBlocking {
        var calls = 0
        val api = FakeContentApi(
            onGet = { _, _ ->
                calls++
                if (calls == 1) throw AppException("B站接口错误（code=-404）", retryable = false)
                singlePageView
            },
        )
        val repository = repo(api)
        val error = failure(repository.getVideoKind("BV1retry"))
        assertEquals("B站接口错误（code=-404）", error.userMessage)
        // 失败不缓存：同一 bvid 第二次仍会真实请求并成功（网络恢复后可重试补角标）。
        assertEquals(VideoKind.SINGLE, repository.getVideoKind("BV1retry").getOrThrow())
        assertEquals(2, api.gets.size)
    }

    @Test
    fun `getVideoKind 对不同 bvid 各自请求一次并分别记忆`() = runBlocking {
        val api = FakeContentApi(
            onGet = { _, params ->
                when (params["bvid"]) {
                    "BV1multip" -> multiPageView
                    "BV1single" -> singlePageView
                    else -> error("unexpected bvid ${params["bvid"]}")
                }
            },
        )
        val repository = repo(api)
        assertEquals(VideoKind.MULTI_PAGE, repository.getVideoKind("BV1multip").getOrThrow())
        assertEquals(VideoKind.SINGLE, repository.getVideoKind("BV1single").getOrThrow())
        // 再次查询：都命中记忆，不再发请求。
        assertEquals(VideoKind.MULTI_PAGE, repository.getVideoKind("BV1multip").getOrThrow())
        assertEquals(VideoKind.SINGLE, repository.getVideoKind("BV1single").getOrThrow())
        assertEquals(2, api.gets.size)
    }

    // ------------------------------------------------------------ 工具

    private fun repo(api: FakeContentApi): BiliMusicRepository = BiliMusicRepository(VideoKindFakeApi(api))

    private fun failure(result: Result<*>): AppException =
        result.exceptionOrNull() as? AppException
            ?: throw AssertionError("expected AppException but got $result")

    /** [BiliMusicApi] 测试实现：GET 委托给 [FakeContentApi]，其余方法固定值。 */
    private class VideoKindFakeApi(
        private val content: FakeContentApi = FakeContentApi(),
    ) : BiliMusicApi {
        override suspend fun getObject(path: String, params: Map<String, String>): JsonObject =
            content.getObject(path, params)

        override suspend fun getArray(path: String, params: Map<String, String>): JsonArray =
            JsonArray(emptyList())

        override suspend fun ensureBuvid(): String? = null

        override fun isLoggedIn(): Boolean = false

        override suspend fun resolveShortLink(url: String): ShortLinkResolution? = null
    }
}
