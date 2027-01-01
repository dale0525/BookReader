package io.legado.app.ui.book.read

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudMenuEntryTest {
    @Test
    fun `long pressing read aloud button hides menu and opens read aloud config sheet`() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        val intents = mutableListOf<ReadBookIntent>()
        val defs = buildAllReadMenuActionDefs(
            context = app,
            state = ReadBookUiState(),
            eyeProtectionActive = false,
            onIntent = { intents += it },
        )
        val action = defs["read_aloud"]
        assertNotNull(action)
        val longClick = action!!.onLongClick
        assertNotNull(longClick)
        longClick!!.invoke()
        assertEquals(
            listOf(ReadBookIntent.HideMenu, ReadBookIntent.ShowReadAloudConfig),
            intents,
        )
    }

    @Test
    fun `classic panel settings entry hides menu and opens read aloud config sheet`() {
        val intents = mutableListOf<ReadBookIntent>()
        requestReadAloudConfigSheet { intents += it }
        assertEquals(
            listOf(ReadBookIntent.HideMenu, ReadBookIntent.ShowReadAloudConfig),
            intents,
        )
        val state = ReadBookUiState().withSheet(ReadBookSheet.ReadAloudConfig)
        assertEquals(true, state.isReadAloudConfigOpen)
    }
}
