package io.legado.app.data.repository

import android.app.Application
import io.legado.app.constant.PreferKey
import io.legado.app.constant.ReadAloudBgMode
import io.legado.app.help.config.AppConfigStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudPlayerBgModeDefaultTest {
    private lateinit var repository: ReadAloudSettingsRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        repository = ReadAloudSettingsRepository()
    }

    @Test
    fun `missing background mode preference falls back to blur`() = runBlocking {
        AppConfigStore.putAllAndAwait(mapOf(PreferKey.readAloudPlayerBgMode to null))
        assertEquals(ReadAloudBgMode.Blur, repository.playerBgMode.first())
        assertEquals(1, repository.playerBgMode.first())
    }
}
