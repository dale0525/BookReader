package io.legado.app.ui.book.read

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * 「切到经典朗读控制」的一次性请求通道。
 *
 * 听书播放界面是独立的 Navigation 3 目的地，盖在阅读界面之上时阅读器整棵子树已被销毁，
 * 只剩 [ReadBookViewModel] 随 back stack 存活。播放界面既拿不到它，也不该直接依赖它，
 * 因此在它之上发一次性请求、由存活的 [ReadBookViewModel] 消费，回到阅读界面时即可落在
 * 经典朗读控制页。
 *
 * 不设 replay：请求只在「阅读界面已经在栈上」时才有意义；没有阅读界面时调用方改为直接打开
 * 阅读界面，不依赖本通道。
 */
object ReadAloudControlsRequestBus {

    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val events: SharedFlow<Unit> = _events

    private var pendingBookUrl: String? = null

    fun request() {
        _events.tryEmit(Unit)
    }

    /**
     * 需要新开阅读界面时先登记待处理请求；目标阅读页入场稳定后消费并打开经典朗读控制。
     * 空字符串表示不限定 bookUrl（路由使用「最后读过的书」）。
     */
    @Synchronized
    fun requestPending(bookUrl: String?) {
        pendingBookUrl = bookUrl.orEmpty().trim()
    }

    /**
     * 仅当「入场完成」或「目标书加载完成」事件同时满足以下条件时才原子消费：
     * 当前顶层路由是目标阅读页，且已加载书籍 URL 与待办 URL 匹配（空待办为通配）。
     */
    @Synchronized
    fun consumePendingForReader(
        isTopReader: Boolean,
        loadedBookUrl: String?,
    ): Boolean {
        if (!isTopReader) return false
        val pending = pendingBookUrl ?: return false
        val loaded = loadedBookUrl.orEmpty().trim()
        if (pending.isNotEmpty() && pending != loaded) return false
        pendingBookUrl = null
        return true
    }

    /**
     * 退出阅读页时取消待办。只取消属于该退出路由的待办，避免切书时旧路由 onDispose
     * 误取消新目标书已经登记的待办。
     */
    @Synchronized
    fun cancelPendingForReader(routeBookUrl: String?) {
        val pending = pendingBookUrl ?: return
        val route = routeBookUrl.orEmpty().trim()
        if (pending.isEmpty() || (route.isNotEmpty() && route == pending)) {
            pendingBookUrl = null
        }
    }
}
