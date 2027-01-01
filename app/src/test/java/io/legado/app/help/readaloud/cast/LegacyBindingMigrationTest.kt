package io.legado.app.help.readaloud.cast

import android.app.Application
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.data.entities.VoicePoolEntity
import io.legado.app.data.entities.VoicePoolMember
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

/**
 * 老用户升级：`cast_characters.voiceId` → `book_voice_bindings` 一次性无损回填，
 * 常规首次访问自动触发、主权威优先并同步镜像、歧义别名不广播、自动补声不误锁。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LegacyBindingMigrationTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val bookUrl = "legacy-book"

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `backfills missing binding from cast voice id`() = runBlocking {
        seedVoice("voice-A", traitsJson = """{"narratorScore":88}""", revision = 7L)
        db.castCharacterDao.insertIgnore(
            CastCharacter(id = "cast-1", bookUrl = bookUrl, name = "张三", poolLabel = "男青年", voiceId = "voice-A"),
        )

        CastAssignmentStore.backfillVoiceBindings(bookUrl)

        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "cast-1",
        )
        assertNotNull(binding)
        assertEquals("voice-A", binding!!.voiceId)
        assertFalse(binding.locked)
        assertEquals(BookVoiceBinding.SOURCE_IMPORT, binding.source)

        // 不改动音色画像与 revision
        val voice = db.readAloudVoiceDao.getVoice("voice-A")!!
        assertEquals("""{"narratorScore":88}""", voice.traitsJson)
        assertEquals(7L, voice.revision)
    }

    @Test
    fun `normal ensureVoice first access triggers one-time lossless backfill`() = runBlocking {
        seedVoice("voice-A")
        val character = CastCharacter(
            id = "cast-1", bookUrl = bookUrl, name = "张三", poolLabel = "男青年", voiceId = "voice-A",
        )
        db.castCharacterDao.insertIgnore(character)

        val result = CastVoicePicker.ensureVoice(character)

        assertEquals("voice-A", result.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "cast-1")
        assertNotNull(binding)
        assertEquals("voice-A", binding!!.voiceId)
        assertFalse(binding.locked)
    }

    @Test
    fun `authoritative binding wins over cast mirror and syncs the mirror`() = runBlocking {
        seedVoice("voice-A")
        seedVoice("voice-B")
        val character = CastCharacter(
            id = "cast-1", bookUrl = bookUrl, name = "张三", poolLabel = "男青年", voiceId = "voice-A",
        )
        db.castCharacterDao.insertIgnore(character)
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = bookUrl, subjectType = "character", subjectId = "cast-1",
                voiceId = "voice-B", locked = true, source = BookVoiceBinding.SOURCE_USER,
            ),
        )

        val result = CastVoicePicker.ensureVoice(character)

        assertEquals("voice-B", result.voiceId)
        assertEquals("voice-B", db.castCharacterDao.getById("cast-1")!!.voiceId)
        val binding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "cast-1")!!
        assertEquals("voice-B", binding.voiceId)
        assertTrue(binding.locked)
    }

    @Test
    fun `does not overwrite a locked manual binding`() = runBlocking {
        seedVoice("voice-A")
        db.castCharacterDao.insertIgnore(
            CastCharacter(id = "cast-1", bookUrl = bookUrl, name = "张三", poolLabel = "男青年", voiceId = "voice-A"),
        )
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = "cast-1",
                voiceId = "locked-voice",
                locked = true,
                source = BookVoiceBinding.SOURCE_USER,
            ),
        )

        CastAssignmentStore.backfillVoiceBindings(bookUrl)

        val binding = db.readAloudVoiceDao.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "cast-1",
        )!!
        assertEquals("locked-voice", binding.voiceId)
        assertTrue(binding.locked)
    }

    @Test
    fun `alias name backfills onto the canonical profile id`() = runBlocking {
        seedVoice("voice-A")
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-1",
                bookUrl = bookUrl,
                name = "李小花",
                aliasesJson = GSON.toJson(listOf("小花")),
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.castCharacterDao.insertIgnore(
            CastCharacter(id = "cast-alias", bookUrl = bookUrl, name = "小花", poolLabel = "女青年", voiceId = "voice-A"),
        )

        CastAssignmentStore.backfillVoiceBindings(bookUrl)

        val canonical = db.readAloudVoiceDao.getBinding(
            bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, "prof-1",
        )
        assertNotNull(canonical)
        assertEquals("voice-A", canonical!!.voiceId)
    }

    @Test
    fun `ambiguous alias is skipped instead of broadcasting to every profile`() = runBlocking {
        seedVoice("voice-A")
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-1", bookUrl = bookUrl, name = "李小花",
                aliasesJson = GSON.toJson(listOf("小花")),
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-2", bookUrl = bookUrl, name = "王小华",
                aliasesJson = GSON.toJson(listOf("小花")),
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.castCharacterDao.insertIgnore(
            CastCharacter(id = "cast-amb", bookUrl = bookUrl, name = "小花", poolLabel = "女青年", voiceId = "voice-A"),
        )

        CastAssignmentStore.backfillVoiceBindings(bookUrl)

        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-1"))
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-2"))
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "cast-amb"))
    }

    @Test
    fun `auto voice selection writes locked false while explicit user choice writes locked true`() =
        runBlocking {
            seedPoolAndVoices()
            db.bookKnowledgeDao.upsertCharacterProfile(
                BookCharacterProfile(
                    id = "auto-1", bookUrl = bookUrl, name = "自动补声",
                    voiceGender = "female", voiceAgeBand = "youth",
                    status = BookCharacterProfile.STATUS_ACTIVE,
                ),
            )
            val autoChar = CastCharacter(
                id = "auto-1", bookUrl = bookUrl, name = "自动补声",
                poolLabel = "女青年", voiceId = "",
            )
            db.castCharacterDao.insertIgnore(autoChar)
            val auto = CastVoicePicker.ensureVoice(autoChar)
            assertEquals("v-female", auto.voiceId)
            val autoBinding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "auto-1")
            assertNotNull(autoBinding)
            assertEquals("v-female", autoBinding!!.voiceId)
            assertFalse(autoBinding.locked)

            val explicitChar = CastCharacter(
                id = "user-1", bookUrl = bookUrl, name = "显式选音",
                poolLabel = "女青年", voiceId = "v-male",
            )
            db.castCharacterDao.insertIgnore(explicitChar)
            CastVoicePicker.bindUserVoice(explicitChar.copy(voiceId = "v-female"))
            val explicitBinding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "user-1")
            assertNotNull(explicitBinding)
            assertTrue(explicitBinding!!.locked)
            assertEquals("v-female", explicitBinding.voiceId)
            assertEquals(BookVoiceBinding.SOURCE_USER, explicitBinding.source)

            // 已有自动绑定后用户显式改选：先 bindUserVoice 锁新音色，ensureVoice 不得再退回旧绑定
            val changeChar = CastCharacter(
                id = "change-1", bookUrl = bookUrl, name = "改选音色",
                poolLabel = "女青年", voiceId = "",
            )
            db.castCharacterDao.insertIgnore(changeChar)
            CastVoicePicker.ensureVoice(changeChar)
            val chosen = changeChar.copy(voiceId = "v-female")
            CastVoicePicker.bindUserVoice(chosen)
            val changed = CastVoicePicker.ensureVoice(chosen)
            assertEquals("v-female", changed.voiceId)
            val changedBinding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "change-1")!!
            assertEquals("v-female", changedBinding.voiceId)
            assertTrue(changedBinding.locked)
        }

    @Test
    fun `locked disabled authoritative binding is never replaced by stale legacy mirror`() =
        runBlocking {
            seedPoolAndVoices()
            seedVoice("voice-disabled", enabled = false)
            seedVoice("voice-legacy-mirror")
            db.readAloudVoiceDao.upsertBinding(
                BookVoiceBindingEntity(
                    bookUrl = bookUrl,
                    subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                    subjectId = "locked-disabled",
                    voiceId = "voice-disabled",
                    locked = true,
                    source = BookVoiceBinding.SOURCE_USER,
                ),
            )
            val character = CastCharacter(
                id = "locked-disabled",
                bookUrl = bookUrl,
                name = "锁定禁用",
                poolLabel = "女青年",
                voiceId = "voice-legacy-mirror",
            )
            db.castCharacterDao.insertIgnore(character)

            val ensured = CastVoicePicker.ensureVoice(character)

            // 禁用锁定 B 同步镜像为 B，绝不退回旧镜像 A
            assertEquals("voice-disabled", ensured.voiceId)
            assertEquals(
                "voice-disabled",
                db.castCharacterDao.getById("locked-disabled")?.voiceId,
            )
            val binding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "locked-disabled")!!
            assertEquals("voice-disabled", binding.voiceId)
            assertTrue(binding.locked)
        }

    private suspend fun seedPoolAndVoices() {
        seedVoice("v-female", traitsJson = """{"voiceGender":"female","ageBand":"youth","narratorScore":5}""")
        seedVoice("v-male", traitsJson = """{"voiceGender":"male","ageBand":"middle","narratorScore":5}""")
        db.voicePoolDao.insert(VoicePoolEntity(id = "pool-f", name = "女青年"))
        db.voicePoolDao.insertMembers(
            listOf(VoicePoolMember("pool-f", "v-female"), VoicePoolMember("pool-f", "v-male")),
        )
    }

    private suspend fun seedVoice(
        id: String,
        traitsJson: String = "[]",
        revision: Long = 0L,
        enabled: Boolean = true,
    ) {
        db.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "engine", name = "Fish Engine", provider = "fish_audio",
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = id,
                engineType = "cloud_tts",
                engineId = "engine",
                speakerId = "speaker-$id",
                displayName = id,
                traitsJson = traitsJson,
                revision = revision,
                enabled = enabled,
                available = true,
            ),
        )
    }
}
