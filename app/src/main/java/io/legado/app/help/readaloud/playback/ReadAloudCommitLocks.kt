package io.legado.app.help.readaloud.playback

/**
 * 按 `bookUrl` 串行化朗读相关的提交事务（自动建档、自动选角入库）。
 *
 * 只在纯 DB 提交阶段持有，绝不跨网络 HTTP / AI 调用，避免长耗时请求把同书其它章节卡住。
 */
internal object ReadAloudCommitLocks {
    private val registry = KeyedMutexRegistry()

    fun key(bookUrl: String): String = "book-commit:$bookUrl"

    suspend fun <T> withLock(bookUrl: String, block: suspend () -> T): T =
        registry.withLock(key(bookUrl), block)
}
