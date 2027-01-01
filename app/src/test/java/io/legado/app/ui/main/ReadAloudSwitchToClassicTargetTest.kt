package io.legado.app.ui.main

import androidx.navigation3.runtime.NavKey
import io.legado.app.ui.book.read.ReadAloudControlsRequestBus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 听书播放弹层「经典控制」按钮的目标判定。
 *
 * 规则：栈顶是阅读界面 → 把请求交给它并打开经典朗读控制；否则 → 打开阅读界面。
 * 播放弹层是全局浮层、不在导航栈上，所以判据是「当前顶层」而不是「上一站」。
 */
class ReadAloudSwitchToClassicTargetTest {

    @Test
    fun `hands request to existing reader when reader is on top`() {
        val backStack: List<NavKey> = listOf(
            MainRouteHome,
            MainRouteReadBook(bookUrl = "book://a"),
        )

        assertTrue(isReaderOnTop(backStack))
    }

    @Test
    fun `opens reader when home is on top`() {
        val backStack: List<NavKey> = listOf(MainRouteHome)

        assertFalse(isReaderOnTop(backStack))
    }

    @Test
    fun `opens reader when stack is empty`() {
        val backStack: List<NavKey> = emptyList()

        assertFalse(isReaderOnTop(backStack))
    }

    @Test
    fun `pending classic request waits for target book then consumes once`() {
        ReadAloudControlsRequestBus.requestPending("book://a")
        // 入场先到：旧书或尚未加载(null)都不能误耗待办。
        assertFalse(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = null,
            )
        )
        assertFalse(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = "book://b",
            )
        )
        // 目标书加载完成后命中并只消费一次。
        assertTrue(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = "book://a",
            )
        )
        assertFalse(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = "book://a",
            )
        )
    }

    @Test
    fun `pending classic request is retained for non top reader and consumed when reader becomes top`() {
        ReadAloudControlsRequestBus.requestPending("book://a")
        assertFalse(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = false,
                loadedBookUrl = "book://a",
            )
        )
        assertTrue(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = "book://a",
            )
        )
    }

    @Test
    fun `exiting target reader cancels pending and stale route disposal does not cancel new target`() {
        ReadAloudControlsRequestBus.requestPending("book://a")
        // 切书时旧路由 A 的 onDispose 不应取消新目标 B 的待办。
        ReadAloudControlsRequestBus.cancelPendingForReader("book://old")
        assertTrue(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = "book://a",
            )
        )

        ReadAloudControlsRequestBus.requestPending("book://b")
        ReadAloudControlsRequestBus.cancelPendingForReader("book://b")
        assertFalse(
            ReadAloudControlsRequestBus.consumePendingForReader(
                isTopReader = true,
                loadedBookUrl = "book://b",
            )
        )
    }

    @Test
    fun `opens reader when reader is not the top entry`() {
        val backStack: List<NavKey> = listOf(
            MainRouteHome,
            MainRouteReadBook(bookUrl = "book://a"),
            MainRouteBookInfo(name = null, author = null, bookUrl = "book://a"),
        )

        assertFalse(isReaderOnTop(backStack))
    }
}
