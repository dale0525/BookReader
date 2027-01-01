package io.legado.app.ui.book.readaloud.cloudtts

import android.net.Uri
import androidx.compose.runtime.Stable
import io.legado.app.data.entities.HttpTTS
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.help.readaloud.playback.FishAudioCloudTtsProvider
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf

@Stable
data class CloudTtsUiState(
    val loading: Boolean = true,
    val engines: ImmutableList<CloudTtsEngineItemUi> = persistentListOf(),
    val systemEngines: ImmutableList<TtsManagedEngineItemUi> = persistentListOf(),
    val httpEngines: ImmutableList<TtsManagedEngineItemUi> = persistentListOf(),
    val voices: ImmutableList<CloudTtsVoiceItemUi> = persistentListOf(),
    val discoveredVoices: ImmutableList<CloudTtsDiscoveredVoiceUi> = persistentListOf(),
    val availableEngines: ImmutableList<TtsEngineOptionUi> = persistentListOf(),
    val engineEditor: CloudTtsEngineEditorUi? = null,
    val voiceEditor: TtsVoicePresetEditorUi? = null,
    val httpTtsEditor: HttpTTS? = null,
    val httpTtsImportState: BaseImportUiState<HttpTTS> = BaseImportUiState.Idle,
    val showVoiceEnginePicker: Boolean = false,
    val activeDialog: CloudTtsDialog? = null,
    val testing: Boolean = false,
    val discovering: Boolean = false,
    val selectedTab: CloudTtsTab = CloudTtsTab.Voices,
    /** 试听文本（用户改过的或内置默认），试听悬浮窗打开时填它。 */
    val previewText: String = "",
    /**
     * 音色批量选择模式：开了之后行尾的试听/删除按钮换成勾选，
     * 列表上方出现「全选 / 删除(n) / 退出」。
     */
    val voiceBatchMode: Boolean = false,
    val selectedVoiceIds: ImmutableSet<String> = persistentSetOf(),
    /** 「添加到声音池」弹层：非空 = 打开，带着要加进去的音色 id。 */
    val poolPicker: VoicePoolPickerUi? = null,
    /**
     * 被用户排除的音色数（源自带目录里不想用的那些）。
     *
     * 大于 0 时才给「恢复」入口——没有排除项时那个按钮按下去没有任何意义。
     */
    val excludedVoiceCount: Int = 0,
    /** Fish Audio 快捷配置卡状态（引擎配置 Tab 恒常显示，不依赖引擎列表是否为空）。 */
    val fishAudio: FishAudioQuickConfigUi = FishAudioQuickConfigUi(),
    /** 已入池的 Fish 在线音色 speakerId 集合，供在线音色选择器显示「已加入」。 */
    val fishAudioVoiceIds: ImmutableSet<String> = persistentSetOf(),
)

enum class FishAudioQuickStatus { NotConfigured, Configured, Connected, InvalidKey }

/** 绑定「最近一次已验证/已判无效」的 Key + model + baseUrl 指纹，配置变更后自动失效。 */
internal fun fishAudioConfigFingerprint(apiKey: String, model: String, baseUrl: String): String =
    "${apiKey.trim()}\n${model.trim()}\n${baseUrl.trim()}"

/** 发起连接测试前对本地输入的完整性检查（缺网关地址 / 地址非法 / 缺密钥），不发送无效请求。 */
enum class FishAudioConnectionTestBlocker { None, MissingBaseUrl, InvalidBaseUrl, MissingApiKey }

internal fun FishAudioQuickConfigUi.connectionTestBlocker(): FishAudioConnectionTestBlocker = when {
    baseUrl.isBlank() -> FishAudioConnectionTestBlocker.MissingBaseUrl
    runCatching { FishAudioCloudTtsProvider.fishBaseUrl(baseUrl) }.isFailure ->
        FishAudioConnectionTestBlocker.InvalidBaseUrl
    apiKey.isBlank() -> FishAudioConnectionTestBlocker.MissingApiKey
    else -> FishAudioConnectionTestBlocker.None
}

@Stable
data class FishAudioQuickConfigUi(
    val engineId: String? = null,
    val apiKey: String = "",
    val apiKeyBoundOrigin: String? = null,
    val baseUrl: String = "",
    val model: String = CloudTtsFishAudio.FREE_MODEL,
    val customModelExpanded: Boolean = false,
    val status: FishAudioQuickStatus = FishAudioQuickStatus.NotConfigured,
    val testing: Boolean = false,
    /** 本地草稿（用户正在输入/切换）优先于数据库快照，避免回调刷新覆盖未保存输入。 */
    val dirty: Boolean = false,
    /** Connected / InvalidKey 只对这份指纹成立；改 Key、地址或模型后清空并回到「待验证」。 */
    val statusFingerprint: String? = null,
)

