package io.legado.app.service

import android.app.Application
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.config.AppConfigStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PreCacheSpeechQueueTest {

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        stopKoin()
        startKoin {
            modules(module {
                single<ReadAloudSettingsGateway> {
                    object : ReadAloudSettingsGateway {
                        override val settings = MutableStateFlow(ReadAloudSettings(useMultiSpeaker = true))
                        override val currentSettings get() = settings.value
                        override suspend fun update(
                            transform: (ReadAloudSettings) -> ReadAloudSettings,
                        ) {
                            settings.value = transform(settings.value)
                        }
                    }
                }
            })
        }
    }

    @Test
    fun `empty plan falls back to single narrator smart merge with real chapter slice`() = runBlocking {
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "第一段。", 0),
            CanonicalSpeechParagraph(1, "第二段。", 5),
        )
        val chapterText = "第一段。\n第二段。"

        val result = buildPreCacheSpeechQueue(
            bookUrl = "book",
            chapterIndex = 0,
            canonicalParagraphs = paragraphs,
            chapterText = chapterText,
            splitPolicy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge),
            enableSpeechEmotion = true,
            displayTitle = "第一章",
            speakTitle = false,
            readOnly = true,
        )

        assertEquals(listOf(chapterText), result.contentList)
        assertEquals(1, result.queue.cues.size)
        assertEquals(chapterText, result.queue.cues.single().text)
        assertEquals(
            result.queue.cues.single().chapterStart + chapterText.length,
            result.queue.cues.single().chapterEnd,
        )
    }

    @Test
    fun `unbuildable queue fails explicitly instead of returning empty`() = runBlocking {
        val failure = runCatching {
            buildPreCacheSpeechQueue(
                bookUrl = "book",
                chapterIndex = 7,
                canonicalParagraphs = emptyList(),
                chapterText = "",
                splitPolicy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge),
                enableSpeechEmotion = true,
                displayTitle = "空章",
                speakTitle = false,
                readOnly = true,
            )
        }.exceptionOrNull()

        assertTrue(failure != null)
        assertTrue(failure!!.message.orEmpty().contains("无法构建预缓存朗读队列"))
    }
}
