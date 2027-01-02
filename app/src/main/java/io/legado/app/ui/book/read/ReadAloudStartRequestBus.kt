package io.legado.app.ui.book.read

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** 台词预览页「从此处朗读」回跳阅读页的一次性请求。 */
data class ReadAloudStartRequest(
    val bookUrl: String,
    val chapterIndex: Int,
    val chapterPosition: Int,
)

/**
 * 预览页可能是独立导航目的地，盖在阅读页之上时阅读页子树已销毁，
 * 只剩 [ReadBookViewModel] 随 back stack 存活；通过本通道把起播请求带回阅读页。
 */
object ReadAloudStartRequestBus {

    private var pending: ReadAloudStartRequest? = null
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** 通知播放器宿主：用户已触发「从此处朗读」，应收起播放器并放弃返回恢复。 */
    val events: SharedFlow<Unit> = _events

    @Synchronized
    fun requestPending(bookUrl: String, chapterIndex: Int, chapterPosition: Int) {
        if (bookUrl.isBlank() || chapterIndex < 0 || chapterPosition < 0) return
        pending = ReadAloudStartRequest(bookUrl.trim(), chapterIndex, chapterPosition)
        _events.tryEmit(Unit)
    }

    @Synchronized
    fun hasPending(): Boolean = pending != null

    /**
     * 仅当目标阅读页在栈顶且已加载书籍匹配时原子消费；否则保留待办等待加载完成。
     */
    @Synchronized
    fun consumePendingForReader(
        isTopReader: Boolean,
        loadedBookUrl: String?,
    ): ReadAloudStartRequest? {
        if (!isTopReader) return null
        val request = pending ?: return null
        val loaded = loadedBookUrl.orEmpty().trim()
        if (loaded.isEmpty() || request.bookUrl != loaded) return null
        pending = null
        return request
    }

    /**
     * 退出阅读页时取消属于它的待办，避免切书后旧路由 onDispose 误取消新目标书请求；
     * 与 [ReadAloudControlsRequestBus] 一致，路由为空（未指定 bookUrl）时不清空待办。
     */
    @Synchronized
    fun cancelPendingForReader(routeBookUrl: String?) {
        val request = pending ?: return
        val route = routeBookUrl.orEmpty().trim()
        if (route.isNotEmpty() && request.bookUrl == route) {
            pending = null
        }
    }

    @Synchronized
    internal fun clearPending() {
        pending = null
    }
}
