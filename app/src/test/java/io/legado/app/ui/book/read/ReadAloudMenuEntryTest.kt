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
    fun `selection menu shows read aloud for body selection and hides it for title only`() {
        val items = listOf(
            ActionMenuItem(io.legado.app.R.id.menu_copy, "copy"),
            ActionMenuItem(io.legado.app.R.id.menu_aloud, "read aloud"),
            ActionMenuItem(io.legado.app.R.id.menu_mark, "mark"),
            ActionMenuItem(io.legado.app.R.id.menu_ai_clean, "clean"),
            ActionMenuItem(io.legado.app.R.id.menu_ai_rewrite, "rewrite"),
        )
        val bodySelection = items.filterSelectionActionMenuItems(
            includesTitle = false,
            bodyStart = 12,
        )
        assertEquals(
            items.map { it.id },
            bodySelection.map { it.id },
        )

        val titleOnly = items.filterSelectionActionMenuItems(
            includesTitle = true,
            bodyStart = null,
        )
        assertEquals(
            listOf(io.legado.app.R.id.menu_copy),
            titleOnly.map { it.id },
        )

        val titleAndBody = items.filterSelectionActionMenuItems(
            includesTitle = true,
            bodyStart = 12,
        )
        assertEquals(
            listOf(io.legado.app.R.id.menu_copy, io.legado.app.R.id.menu_aloud),
            titleAndBody.map { it.id },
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
