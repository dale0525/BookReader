package io.legado.app.service

import android.app.Application
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.config.AppConfigStore
import kotlinx.coroutines.CancellationException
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
                single<ChapterSpeechGateway> { FakeChapterSpeechGateway() }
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

    @Test
    fun `sentence fallback keeps per sentence units without smart merge`() = runBlocking {
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "第一句。第二句。", 0),
        )
        val chapterText = "第一句。第二句。"

        val result = buildPreCacheSpeechQueue(
            bookUrl = "book",
            chapterIndex = 0,
            canonicalParagraphs = paragraphs,
            chapterText = chapterText,
            splitPolicy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence),
            enableSpeechEmotion = true,
            displayTitle = "第一章",
            speakTitle = false,
            readOnly = true,
        )

        assertEquals(listOf("第一句。", "第二句。"), result.contentList)
        assertEquals(2, result.queue.cues.size)
        assertEquals(listOf("第一句。", "第二句。"), result.queue.cues.map { it.text })
    }

    @Test
    fun `missing chapter speech gateway fails explicitly instead of assuming no locks`() = runBlocking {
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

        val failure = runCatching {
            buildPreCacheSpeechQueue(
                bookUrl = "book",
                chapterIndex = 0,
                canonicalParagraphs = listOf(CanonicalSpeechParagraph(0, "第一句。", 0)),
                chapterText = "第一句。",
                splitPolicy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence),
                enableSpeechEmotion = true,
                displayTitle = "第一章",
                speakTitle = false,
                readOnly = true,
            )
        }.exceptionOrNull()

        assertTrue(failure != null)
        assertTrue(failure!!.message.orEmpty().contains("无法确认锁定朗读片段"))
    }

    @Test
    fun `fallback with existing user locks fails explicitly instead of dropping them`() = runBlocking {
        val paragraphs = listOf(CanonicalSpeechParagraph(0, "第一句。", 0))
        val gateway = FakeChapterSpeechGateway().apply {
            locks = listOf(lockedSegment(paragraphs.first()))
        }
        installChapterSpeechGateway(gateway)

        val failure = runCatching {
            buildPreCacheSpeechQueue(
                bookUrl = "book",
                chapterIndex = 0,
                canonicalParagraphs = paragraphs,
                chapterText = "第一句。",
                splitPolicy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence),
                enableSpeechEmotion = true,
                displayTitle = "第一章",
                speakTitle = false,
                readOnly = true,
            )
        }.exceptionOrNull()

        assertTrue(failure != null)
        assertTrue(failure!!.message.orEmpty().contains("无法保留既有锁定"))
    }

    @Test
    fun `fallback lock lookup rethrows cancellation instead of swallowing it`() = runBlocking {
        installChapterSpeechGateway(FakeChapterSpeechGateway(cancelWith = "lock lookup cancelled"))

        val failure = runCatching {
            buildPreCacheSpeechQueue(
                bookUrl = "book",
                chapterIndex = 0,
                canonicalParagraphs = listOf(CanonicalSpeechParagraph(0, "第一句。", 0)),
                chapterText = "第一句。",
                splitPolicy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge),
                enableSpeechEmotion = true,
                displayTitle = "第一章",
                speakTitle = false,
                readOnly = true,
            )
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals("lock lookup cancelled", failure?.message)
    }

    private fun installChapterSpeechGateway(gateway: ChapterSpeechGateway) {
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
                single<ChapterSpeechGateway> { gateway }
            })
        }
    }

    private fun lockedSegment(paragraph: CanonicalSpeechParagraph): ChapterSpeechSegment =
        ChapterSpeechSegment(
            id = "locked-segment",
            analysisId = "analysis",
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = paragraph.index,
            start = 0,
            end = paragraph.text.length,
            chapterPosition = paragraph.chapterPosition,
            text = paragraph.text,
            roleType = SpeechRoleType.Narrator,
            characterId = null,
            characterName = "",
            emotion = SpeechEmotion.Neutral.storageValue,
            confidence = 1f,
            source = SpeechResolutionSource.Rule,
            userLocked = true,
        )

    private class FakeChapterSpeechGateway(
        private val cancelWith: String? = null,
    ) : ChapterSpeechGateway {
        var locks: List<ChapterSpeechSegment> = emptyList()

        override suspend fun getAnalysis(
            bookUrl: String,
            chapterIndex: Int,
            contentHash: String,
            resolverVersion: String,
        ): ChapterSpeechAnalysis? = null

        override suspend fun getUserLockedSegmentsForChapter(
            bookUrl: String,
            chapterIndex: Int,
        ): List<ChapterSpeechSegment> {
            cancelWith?.let { throw CancellationException(it) }
            return locks
        }

        override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) = Unit
        override suspend fun saveAnalysis(
            analysis: ChapterSpeechAnalysis,
            segments: List<ChapterSpeechSegment>,
        ) = Unit

        override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> = emptyList()
        override suspend fun replaceSegments(analysisId: String, segments: List<ChapterSpeechSegment>) = Unit
        override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) = Unit
    }
}
