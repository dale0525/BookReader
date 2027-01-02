package io.legado.app.ui.book.read

import io.legado.app.feature.reader.core.navigation.ReaderChapterPaginationSnapshot
import io.legado.app.feature.reader.core.readaloud.ReaderVisibleTextPosition

/** 阅读页点击「朗读」时的目标位置与是否应清理过期的停播记录。 */
internal data class ReadAloudResumeTarget(
    val chapterPosition: Int,
    val resumedFromLast: Boolean,
    val clearStalePosition: Boolean,
)

/**
 * 同书同章且当前页包含上次停播位置时续读；翻页、切章或换书则从当前可见页开头朗读，
 * 并清理已失效的停播位置，避免下次继续命中错误段落。
 */
internal fun resolveReadAloudResumeTarget(
    currentBookUrl: String,
    visiblePosition: ReaderVisibleTextPosition,
    pagination: ReaderChapterPaginationSnapshot?,
    lastBookUrl: String?,
    lastChapterIndex: Int,
    lastChapterPosition: Int,
): ReadAloudResumeTarget {
    val startVisible = ReadAloudResumeTarget(
        chapterPosition = visiblePosition.chapterPosition,
        resumedFromLast = false,
        clearStalePosition = true,
    )
    val lastUrl = lastBookUrl?.trim().orEmpty()
    if (lastUrl.isEmpty() || lastChapterIndex < 0 || lastChapterPosition < 0) {
        return ReadAloudResumeTarget(
            chapterPosition = visiblePosition.chapterPosition,
            resumedFromLast = false,
            clearStalePosition = false,
        )
    }
    val currentUrl = currentBookUrl.trim()
    if (currentUrl.isEmpty() ||
        lastUrl != currentUrl ||
        lastChapterIndex != visiblePosition.chapterIndex
    ) {
        return startVisible
    }
    val samePage = if (pagination != null && pagination.pageStarts.isNotEmpty()) {
        pagination.chapterIndex == visiblePosition.chapterIndex &&
            lastChapterPosition < pagination.contentEnd &&
            pagination.pageIndex(lastChapterPosition) ==
            pagination.pageIndex(visiblePosition.chapterPosition)
    } else {
        lastChapterPosition == visiblePosition.chapterPosition
    }
    return if (samePage) {
        ReadAloudResumeTarget(
            chapterPosition = lastChapterPosition,
            resumedFromLast = true,
            clearStalePosition = false,
        )
    } else {
        startVisible
    }
}