internal fun FishAudioQuickConfigUi.withBaseUrl(value: String): FishAudioQuickConfigUi {
    val changed = value.trim() != baseUrl.trim()
    return copy(
        baseUrl = value,
        status = when {
            apiKey.isBlank() -> FishAudioQuickStatus.NotConfigured
            changed -> FishAudioQuickStatus.Configured
            else -> status
        },
        statusFingerprint = if (changed) null else statusFingerprint,
        dirty = true,
    )
}

internal fun FishAudioQuickConfigUi.withApiKey(value: String): FishAudioQuickConfigUi {
    val keyUnchanged = value.trim() == apiKey.trim()
    val boundOrigin = when {
        value.isBlank() -> null
        keyUnchanged && apiKeyBoundOrigin != null -> apiKeyBoundOrigin
        else -> fishOriginOf(baseUrl)
    }
    return when {
        value.isBlank() -> copy(
            apiKey = value,
            apiKeyBoundOrigin = null,
            status = FishAudioQuickStatus.NotConfigured,
            statusFingerprint = null,
            dirty = true,
        )
        keyUnchanged && status != FishAudioQuickStatus.NotConfigured -> copy(
            apiKey = value,
            apiKeyBoundOrigin = boundOrigin,
            dirty = true,
        )
        else -> copy(
            apiKey = value,
            apiKeyBoundOrigin = boundOrigin,
            status = FishAudioQuickStatus.Configured,
            statusFingerprint = null,
            dirty = true,
        )
    }
}

internal fun FishAudioQuickConfigUi.withModel(model: String): FishAudioQuickConfigUi {
    val normalized = model.trim()
    if (normalized.isEmpty()) return this
    val changed = normalized != this.model
    return copy(
        model = normalized,
        customModelExpanded = normalized !in CloudTtsFishAudio.MODELS,
        status = when {
            apiKey.isBlank() -> FishAudioQuickStatus.NotConfigured
            changed -> FishAudioQuickStatus.Configured
            else -> status
        },
        statusFingerprint = if (changed) null else statusFingerprint,
        dirty = true,
    )
}

/**
 * 旧引擎卡可能直接测试刚编辑/尚未落库的 Fish 引擎：先把快捷卡对齐到被测引擎的
 * key+model，让快捷卡与旧引擎卡共用同一套连接测试状态；配置变化即复位为待验证。
 * 用户已有未保存草稿（[dirty]）时保持原样，绝不用被测引擎配置覆盖用户输入。
 */
internal fun FishAudioQuickConfigUi.alignToTestedFishEngine(
    engine: CloudTtsEngine,
): FishAudioQuickConfigUi {
    if (engine.provider != CloudTtsProviderType.FishAudio) return this
    if (dirty) return this
    val testedModel = engine.model.trim().ifBlank { CloudTtsFishAudio.FREE_MODEL }
    val testedBaseUrl = engine.baseUrl.trim()
    val fingerprint = fishAudioConfigFingerprint(engine.apiKey, testedModel, testedBaseUrl)
    if (fishAudioConfigFingerprint(apiKey, model, baseUrl) == fingerprint) return this
    return copy(
        apiKey = engine.apiKey.trim(),
        apiKeyBoundOrigin = if (engine.apiKey.isBlank()) null else fishOriginOf(testedBaseUrl),
        baseUrl = testedBaseUrl,
        model = testedModel,
        customModelExpanded = testedModel !in CloudTtsFishAudio.MODELS,
        status = if (engine.apiKey.isBlank()) {
            FishAudioQuickStatus.NotConfigured
        } else {
            FishAudioQuickStatus.Configured
        },
        statusFingerprint = null,
    )
}

/** Fish 连接测试发起时的 UI 指纹与请求代际快照；返回写回状态前必须逐项一致。 */
internal data class FishAudioConnectionTestSnapshot(
    val generation: Long,
    val fingerprint: String,
)

/** 连接测试启动结果：统一忙态后的状态 + Fish 专用快照（非 Fish 为 null）。 */
internal data class ConnectionTestLaunch(
    val state: CloudTtsUiState,
    val fishSnapshot: FishAudioConnectionTestSnapshot?,
)

internal fun FishAudioQuickConfigUi.beginConnectionTestSnapshot(
    baseUrl: String,
    generation: Long,
): FishAudioConnectionTestSnapshot = FishAudioConnectionTestSnapshot(
    generation = generation,
    fingerprint = fishAudioConfigFingerprint(apiKey, model, baseUrl),
)

