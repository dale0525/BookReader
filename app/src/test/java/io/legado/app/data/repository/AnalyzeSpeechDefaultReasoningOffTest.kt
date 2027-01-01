package io.legado.app.data.repository

import io.legado.app.data.dao.AiProfileDao
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.usecase.speechAnalysisParams
import io.legado.app.utils.GSON
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.lang.reflect.Proxy

class AnalyzeSpeechDefaultReasoningOffTest {

    private val providers = mutableMapOf<String, AiProviderProfile>()
    private val models = mutableMapOf<String, AiModelProfile>()
    private val presets = mutableMapOf<String, AiTaskPreset>()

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
            "getDefaultPreset" -> presets.values
                .filter { it.taskType == args[0] && it.enabled }
                .sortedWith(compareByDescending<AiTaskPreset> { it.isDefault }.thenBy { it.sortNumber })
                .firstOrNull()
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
                val value = args[0] as AiTaskPreset
                presets[value.id] = value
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

    @Test
    fun `analyze speech preset defaults reasoning off even when model defaults high`() = runBlocking {
        val provider = repository.saveProvider(
            AiProviderDraft(providerName = "Test", protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://example.invalid/v1", apiKey = "key"),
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
        val preset = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)

        assertNotNull(preset)
        assertEquals(AiReasoningLevel.OFF, preset!!.params.reasoningLevel)
        assertEquals(AiReasoningLevel.HIGH, preset.model.defaultParams.reasoningLevel)
        assertEquals(AiReasoningLevel.OFF, speechAnalysisParams(preset).reasoningLevel)
        val rawPreset = presets.values.first { it.taskType == AiTaskType.ANALYZE_SPEECH }
        assertEquals(
            AiReasoningLevel.OFF,
            GSON.fromJson(rawPreset.paramsJson, AiGenerationParams::class.java).reasoningLevel,
        )
    }

    @Test
    fun `changing default model does not override explicit analyze speech reasoning`() = runBlocking {
        val provider = repository.saveProvider(
            AiProviderDraft(providerName = "Test", protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://example.invalid/v1", apiKey = "key"),
        )
        val first = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "First",
                modelId = "first-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        repository.setDefaultModel(first.id)
        repository.saveTaskPreset(
            taskType = AiTaskType.ANALYZE_SPEECH,
            promptTemplate = "自定义分析提示词",
            temperature = 0.1f,
            maxOutputTokens = 800,
            reasoningLevel = AiReasoningLevel.LOW,
        )

        val second = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Second",
                modelId = "second-model",
                reasoningLevel = AiReasoningLevel.MAX,
            ),
        )
        repository.setDefaultModel(second.id)
        val preset = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)!!

