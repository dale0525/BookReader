package io.legado.app.ui.book.read.sheet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.AiImageModels
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.FishAudioConnectionRecord
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.model.readaloud.matches
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.playback.isReadAloudGatewayConfigured
import io.legado.app.help.readaloud.playback.resolveEffectiveReadAloudEngine
import io.legado.app.help.readaloud.playback.resolveReadAloudEngineSelection
import io.legado.app.ui.book.readaloud.player.isReadAloudVoiceSelected
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.koin.compose.koinInject

/**
 * 「AI 朗读准备度」卡片需要的只读快照。
 *
 * 所有字段都从现有只读观察流派生：渲染和观察都不会写库、不会自动选音。
 */
@Stable
data class ReadAloudAiReadiness(
    val fishReady: Boolean = false,
    val fishKeyInvalid: Boolean = false,
    val fishModelName: String = "",
    val narratorVoiceName: String = "",
    val aiConfigured: Boolean = false,
    val aiModelName: String = "",
) {
    companion object {
        fun isFishReady(engine: CloudTtsEngine?): Boolean =
            isReadAloudGatewayConfigured(engine)
    }
}

/**
 * 观察当前书与全局朗读配置，产出只读准备度快照。
 *
 * 必须由宿主（阅读页 / 听书播放页）调用一次并传入 `ReadAloudConfigContent`，
 * 面板本身只消费数据，不在渲染期查询或写入任何存储。
 */
@Composable
fun rememberReadAloudAiReadiness(
    bookUrl: String,
    bookTtsEngine: String? = null,
): ReadAloudAiReadiness {
    val cloudTtsEngineGateway: CloudTtsEngineGateway = koinInject()
    val voiceGateway: ReadAloudVoiceGateway = koinInject()
    val readAloudSettingsGateway: ReadAloudSettingsGateway = koinInject()
    val aiProfileGateway: AiProfileGateway = koinInject()
    val readiness by produceState(
        initialValue = ReadAloudAiReadiness(),
        key1 = bookUrl,
        key2 = cloudTtsEngineGateway,
        key3 = voiceGateway,
        key4 = bookTtsEngine,
    ) {
        val enginesFlow = cloudTtsEngineGateway.observeAllReadOnly()
        val voiceFlow = combine(
            voiceGateway.observeVoices(),
            voiceGateway.observeBindings(bookUrl),
            readAloudSettingsGateway.settings,
        ) { voices, bindings, settings -> Triple(voices, bindings, settings) }
        val aiFlow = combine(
            aiProfileGateway.observePresets(),
            aiProfileGateway.observeModels(),
            aiProfileGateway.observeProviders(),
        ) { presets, models, providers -> Triple(presets, models, providers) }
        combine(
            enginesFlow,
            voiceFlow,
            aiFlow,
            FishAudioConnectionStatusHolder.status,
        ) { engines, (voices, bindings, settings), (presets, models, providers), record ->
            resolveReadAloudAiReadiness(
                engines = engines,
                connectionRecord = record,
                voices = voices,
                bindings = bindings,
                settings = settings,
                bookTtsEngine = bookTtsEngine,
                presets = presets,
                models = models,
                providers = providers,
            )
        }.collect { value = it }
    }
    return readiness
}

/**
 * 只读准备度解析：优先采用单书 `Book.config.ttsEngine` 覆盖，再回落到全局 `settings.ttsEngine`。
 * 任何输入都只参与计算，不读写存储、不自动选择音色。
 */
