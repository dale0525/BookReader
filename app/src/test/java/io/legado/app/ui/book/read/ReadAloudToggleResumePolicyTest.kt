package io.legado.app.ui.book.read

import io.legado.app.feature.reader.core.navigation.ReaderChapterPaginationSnapshot
import io.legado.app.feature.reader.core.readaloud.ReaderVisibleTextPosition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ReadAloudToggleResumePolicyTest {

    @Before
    fun clearStartBusBefore() {
        ReadAloudStartRequestBus.clearPending()
    }

    @After
    fun clearStartBusAfter() {
        ReadAloudStartRequestBus.clearPending()
    }

    private fun pagination(vararg starts: Int, end: Int = 1000, chapterIndex: Int = 2) =
        ReaderChapterPaginationSnapshot(
            chapterIndex = chapterIndex,
            pageStarts = starts.toList(),
            contentEnd = end,
            generation = 1L,
        )

    @Test
    fun `same page resumes from last stopped position`() {
        val target = resolveReadAloudResumeTarget(
            currentBookUrl = "book",
            visiblePosition = ReaderVisibleTextPosition(2, 120),
            pagination = pagination(0, 100, 200),
            lastBookUrl = "book",
            lastChapterIndex = 2,
            lastChapterPosition = 135,
        )
        assertEquals(135, target.chapterPosition)
        assertTrue(target.resumedFromLast)
        assertFalse(target.clearStalePosition)
    }

    @Test
    fun `page changed starts from visible page start and clears stale position`() {
        val target = resolveReadAloudResumeTarget(
            currentBookUrl = "book",
            visiblePosition = ReaderVisibleTextPosition(2, 220),
            pagination = pagination(0, 100, 200),
            lastBookUrl = "book",
            lastChapterIndex = 2,
            lastChapterPosition = 135,
        )
        assertEquals(220, target.chapterPosition)
        assertFalse(target.resumedFromLast)
        assertTrue(target.clearStalePosition)
    }

    @Test
    fun `chapter or book changed starts from visible start and clears stale position`() {
        val chapterChanged = resolveReadAloudResumeTarget(
            currentBookUrl = "book",
            visiblePosition = ReaderVisibleTextPosition(3, 20),
            pagination = pagination(0, 100),
            lastBookUrl = "book",
            lastChapterIndex = 2,
            lastChapterPosition = 135,
        )
        assertEquals(20, chapterChanged.chapterPosition)
        assertTrue(chapterChanged.clearStalePosition)

        val bookChanged = resolveReadAloudResumeTarget(
            currentBookUrl = "book-b",
            visiblePosition = ReaderVisibleTextPosition(2, 20),
            pagination = pagination(0, 100),
            lastBookUrl = "book-a",
            lastChapterIndex = 2,
            lastChapterPosition = 135,
        )
        assertEquals(20, bookChanged.chapterPosition)
        assertTrue(bookChanged.clearStalePosition)
    }

    @Test
    fun `missing last position starts from visible without clearing`() {
        val target = resolveReadAloudResumeTarget(
            currentBookUrl = "book",
            visiblePosition = ReaderVisibleTextPosition(2, 120),
            pagination = pagination(0, 100),
            lastBookUrl = null,
            lastChapterIndex = -1,
            lastChapterPosition = 0,
        )
        assertEquals(120, target.chapterPosition)
        assertFalse(target.resumedFromLast)
        assertFalse(target.clearStalePosition)
    }

    @Test
    fun `start request bus only consumes matching top reader request once`() {
        assertNull(ReadAloudStartRequestBus.consumePendingForReader(true, "book"))
        ReadAloudStartRequestBus.requestPending("book", 3, 420)
        assertNull(ReadAloudStartRequestBus.consumePendingForReader(false, "book"))
        assertNull(ReadAloudStartRequestBus.consumePendingForReader(true, "other"))
        val request = ReadAloudStartRequestBus.consumePendingForReader(true, "book")
        assertEquals(ReadAloudStartRequest("book", 3, 420), request)
        assertNull(ReadAloudStartRequestBus.consumePendingForReader(true, "book"))
    }

    @Test
    fun `start request bus cancel only removes matching route and null keeps pending`() {
        ReadAloudStartRequestBus.requestPending("book", 3, 420)
        ReadAloudStartRequestBus.cancelPendingForReader("other")
        ReadAloudStartRequestBus.cancelPendingForReader(null)
        assertEquals(
            ReadAloudStartRequest("book", 3, 420),
            ReadAloudStartRequestBus.consumePendingForReader(true, "book"),
        )
        ReadAloudStartRequestBus.requestPending("book", 3, 420)
        ReadAloudStartRequestBus.cancelPendingForReader("book")
        assertNull(ReadAloudStartRequestBus.consumePendingForReader(true, "book"))
    }

    @Test
    fun `position at content end or mismatched pagination chapter is not same page`() {
        val endPosition = resolveReadAloudResumeTarget(
            currentBookUrl = "book",
            visiblePosition = ReaderVisibleTextPosition(2, 900),
            pagination = pagination(0, 100, 200, end = 1000),
            lastBookUrl = "book",
            lastChapterIndex = 2,
            lastChapterPosition = 1000,
        )
        assertEquals(900, endPosition.chapterPosition)
        assertFalse(endPosition.resumedFromLast)
        assertTrue(endPosition.clearStalePosition)

        val mismatchedPagination = resolveReadAloudResumeTarget(
            currentBookUrl = "book",
            visiblePosition = ReaderVisibleTextPosition(2, 120),
            pagination = pagination(0, 100, 200, chapterIndex = 3),
            lastBookUrl = "book",
            lastChapterIndex = 2,
            lastChapterPosition = 135,
        )
        assertEquals(120, mismatchedPagination.chapterPosition)
        assertFalse(mismatchedPagination.resumedFromLast)
    }
}
