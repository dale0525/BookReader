package io.legado.app.data.repository

import android.app.Application
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.data.security.CloudTtsCredentialCipher
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

/** 验证引擎 upsert 与云音色 revision bump 在同一数据库事务内联动。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CloudTtsEngineRepositoryTest {
    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database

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

    private fun repository() = CloudTtsEngineRepository(
        dao = db.cloudTtsEngineDao,
        credentialCipher = CloudTtsCredentialCipher(),
        database = db,
    )

    private fun engine(model: String = "s3-pro-free", baseUrl: String = "https://api.fish.audio") =
        CloudTtsEngine(
            id = "fish-1",
            name = "Fish",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = baseUrl,
            model = model,
            enabled = true,
            createdAt = 100L,
            updatedAt = 100L,
        )

    private suspend fun insertCloudVoice(engineId: String, revision: Long = 0L) {
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = "voice-$engineId",
                engineType = "cloud_tts",
                engineId = engineId,
                speakerId = "ref",
                displayName = "Fish Voice",
                revision = revision,
                createdAt = 1L,
                updatedAt = 100L,
            ),
        )
    }

    private suspend fun revisionOf(voiceId: String): Long =
        db.readAloudVoiceDao.getVoice(voiceId)!!.revision

    @Test
    fun `upsert bumps cloud voice revision atomically when model or base url changes`() = runBlocking {
        val repo = repository()
        repo.upsert(engine())
        insertCloudVoice("fish-1")
        assertEquals(0L, revisionOf("voice-fish-1"))

        // 仅改名不触发缓存失效。
        repo.upsert(engine().copy(name = "Fish Renamed"))
        assertEquals(0L, revisionOf("voice-fish-1"))

        repo.upsert(engine(model = "s3-pro"))
        assertEquals(1L, revisionOf("voice-fish-1"))

        repo.upsert(engine(model = "s3-pro", baseUrl = "https://proxy.example.com"))
        assertEquals(2L, revisionOf("voice-fish-1"))

        // 同一事务提交后，引擎新配置与 revision 均可见。
        assertEquals("https://proxy.example.com", repo.get("fish-1")?.baseUrl)
        assertEquals("s3-pro", repo.get("fish-1")?.model)
    }

    @Test
    fun `engine write rolls back atomically when transaction revision bump fails`() = runBlocking {
        val repo = repository()
        repo.upsert(engine())
        insertCloudVoice("fish-1", revision = 2L)
        // 用 SQLite trigger 让事务内的 revision bump UPDATE 失败，验证引擎写入一起回滚（不引入 MockK/Koin）。
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_cloud_voice_bump BEFORE UPDATE ON read_aloud_voices " +
                "BEGIN SELECT RAISE(ABORT, 'bump failed'); END",
        )

        val error = runCatching {
            repo.upsert(engine(model = "s3-pro", baseUrl = "https://proxy.example.com"))
        }.exceptionOrNull()
        assertNotNull("bump failure must propagate", error)

        assertEquals(2L, revisionOf("voice-fish-1"))
        val unchanged = repo.get("fish-1")
        assertEquals("s3-pro-free", unchanged?.model)
        assertEquals("https://api.fish.audio", unchanged?.baseUrl)
    }

    @Test
    fun `first insert does not bump and other engines voices untouched`() = runBlocking {
        val repo = repository()
        insertCloudVoice("fish-1", revision = 5L)
        insertCloudVoice("other", revision = 7L)

        // 首次创建引擎没有旧配置可比，不应误 bump。
        repo.upsert(engine())
        assertEquals(5L, revisionOf("voice-fish-1"))
        assertEquals(7L, revisionOf("voice-other"))

        repo.upsert(engine(model = "s3-pro"))
        assertEquals(6L, revisionOf("voice-fish-1"))
        assertEquals(7L, revisionOf("voice-other"))
    }
}