fun resolveReadAloudAiReadiness(
    engines: List<CloudTtsEngine>,
    connectionRecord: FishAudioConnectionRecord?,
    voices: List<ReadAloudVoice>,
    bindings: List<BookVoiceBinding>,
    settings: ReadAloudSettings,
    bookTtsEngine: String? = null,
    presets: List<AiTaskPreset> = emptyList(),
    models: List<AiModelProfile> = emptyList(),
    providers: List<AiProviderProfile> = emptyList(),
): ReadAloudAiReadiness {
    val effectiveEngine = resolveEffectiveReadAloudEngine(
        engines = engines,
        settingsTtsEngine = settings.ttsEngine,
        bookTtsEngine = bookTtsEngine,
    )
    val fishReady = ReadAloudAiReadiness.isFishReady(effectiveEngine)
    val fishKeyInvalid = effectiveEngine != null &&
        connectionRecord != null &&
        connectionRecord.state == FishAudioConnectionState.AuthError &&
        connectionRecord.matches(effectiveEngine)
    val aiModelName = resolveAiAnalysisModelName(presets, models, providers)
    return ReadAloudAiReadiness(
        fishReady = fishReady,
        fishKeyInvalid = fishKeyInvalid,
        fishModelName = if (fishReady) effectiveEngine?.model.orEmpty() else "",
        narratorVoiceName = resolveNarratorVoiceName(
            voices = voices,
            bindings = bindings,
            settings = settings,
            bookTtsEngine = bookTtsEngine,
            validEngineIds = engines
                .filter {
                    it.enabled &&
                        it.provider == CloudTtsProviderType.FishAudio
                }
                .mapTo(mutableSetOf()) { it.id },
        ),
        aiConfigured = aiModelName != null,
        aiModelName = aiModelName.orEmpty(),
    )
}

private fun resolveNarratorVoiceName(
    voices: List<ReadAloudVoice>,
    bindings: List<BookVoiceBinding>,
    settings: ReadAloudSettings,
    bookTtsEngine: String?,
    validEngineIds: Set<String>,
): String {
    val narratorBinding = bindings.firstOrNull {
        it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
            it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
    } ?: bindings.firstOrNull { it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR }
    if (narratorBinding != null) {
        val boundVoice = voices.firstOrNull { it.id == narratorBinding.voiceId }
        if (boundVoice != null) return boundVoice.displayName
    }
    val effectiveEngine = bookTtsEngine?.takeIf { it.isNotBlank() } ?: settings.ttsEngine
    val selection = resolveReadAloudEngineSelection(settings.ttsEngine, bookTtsEngine)
        ?: return ""
    if (selection.engineId !in validEngineIds) return ""
    val globalVoice = voices.firstOrNull {
        isReadAloudVoiceSelected(it, narratorVoiceId = null, currentEngine = effectiveEngine)
    }
    return globalVoice?.displayName.orEmpty()
}

private const val DEFAULT_SUMMARY_PRESET_ID = "default_summarize_chapter"
private const val DEFAULT_CHAT_PRESET_ID = "default_chat"

/**
 * 与 `AiProfileGateway.getTaskPreset(ANALYZE_SPEECH) ?: getTaskPreset(CHAT)` 同口径，
 * 但只从观察流计算：仓库的 getTaskPreset 会顺带回写旧预设的模型对齐，
 * 准备度展示要求纯只读，不能因为打开设置面板触发写库。
 */
private fun resolveAiAnalysisModelName(
    presets: List<AiTaskPreset>,
    models: List<AiModelProfile>,
    providers: List<AiProviderProfile>,
): String? {
    fun pick(taskType: String): AiTaskPreset? = presets
        .asSequence()
        .filter { it.taskType == taskType && it.enabled }
        .sortedWith(
            compareByDescending<AiTaskPreset> { it.isDefault }
                .thenBy { it.sortNumber }
                .thenBy { it.createdAt }
        )
        .firstOrNull()

    val preset = pick(AiTaskType.ANALYZE_SPEECH) ?: pick(AiTaskType.CHAT) ?: return null
    val chatDefaultModelId = presets
        .firstOrNull { it.id == DEFAULT_CHAT_PRESET_ID }
        ?.modelProfileId
        .orEmpty()
    val modelProfileId = if (
        preset.id != DEFAULT_SUMMARY_PRESET_ID &&
        preset.id != DEFAULT_CHAT_PRESET_ID &&
        chatDefaultModelId.isNotEmpty() &&
        preset.modelProfileId != chatDefaultModelId
    ) {
        chatDefaultModelId
    } else {
        preset.modelProfileId
    }
    val model = models.firstOrNull { it.id == modelProfileId } ?: return null
    val provider = providers.firstOrNull { it.id == model.providerId } ?: return null
    if (!AiImageModels.isTextModel(provider.protocol, model.modelId, model.capabilities)) {
        return null
    }
    return model.displayName.ifBlank { model.modelId }
}