/** 返回结果只在请求代际未过期且当前 UI 的 (apiKey, model, baseUrl) 指纹仍与发起时一致时有效。 */
internal fun FishAudioQuickConfigUi.isConnectionTestResultFresh(
    snapshot: FishAudioConnectionTestSnapshot,
    currentGeneration: Long,
    currentBaseUrl: String = baseUrl,
): Boolean = snapshot.generation == currentGeneration &&
    fishAudioConfigFingerprint(apiKey, model, currentBaseUrl) == snapshot.fingerprint

/**
 * 写回 Fish 连接测试结果：过期请求或测试期间被用户改写的配置一律丢弃，
 * 既不改写当前输入草稿，也不误标「已连接」/「密钥异常」。
 */
internal fun FishAudioQuickConfigUi.applyConnectionTestResult(
    snapshot: FishAudioConnectionTestSnapshot,
    currentGeneration: Long,
    engine: CloudTtsEngine,
    currentBaseUrl: String = baseUrl,
    success: Boolean,
    invalidKey: Boolean = false,
): FishAudioQuickConfigUi {
    if (!isConnectionTestResultFresh(snapshot, currentGeneration, currentBaseUrl)) return this
    return if (success) {
        afterConnectionTestSuccess(engine, currentBaseUrl)
    } else {
        afterConnectionTestFailure(engine, invalidKey, currentBaseUrl)
    }
}

/**
 * 发起连接测试：顶层 testing 与 Fish 快捷卡 testing 统一置忙；
 * 已在忙时返回 null，保证旧引擎卡与快捷卡共用同一忙态、不可重入。
 */
internal fun CloudTtsUiState.beginConnectionTest(
    engine: CloudTtsEngine,
    fishGeneration: Long,
): ConnectionTestLaunch? {
    if (testing) return null
    val busyState = copy(testing = true, fishAudio = fishAudio.copy(testing = true))
    if (engine.provider != CloudTtsProviderType.FishAudio) {
        return ConnectionTestLaunch(busyState, null)
    }
    val aligned = fishAudio.alignToTestedFishEngine(engine)
    val snapshot = aligned.beginConnectionTestSnapshot(engine.baseUrl, fishGeneration)
    return ConnectionTestLaunch(
        state = copy(testing = true, fishAudio = aligned.copy(testing = true)),
        fishSnapshot = snapshot,
    )
}

/** 快捷卡发起 Fish 连接测试：同样置统一忙态并捕获当前 UI 草稿指纹。 */
internal fun CloudTtsUiState.beginFishConnectionTest(
    baseUrl: String,
    fishGeneration: Long,
): ConnectionTestLaunch? {
    if (testing) return null
    val snapshot = fishAudio.beginConnectionTestSnapshot(baseUrl, fishGeneration)
    return ConnectionTestLaunch(
        state = copy(testing = true, fishAudio = fishAudio.copy(testing = true)),
        fishSnapshot = snapshot,
    )
}

/** 结束连接测试：同时复位顶层与 Fish 快捷卡忙态，保留用户草稿与验证结果。 */
internal fun CloudTtsUiState.finishConnectionTest(): CloudTtsUiState =
    copy(testing = false, fishAudio = fishAudio.copy(testing = false))

internal fun FishAudioQuickConfigUi.afterConnectionTestSuccess(
    engine: CloudTtsEngine,
    currentBaseUrl: String = baseUrl,
): FishAudioQuickConfigUi {
    val fingerprint = fishAudioConfigFingerprint(engine.apiKey, engine.model, engine.baseUrl)
    if (fishAudioConfigFingerprint(apiKey, model, currentBaseUrl) != fingerprint) return this
    return copy(
        status = FishAudioQuickStatus.Connected,
        statusFingerprint = fingerprint,
    )
}

internal fun FishAudioQuickConfigUi.afterConnectionTestFailure(
    engine: CloudTtsEngine,
    invalidKey: Boolean,
    currentBaseUrl: String = baseUrl,
): FishAudioQuickConfigUi {
    val fingerprint = fishAudioConfigFingerprint(engine.apiKey, engine.model, engine.baseUrl)
    if (fishAudioConfigFingerprint(apiKey, model, currentBaseUrl) != fingerprint) return this
    return when {
        invalidKey -> copy(
            status = FishAudioQuickStatus.InvalidKey,
            statusFingerprint = fingerprint,
        )
        status == FishAudioQuickStatus.Connected && statusFingerprint == fingerprint -> copy(
            status = FishAudioQuickStatus.Configured,
            statusFingerprint = null,
        )
        else -> this
    }
}

