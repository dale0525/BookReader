package io.legado.app.domain.model.readaloud

/**
 * AI 分析降级原因。区分「压根没配模型」和「配了但调用失败/超时」，
 * 两者对用户的提示完全不同：前者是可选配置引导，后者是「暂时不可用，可按基础规则朗读」。
 */
enum class SpeechAiDegradeReason(val storageValue: String) {
    /** 正常，无降级。 */
    None("none"),
    /** 用户没配置 AI 分析模型（未配置对话 / 分析预设）。 */
    NotConfigured("not_configured"),
    /** 配置了模型，但调用抛错（网络 / 鉴权 / 余额 / 返回格式等）。 */
    Failed("failed"),
    /** 配置了模型，但调用超时。 */
    Timeout("timeout");

    companion object {
        fun fromStorage(value: String): SpeechAiDegradeReason =
            entries.firstOrNull { it.storageValue == value } ?: None
    }
}

/**
 * 听书链路只读的降级状态：AI 分析降级 + 音色回退。
 *
 * 由 [io.legado.app.service.readaloud.ReadAloudBookSession] 持有，服务写入、播放器 UI 只读消费，
 * 不做任何视图渲染决策（T3 负责展示轻提示）。这里是唯一的状态载体，避免各层各自拼半份。
 */
data class ReadAloudDegradeState(
    /** AI 分析降级原因；[SpeechAiDegradeReason.None] = 正常。 */
    val aiReason: SpeechAiDegradeReason = SpeechAiDegradeReason.None,
    /** 给用户看的一句话补充说明（已脱敏，不携带正文与 Key）。 */
    val aiDetail: String = "",
    /** 发生降级的章节下标；-1 = 无。 */
    val aiChapterIndex: Int = -1,
    val aiUpdatedAt: Long = 0L,
    /** 本次章节计划里发生过的音色回退（角色绑定音色失效/禁用时的固定降级链结果）。 */
    val voiceFallbacks: List<VoiceFallbackNotice> = emptyList(),
) {
    /**
     * 一条音色回退记录：角色原本绑定的音色不可用时，实际用了哪个兜底音色以及原因。
     *
     * 降级链固定为「同性别可用备用音色 → 书籍旁白 → 全局默认音色」，绝不串成其他角色的音色。
     */
    data class VoiceFallbackNotice(
        val characterId: String?,
        val requestedVoiceId: String,
        val requestedName: String,
        val fallbackVoiceId: String,
        val fallbackName: String,
        val reason: String,
    )

    val hasAiDegrade: Boolean get() = aiReason != SpeechAiDegradeReason.None
    val hasVoiceFallback: Boolean get() = voiceFallbacks.isNotEmpty()
    val isHealthy: Boolean get() = !hasAiDegrade && !hasVoiceFallback

    /** 只替换 AI 部分，保留已有音色回退（两者独立来源）。 */
    fun withAi(
        reason: SpeechAiDegradeReason,
        detail: String = "",
        chapterIndex: Int = aiChapterIndex,
        updatedAt: Long = System.currentTimeMillis(),
    ): ReadAloudDegradeState = copy(
        aiReason = reason,
        aiDetail = detail,
        aiChapterIndex = chapterIndex,
        aiUpdatedAt = updatedAt,
    )

    companion object {
        val Healthy = ReadAloudDegradeState()
    }
}
