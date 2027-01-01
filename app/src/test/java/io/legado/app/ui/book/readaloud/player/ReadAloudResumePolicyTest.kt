package io.legado.app.ui.book.readaloud.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudResumePolicyTest {
    private fun snapshot(
        wasRunning: Boolean = true,
        bookUrl: String = "book://a",
        sessionBookUrl: String = bookUrl,
        generation: Long = 7L,
        chapterIndex: Int = 3,
        position: Int = 120,
        sourceKey: String? = "cloud_tts:fish-1:speaker-a",
    ) = ReadAloudResumeSnapshot(
        bookUrl = bookUrl,
        sessionBookUrl = sessionBookUrl,
        sessionGeneration = generation,
        chapterIndex = chapterIndex,
        chapterPosition = position,
        wasRunning = wasRunning,
        sourceKey = sourceKey,
    )

    @Test
    fun `restarts only when same live session source actually changed`() {
        assertTrue(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(),
                afterWasRunning = true,
                afterBookUrl = "book://a",
                afterSessionBookUrl = "book://a",
                afterSessionGeneration = 7L,
                afterChapterIndex = 3,
                afterSourceKey = "cloud_tts:fish-1:speaker-b",
            )
        )
    }

    @Test
    fun `does not restart when paused or source unchanged`() {
        assertFalse(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(wasRunning = false),
                afterWasRunning = true,
                afterBookUrl = "book://a",
                afterSessionBookUrl = "book://a",
                afterSessionGeneration = 7L,
                afterChapterIndex = 3,
                afterSourceKey = "cloud_tts:fish-1:speaker-b",
            )
        )
        assertFalse(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(sourceKey = "cloud_tts:fish-1:speaker-a"),
                afterWasRunning = true,
                afterBookUrl = "book://a",
                afterSessionBookUrl = "book://a",
                afterSessionGeneration = 7L,
                afterChapterIndex = 3,
                afterSourceKey = "cloud_tts:fish-1:speaker-a",
            )
        )
        assertFalse(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(),
                afterWasRunning = false,
                afterBookUrl = "book://a",
                afterSessionBookUrl = "book://a",
                afterSessionGeneration = 7L,
                afterChapterIndex = 3,
                afterSourceKey = "cloud_tts:fish-1:speaker-b",
            )
        )
    }

    @Test
    fun `does not restart after book switch chapter change or session replacement`() {
        assertFalse(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(),
                afterWasRunning = true,
                afterBookUrl = "book://b",
                afterSessionBookUrl = "book://b",
                afterSessionGeneration = 7L,
                afterChapterIndex = 3,
                afterSourceKey = "cloud_tts:fish-1:speaker-b",
            )
        )
        assertFalse(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(),
                afterWasRunning = true,
                afterBookUrl = "book://a",
                afterSessionBookUrl = "book://a",
                afterSessionGeneration = 8L,
                afterChapterIndex = 3,
                afterSourceKey = "cloud_tts:fish-1:speaker-b",
            )
        )
        assertFalse(
            shouldRestartReadAloudPlayback(
                snapshot = snapshot(),
                afterWasRunning = true,
                afterBookUrl = "book://a",
                afterSessionBookUrl = "book://a",
                afterSessionGeneration = 7L,
                afterChapterIndex = 4,
                afterSourceKey = "cloud_tts:fish-1:speaker-b",
            )
        )
    }

    @Test
    fun `preserves genuine chapter position zero instead of falling back to reader page`() {
        assertEquals(0, resolveReadAloudResumePosition(sessionPosition = 0, readerPosition = 456))
        assertEquals(120, resolveReadAloudResumePosition(sessionPosition = 120, readerPosition = 456))
        assertEquals(456, resolveReadAloudResumePosition(sessionPosition = null, readerPosition = 456))
    }
}
