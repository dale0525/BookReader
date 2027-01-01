package io.legado.app.ui.book.readaloud.player

/** 音色切换前冻结的朗读会话快照，用于判断是否允许重启播放。 */
internal data class ReadAloudResumeSnapshot(
    val bookUrl: String,
    val sessionBookUrl: String,
    val sessionGeneration: Long,
    val chapterIndex: Int,
    val chapterPosition: Int,
    val wasRunning: Boolean,
    val sourceKey: String?,
)

/**
 * 章节位置 0 是合法播放位置：只要已有朗读会话就原样保留，绝不回退到阅读页位置。
 */
internal fun resolveReadAloudResumePosition(
    sessionPosition: Int?,
    readerPosition: Int,
): Int = sessionPosition?.coerceAtLeast(0) ?: readerPosition.coerceAtLeast(0)

/**
 * 仅当音色切换前后仍是同一个朗读会话（同 bookUrl、同 chapterIndex、同 generation）、
 * 切换前确实在播放且生效音源发生变化时才重启；暂停态、切书、切章都不重启。
 */
internal fun shouldRestartReadAloudPlayback(
    snapshot: ReadAloudResumeSnapshot,
    afterWasRunning: Boolean,
    afterBookUrl: String,
    afterSessionBookUrl: String,
    afterSessionGeneration: Long,
    afterChapterIndex: Int,
    afterSourceKey: String?,
): Boolean {
    if (!snapshot.wasRunning || !afterWasRunning) return false
    if (snapshot.bookUrl.isBlank()) return false
    if (snapshot.sourceKey == afterSourceKey) return false
    if (snapshot.bookUrl != afterBookUrl) return false
    if (snapshot.sessionBookUrl != snapshot.bookUrl) return false
    if (afterSessionBookUrl != snapshot.bookUrl) return false
    if (snapshot.sessionGeneration != afterSessionGeneration) return false
    if (snapshot.chapterIndex != afterChapterIndex) return false
    return true
}