/** 把音色加进角色声音池的弹层内容：待加的音色 + 可选的池列表。 */
@Stable
data class VoicePoolPickerUi(
    val voiceIds: ImmutableList<String>,
    val voiceLabel: String,
    val pools: ImmutableList<VoicePoolOptionUi>,
)

@Stable
data class VoicePoolOptionUi(
    val id: String,
    val name: String,
    val groupName: String,
    val memberCount: Int,
)

enum class CloudTtsTab { Voices, Engines }

@Stable
data class CloudTtsEngineItemUi(
    val id: String,
    val title: String,
    val summary: String,
    val selected: Boolean = false,
)

@Stable
data class TtsManagedEngineItemUi(
    val engineType: String,
    val engineId: String,
    val title: String,
    val summary: String = "",
    val selected: Boolean = false,
    val loginUrl: String = "",
)
@Stable data class CloudTtsVoiceItemUi(
    val id: String,
    val title: String,
    val summary: String,
    val deletable: Boolean,
    val editable: Boolean,
)
@Stable data class TtsEngineOptionUi(
    val engineType: String,
    val engineId: String,
    val title: String,
    val summary: String,
    val catalogHint: String,
    val remoteCatalog: Boolean = false,
)
@Stable data class CloudTtsDiscoveredVoiceUi(
    val id: String,
    val label: String,
    val locale: String,
    val styles: ImmutableList<String>,
    val roles: ImmutableList<String>,
    /** Fish 等远端目录的音色画像 JSON，保存音色时合并进 traitsJson。 */
    val traitsJson: String = "",
    val sampleAudioUrl: String? = null,
    val gender: String = "",
)

@Stable
data class CloudTtsEngineEditorUi(
    val editingEngineId: String? = null,
    val name: String = "",
    val provider: String = "mimo",
    val baseUrl: String = "",
    val apiKey: String = "",
    val apiKeyBoundOrigin: String? = null,
    val secretKey: String = "",
    val region: String = "",
    val appId: String = "",
    val model: String = "",
    val optionsJson: String = "{}",
)

@Stable
data class TtsVoicePresetEditorUi(
    val editingVoiceId: String? = null,
    val engineType: String = "",
    val engineId: String = "",
    val engineName: String = "",
    val voiceId: String = "",
    val voiceName: String = "",
    val locale: String = "",
    val style: String = "",
    val role: String = "",
    val instructions: String = "",
    val automaticEmotion: Boolean = true,
    val characterPersonality: Boolean = true,
    val thoughtPerformance: Boolean = true,
    val speed: String = "1.0",
    val pitch: String = "1.0",
    val volume: String = "1.0",
    val format: String = "mp3",
    val formatOptions: ImmutableList<String> = persistentListOf(),
)

