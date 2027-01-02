package io.legado.app.ui.book.read

/**
 * 阅读页处理「从此处朗读」待办所需的宿主能力。
 * 抽成窄接口让冷开延迟消费、同章跨页同步与跨章跳转可被纯单测覆盖。
 */
internal interface ReadAloudStartTarget {
    fun isReaderContentReady(): Boolean

    fun clearSheets()

    fun isCurrentChapter(chapterIndex: Int): Boolean

    fun openChapter(chapterIndex: Int, chapterPosition: Int, onReady: () -> Unit)

    fun syncChapterPosition(chapterIndex: Int, chapterPosition: Int)

    fun startReadAloud(chapterPosition: Int)
}

/**
 * 消费台词预览页「从此处朗读」待办。
 *
 * - 阅读页尚未就绪（冷开章节异步加载中）时不消费 Bus，等 contentLoadFinish 再次调用；
 * - 消费后先清掉单章设置弹层，再按同章/跨章定位到目标句并起播。
 */
internal fun dispatchPendingReadAloudStart(
    isTopReader: Boolean,
    loadedBookUrl: String?,
    target: ReadAloudStartTarget,
): Boolean {
    if (!target.isReaderContentReady()) return false
    val request = ReadAloudStartRequestBus.consumePendingForReader(
        isTopReader = isTopReader,
        loadedBookUrl = loadedBookUrl,
    ) ?: return false
    target.clearSheets()
    if (!target.isCurrentChapter(request.chapterIndex)) {
        target.openChapter(request.chapterIndex, request.chapterPosition) {
            target.syncChapterPosition(request.chapterIndex, request.chapterPosition)
            target.startReadAloud(request.chapterPosition)
        }
    } else {
        target.syncChapterPosition(request.chapterIndex, request.chapterPosition)
        target.startReadAloud(request.chapterPosition)
    }
    return true
}
