package com.bbplayer.android.ui.screens.search

import androidx.compose.runtime.saveable.SaverScope
import com.bbplayer.android.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** [SearchUiStateSaver]：JSON 往返一致 + 损坏数据安全回退。 */
class SearchUiStateSaverTest {

    private val scope = object : SaverScope {
        override fun canBeSaved(value: Any): Boolean = true
    }

    private fun track(bvid: String, cid: Long) = Track(
        bvid = bvid,
        cid = cid,
        title = "标题 $bvid",
        uploader = "UP 主",
        uploaderMid = 12345L,
        coverUrl = "https://example.invalid/cover.jpg",
        durationMs = 213_000L,
        playCount = 42_000L,
        pageTitle = "P1",
        pubDateSec = 1_700_000_000L,
        qualityId = 30280,
    )

    private fun save(state: SearchUiState): String? =
        with(SearchUiStateSaver) { scope.save(state) }

    @Test
    fun roundTripPreservesSessionFields() {
        val state = SearchUiState(
            query = "小酒馆经典民谣",
            submittedQuery = "小酒馆",
            results = listOf(track("BV1o6k4YUEeX", 1L), track("BV1xx411c7mD", 2L)),
            requestId = 7,
            completedRequestId = 7,
            knownCollections = mapOf("BV1o6k4YUEeX" to true, "BV1xx411c7mD" to false),
        )

        val restored = save(state)?.let { SearchUiStateSaver.restore(it) }

        assertNotNull(restored)
        assertEquals(state, restored)
        assertEquals(2, restored!!.results.size)
        assertEquals("BV1o6k4YUEeX", restored.results[0].bvid)
        assertEquals(213_000L, restored.results[0].durationMs)
        assertEquals(7, restored.completedRequestId)
        assertEquals(mapOf("BV1o6k4YUEeX" to true, "BV1xx411c7mD" to false), restored.knownCollections)
    }

    @Test
    fun roundTripPreservesEmptyState() {
        val state = SearchUiState()

        val restored = save(state)?.let { SearchUiStateSaver.restore(it) }

        assertEquals(state, restored)
    }

    @Test
    fun corruptedJsonRestoresToNull() {
        assertNull(SearchUiStateSaver.restore("this is not json"))
        assertNull(SearchUiStateSaver.restore("{"))
    }

    @Test
    fun wrongShapeJsonRestoresToNull() {
        // 合法 JSON，但不是 SearchUiState 的结构（query 应为字符串）。
        assertNull(SearchUiStateSaver.restore("""{"query":123}"""))
        assertNull(SearchUiStateSaver.restore("""[1,2,3]"""))
    }
}
