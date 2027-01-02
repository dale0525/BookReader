package io.legado.app.data.repository

import android.app.Application
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.GlobalVoiceBindingEntity
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudGlobalVoiceBindingRoomTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var settings: MutableStateFlow<ReadAloudSettings>
    private lateinit var repository: ReadAloudVoiceRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        settings = MutableStateFlow(ReadAloudSettings())
        repository = ReadAloudVoiceRepository(
            dao = fixture.database.readAloudVoiceDao,
            database = fixture.database,
            settingsGateway = TestSettingsGateway(settings),
        )
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `global bindings round trip through Room and observe flow`() = runBlocking {
        seedVoice("voice-male", engineId = "engine-1", speakerId = "male")
        seedVoice("voice-female", engineId = "engine-1", speakerId = "female")
        val male = GlobalVoiceBinding(
            subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
            subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
            voiceId = "voice-male",
            updatedAt = 10L,
        )
        val female = GlobalVoiceBinding(
            subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
            subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
            voiceId = "voice-female",
            updatedAt = 20L,
        )

        repository.upsertGlobalBinding(male)
        repository.upsertGlobalBinding(female)

        assertEquals(male, repository.getGlobalBinding(male.subjectType, male.subjectId))
        assertEquals(
            listOf(
                GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE to GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE to GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
            ),
            repository.getGlobalBindings().map { it.subjectType to it.subjectId },
        )
        assertEquals(2, repository.observeGlobalBindings().first().size)

        repository.deleteGlobalBinding(male)
        assertNull(repository.getGlobalBinding(male.subjectType, male.subjectId))
        assertEquals(listOf(female), repository.getGlobalBindings())

        repository.clearGlobalBindings()
        assertTrue(repository.getGlobalBindings().isEmpty())
    }

    @Test
    fun `global narrator binding and ttsEngine stay in sync as single source of truth`() =
        runBlocking {
            seedVoice("voice-a", engineId = "engine-1", speakerId = "speaker-a")
            seedVoice("voice-b", engineId = "engine-1", speakerId = "speaker-b")
            val narratorA = GlobalVoiceBinding(
                subjectType = GlobalVoiceBinding.SUBJECT_NARRATOR,
                subjectId = GlobalVoiceBinding.SUBJECT_NARRATOR,
                voiceId = "voice-a",
                locked = true,
                updatedAt = 10L,
            )

            repository.upsertGlobalBinding(narratorA)

            val selection = GSON.fromJsonObject<ReadAloudEngineSelection>(
                settings.value.ttsEngine!!,
            ).getOrThrow()
            assertEquals("engine-1", selection.engineId)
            assertEquals("speaker-a", selection.speakerId)
            val effectiveNarrator = repository.getGlobalBinding(
                GlobalVoiceBinding.SUBJECT_NARRATOR,
                GlobalVoiceBinding.SUBJECT_NARRATOR,
            )
            assertEquals("voice-a", effectiveNarrator?.voiceId)
            assertEquals(true, effectiveNarrator?.locked)
            assertEquals(BookVoiceBinding.SOURCE_USER, effectiveNarrator?.source)
            assertEquals(
                listOf("voice-a"),
                repository.observeGlobalBindings().first().map { it.voiceId },
            )

            // 全局 ttsEngine 被其他入口修改后，投影始终以 ttsEngine 为准，不返回过期行。
            settings.value = settings.value.copy(
                ttsEngine = """{"engineType":"cloud_tts","engineId":"engine-1","speakerId":"speaker-b"}""",
            )
            val effective = repository.getGlobalBinding(
                GlobalVoiceBinding.SUBJECT_NARRATOR,
                GlobalVoiceBinding.SUBJECT_NARRATOR,
            )
            assertEquals("voice-b", effective?.voiceId)
            assertEquals(
                listOf("voice-b"),
                repository.getGlobalBindings().map { it.voiceId },
            )

            repository.deleteGlobalBinding(narratorA)
            assertNull(settings.value.ttsEngine)
            assertNull(repository.getGlobalBinding(
                GlobalVoiceBinding.SUBJECT_NARRATOR,
                GlobalVoiceBinding.SUBJECT_NARRATOR,
            ))
        }

    @Test
    fun `excluded narrator voice is hidden consistently from observe and suspend reads`() = runBlocking {
        seedVoice("voice-a", engineId = "engine-1", speakerId = "speaker-a")
        repository.upsertGlobalBinding(
            GlobalVoiceBinding(
                subjectType = GlobalVoiceBinding.SUBJECT_NARRATOR,
                subjectId = GlobalVoiceBinding.SUBJECT_NARRATOR,
                voiceId = "voice-a",
                locked = true,
                updatedAt = 10L,
            )
        )
        val stored = repository.getVoice("voice-a")!!
        repository.upsertVoice(stored.copy(excluded = true))

        assertTrue(repository.observeGlobalBindings().first().isEmpty())
        assertTrue(repository.getGlobalBindings().isEmpty())
        assertNull(
            repository.getGlobalBinding(
                GlobalVoiceBinding.SUBJECT_NARRATOR,
                GlobalVoiceBinding.SUBJECT_NARRATOR,
            )
        )
    }

    @Test
    fun `deleting engine bindings clears both book and global bindings`() = runBlocking {
        seedVoice("voice-a", engineId = "engine-1", speakerId = "speaker-a")
        seedVoice("voice-other", engineId = "engine-2", speakerId = "speaker-b")
        val dao = fixture.database.readAloudVoiceDao
        dao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "char-1",
                voiceId = "voice-a",
                createdAt = 1L,
                updatedAt = 1L,
            )
        )
        dao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = "book",
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "char-2",
                voiceId = "voice-other",
                createdAt = 1L,
                updatedAt = 1L,
            )
        )
        dao.upsertGlobalBinding(
            GlobalVoiceBindingEntity(
                subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
                voiceId = "voice-a",
                updatedAt = 1L,
            )
        )
        dao.upsertGlobalBinding(
            GlobalVoiceBindingEntity(
                subjectType = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                subjectId = GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
                voiceId = "voice-other",
                updatedAt = 1L,
            )
        )

        dao.deleteBindingsByEngine("engine-1")

        assertEquals(
            listOf("char-2"),
            dao.getBindings("book").map { it.subjectId },
        )
        assertEquals(
            listOf(GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE),
            dao.getGlobalBindings().map { it.subjectType },
        )
    }

    private suspend fun seedVoice(id: String, engineId: String, speakerId: String) {
        fixture.database.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = engineId,
                name = engineId,
                provider = "fish_audio",
                baseUrl = "https://example.invalid/v1",
                apiKey = "key",
                model = "s3-pro-free",
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            )
        )
        repository.upsertVoice(
            ReadAloudVoice(
                id = id,
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engineId,
                speakerId = speakerId,
                displayName = id,
            )
        )
    }

    private class TestSettingsGateway(
        override val settings: MutableStateFlow<ReadAloudSettings>,
    ) : ReadAloudSettingsGateway {
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }
}
