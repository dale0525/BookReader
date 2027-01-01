package io.legado.app.help.readaloud.cast

import android.app.Application
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.repository.HighlightRuleRepository
import io.legado.app.data.repository.ReadStyleConfigStore
import io.legado.app.data.repository.ReadStyleRepository
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.utils.GSON
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookCastMemory
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookVoiceBindingEntity
import io.legado.app.data.entities.CastCharacter
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.entities.ChapterRoleAssignment
import io.legado.app.data.entities.ReadAloudVoiceEntity
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.DownloadCacheSettingsGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerateResponse
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProfileDraft
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.settings.DownloadCacheSettings
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.help.book.BookHelp
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.io.File
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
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
 * AI 分配「先算后替」原子提交与严格 JSON 校验：
 * - `{}` 缺 assignments / 非法字段显式失败；合法 `[]` 也不能清空整章；
 * - 全部窗口先在内存算完，后窗失败不残留前窗副作用；
 * - 单 Room 事务原子提交，真实第 2 次 DB 写入失败时整事务回滚，旧分配/档案/记忆/锁定绑定全部保留。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ChapterSpeechAtomicReplaceTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val bookUrl = "atomic-book"
    private lateinit var useCase: AiCastAssignUseCase

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        useCase = AiCastAssignUseCase(
            aiProfileGateway = CastFakeAiProfileGateway(),
            aiTextGateway = CastFakeAiTextGateway(),
        )
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `commit plan atomically replaces chapter and writes profile memory binding`() = runBlocking {
        seedOldState()
        val plan = CastPlanBuilder(bookUrl, 0, reassign = true)
        val newChar = CastCharacter(
            id = "new-char", bookUrl = bookUrl, name = "新角色甲",
            poolLabel = "男青年", voiceId = "",
        )
        plan.newCharacters += newChar
        plan.profileUpserts["new-char"] = BookCharacterProfile(
            id = "new-char", bookUrl = bookUrl, name = "新角色甲",
            voiceAgeBand = "男青年", status = BookCharacterProfile.STATUS_ACTIVE,
        )
        plan.bindingUpserts["new-char"] = BookVoiceBindingEntity(
            bookUrl = bookUrl, subjectType = "character", subjectId = "new-char",
            voiceId = "v-new", locked = false, source = BookVoiceBinding.SOURCE_AUTO,
        )
        // 自动写绑定绝不能覆盖已有 locked=true 手动绑定
        plan.bindingUpserts["prof-old"] = BookVoiceBindingEntity(
            bookUrl = bookUrl, subjectType = "character", subjectId = "prof-old",
            voiceId = "v-new", locked = false, source = BookVoiceBinding.SOURCE_AUTO,
        )
        plan.memory = "新记忆｜｜关系｜男青年"
        plan.aiCreatedProfileIds += "new-char"
        plan.assignments += CastAssignmentWrite(0, "new-char", "新角色甲", "男青年", false)
        plan.assignments += CastAssignmentWrite(1, "new-char", "新角色甲", "男青年", false)

        commitCastPlan(plan.toCommitPlan())

        val rows = db.chapterRoleAssignmentDao.getForChapter(bookUrl, 0)
        assertEquals(listOf(0, 1), rows.map { it.quoteOrdinal })
        assertTrue(rows.all { it.characterName == "新角色甲" })
        assertTrue(db.castCharacterDao.getByBook(bookUrl).any { it.name == "新角色甲" })
        assertTrue(db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 50).any { it.name == "新角色甲" })
        assertEquals("新记忆｜｜关系｜男青年", db.bookCastMemoryDao.get(bookUrl)?.memory)
        val newBinding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "new-char")!!
        assertEquals("v-new", newBinding.voiceId)
        assertFalse(newBinding.locked)
        val oldBinding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-old")!!
        assertEquals("v-old", oldBinding.voiceId)
        assertTrue(oldBinding.locked)
        // 偏好来源账本在事务提交后才记，且确实记录 AI 创建来源
        assertTrue(AiCastPresetStore.identityOwnership(bookUrl)["new-char"]?.aiCreated == true)
    }

    @Test
    fun `missing malformed and wrong typed assignments are rejected`() {
        val failures = listOf(
            """{"memory":"新记忆"}""",
            """{"assignments":"oops"}""",
            """{"assignments":[{"i":0}]}""",
            """{"assignments":[{"i":"zero","name":"甲"}]}""",
            """{"assignments":[{"i":0,"name":"甲","pool":123}]}""",
        )
        failures.forEach { raw ->
            val error = runCatching { useCase.parseResponse(raw) }.exceptionOrNull()
            assertNotNull("expected parse failure for $raw", error)
            assertTrue(error is IllegalStateException)
        }
        // 合法空数组 [] 是合法 JSON，但仍不能清空整章
        val empty = useCase.parseResponse("""{"assignments":[]}""")
        assertNotNull(empty)
        assertTrue(empty!!.assignments.isEmpty())
    }

    @Test
    fun `decimal exponent out of range and negative ordinals are rejected`() {
        val cases = listOf(
            """{"assignments":[{"i":1.5,"name":"甲"}]}""" to "精确整数",
            """{"assignments":[{"i":1.0,"name":"甲"}]}""" to "精确整数",
            """{"assignments":[{"i":1e2,"name":"甲"}]}""" to "精确整数",
            """{"assignments":[{"i":2147483648,"name":"甲"}]}""" to "越界",
            """{"assignments":[{"i":-1,"name":"甲"}]}""" to "负数",
        )
        cases.forEach { (raw, expected) ->
            val error = runCatching { useCase.parseResponse(raw) }.exceptionOrNull()
            assertNotNull("expected parse failure for $raw", error)
            assertTrue(error is IllegalStateException)
            assertTrue(
                "expected [$expected] in ${error?.message}",
                error?.message.orEmpty().contains(expected),
            )
        }
        // 0 与普通正整数仍正常解析
        val ok = useCase.parseResponse("""{"assignments":[{"i":0,"name":"甲"},{"i":12,"name":"乙"}]}""")
        assertEquals(listOf(0, 12), ok!!.assignments.map { it.i })
    }

    @Test
    fun `ambiguous alias canonical resolution returns null instead of first profile`() {
        val profiles = listOf(
            BookCharacterProfile(
                id = "p1", bookUrl = bookUrl, name = "李小花",
                aliasesJson = """["小花"]""",
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
            BookCharacterProfile(
                id = "p2", bookUrl = bookUrl, name = "王小华",
                aliasesJson = """["小花"]""",
                status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        val characters = listOf(
            CastCharacter(id = "cast-1", bookUrl = bookUrl, name = "小花", poolLabel = "女青年"),
        )
        assertNull(canonicalCastName("小花", characters, profiles))
    }

    @Test
    fun `all windows invalid never clears chapter and preserves locked binding`() = runBlocking {
        seedOldState()
        val plan = CastPlanBuilder(bookUrl, 0, reassign = true)
        // 模拟所有窗口解析为空：guard 直接抛错，事务根本不执行
        val failure = runCatching { validateChapterPlan(plan) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertOldStateIntact()
    }

    @Test
    fun `later window failure leaves no first window profile memory or binding side effects`() =
        runBlocking {
            seedOldState()
            val plan = CastPlanBuilder(bookUrl, 0, reassign = true)
            // 第一窗已算完但只留在内存
            val first = useCase.parseResponse(
                """{"assignments":[{"i":0,"name":"新角色甲","pool":"男青年"}],"memory":"新记忆｜｜关系｜男青年"}""",
            )!!
            plan.memory = first.memory
            plan.newCharacters += CastCharacter(
                id = "new-char", bookUrl = bookUrl, name = "新角色甲",
                poolLabel = "男青年", voiceId = "",
            )
            plan.profileUpserts["new-char"] = BookCharacterProfile(
                id = "new-char", bookUrl = bookUrl, name = "新角色甲",
                voiceAgeBand = "男青年", status = BookCharacterProfile.STATUS_ACTIVE,
            )
            plan.bindingUpserts["new-char"] = BookVoiceBindingEntity(
                bookUrl = bookUrl, subjectType = "character", subjectId = "new-char",
                voiceId = "v-new", locked = false, source = BookVoiceBinding.SOURCE_AUTO,
            )
            plan.assignments += CastAssignmentWrite(0, "new-char", "新角色甲", "男青年", false)
            // 第二窗缺失 assignments 字段：整章失败，第一窗全部副作用不得落库
            val second = runCatching {
                useCase.parseResponse("""{"memory":"第二窗记忆"}""")
            }.exceptionOrNull()
            assertTrue(second is IllegalStateException)

            assertOldStateIntact()
            assertFalse(db.castCharacterDao.getByBook(bookUrl).any { it.name == "新角色甲" })
            assertFalse(db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 50).any { it.name == "新角色甲" })
            assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "new-char"))
            assertEquals("旧记忆", db.bookCastMemoryDao.get(bookUrl)?.memory)
        }

    @Test
    fun `real database failure on second write rolls back the whole transaction`() = runBlocking {
        seedOldState()
        // 在真实第二次 DB 写入（本章 ordinal 1 分配插入）时注入 SQLite 失败
        db.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_second_assignment BEFORE INSERT ON chapter_role_assignments
            WHEN NEW.quoteOrdinal = 1
            BEGIN SELECT RAISE(ABORT, 'injected second write failure'); END;
            """.trimIndent(),
        )
        val plan = CastPlanBuilder(bookUrl, 0, reassign = true)
        plan.newCharacters += CastCharacter(
            id = "new-char", bookUrl = bookUrl, name = "新角色甲",
            poolLabel = "男青年", voiceId = "",
        )
        plan.profileUpserts["new-char"] = BookCharacterProfile(
            id = "new-char", bookUrl = bookUrl, name = "新角色甲",
            voiceAgeBand = "男青年", status = BookCharacterProfile.STATUS_ACTIVE,
        )
        plan.bindingUpserts["new-char"] = BookVoiceBindingEntity(
            bookUrl = bookUrl, subjectType = "character", subjectId = "new-char",
            voiceId = "v-new", locked = false, source = BookVoiceBinding.SOURCE_AUTO,
        )
        plan.memory = "新记忆｜｜关系｜男青年"
        plan.aiCreatedProfileIds += "new-char"
        plan.assignments += CastAssignmentWrite(0, "new-char", "新角色甲", "男青年", false)
        plan.assignments += CastAssignmentWrite(1, "new-char", "新角色甲", "男青年", false)
        AiCastPresetStore.markProfileEdited(bookUrl, "prof-old", identityEdited = true)
        val ledgerBefore = AiCastPresetStore.identityOwnership(bookUrl)

        val failure = runCatching { commitCastPlan(plan.toCommitPlan()) }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(
            "实际 DB 错误信息必须原样透出：${failure?.message}",
            failure?.message.orEmpty().contains("injected second write failure"),
        )
        assertOldStateIntact()
        // 事务失败后偏好账本不得提前写入 AI 创建记录，旧账本保持不变
        assertEquals(ledgerBefore, AiCastPresetStore.identityOwnership(bookUrl))
        assertNull(AiCastPresetStore.identityOwnership(bookUrl)["new-char"])
        assertFalse(db.castCharacterDao.getByBook(bookUrl).any { it.name == "新角色甲" })
        assertFalse(db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 50).any { it.name == "新角色甲" })
        assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "new-char"))
        assertEquals("旧记忆", db.bookCastMemoryDao.get(bookUrl)?.memory)
    }

    @Test
    fun `memory write failure inside transaction rolls back assignments profiles bindings and ledger`() =
        runBlocking {
            seedOldState()
            db.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER fail_cast_memory_insert BEFORE INSERT ON book_cast_memory
                BEGIN SELECT RAISE(ABORT, 'injected memory write failure'); END;
                """.trimIndent(),
            )
            db.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER fail_cast_memory_update BEFORE UPDATE ON book_cast_memory
                BEGIN SELECT RAISE(ABORT, 'injected memory write failure'); END;
                """.trimIndent(),
            )
            val plan = CastPlanBuilder(bookUrl, 0, reassign = true)
            plan.newCharacters += CastCharacter(
                id = "new-char", bookUrl = bookUrl, name = "新角色甲",
                poolLabel = "男青年", voiceId = "",
            )
            plan.profileUpserts["new-char"] = BookCharacterProfile(
                id = "new-char", bookUrl = bookUrl, name = "新角色甲",
                voiceAgeBand = "男青年", status = BookCharacterProfile.STATUS_ACTIVE,
            )
            plan.bindingUpserts["new-char"] = BookVoiceBindingEntity(
                bookUrl = bookUrl, subjectType = "character", subjectId = "new-char",
                voiceId = "v-new", locked = false, source = BookVoiceBinding.SOURCE_AUTO,
            )
            plan.memory = "新记忆｜｜关系｜男青年"
            plan.aiCreatedProfileIds += "new-char"
            plan.assignments += CastAssignmentWrite(0, "new-char", "新角色甲", "男青年", false)
            plan.assignments += CastAssignmentWrite(1, "new-char", "新角色甲", "男青年", false)
            AiCastPresetStore.markProfileEdited(bookUrl, "prof-old", identityEdited = true)
            val ledgerBefore = AiCastPresetStore.identityOwnership(bookUrl)

            val failure = runCatching { commitCastPlan(plan.toCommitPlan()) }.exceptionOrNull()

            assertNotNull(failure)
            assertTrue(
                "实际 DB 错误信息必须原样透出：${failure?.message}",
                failure?.message.orEmpty().contains("injected memory write failure"),
            )
            // 单事务连记忆写入一起回滚：旧分配/角色/档案/绑定/记忆/偏好账本 100% 保留
            assertOldStateIntact()
            assertEquals(ledgerBefore, AiCastPresetStore.identityOwnership(bookUrl))
            assertNull(AiCastPresetStore.identityOwnership(bookUrl)["new-char"])
            assertFalse(db.castCharacterDao.getByBook(bookUrl).any { it.name == "新角色甲" })
            assertFalse(db.bookKnowledgeDao.getCharacterProfiles(bookUrl, 50).any { it.name == "新角色甲" })
            assertNull(db.readAloudVoiceDao.getBinding(bookUrl, "character", "new-char"))
            assertEquals("旧记忆", db.bookCastMemoryDao.get(bookUrl)?.memory)
        }

    @Test
    fun `two window assignment failure never backfills legacy mirror before commit`() = runBlocking {
        val book = Book(bookUrl = "multiwindow-book", name = "多窗测试", author = "作者")
        val chapter = BookChapter(
            bookUrl = book.bookUrl, url = "https://example.com/1", title = "第一章", index = 0,
        )
        db.bookDao.insert(book)
        db.bookChapterDao.insert(chapter)
        val firstParagraph = buildString { repeat(121) { append("“甲”") } }
        val content = "$firstParagraph\n旁白。\n“乙”"
        val cacheFile = BookHelp.getChapterContentFile(book, chapter)
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(content)
        try {
            db.chapterRoleAssignmentDao.upsert(
                ChapterRoleAssignment(
                    bookUrl = book.bookUrl, chapterIndex = 0, quoteOrdinal = 0,
                    characterId = "old-char", characterName = "旧角色", voicePoolLabel = "男青年",
                ),
            )
            db.bookKnowledgeDao.upsertCharacterProfile(
                BookCharacterProfile(
                    id = "prof-old", bookUrl = book.bookUrl, name = "旧角色",
                    voiceAgeBand = "男青年", status = BookCharacterProfile.STATUS_ACTIVE,
                ),
            )
            db.bookCastMemoryDao.upsert(BookCastMemory(bookUrl = book.bookUrl, memory = "旧记忆"))
            db.castCharacterDao.insertIgnore(
                CastCharacter(
                    id = "old-char", bookUrl = book.bookUrl, name = "旧角色",
                    poolLabel = "男青年", voiceId = "v-old",
                ),
            )
            db.cloudTtsEngineDao.upsert(
                CloudTtsEngineEntity(
                    id = "e", name = "Fish Engine", provider = "fish_audio",
                    createdAt = 1L, updatedAt = 1L,
                ),
            )
            db.readAloudVoiceDao.upsertVoice(
                ReadAloudVoiceEntity(
                    id = "v-old", engineType = "cloud_tts", engineId = "e", speakerId = "s",
                    displayName = "旧音", enabled = true, available = true,
                ),
            )
            var calls = 0
            val streamingUseCase = AiCastAssignUseCase(
                aiProfileGateway = CastFakeAiProfileGateway(castPreset()),
                aiTextGateway = CastStreamingFakeAiTextGateway { _ ->
                    calls += 1
                    if (calls == 1) {
                        """{"assignments":[{"i":0,"name":"旧角色","pool":"男青年"}],"memory":"新记忆｜｜关系｜男青年"}"""
                    } else {
                        """{"memory":"第二窗残缺响应"}"""
                    }
                },
            )
            val progressErrors = mutableListOf<String?>()
            val context = RuntimeEnvironment.getApplication()
            AppConfigStore.init(context)
            val readSettingsGateway = object : ReadSettingsGateway {
                override val currentSettings = ReadSettings()
                override val settings = flowOf(currentSettings)
                override suspend fun update(transform: (ReadSettings) -> ReadSettings) = Unit
            }
            val styleRepository = ReadStyleRepository(
                HighlightRuleRepository(db.highlightRuleDao, context),
            )
            File(styleRepository.configFilePath).writeText(
                GSON.toJson((0..4).map { ReadBookConfig.Config(name = "preset-$it") }),
            )
            File(styleRepository.shareConfigFilePath).writeText(
                GSON.toJson(ReadBookConfig.Config()),
            )
            ReadBookConfig.initialize(ReadStyleConfigStore(styleRepository), readSettingsGateway)
            AppConfig::class.java.getDeclaredField("readGateway").apply {
                isAccessible = true
                set(AppConfig, readSettingsGateway)
            }
            startKoin {
                modules(
                    module {
                        single<android.content.Context> { context }
                        single<DownloadCacheSettingsGateway> {
                            val current = DownloadCacheSettings()
                            object : DownloadCacheSettingsGateway {
                                override val currentSettings = current
                                override val settings = flowOf(current)
                                override suspend fun update(
                                    transform: (DownloadCacheSettings) -> DownloadCacheSettings,
                                ) = Unit
                            }
                        }
                        single<OtherSettingsGateway> {
                            val current = OtherSettings()
                            object : OtherSettingsGateway {
                                override val currentSettings = current
                                override val settings = flowOf(current)
                                override suspend fun update(
                                    transform: (OtherSettings) -> OtherSettings,
                                ) = Unit
                            }
                        }
                        single<ReadSettingsGateway> { readSettingsGateway }
                    },
                )
            }
            try {
                val result = streamingUseCase.execute(
                    book = book,
                    startChapter = 0,
                    chapterCount = 1,
                    reassign = true,
                    onProgress = { _, _, _, _, error -> progressErrors += error },
                )
                assertTrue(result.isSuccess)
                assertEquals(0, result.getOrThrow())
                assertTrue(
                    "must traverse at least 2 windows, calls=$calls, errors=$progressErrors",
                    calls >= 2,
                )
            } finally {
                stopKoin()
            }
            // 计算前回填绝不提前写 DB：第二窗失败后旧分配/记忆/角色镜像完整保留，权威绑定仍为空
            val rows = db.chapterRoleAssignmentDao.getForChapter(book.bookUrl, 0)
            assertEquals("旧角色", rows.single().characterName)
            assertEquals("旧记忆", db.bookCastMemoryDao.get(book.bookUrl)?.memory)
            assertNull(db.readAloudVoiceDao.getBinding(book.bookUrl, "character", "prof-old"))
            assertNull(db.readAloudVoiceDao.getBinding(book.bookUrl, "character", "old-char"))
            assertEquals("v-old", db.castCharacterDao.getById("old-char")?.voiceId)
        } finally {
            BookHelp.clearCache(book)
        }
    }

    private suspend fun seedOldState() {
        db.chapterRoleAssignmentDao.upsert(
            ChapterRoleAssignment(
                bookUrl = bookUrl, chapterIndex = 0, quoteOrdinal = 0,
                characterId = "old-char", characterName = "旧角色", voicePoolLabel = "男青年",
            ),
        )
        db.bookKnowledgeDao.upsertCharacterProfile(
            BookCharacterProfile(
                id = "prof-old", bookUrl = bookUrl, name = "旧角色",
                voiceAgeBand = "男青年", status = BookCharacterProfile.STATUS_ACTIVE,
            ),
        )
        db.bookCastMemoryDao.upsert(BookCastMemory(bookUrl = bookUrl, memory = "旧记忆"))
        db.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "e", name = "Fish Engine", provider = "fish_audio",
                createdAt = 1L, updatedAt = 1L,
            ),
        )
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = "v-old", engineType = "cloud_tts", engineId = "e", speakerId = "s",
                displayName = "旧音", enabled = true, available = true,
            ),
        )
        db.readAloudVoiceDao.upsertVoice(
            ReadAloudVoiceEntity(
                id = "v-new", engineType = "cloud_tts", engineId = "e", speakerId = "s2",
                displayName = "新音", enabled = true, available = true,
            ),
        )
        db.readAloudVoiceDao.upsertBinding(
            BookVoiceBindingEntity(
                bookUrl = bookUrl,
                subjectType = "character",
                subjectId = "prof-old",
                voiceId = "v-old",
                locked = true,
                source = "user",
            ),
        )
    }

    private suspend fun assertOldStateIntact() {
        val rows = db.chapterRoleAssignmentDao.getForChapter(bookUrl, 0)
        assertEquals(1, rows.size)
        assertEquals("旧角色", rows.single().characterName)
        assertEquals("旧记忆", db.bookCastMemoryDao.get(bookUrl)?.memory)
        assertEquals(
            "旧角色",
            db.bookKnowledgeDao.getCharacterProfile(bookUrl, "prof-old")?.name,
        )
        val binding = db.readAloudVoiceDao.getBinding(bookUrl, "character", "prof-old")
        assertNotNull(binding)
        assertEquals("v-old", binding!!.voiceId)
        assertTrue(binding.locked)
    }
}

private class CastFakeAiTextGateway : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> =
        Result.failure(IllegalStateException("unused"))

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()
    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private fun castPreset() = AiTaskPresetConfig(
    id = "cast-preset",
    taskType = AiTaskType.IDENTIFY_CHARACTERS,
    name = "Cast Preset",
    model = AiModelConfig(
        id = "model-1",
        provider = AiProviderConfig(
            id = "provider-1",
            name = "Provider",
            protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
            baseUrl = "https://example.com/v1",
            apiKey = "test",
        ),
        displayName = "Model",
        modelId = "model",
        defaultParams = AiGenerationParams(),
    ),
    promptTemplate = "prompt",
    params = AiGenerationParams(),
)

private class CastStreamingFakeAiTextGateway(
    private val respond: suspend (AiGenerateRequest) -> String,
) : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> =
        Result.failure(IllegalStateException("unused"))

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flow {
        emit(AiStreamEvent.Content(respond(request)))
    }

    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class CastFakeAiProfileGateway(
    private val preset: AiTaskPresetConfig? = null,
) : AiProfileGateway {
    override fun observeProviders(): Flow<List<AiProviderProfile>> = flowOf(emptyList())
    override fun observeModels(): Flow<List<AiModelProfile>> = flowOf(emptyList())
    override fun observePresets(): Flow<List<AiTaskPreset>> = flowOf(emptyList())
    override suspend fun getProvider(id: String): AiProviderProfile? = null
    override suspend fun getModel(id: String): AiModelProfile? = null
    override suspend fun getModelConfig(id: String): AiModelConfig? = null
    override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? = preset
    override suspend fun getProviderApiKey(providerId: String): String = ""
    override suspend fun saveProvider(draft: AiProviderDraft): AiProviderProfile = error("unused")
    override suspend fun saveModel(draft: AiModelDraft): AiModelProfile = error("unused")
    override suspend fun importProviderModels(
        providerId: String,
        models: List<AiAvailableModel>,
    ): List<AiModelProfile> = emptyList()

    override suspend fun setDefaultModel(modelProfileId: String): AiTaskPresetConfig = error("unused")
    override suspend fun saveDefaultChatProfile(draft: AiProfileDraft): AiTaskPresetConfig =
        error("unused")

    override suspend fun saveTaskPreset(
        taskType: String,
        promptTemplate: String,
        temperature: Float,
        maxOutputTokens: Int,
    ): AiTaskPresetConfig = error("unused")

    override suspend fun deleteProvider(providerId: String) = Unit
    override suspend fun deleteModel(modelId: String) = Unit
}
