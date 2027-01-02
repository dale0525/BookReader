package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.utils.GSON

/** 合并 Fish 音色画像：强制保留 `voiceGender`/`ageBand`/`timbreTags`/`narratorScore` 与 `sampleAudioUrl`。 */
internal fun mergeFishAudioTraitsJson(
    descriptor: CloudTtsVoiceDescriptor,
    existingTraitsJson: String = "",
): String {
    val existing = runCatching {
        GSON.fromJson(existingTraitsJson, CloudTtsVoiceConfig::class.java)
    }.getOrNull()
    val parsed = runCatching {
        GSON.fromJson(descriptor.traitsJson, CloudTtsVoiceConfig::class.java)
    }.getOrNull() ?: CloudTtsVoiceConfig()
    val portraitGender = parsed.voiceGender.takeIf { it.isNotBlank() && it != "unknown" }
        ?: descriptor.gender.takeIf(String::isNotBlank)
        ?: existing?.voiceGender?.takeIf { it.isNotBlank() }
        ?: "unknown"
    val portraitAge = parsed.ageBand.takeIf { it.isNotBlank() && it != "unknown" }
        ?: existing?.ageBand?.takeIf { it.isNotBlank() }
        ?: "unknown"
    val portraitTags = parsed.timbreTags.ifEmpty { existing?.timbreTags.orEmpty() }
    val narratorScore = parsed.narratorScore.takeIf { it > 0 } ?: (existing?.narratorScore ?: 0)
    val sample = parsed.sampleAudioUrl?.takeIf(String::isNotBlank)
        ?: descriptor.sampleAudioUrl?.takeIf(String::isNotBlank)
        ?: existing?.sampleAudioUrl?.takeIf(String::isNotBlank)
    val base = existing ?: parsed
    return GSON.toJson(
        base.copy(
            voiceGender = portraitGender,
            ageBand = portraitAge,
            timbreTags = portraitTags,
            narratorScore = narratorScore,
            sampleAudioUrl = sample,
        )
    )
}

/** 从在线音色描述构造落库音色（云 TTS 加入音色库、自动选角与角色配音锁定共用）。 */
internal fun buildFishAudioReadAloudVoice(
    engineId: String,
    descriptor: CloudTtsVoiceDescriptor,
    existing: ReadAloudVoice? = null,
    now: Long = System.currentTimeMillis(),
): ReadAloudVoice = ReadAloudVoice(
    id = SpeechIdentity.voiceId(ReadAloudVoice.ENGINE_CLOUD, engineId, descriptor.id),
    engineType = ReadAloudVoice.ENGINE_CLOUD,
    engineId = engineId,
    speakerId = descriptor.id,
    displayName = descriptor.displayName.ifBlank { descriptor.id },
    traitsJson = mergeFishAudioTraitsJson(descriptor, existing?.traitsJson.orEmpty()),
    emotionCatalogJson = descriptor.styles.takeIf { it.isNotEmpty() }
        ?.let(GSON::toJson)
        ?: existing?.emotionCatalogJson
        ?: "[]",
    managedBy = ReadAloudVoice.MANAGED_BY_USER,
    enabled = true,
    available = true,
    excluded = false,
    createdAt = existing?.createdAt ?: now,
    revision = (existing?.revision ?: 0L) + 1L,
    updatedAt = now,
)