sealed interface CloudTtsIntent {
    data class SelectTab(val tab: CloudTtsTab) : CloudTtsIntent
    data class SetBookContext(val bookUrl: String?) : CloudTtsIntent
    data object AddEngine : CloudTtsIntent
    data object AddVoice : CloudTtsIntent
    data class AddVoiceForEngine(val engineType: String, val engineId: String) : CloudTtsIntent
    data class EditEngine(val id: String) : CloudTtsIntent
    data class DeleteEngine(val id: String) : CloudTtsIntent
    data class SetDefaultEngine(val engineType: String, val engineId: String) : CloudTtsIntent
    data object ApplyDefaultEngineGlobally : CloudTtsIntent
    data object ApplyDefaultEngineForBook : CloudTtsIntent
    data class EditHttpTts(val engineId: String? = null) : CloudTtsIntent
    data class SaveHttpTts(val value: HttpTTS) : CloudTtsIntent
    data class DeleteHttpTts(val engineId: String) : CloudTtsIntent
    data class OpenHttpTtsLogin(val engineId: String) : CloudTtsIntent
    data object DismissHttpTtsEditor : CloudTtsIntent
    data class ImportHttpTtsSource(val text: String) : CloudTtsIntent
    data object ImportHttpTtsFile : CloudTtsIntent
    data class ImportHttpTtsFileSelected(val uri: Uri) : CloudTtsIntent
    data object CancelHttpTtsImport : CloudTtsIntent
    data class ToggleHttpTtsImportSelection(val index: Int) : CloudTtsIntent
    data class ToggleHttpTtsImportAll(val selected: Boolean) : CloudTtsIntent
    data class UpdateHttpTtsImportItem(val index: Int, val value: HttpTTS) : CloudTtsIntent
    data object SaveImportedHttpTts : CloudTtsIntent
    data object ExportHttpTtsFile : CloudTtsIntent
    data class ExportHttpTtsFileSelected(val uri: Uri) : CloudTtsIntent
    data object ExportHttpTtsUrl : CloudTtsIntent
    data object ClearTtsCache : CloudTtsIntent
       data class RequestDeleteVoice(val id: String) : CloudTtsIntent
    data object ConfirmDeleteVoice : CloudTtsIntent
    /** 进入/退出音色批量选择模式（退出会清空已勾选的）。 */
    data object ToggleVoiceBatchMode : CloudTtsIntent
    data class ToggleVoiceSelection(val id: String) : CloudTtsIntent
    /** 全选/取消全选当前列表里可删的音色。 */
    data object ToggleSelectAllVoices : CloudTtsIntent
    data object RequestDeleteSelectedVoices : CloudTtsIntent
    data object ConfirmDeleteSelectedVoices : CloudTtsIntent
    /** 把排除掉的音色全部放回来（源自带目录的那些）。 */
    data object RestoreExcludedVoices : CloudTtsIntent
    /** 打开「添加到声音池」弹层；[ids] 为空时按批量勾选的那一批处理。 */
    data class RequestAddToPool(val ids: List<String>) : CloudTtsIntent
    data object DismissPoolPicker : CloudTtsIntent
    data class ConfirmAddToPool(val poolId: String) : CloudTtsIntent
    data class EditVoice(val id: String) : CloudTtsIntent
    data class UpdateEngineEditor(val editor: CloudTtsEngineEditorUi) : CloudTtsIntent
    data class UpdateVoiceEditor(val editor: TtsVoicePresetEditorUi) : CloudTtsIntent
    data object DismissEngineEditor : CloudTtsIntent
    data object DismissVoiceEditor : CloudTtsIntent
    data object DismissVoiceEnginePicker : CloudTtsIntent
    data class SelectEngine(val engineType: String, val engineId: String) : CloudTtsIntent
    data object DiscoverVoices : CloudTtsIntent
    data class SelectVoice(val id: String) : CloudTtsIntent
    data object TestEngine : CloudTtsIntent
    data object Preview : CloudTtsIntent
    /**
     * 列表行上的试听按钮：不打开编辑弹窗，直接按该音色合成一句。
     * [text] 非空 = 用这句（试听悬浮窗里正在编辑的草稿），否则用已保存的默认文本。
     */
    data class PreviewVoice(val id: String, val text: String? = null) : CloudTtsIntent
    /** 保存默认试听文本（试听悬浮窗的「确定」）。 */
    data class SavePreviewText(val text: String) : CloudTtsIntent
    data object Save : CloudTtsIntent
    data class UpdateFishAudioBaseUrl(val value: String) : CloudTtsIntent
    data class UpdateFishAudioApiKey(val value: String) : CloudTtsIntent
    data class SelectFishAudioModel(val model: String) : CloudTtsIntent
    data class SetFishAudioCustomModelExpanded(val expanded: Boolean) : CloudTtsIntent
    data object TestFishAudioConnection : CloudTtsIntent
    data object OpenFishAudioVoiceBrowser : CloudTtsIntent
    data object MarkFishAudioKeyInvalid : CloudTtsIntent
    data class AddFishAudioVoice(val descriptor: CloudTtsVoiceDescriptor) : CloudTtsIntent
    data object DismissError : CloudTtsIntent
    data object CopyError : CloudTtsIntent
    data class ReportError(val message: String) : CloudTtsIntent
}

sealed interface CloudTtsEffect {
    data class ShowToast(val message: String) : CloudTtsEffect
    data class PlayPreview(val path: String) : CloudTtsEffect
    data class CopyText(val text: String, val message: String) : CloudTtsEffect
    data object OpenHttpTtsImportPicker : CloudTtsEffect
    data object OpenHttpTtsExportPicker : CloudTtsEffect
    data class OpenHttpTtsLogin(val engineId: Long) : CloudTtsEffect
    data class ShowFishAudioVoiceBrowser(val engine: CloudTtsEngine?) : CloudTtsEffect
}

sealed interface CloudTtsDialog {
    data class Error(val message: String) : CloudTtsDialog
    data class DeleteVoice(val id: String, val title: String) : CloudTtsDialog
    /** 批量删除确认：[count] 只用于文案，真正删的是 [ids]。 */
    data class DeleteVoices(val ids: ImmutableList<String>, val count: Int) : CloudTtsDialog
    data class DefaultEngineScope(val value: String?, val title: String) : CloudTtsDialog
}
