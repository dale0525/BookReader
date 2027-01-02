package io.legado.app.ui.book.read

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

    @Synchronized
    fun requestPending(bookUrl: String, chapterIndex: Int, chapterPosition: Int) {
        if (bookUrl.isBlank() || chapterIndex < 0 || chapterPosition < 0) return
        pending = ReadAloudStartRequest(bookUrl.trim(), chapterIndex, chapterPosition)
    }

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

    /** 退出阅读页时取消属于它的待办，避免切书后旧路由 onDispose 误取消新目标书请求。 */
    @Synchronized
    fun cancelPendingForReader(routeBookUrl: String?) {
        val request = pending ?: return
        val route = routeBookUrl.orEmpty().trim()
        if (route.isEmpty() || request.bookUrl == route) {
            pending = null
        }
    }
}