        assertEquals(AiReasoningLevel.LOW, preset.params.reasoningLevel)
        assertEquals("自定义分析提示词", preset.promptTemplate)
        assertEquals(second.id, preset.model.id)
    }


    @Test
    fun `existing analyze preset with auto reasoning migrates to off instead of model high`() = runBlocking {
        val provider = repository.saveProvider(
            AiProviderDraft(providerName = "Test", protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://example.invalid/v1", apiKey = "key"),
        )
        val model = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Thinking",
                modelId = "thinking-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        presets["default_analyze_speech"] = AiTaskPreset(
            id = "default_analyze_speech",
            taskType = AiTaskType.ANALYZE_SPEECH,
            name = "Default Read-aloud Analysis",
            modelProfileId = model.id,
            promptTemplate = "",
            paramsJson = GSON.toJson(AiGenerationParams(reasoningLevel = AiReasoningLevel.AUTO)),
            isDefault = true,
        )

        val preset = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)!!

        assertEquals(AiReasoningLevel.OFF, preset.params.reasoningLevel)
        assertEquals(
            AiReasoningLevel.OFF,
            GSON.fromJson(presets.getValue("default_analyze_speech").paramsJson, AiGenerationParams::class.java).reasoningLevel,
        )
    }

    @Test
    fun `explicit auto for analyze speech inherits model default without freezing it`() = runBlocking {
        val provider = repository.saveProvider(
            AiProviderDraft(providerName = "Test", protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://example.invalid/v1", apiKey = "key"),
        )
        val high = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "High",
                modelId = "high-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        repository.setDefaultModel(high.id)
        repository.saveTaskPreset(
            taskType = AiTaskType.ANALYZE_SPEECH,
            promptTemplate = "提示词",
            temperature = 0.1f,
            maxOutputTokens = 800,
            reasoningLevel = AiReasoningLevel.AUTO,
        )
        val rawAuto = GSON.fromJson(
            presets.values.first { it.taskType == AiTaskType.ANALYZE_SPEECH }.paramsJson,
            AiGenerationParams::class.java,
        )
        assertEquals(AiReasoningLevel.AUTO, rawAuto.reasoningLevel)
        assertEquals(true, rawAuto.reasoningLevelExplicit)
        val first = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)!!
        assertEquals(AiReasoningLevel.AUTO, first.presetReasoningLevel)
        assertEquals(AiReasoningLevel.HIGH, first.params.reasoningLevel)
        assertEquals(AiReasoningLevel.HIGH, speechAnalysisParams(first).reasoningLevel)

        val low = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Low",
                modelId = "low-model",
                reasoningLevel = AiReasoningLevel.LOW,
            ),
        )
        repository.setDefaultModel(low.id)
        val second = repository.getTaskPreset(AiTaskType.ANALYZE_SPEECH)!!
        assertEquals(AiReasoningLevel.AUTO, second.presetReasoningLevel)
        assertEquals(AiReasoningLevel.LOW, second.params.reasoningLevel)
    }

    @Test
    fun `non analyze task prompt save keeps raw auto instead of merged model high`() = runBlocking {
        val provider = repository.saveProvider(
            AiProviderDraft(providerName = "Test", protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS, baseUrl = "https://example.invalid/v1", apiKey = "key"),
        )
        val high = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "High",
                modelId = "high-model",
                reasoningLevel = AiReasoningLevel.HIGH,
            ),
        )
        repository.setDefaultModel(high.id)
        repository.saveTaskPreset(
            taskType = AiTaskType.CLEAN_SELECTION,
            promptTemplate = "清洗提示词",
            temperature = 0.2f,
            maxOutputTokens = 500,
            reasoningLevel = null,
        )
        val raw = GSON.fromJson(
            presets.values.first { it.taskType == AiTaskType.CLEAN_SELECTION }.paramsJson,
            AiGenerationParams::class.java,
        )
        assertEquals(AiReasoningLevel.AUTO, raw.reasoningLevel)
        val first = repository.getTaskPreset(AiTaskType.CLEAN_SELECTION)!!
        assertEquals(AiReasoningLevel.AUTO, first.presetReasoningLevel)
        assertEquals(AiReasoningLevel.HIGH, first.params.reasoningLevel)

        val low = repository.saveModel(
            AiModelDraft(
                providerId = provider.id,
                modelName = "Low",
                modelId = "low-model",
                reasoningLevel = AiReasoningLevel.LOW,
            ),
        )
        repository.setDefaultModel(low.id)
        val second = repository.getTaskPreset(AiTaskType.CLEAN_SELECTION)!!
        assertEquals(AiReasoningLevel.AUTO, second.presetReasoningLevel)
        assertEquals(AiReasoningLevel.LOW, second.params.reasoningLevel)
    }

    @Test
    fun `legacy reasoning parser maps old settings value and ignores blank`() {
        assertEquals(AiReasoningLevel.HIGH, parseLegacySpeechAnalysisReasoningLevel("high"))
        assertEquals(AiReasoningLevel.OFF, parseLegacySpeechAnalysisReasoningLevel("off"))
        assertEquals(AiReasoningLevel.AUTO, parseLegacySpeechAnalysisReasoningLevel("auto"))
        assertEquals(null, parseLegacySpeechAnalysisReasoningLevel(null))
        assertEquals(null, parseLegacySpeechAnalysisReasoningLevel("  "))
    }
}
