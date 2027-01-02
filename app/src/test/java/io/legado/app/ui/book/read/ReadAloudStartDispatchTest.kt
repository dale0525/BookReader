package io.legado.app.ui.book.read

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import io.legado.app.ui.book.readaloud.shouldCollapseReadAloudPlayerForStart
import org.junit.Test

class ReadAloudStartDispatchTest {

    private class FakeTarget(
        var ready: Boolean = true,
        var currentChapter: Int = 1,
    ) : ReadAloudStartTarget {
        val calls = mutableListOf<String>()
        var openCallback: (() -> Unit)? = null

        override fun isReaderContentReady(): Boolean = ready

        override fun clearSheets() {
            calls += "clearSheets"
        }

        override fun isCurrentChapter(chapterIndex: Int): Boolean = currentChapter == chapterIndex

        override fun openChapter(
            chapterIndex: Int,
            chapterPosition: Int,
            onReady: () -> Unit,
        ) {
            calls += "open:$chapterIndex:$chapterPosition"
            openCallback = onReady
        }

        override fun syncChapterPosition(chapterIndex: Int, chapterPosition: Int) {
            calls += "sync:$chapterIndex:$chapterPosition"
        }

        override fun startReadAloud(chapterPosition: Int) {
            calls += "start:$chapterPosition"
        }
    }

    @Before
    fun setUp() {
        ReadAloudStartRequestBus.clearPending()
    }

    @After
    fun tearDown() {
        ReadAloudStartRequestBus.clearPending()
    }

    @Test
    fun `cold reader keeps request pending until content ready then syncs same chapter before starting`() {
        val target = FakeTarget(ready = false, currentChapter = 2)
        ReadAloudStartRequestBus.requestPending("book", 2, 420)

        assertFalse(dispatchPendingReadAloudStart(true, "book", target))
        assertTrue(ReadAloudStartRequestBus.hasPending())
        assertTrue(target.calls.isEmpty())

        target.ready = true
        assertTrue(dispatchPendingReadAloudStart(true, "book", target))
        assertEquals(
            listOf("clearSheets", "sync:2:420", "start:420"),
            target.calls,
        )
        assertFalse(ReadAloudStartRequestBus.hasPending())
    }

    @Test
    fun `cross chapter opens chapter first then syncs and starts from segment position`() {
        val target = FakeTarget(ready = true, currentChapter = 1)
        ReadAloudStartRequestBus.requestPending("book", 2, 420)

        assertTrue(dispatchPendingReadAloudStart(true, "book", target))
        assertEquals(listOf("clearSheets", "open:2:420"), target.calls)

        target.openCallback?.invoke()
        assertEquals(
            listOf("clearSheets", "open:2:420", "sync:2:420", "start:420"),
            target.calls,
        )
    }

    @Test
    fun `wrong book or non top reader leaves request pending`() {
        val target = FakeTarget(ready = true, currentChapter = 2)
        ReadAloudStartRequestBus.requestPending("book", 2, 420)

        assertFalse(dispatchPendingReadAloudStart(false, "book", target))
        assertFalse(dispatchPendingReadAloudStart(true, "other", target))
        assertTrue(ReadAloudStartRequestBus.hasPending())
        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `player is collapsed when any visible or config state is active on start read aloud`() {
        assertFalse(
            shouldCollapseReadAloudPlayerForStart(
                visible = false,
                expanded = false,
                configVisible = false,
                hasActiveNumberConfig = false,
            )
        )
        assertTrue(
            shouldCollapseReadAloudPlayerForStart(
                visible = true,
                expanded = false,
                configVisible = false,
                hasActiveNumberConfig = false,
            )
        )
        assertTrue(
            shouldCollapseReadAloudPlayerForStart(
                visible = false,
                expanded = false,
                configVisible = true,
                hasActiveNumberConfig = false,
            )
        )
        assertTrue(
            shouldCollapseReadAloudPlayerForStart(
                visible = false,
                expanded = true,
                configVisible = false,
                hasActiveNumberConfig = false,
            )
        )
    }
}
