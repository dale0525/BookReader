package io.legado.app.data.repository

import android.app.Application
import io.legado.app.constant.PreferKey
import io.legado.app.data.dao.AiProfileDao
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskType
import io.legado.app.help.config.AppConfigStore
import io.legado.app.utils.GSON
import io.legado.app.domain.model.AiGenerationParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AnalyzeSpeechLegacyMigrationTest {

    private val providers = mutableMapOf<String, AiProviderProfile>()
    private val models = mutableMapOf<String, AiModelProfile>()
    private val presets = mutableMapOf<String, AiTaskPreset>()
    private var failInsertPreset = false
    private var holdConcurrentAnalyzeReads = false
    private var firstAnalyzeReadEntered = CountDownLatch(1)
    private var secondAnalyzeReadEntered = CountDownLatch(1)
    private var firstMigrationCleared = CountDownLatch(1)
    private val analyzeReadCounter = AtomicInteger(0)
    private val analyzeMigrationWrites = AtomicInteger(0)

    private val dao = Proxy.newProxyInstance(
        AiProfileDao::class.java.classLoader,
        arrayOf(AiProfileDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "observeProviders" -> flowOf(providers.values.toList())
            "observeModels" -> flowOf(models.values.toList())
            "observePresets" -> flowOf(presets.values.toList())
            "getProvider" -> providers[args[0] as String]
            "getModel" -> models[args[0] as String]
            "getModelsByProvider" -> models.values.filter { it.providerId == args[0] }
            "getPreset" -> presets[args[0] as String]
            "getDefaultPreset" -> {
                val taskType = args[0] as String
                val found = presets.values
                    .filter { it.taskType == taskType && it.enabled }
                    .sortedWith(compareByDescending<AiTaskPreset> { it.isDefault }.thenBy { it.sortNumber })
                    .firstOrNull()
                if (holdConcurrentAnalyzeReads && taskType == AiTaskType.ANALYZE_SPEECH) {
                    when (analyzeReadCounter.incrementAndGet()) {
                        1 -> {
                            firstAnalyzeReadEntered.countDown()
                            secondAnalyzeReadEntered.await(300, TimeUnit.MILLISECONDS)
                        }
                        2 -> {
                            secondAnalyzeReadEntered.countDown()
                            firstMigrationCleared.await(2, TimeUnit.SECONDS)
                        }
                    }
                }
                found
            }
            "insertProvider" -> {
                val value = args[0] as AiProviderProfile
                providers[value.id] = value
                Unit
            }
            "insertModel" -> {
                val value = args[0] as AiModelProfile
                models[value.id] = value
                Unit
            }
            "insertPreset" -> {
                if (failInsertPreset) error("serialized DB write failed")
                val value = args[0] as AiTaskPreset
                presets[value.id] = value
                if (holdConcurrentAnalyzeReads && value.taskType == AiTaskType.ANALYZE_SPEECH) {
                    analyzeMigrationWrites.incrementAndGet()
                }
                Unit
            }
            "updateProvider" -> {
                val value = args[0] as AiProviderProfile
                providers[value.id] = value
                Unit
            }
            "updateModel" -> {
                val value = args[0] as AiModelProfile
                models[value.id] = value
                Unit
            }
            "updatePreset" -> {
                val value = args[0] as AiTaskPreset
                presets[value.id] = value
                Unit
            }
            "deleteProvider" -> { providers.remove(args[0] as String); Unit }
            "deleteModel" -> { models.remove(args[0] as String); Unit }
            "deleteModelsByProvider" -> {
                models.values.filter { it.providerId == args[0] }.forEach { models.remove(it.id) }
                Unit
            }
            "countProviders" -> providers.size
            else -> error("Unexpected DAO operation: ${method.name}")
        }
    } as AiProfileDao

    private val repository = AiProfileRepository(dao)

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
    }

    @Test
    fun `legacy speech reasoning key is cleared only after successful preset write`() = runBlocking {
        AppConfigStore.putAllAndAwait(mapOf(PreferKey.speechAnalysisReasoningLevel to "high"))
        val provider = repository.saveProvider(
            AiProviderDraft(
                providerName = "Test",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.invalid/v1",
                apiKey = "key",
            ),
        )
        val model = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Thinking",
                modelId = "thinking-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        repository.setDefaultModel(model.id)
        // setDefaultModel 创建默认 ANALYZE_SPEECH 时已经完成一次迁移；重新种下旧键模拟升级中断
        AppConfigStore.putAllAndAwait(mapOf(PreferKey.speechAnalysisReasoningLevel to "high"))

        failInsertPreset = true
        val failure = runCatching {
            repository.saveTaskPreset(
                taskType = AiTaskType.ANALYZE_SPEECH,
                promptTemplate = "提示词",
                temperature = 0.1f,
                maxOutputTokens = 800,
                reasoningLevel = null,
            )
        }
        assertTrue(failure.isFailure)
        assertEquals("high", AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel))

        failInsertPreset = false
        repository.saveTaskPreset(
            taskType = AiTaskType.ANALYZE_SPEECH,
            promptTemplate = "提示词",
            temperature = 0.1f,
            maxOutputTokens = 800,
            reasoningLevel = AiReasoningLevel.AUTO,
        )
        val deadline = System.nanoTime() + 3_000_000_000L
        while (AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel) != null &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(10)
        }
        assertEquals(null, AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel))
        val raw = GSON.fromJson(
            presets.values.first { it.taskType == AiTaskType.ANALYZE_SPEECH }.paramsJson,
            AiGenerationParams::class.java,
        )
        assertEquals(AiReasoningLevel.AUTO, raw.reasoningLevel)
    }

    @Test
    fun `legacy explicit auto stays explicit auto and inherits model default`() = runBlocking {
        AppConfigStore.putAllAndAwait(mapOf(PreferKey.speechAnalysisReasoningLevel to "auto"))
        val provider = repository.saveProvider(
            AiProviderDraft(
                providerName = "Test",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.invalid/v1",
                apiKey = "key",
            ),
        )
        val model = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Thinking",
                modelId = "thinking-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        val now = System.currentTimeMillis()
        presets["default_analyze_speech"] = AiTaskPreset(
            id = "default_analyze_speech",
            taskType = AiTaskType.ANALYZE_SPEECH,
            name = "Default Read-aloud Analysis",
            modelProfileId = model.id,
            promptTemplate = "",
            paramsJson = GSON.toJson(
                AiGenerationParams(
                    reasoningLevel = AiReasoningLevel.AUTO,
                    reasoningLevelExplicit = false,
                )
            ),
            isDefault = true,
            createdAt = now,
            updatedAt = now,
        )

        val config = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)

        assertTrue(config != null)
        assertEquals(AiReasoningLevel.AUTO, config!!.presetReasoningLevel)
        assertEquals(AiReasoningLevel.HIGH, config.params.reasoningLevel)
        val raw = GSON.fromJson(
            presets.getValue("default_analyze_speech").paramsJson,
            AiGenerationParams::class.java,
        )
        assertEquals(AiReasoningLevel.AUTO, raw.reasoningLevel)
        assertTrue(raw.reasoningLevelExplicit)
        assertEquals(null, AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel))
    }

    @Test
    fun `concurrent first reads serialize migration without overwriting high with off`() = runBlocking {
        AppConfigStore.putAllAndAwait(mapOf(PreferKey.speechAnalysisReasoningLevel to "high"))
        val provider = repository.saveProvider(
            AiProviderDraft(
                providerName = "Test",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.invalid/v1",
                apiKey = "key",
            ),
        )
        val model = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Thinking",
                modelId = "thinking-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        val now = System.currentTimeMillis()
        presets["default_analyze_speech"] = AiTaskPreset(
            id = "default_analyze_speech",
            taskType = AiTaskType.ANALYZE_SPEECH,
            name = "Default Read-aloud Analysis",
            modelProfileId = model.id,
            promptTemplate = "",
            paramsJson = GSON.toJson(
                AiGenerationParams(
                    reasoningLevel = AiReasoningLevel.AUTO,
                    reasoningLevelExplicit = false,
                )
            ),
            isDefault = true,
            createdAt = now,
            updatedAt = now,
        )
        holdConcurrentAnalyzeReads = true
        firstAnalyzeReadEntered = CountDownLatch(1)
        secondAnalyzeReadEntered = CountDownLatch(1)
        firstMigrationCleared = CountDownLatch(1)
        analyzeReadCounter.set(0)
        analyzeMigrationWrites.set(0)

        val results = runBlocking {
            val first = async(Dispatchers.Default) {
                val result = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)
                val deadline = System.nanoTime() + 2_000_000_000L
                while (AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel) != null &&
                    System.nanoTime() < deadline
                ) {
                    Thread.sleep(10)
                }
                firstMigrationCleared.countDown()
                result
            }
            val second = async(Dispatchers.Default) {
                repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)
            }
            awaitAll(first, second)
        }

        assertTrue(results.all { it != null })
        assertTrue(results.all { it!!.params.reasoningLevel == AiReasoningLevel.HIGH })
        assertEquals(2, analyzeReadCounter.get())
        assertEquals(1, analyzeMigrationWrites.get())
        val raw = GSON.fromJson(
            presets.getValue("default_analyze_speech").paramsJson,
            AiGenerationParams::class.java,
        )
        assertEquals(AiReasoningLevel.HIGH, raw.reasoningLevel)
        assertTrue(raw.reasoningLevelExplicit)
        assertEquals(null, AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel))
    }
}
