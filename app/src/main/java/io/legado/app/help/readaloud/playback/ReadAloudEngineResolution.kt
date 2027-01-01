package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject

/**
 * 解析生效的朗读引擎选择：单书覆盖优先，空白覆盖回落全局；无效覆盖不借用其它网关。
 * 纯只读，不写库，不自动选音。
 */
internal fun resolveReadAloudEngineSelection(
    settingsTtsEngine: String?,
    bookTtsEngine: String? = null,
): ReadAloudEngineSelection? {
    val raw = bookTtsEngine?.takeIf { it.isNotBlank() } ?: settingsTtsEngine
    if (raw.isNullOrBlank()) return null
    val selection = GSON.fromJsonObject<ReadAloudEngineSelection>(raw).getOrNull() ?: return null
    if (selection.engineType.orEmpty() != ReadAloudVoice.ENGINE_CLOUD) return null
    if (selection.engineId.orEmpty().isBlank()) return null
    return selection
}

/**
 * 与播放路由、准备度、配音页共用的只读生效引擎解析：
 * 单书覆盖优先（空白回落全局），解析后必须命中启用中的 Fish Audio 引擎；
 * 已删除/停用的覆盖绝不借用其它网关。
 */
fun resolveEffectiveReadAloudEngine(
    engines: List<CloudTtsEngine>,
    settingsTtsEngine: String?,
    bookTtsEngine: String? = null,
): CloudTtsEngine? {
    val selection = resolveReadAloudEngineSelection(settingsTtsEngine, bookTtsEngine) ?: return null
    return engines.firstOrNull {
        it.id == selection.engineId &&
            it.enabled &&
            it.provider == CloudTtsProviderType.FishAudio
    }
}

/**
 * 可用于在线选音/拉取音色目录的网关：必须启用、地址合法、Key 非空、模型非空。
 * 跨域名清空 Key 后的引擎仍保留在库中，但绝不算可用网关。
 */
fun isReadAloudGatewayConfigured(engine: CloudTtsEngine?): Boolean = engine != null &&
    engine.enabled &&
    engine.provider == CloudTtsProviderType.FishAudio &&
    engine.baseUrl.isNotBlank() &&
    engine.apiKey.isNotBlank() &&
    engine.model.isNotBlank() &&
    runCatching { FishAudioCloudTtsProvider.fishBaseUrl(engine.baseUrl) }.isSuccess

/**
 * 选音器使用的网关：优先当前生效且配置完整的网关；若旧覆盖已删/为系统/为空，
 * 则回落到用户刚配置好的可用 Fish 网关，避免反复跳回网关配置页。
 */
fun resolveSelectableReadAloudGateway(
    engines: List<CloudTtsEngine>,
    settingsTtsEngine: String?,
    bookTtsEngine: String? = null,
): CloudTtsEngine? {
    val effective = resolveEffectiveReadAloudEngine(engines, settingsTtsEngine, bookTtsEngine)
    if (isReadAloudGatewayConfigured(effective)) return effective
    return engines.firstOrNull(::isReadAloudGatewayConfigured)
}
