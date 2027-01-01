package io.legado.app.ui.book.read

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadBookRouteEntranceSettledTest {

    @Test
    fun `no animated visibility scope is immediately settled`() {
        assertTrue(
            isReaderEntranceSettled(
                hasAnimatedVisibilityScope = false,
                isRunning = true,
                currentVisible = false,
                targetVisible = false,
            )
        )
    }

    @Test
    fun `running transition is not settled until visible target reached`() {
        assertFalse(
            isReaderEntranceSettled(
                hasAnimatedVisibilityScope = true,
                isRunning = true,
                currentVisible = false,
                targetVisible = true,
            )
        )
        assertFalse(
            isReaderEntranceSettled(
                hasAnimatedVisibilityScope = true,
                isRunning = false,
                currentVisible = true,
                targetVisible = false,
            )
        )
        assertTrue(
            isReaderEntranceSettled(
                hasAnimatedVisibilityScope = true,
                isRunning = false,
                currentVisible = true,
                targetVisible = true,
            )
        )
    }
}
