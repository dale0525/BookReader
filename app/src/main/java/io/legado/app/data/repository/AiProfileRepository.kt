package io.legado.app.data.repository

import io.legado.app.constant.PreferKey
import io.legado.app.data.dao.AiProfileDao
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiImageModels
import io.legado.app.domain.model.AiModelRegistry
import io.legado.app.domain.model.AiProfileDraft
import io.legado.app.domain.model.AiPromptTemplate
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskRuntimeOptions
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.AiGenerationConstants
import io.legado.app.help.config.AppConfigStore
import io.legado.app.utils.GSON
import io.legado.app.utils.nameUuidFromBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

class AiProfileRepository(
    private val aiProfileDao: AiProfileDao
) : AiProfileGateway {

    /** 串行化 ANALYZE_SPEECH 预设迁移与旧键清理，防止并发首读用 OFF 覆盖已迁移的 HIGH/AUTO。 */
    private val analyzeSpeechMigrationMutex = Mutex()

    override fun observeProviders(): Flow<List<AiProviderProfile>> = aiProfileDao.observeProviders()

    override fun observeModels(): Flow<List<AiModelProfile>> = aiProfileDao.observeModels()

    override fun observePresets(): Flow<List<AiTaskPreset>> = aiProfileDao.observePresets()

    override suspend fun getProvider(id: String): AiProviderProfile? = withContext(Dispatchers.IO) {
        aiProfileDao.getProvider(id)
    }

    override suspend fun getModel(id: String): AiModelProfile? = withContext(Dispatchers.IO) {
        aiProfileDao.getModel(id)
    }

    override suspend fun getModelConfig(id: String): AiModelConfig? = withContext(Dispatchers.IO) {
        val model = aiProfileDao.getModel(id)?.takeIf { it.enabled } ?: return@withContext null
        val provider = aiProfileDao.getProvider(model.providerId)?.takeIf { it.enabled } ?: return@withContext null
        model.toConfig(provider)
    }

    override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? = withContext(Dispatchers.IO) {
        if (taskType == AiTaskType.ANALYZE_SPEECH) {
            analyzeSpeechMigrationMutex.withLock {
                // 进入锁后重读最新预设与旧键，串行化并发首读，绝不基于过期快照覆盖已有迁移结果。
                val existing = aiProfileDao.getDefaultPreset(taskType)
                if (existing != null) {
                    return@withLock existing.migrateAnalyzeSpeechReasoning()
                        .followCurrentDefaultModel()
                        .toConfig()
                }
                val chat = aiProfileDao.getPreset(DEFAULT_CHAT_PRESET_ID)
                    ?: aiProfileDao.getDefaultPreset(AiTaskType.CHAT)
                    ?: return@withLock null
                val legacy = readLegacySpeechAnalysisReasoningLevel()
                val now = System.currentTimeMillis()
                val preset = AiTaskPreset(
                    id = DEFAULT_ANALYZE_SPEECH_PRESET_ID,
                    taskType = AiTaskType.ANALYZE_SPEECH,
                    name = "Default Read-aloud Analysis",
                    modelProfileId = chat.modelProfileId,
                    promptTemplate = "",
                    paramsJson = GSON.toJson(
                        AiGenerationParams(
                            reasoningLevel = legacy ?: AiReasoningLevel.OFF,
                            reasoningLevelExplicit = true,
                        )
                    ),
                    isDefault = true,
                    createdAt = now,
                    updatedAt = now
                )
                aiProfileDao.insertPreset(preset)
                clearLegacySpeechAnalysisReasoningLevel()
                preset.toConfig()
            }
        } else {
            aiProfileDao.getDefaultPreset(taskType)?.followCurrentDefaultModel()?.toConfig()
        }
    }

    /**
     * 旧版朗读设置的 `speechAnalysisReasoningLevel` 一次性并入 ANALYZE_SPEECH 任务预设：
     * 预设仍是 AUTO/缺省时采用旧值（无旧值则 OFF）；旧设置显式 `auto` 保留为显式 AUTO，
     * 已有显式档位时旧值直接丢弃。调用方必须持有 [analyzeSpeechMigrationMutex]。
     */
    private suspend fun AiTaskPreset.migrateAnalyzeSpeechReasoning(): AiTaskPreset {
        val params = parseParams(paramsJson)
        if (params.reasoningLevel != AiReasoningLevel.AUTO || params.reasoningLevelExplicit) {
            return this
        }
        val legacy = readLegacySpeechAnalysisReasoningLevel()
        val effective = legacy ?: AiReasoningLevel.OFF
        val updated = copy(
            paramsJson = GSON.toJson(
                params.copy(
                    reasoningLevel = effective,
                    reasoningLevelExplicit = true,
                )
            ),
            updatedAt = System.currentTimeMillis(),
        )
        aiProfileDao.insertPreset(updated)
        clearLegacySpeechAnalysisReasoningLevel()
        return updated
    }

    /**
     * 「我选的 AI」是一个全局选择：只有摘要 / 对话这两行有界面会写模型，
     * 其余任务类型（分配角色、场景分配、人物识别、语音精炼、选中清洗、书架自动分组、文本工厂…）
     * 的行是第一次落库时快照的模型，之后没人再改 —— 用户换了默认 AI 却还在调旧的。
     * 读的时候顺手跟当前默认对齐并写回去，老数据不用重新设一次默认才生效。
     */
    private suspend fun AiTaskPreset.followCurrentDefaultModel(): AiTaskPreset {
        if (id == DEFAULT_SUMMARY_PRESET_ID || id == DEFAULT_CHAT_PRESET_ID) {
            return this
        }
        val current = aiProfileDao.getPreset(DEFAULT_CHAT_PRESET_ID)?.modelProfileId.orEmpty()
        if (current.isEmpty() || modelProfileId == current) return this
        val updated = copy(modelProfileId = current, updatedAt = System.currentTimeMillis())
        aiProfileDao.insertPreset(updated)
        return updated
    }

    override suspend fun getProviderApiKey(providerId: String): String = withContext(Dispatchers.IO) {
        aiProfileDao.getProvider(providerId)
            ?.apiKey
            .orEmpty()
    }

    override suspend fun saveProvider(draft: AiProviderDraft): AiProviderProfile = withContext(Dispatchers.IO) {
        require(draft.providerName.isNotBlank()) { "Provider name is required" }
        require(draft.baseUrl.isNotBlank()) { "Base URL is required" }

        val providerId = draft.providerId?.takeIf { it.isNotBlank() } ?: newId("provider")
        val existingProvider = aiProfileDao.getProvider(providerId)
        val apiKey = draft.apiKey.ifBlank { existingProvider?.apiKey.orEmpty() }
        val now = System.currentTimeMillis()
        val provider = AiProviderProfile(
            id = providerId,
            name = draft.providerName,
            protocol = draft.protocol,
            baseUrl = draft.baseUrl,
            modelsUrl = draft.modelsUrl?.takeIf { it.isNotBlank() },
            apiKey = apiKey,
            authType = existingProvider?.authType ?: AiProviderProfile.AUTH_TYPE_BEARER,
            secretRef = existingProvider?.secretRef,
            headersJson = existingProvider?.headersJson,
            chatPath = existingProvider?.chatPath,
            responsesPath = existingProvider?.responsesPath,
            messagesPath = existingProvider?.messagesPath,
            modelsPath = existingProvider?.modelsPath,
            customHeadersJson = draft.customHeaders.toHeadersJson(),
            enabled = existingProvider?.enabled ?: true,
            createdAt = existingProvider?.createdAt ?: now,
            updatedAt = now
        )
        aiProfileDao.insertProvider(provider)
        provider
    }

    override suspend fun saveModel(draft: AiModelDraft): AiModelProfile = withContext(Dispatchers.IO) {
        require(draft.providerId.isNotBlank()) { "Provider is required" }
        require(draft.modelId.isNotBlank()) { "Model is required" }

        val existingProvider = aiProfileDao.getProvider(draft.providerId)
        require(existingProvider != null) { "Provider is required" }
        val modelProfileId = draft.modelProfileId?.takeIf { it.isNotBlank() } ?: stableModelId(
            providerId = draft.providerId,
            modelId = draft.modelId
        )
        val existingModel = aiProfileDao.getModel(modelProfileId)
        val now = System.currentTimeMillis()
        val params = AiGenerationParams(
            temperature = draft.temperature,
            reasoningLevel = draft.reasoningLevel
        )
        val model = AiModelProfile(
            id = modelProfileId,
            providerId = draft.providerId,
            displayName = draft.modelName.ifBlank { draft.modelId },
            modelId = draft.modelId,
            contextWindow = draft.contextWindow,
            maxOutputTokens = draft.maxOutputTokens,
            capabilities = draft.capabilities?.plus(AiImageModels.EXPLICIT_CAPABILITIES)?.joinToString(",")
                ?: existingModel?.takeIf { it.modelId == draft.modelId }?.capabilities
                ?: if (existingProvider.protocol in AiProtocol.imageProtocols && AiImageModels.inferCapabilities(draft.modelId) == null)
                    (AiImageModels.outputCapabilities + io.legado.app.domain.model.AiCapability.VISION).joinToString(",")
                else mergeCapabilities(existingModel?.capabilities, draft.modelId),
            defaultParamsJson = GSON.toJson(params),
            enabled = existingModel?.enabled ?: true,
            sortNumber = existingModel?.sortNumber ?: 0,
            createdAt = existingModel?.createdAt ?: now,
            updatedAt = now
        )
        aiProfileDao.insertModel(model)
        model
    }

    override suspend fun importProviderModels(
        providerId: String,
        models: List<AiAvailableModel>
    ): List<AiModelProfile> = withContext(Dispatchers.IO) {
        val provider = aiProfileDao.getProvider(providerId) ?: error("Provider is required")
        val now = System.currentTimeMillis()
        models.distinctBy { it.id }.filter { provider.protocol !in AiProtocol.imageProtocols || AiImageModels.inferCapabilities(it.id) != null }.map { availableModel ->
            val modelProfileId = stableModelId(providerId, availableModel.id)
            val existingModel = aiProfileDao.getModel(modelProfileId)
            AiModelProfile(
                id = modelProfileId,
                providerId = providerId,
                displayName = availableModel.name.ifBlank { availableModel.id },
                modelId = availableModel.id,
                contextWindow = availableModel.contextWindow.takeIf { it > 0 } ?: existingModel?.contextWindow ?: 0,
                maxOutputTokens = availableModel.maxOutputTokens.takeIf { it > 0 } ?: existingModel?.maxOutputTokens ?: 0,
                capabilities = existingModel?.capabilities ?: mergeCapabilities(null, availableModel.id),
                defaultParamsJson = existingModel?.defaultParamsJson ?: GSON.toJson(
                    AiGenerationParams(reasoningLevel = AiReasoningLevel.MEDIUM)
                ),
                enabled = existingModel?.enabled ?: true,
                sortNumber = existingModel?.sortNumber ?: 0,
                createdAt = existingModel?.createdAt ?: now,
                updatedAt = now
            ).also { aiProfileDao.insertModel(it) }
        }
    }

    override suspend fun setDefaultModel(modelProfileId: String): AiTaskPresetConfig = withContext(Dispatchers.IO) {
        val model = aiProfileDao.getModel(modelProfileId) ?: error("Model is required")
        val provider = aiProfileDao.getProvider(model.providerId) ?: error("Provider is required")
        require(AiImageModels.isTextModel(provider.protocol, model.modelId, model.capabilities)) { "Choose a text model for text tasks" }
        val params = parseParams(model.defaultParamsJson)
        saveDefaultPresets(modelProfileId, params)
        aiProfileDao.getPreset(DEFAULT_CHAT_PRESET_ID)?.toConfig()
            ?: error("Failed to save default model")
    }

    override suspend fun deleteProvider(providerId: String) = withContext(Dispatchers.IO) {
        aiProfileDao.deleteModelsByProvider(providerId)
        aiProfileDao.deleteProvider(providerId)
    }

    override suspend fun deleteModel(modelId: String) = withContext(Dispatchers.IO) {
        aiProfileDao.deleteModel(modelId)
    }

    override suspend fun saveTaskPreset(
        taskType: String,
        promptTemplate: String,
        temperature: Float,
        maxOutputTokens: Int,
        reasoningLevel: AiReasoningLevel?
    ): AiTaskPresetConfig = withContext(Dispatchers.IO) {
        val result = analyzeSpeechMigrationMutex.withLock {
            runCatching {
                val existingPreset = aiProfileDao.getDefaultPreset(taskType)
                val presetId = existingPreset?.id ?: when (taskType) {
                    AiTaskType.SUMMARIZE_CHAPTER -> DEFAULT_SUMMARY_PRESET_ID
                    AiTaskType.CHAT -> DEFAULT_CHAT_PRESET_ID
                    AiTaskType.ANALYZE_SPEECH -> DEFAULT_ANALYZE_SPEECH_PRESET_ID
                    else -> newId("preset")
                }
                val modelsList = aiProfileDao.observeModels().firstOrNull()
                val providers = aiProfileDao.observeProviders().firstOrNull().orEmpty().associateBy { it.id }
                val textModels = modelsList.orEmpty().filter { model -> providers[model.providerId]?.let { AiImageModels.isTextModel(it.protocol, model.modelId, model.capabilities) } == true }
                val modelProfileId = existingPreset?.modelProfileId
                    ?.takeIf { id -> textModels.any { it.id == id } }
                    ?: textModels.firstOrNull()?.id
                    ?: ""
                val currentParams = parseParams(existingPreset?.paramsJson)
                val legacyReasoning = if (taskType == AiTaskType.ANALYZE_SPEECH) {
                    readLegacySpeechAnalysisReasoningLevel()
                } else {
                    null
                }
                var reasoningExplicit = currentParams.reasoningLevelExplicit
                val effectiveReasoning = when {
                    reasoningLevel != null -> {
                        reasoningExplicit = true
                        reasoningLevel
                    }
                    taskType == AiTaskType.ANALYZE_SPEECH -> {
                        if (currentParams.reasoningLevel == AiReasoningLevel.AUTO &&
                            !currentParams.reasoningLevelExplicit
                        ) {
                            reasoningExplicit = true
                            legacyReasoning ?: AiReasoningLevel.OFF
                        } else {
                            if (currentParams.reasoningLevel != AiReasoningLevel.AUTO) {
                                reasoningExplicit = true
                            }
                            currentParams.reasoningLevel
                        }
                    }
                    else -> currentParams.reasoningLevel
                }
                val updatedParams = currentParams.copy(
                    temperature = temperature,
                    maxOutputTokens = maxOutputTokens,
                    reasoningLevel = effectiveReasoning,
                    reasoningLevelExplicit = reasoningExplicit,
                )
                val now = System.currentTimeMillis()
                val preset = AiTaskPreset(
                    id = presetId,
                    taskType = taskType,
                    name = existingPreset?.name ?: when (taskType) {
                        AiTaskType.SUMMARIZE_CHAPTER -> "Default Chapter Summary"
                        AiTaskType.CHAT -> "Default Chat"
                        AiTaskType.ANALYZE_SPEECH -> "Default Read-aloud Analysis"
                        else -> "Default Preset"
                    },
                    modelProfileId = modelProfileId,
                    promptTemplate = promptTemplate.ifBlank {
                        when (taskType) {
                            AiTaskType.SUMMARIZE_CHAPTER -> AiPromptTemplate.DEFAULT_CHAPTER_SUMMARY
                            AiTaskType.ANALYZE_SPEECH -> existingPreset?.promptTemplate.orEmpty()
                            else -> "You are a helpful AI assistant."
                        }
                    },
                    paramsJson = GSON.toJson(updatedParams),
                    chunkPolicyJson = existingPreset?.chunkPolicyJson,
                    enabled = existingPreset?.enabled ?: true,
                    isDefault = existingPreset?.isDefault ?: true,
                    sortNumber = existingPreset?.sortNumber ?: 0,
                    createdAt = existingPreset?.createdAt ?: now,
                    updatedAt = now
                )
                aiProfileDao.insertPreset(preset)
                if (taskType == AiTaskType.ANALYZE_SPEECH) {
                    clearLegacySpeechAnalysisReasoningLevel()
                }
                preset.toConfig() ?: error("Failed to save task preset")
            }
        }
        result.getOrElse { error ->
            throw IllegalStateException("保存 AI 预设配置失败: ${error.localizedMessage ?: "未知错误"}", error)
        }
    }

    override suspend fun saveDefaultChatProfile(draft: AiProfileDraft): AiTaskPresetConfig = withContext(Dispatchers.IO) {
        require(draft.baseUrl.isNotBlank()) { "Base URL is required" }
        require(draft.modelId.isNotBlank()) { "Model is required" }

        val providerId = draft.providerId?.takeIf { it.isNotBlank() } ?: newId("provider")
        val existingProvider = aiProfileDao.getProvider(providerId)
        val modelProfileId = draft.modelProfileId?.takeIf { it.isNotBlank() } ?: newId("model")
        val existingModel = aiProfileDao.getModel(modelProfileId)
        require(AiImageModels.isTextModel(draft.protocol, draft.modelId, existingModel?.capabilities.orEmpty())) { "Choose a text model for text tasks" }
        val apiKey = draft.apiKey.ifBlank { existingProvider?.apiKey.orEmpty() }
        require(apiKey.isNotBlank()) { "API key is required" }
        val now = System.currentTimeMillis()
        val params = AiGenerationParams(temperature = draft.temperature)
        val existingChatPreset = aiProfileDao.getPreset(DEFAULT_CHAT_PRESET_ID)
        val runtimeOptions = existingChatPreset
            ?.chunkPolicyJson
            ?.let { parseRuntimeOptions(it) }
            ?: AiTaskRuntimeOptions(
                maxInputChars = draft.maxInputChars,
                concurrentRequests = draft.concurrentRequests,
                retryCount = draft.retryCount
            )

        aiProfileDao.insertProvider(
            AiProviderProfile(
                id = providerId,
                name = draft.providerName.ifBlank { "Default AI Provider" },
                protocol = draft.protocol,
                baseUrl = draft.baseUrl,
                modelsUrl = existingProvider?.modelsUrl,
                apiKey = apiKey,
                secretRef = existingProvider?.secretRef,
                headersJson = existingProvider?.headersJson,
                chatPath = existingProvider?.chatPath,
                responsesPath = existingProvider?.responsesPath,
                messagesPath = existingProvider?.messagesPath,
                modelsPath = existingProvider?.modelsPath,
                customHeadersJson = existingProvider?.customHeadersJson,
                createdAt = existingProvider?.createdAt ?: now,
                updatedAt = now
            )
        )
        aiProfileDao.insertModel(
            AiModelProfile(
                id = modelProfileId,
                providerId = providerId,
                displayName = draft.modelName.ifBlank { draft.modelId },
                modelId = draft.modelId,
                contextWindow = draft.contextWindow,
                maxOutputTokens = draft.maxOutputTokens,
                capabilities = mergeCapabilities(existingModel?.capabilities, draft.modelId),
                defaultParamsJson = GSON.toJson(params),
                createdAt = existingModel?.createdAt ?: now,
                updatedAt = now
            )
        )
        saveDefaultPresets(modelProfileId, params, runtimeOptions)
        aiProfileDao.getPreset(DEFAULT_CHAT_PRESET_ID)?.toConfig()
            ?: error("Failed to save AI profile")
    }

    private suspend fun saveDefaultPresets(
        modelProfileId: String,
        params: AiGenerationParams,
        runtimeOptions: AiTaskRuntimeOptions? = null
    ) {
        val now = System.currentTimeMillis()
        val existingSummaryPreset = aiProfileDao.getPreset(DEFAULT_SUMMARY_PRESET_ID)
        aiProfileDao.insertPreset(
            AiTaskPreset(
                id = DEFAULT_SUMMARY_PRESET_ID,
                taskType = AiTaskType.SUMMARIZE_CHAPTER,
                name = "Default Chapter Summary",
                modelProfileId = modelProfileId,
                promptTemplate = existingSummaryPreset?.promptTemplate ?: AiPromptTemplate.DEFAULT_CHAPTER_SUMMARY,
                paramsJson = existingSummaryPreset?.paramsJson ?: GSON.toJson(params),
                isDefault = true,
                createdAt = existingSummaryPreset?.createdAt ?: now,
                updatedAt = now
            )
        )
        val existingChatPreset = aiProfileDao.getPreset(DEFAULT_CHAT_PRESET_ID)
        aiProfileDao.insertPreset(
            AiTaskPreset(
                id = DEFAULT_CHAT_PRESET_ID,
                taskType = AiTaskType.CHAT,
                name = "Default Chat",
                modelProfileId = modelProfileId,
                promptTemplate = "You are a helpful AI assistant.",
                paramsJson = GSON.toJson(params),
                chunkPolicyJson = GSON.toJson(
                    runtimeOptions
                        ?: existingChatPreset?.chunkPolicyJson?.let { parseRuntimeOptions(it) }
                        ?: AiTaskRuntimeOptions()
                ),
                isDefault = true,
                createdAt = existingChatPreset?.createdAt ?: now,
                updatedAt = now
            )
        )
        analyzeSpeechMigrationMutex.withLock {
            // 锁内重读最新预设与旧键，避免并发首读时用 OFF 覆盖已迁移的 HIGH/AUTO。
            val legacyReasoning = readLegacySpeechAnalysisReasoningLevel()
            val existingAnalyzePreset = aiProfileDao.getDefaultPreset(AiTaskType.ANALYZE_SPEECH)
            if (existingAnalyzePreset != null) {
                val analyzeParams = parseParams(existingAnalyzePreset.paramsJson)
                val needsMigration = analyzeParams.reasoningLevel == AiReasoningLevel.AUTO &&
                    !analyzeParams.reasoningLevelExplicit
                val effectiveReasoning = if (needsMigration) {
                    legacyReasoning ?: AiReasoningLevel.OFF
                } else {
                    analyzeParams.reasoningLevel
                }
                val effectiveExplicit = analyzeParams.reasoningLevelExplicit ||
                    needsMigration ||
                    analyzeParams.reasoningLevel != AiReasoningLevel.AUTO
                val updated = existingAnalyzePreset.copy(
                    modelProfileId = modelProfileId,
                    paramsJson = GSON.toJson(
                        analyzeParams.copy(
                            reasoningLevel = effectiveReasoning,
                            reasoningLevelExplicit = effectiveExplicit,
                        )
                    ),
                    updatedAt = now
                )
                if (existingAnalyzePreset.modelProfileId != modelProfileId ||
                    analyzeParams.reasoningLevel != effectiveReasoning ||
                    analyzeParams.reasoningLevelExplicit != effectiveExplicit
                ) {
                    aiProfileDao.insertPreset(updated)
                    clearLegacySpeechAnalysisReasoningLevel()
                }
            } else {
                aiProfileDao.insertPreset(
                    AiTaskPreset(
                        id = DEFAULT_ANALYZE_SPEECH_PRESET_ID,
                        taskType = AiTaskType.ANALYZE_SPEECH,
                        name = "Default Read-aloud Analysis",
                        modelProfileId = modelProfileId,
                        promptTemplate = "",
                        paramsJson = GSON.toJson(
                            AiGenerationParams(
                                reasoningLevel = legacyReasoning ?: AiReasoningLevel.OFF,
                                reasoningLevelExplicit = true,
                            )
                        ),
                        isDefault = true,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                clearLegacySpeechAnalysisReasoningLevel()
            }
        }
        // 「我选的 AI」是一个全局选择：其余任务类型的预设行没有任何各自的模型选择界面，
        // 只写这三行的话，分配角色 / 场景分配 / 人物识别 / 语音精炼 / 选中清洗 /
        // 书架自动分组 / 文本工厂 会永远停在第一次落库时快照的那个旧模型上。
        val canonicalIds = setOf(
            DEFAULT_SUMMARY_PRESET_ID,
            DEFAULT_CHAT_PRESET_ID,
            DEFAULT_ANALYZE_SPEECH_PRESET_ID,
        )
        aiProfileDao.observePresets().firstOrNull().orEmpty().forEach { preset ->
            if (preset.id in canonicalIds || preset.modelProfileId == modelProfileId) return@forEach
            aiProfileDao.insertPreset(preset.copy(modelProfileId = modelProfileId, updatedAt = now))
        }
    }

    private suspend fun AiTaskPreset.toConfig(): AiTaskPresetConfig? {
        val model = aiProfileDao.getModel(modelProfileId) ?: return null
        val provider = aiProfileDao.getProvider(model.providerId) ?: return null
        if (!AiImageModels.isTextModel(provider.protocol, model.modelId, model.capabilities)) return null
        val presetParams = parseParams(paramsJson).let { parsed ->
            // 旧数据/未设置的 AUTO 迁移为 OFF；用户显式选择 AUTO（reasoningLevelExplicit）则保留，
            // 让 mergeWithFallback 继承模型默认档位。
            if (taskType == AiTaskType.ANALYZE_SPEECH &&
                parsed.reasoningLevel == AiReasoningLevel.AUTO &&
                !parsed.reasoningLevelExplicit
            ) {
                parsed.copy(reasoningLevel = AiReasoningLevel.OFF, reasoningLevelExplicit = true)
            } else {
                parsed
            }
        }
        val modelParams = parseParams(model.defaultParamsJson)
        val mergedParams = presetParams.mergeWithFallback(
            modelParams = modelParams,
            modelMaxOutputTokens = model.maxOutputTokens,
            taskType = taskType
        )
        return AiTaskPresetConfig(
            id = id,
            taskType = taskType,
            name = name,
            model = model.toConfig(provider),
            promptTemplate = promptTemplate,
            params = mergedParams,
            runtimeOptions = parseRuntimeOptions(chunkPolicyJson),
            presetReasoningLevel = presetParams.reasoningLevel,
        )
    }

    private fun AiModelProfile.toConfig(provider: AiProviderProfile): AiModelConfig {
        return AiModelConfig(
            id = id,
            provider = AiProviderConfig(
                id = provider.id,
                name = provider.name,
                protocol = provider.protocol,
                baseUrl = provider.baseUrl,
                apiKey = provider.apiKey,
                modelsUrl = provider.modelsUrl,
                headers = parseHeaders(provider.headersJson),
                chatPath = provider.chatPath ?: "/chat/completions",
                responsesPath = provider.responsesPath ?: "/responses",
                messagesPath = provider.messagesPath ?: "/v1/messages",
                modelsPath = provider.modelsPath,
                customHeaders = parseHeaders(provider.customHeadersJson)
            ),
            displayName = displayName,
            modelId = modelId,
            contextWindow = contextWindow,
            maxOutputTokens = maxOutputTokens,
            capabilities = AiImageModels.capabilities(modelId, capabilities),
            defaultParams = parseParams(defaultParamsJson)
        )
    }

    private fun parseParams(json: String?): AiGenerationParams {
        if (json.isNullOrBlank()) return AiGenerationParams()
        return runCatching {
            GSON.fromJson(json, AiGenerationParams::class.java)
        }.getOrDefault(AiGenerationParams())
    }

    private fun parseRuntimeOptions(json: String?): AiTaskRuntimeOptions {
        if (json.isNullOrBlank()) return AiTaskRuntimeOptions()
        return runCatching {
            GSON.fromJson(json, AiTaskRuntimeOptions::class.java)
        }.getOrDefault(AiTaskRuntimeOptions())
    }

    private fun parseHeaders(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            GSON.fromJson(json, Map::class.java)
                .mapKeys { it.key.toString() }
                .mapValues { it.value.toString() }
        }.getOrDefault(emptyMap())
    }

    /** Serializes custom headers to the `customHeadersJson` column; `null` when there are none. */
    private fun Map<String, String>.toHeadersJson(): String? =
        takeIf { it.isNotEmpty() }?.let { GSON.toJson(it) }

    /** 旧版朗读设置里的推理档位一次性迁移到 ANALYZE_SPEECH 任务预设；先读，DB 写成功后再清。 */
    private fun readLegacySpeechAnalysisReasoningLevel(): AiReasoningLevel? {
        val raw = runCatching {
            AppConfigStore.getString(PreferKey.speechAnalysisReasoningLevel)
        }.getOrNull() ?: return null
        return parseLegacySpeechAnalysisReasoningLevel(raw)
    }

    private fun clearLegacySpeechAnalysisReasoningLevel() {
        runCatching { AppConfigStore.remove(PreferKey.speechAnalysisReasoningLevel) }
    }

    private fun mergeCapabilities(existing: String?, modelId: String): String {
        return (existing.orEmpty().split(',') + AiModelRegistry.inferCapabilities(modelId))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(",")
    }

    private companion object {
        const val DEFAULT_SUMMARY_PRESET_ID = "default_summarize_chapter"
        const val DEFAULT_CHAT_PRESET_ID = "default_chat"
        const val DEFAULT_ANALYZE_SPEECH_PRESET_ID = "default_analyze_speech"

        fun newId(prefix: String): String = "${prefix}_${Uuid.random().toString().replace("-", "")}"

        fun stableModelId(providerId: String, modelId: String): String {
            val uuid = nameUuidFromBytes("$providerId:$modelId".toByteArray())
                .toString()
                .replace("-", "")
            return "model_$uuid"
        }
    }
}

internal fun parseLegacySpeechAnalysisReasoningLevel(raw: String?): AiReasoningLevel? {
    val value = raw?.trim()?.lowercase().orEmpty()
    if (value.isEmpty()) return null
    // 旧设置里显式保存的 auto 必须原样保留为显式 AUTO，不能误当成未设置而转 OFF。
    return AiReasoningLevel.fromStorage(value, AiReasoningLevel.OFF)
}
