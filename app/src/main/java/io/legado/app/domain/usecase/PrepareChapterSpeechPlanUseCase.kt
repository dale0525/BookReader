package io.legado.app.domain.usecase

import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.SpeechAiDegradeReason
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.help.readaloud.segment.RuleBasedSpeechSegmenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/**
 * Builds the persisted speech plan used by a read-aloud session.
 *
 * Segmentation is pagination independent, while speaker resolution is refreshed when the
 * character database changes. Keeping the orchestration here prevents Android services from
 * knowing about the analysis cache or character repository.
 */
class PrepareChapterSpeechPlanUseCase(
    private val analyzeChapterSpeech: AnalyzeChapterSpeechUseCase,
    private val resolveLocalSpeakers: ResolveLocalSpeakersUseCase,
    private val refineSpeechWithAi: RefineSpeechWithAiUseCase,
    private val buildSpeechPlan: BuildSpeechPlanUseCase,
    private val autoCastOnlineVoices: AutoCastOnlineVoicesUseCase? = null,
) {

    suspend operator fun invoke(
        bookUrl: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        preferredDefaultVoiceId: String? = null,
        analysisMode: SpeechAnalysisMode = SpeechAnalysisMode.Rule,
        analysisReasoningLevel: AiReasoningLevel? = null,
        useMultiSpeaker: Boolean = true,
        policy: ContentSplitPolicy,
        /** 情绪语气演绎开关；关闭时只在计划产出边界投影为中性，不污染缓存。 */
        enableSpeechEmotion: Boolean = true,
        /** 已进入合成队列的片段不能被 AI 精修覆盖。 */
        queuedSegmentIds: Set<String> = emptySet(),
        /** 实时队列快照提供器（生产链路由播放服务注入，不永远传空集）。 */
        queuedSegmentIdsProvider: (() -> Set<String>)? = null,
        /** AI 降级/恢复状态回传：未配置/失败/超时显式上报；成功时上报 None 清除错误态。 */
        onDegrade: (ReadAloudDegradeState) -> Unit = {},
        /** 角色绑定音色不可用、按固定降级链回退时的只读通知。 */
        onVoiceFallback: (ReadAloudDegradeState.VoiceFallbackNotice) -> Unit = {},
        /** 用户显式「AI 重新分析」：跳过 AI 缓存直接重新请求（仍不覆盖锁定/已入队段）。 */
        forceRefresh: Boolean = false,
        /** 仅复用已有 AI 分析缓存，绝不发起 AI 请求（首播快路径）。 */
        cacheOnly: Boolean = false,
    ): List<SpeechPlanItem> {
        if (paragraphs.isEmpty()) return emptyList()
        val requestedMode = if (
            cacheOnly &&
            analysisMode != SpeechAnalysisMode.Rule &&
            !refineSpeechWithAi.hasCachedAiAnalysis(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                mode = analysisMode,
                policy = policy,
                reasoningLevel = analysisReasoningLevel,
            )
        ) {
            SpeechAnalysisMode.Rule
        } else {
            analysisMode
        }
        val ruleVersion = ruleResolverVersion(policy)
        var resolverError: Throwable? = null
        val analysisSnapshot: SpeechAnalysisSnapshot? = if (requestedMode == SpeechAnalysisMode.Rule) {
            null
        } else {
            try {
                refineSpeechWithAi.prepareSnapshot(
                    bookUrl = bookUrl,
                    mode = requestedMode,
                    policy = policy,
                    reasoningLevel = analysisReasoningLevel,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                resolverError = error
                null
            }
        }
        val resolverVersion = analysisSnapshot?.resolverVersion ?: ruleVersion
        val effectiveMode = if (isRuleResolverVersion(resolverVersion, policy)) {
            SpeechAnalysisMode.Rule
        } else {
            requestedMode
        }
        // 请求了 AI 却回落到纯规则 = 没配模型（resolverVersion 里 resolvePreset 抛错）。
        if (requestedMode != SpeechAnalysisMode.Rule && effectiveMode == SpeechAnalysisMode.Rule) {
            reportDegrade(onDegrade, degradeReasonFor(resolverError), chapterIndex)
        }
        val analysis = analyzeChapterSpeech(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphs = paragraphs,
            resolverVersion = resolverVersion,
            policy = policy,
        )
        val locallyResolved = resolveLocalSpeakers(
            analysisResult = analysis,
            paragraphs = paragraphs,
            prefetchedProfiles = analysisSnapshot?.profiles,
        )
        var refineSucceeded = false
        val resolved = if (effectiveMode == SpeechAnalysisMode.Rule) {
            locallyResolved
        } else {
            try {
                val refined = refineSpeechWithAi(
                    analysisResult = locallyResolved,
                    paragraphs = paragraphs,
                    mode = effectiveMode,
                    reasoningLevel = analysisReasoningLevel,
                    policy = policy,
                    enableSpeechEmotion = enableSpeechEmotion,
                    queuedSegmentIds = queuedSegmentIds,
                    queuedSegmentIdsProvider = queuedSegmentIdsProvider,
                    forceRefresh = forceRefresh,
                    snapshot = analysisSnapshot,
                    cacheOnly = cacheOnly,
                )
                refineSucceeded = true
                // AI 精修成功：清除上一次的 AI 降级错误状态
                onDegrade(
                    ReadAloudDegradeState(
                        aiReason = SpeechAiDegradeReason.None,
                        aiChapterIndex = chapterIndex,
                    )
                )
                refined
            } catch (error: TimeoutCancellationException) {
                // 超时必须先于一般 CancellationException 处理：记录 Timeout 并回落规则计划
                reportDegrade(onDegrade, SpeechAiDegradeReason.Timeout, chapterIndex)
                locallyResolved
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // AI 调用失败：显式降级为纯规则结果，并回传脱敏原因，绝不让用户以为 AI 生效了。
                reportDegrade(onDegrade, degradeReasonFor(error), chapterIndex)
                locallyResolved
            }
        }
        // AI 精修完成后自动从在线音色库为新角色/未绑定角色/旁白选角（失败静默，不阻塞计划）。
        // 首播缓存快路径不做在线召回，避免阻塞起播。
        if (!cacheOnly && refineSucceeded && useMultiSpeaker && autoCastOnlineVoices != null) {
            val keywords = refineSpeechWithAi.consumeVoiceSearchKeywords(bookUrl, chapterIndex)
            try {
                autoCastOnlineVoices.invoke(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    segments = resolved.segments,
                    voiceSearchKeywords = keywords,
                    reasoningLevel = analysisReasoningLevel ?: AiReasoningLevel.OFF,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // 自动选角失败保持静默，后续 buildSpeechPlan 继续本地打分/旁白兜底。
            }
        }
        // 统一返回/计划产出边界按开关投影情绪：false 时不把 neutral 写回缓存，重开 true 立即恢复
        val projectedSegments = if (enableSpeechEmotion) {
            resolved.segments
        } else {
            resolved.segments.map { it.copy(emotion = SpeechEmotion.Neutral.storageValue) }
        }
        return buildSpeechPlan(
            bookUrl = bookUrl,
            segments = projectedSegments,
            preferredDefaultVoiceId = preferredDefaultVoiceId,
            characterPerformances = resolved.characterPerformances.associateBy { it.characterId },
            useMultiSpeaker = useMultiSpeaker,
            onVoiceFallback = onVoiceFallback,
        )
    }

    /**
     * 后台预分析下一章：只把分析缓存与 AI 精修结果写到库里，不构建播放计划、不阻塞当前章首播。
     * 调用方负责异步、限流、去重与切书/切章/停止时取消。
     */
    suspend fun preAnalyzeChapter(
        bookUrl: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        analysisMode: SpeechAnalysisMode = SpeechAnalysisMode.Rule,
        analysisReasoningLevel: AiReasoningLevel? = null,
        policy: ContentSplitPolicy,
        enableSpeechEmotion: Boolean = true,
    ) {
        if (paragraphs.isEmpty() || analysisMode == SpeechAnalysisMode.Rule) return
        val analysisSnapshot = refineSpeechWithAi.prepareSnapshot(
            bookUrl = bookUrl,
            mode = analysisMode,
            policy = policy,
            reasoningLevel = analysisReasoningLevel,
        )
        val analysis = analyzeChapterSpeech(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphs = paragraphs,
            resolverVersion = analysisSnapshot.resolverVersion,
            policy = policy,
        )
        val locallyResolved = resolveLocalSpeakers(
            analysisResult = analysis,
            paragraphs = paragraphs,
            prefetchedProfiles = analysisSnapshot.profiles,
        )
        val refined = refineSpeechWithAi(
            analysisResult = locallyResolved,
            paragraphs = paragraphs,
            mode = analysisMode,
            reasoningLevel = analysisReasoningLevel,
            policy = policy,
            enableSpeechEmotion = enableSpeechEmotion,
            snapshot = analysisSnapshot,
        )
        if (autoCastOnlineVoices != null) {
            val keywords = refineSpeechWithAi.consumeVoiceSearchKeywords(bookUrl, chapterIndex)
            try {
                autoCastOnlineVoices.invoke(
                    bookUrl = bookUrl,
                    chapterIndex = chapterIndex,
                    segments = refined.segments,
                    voiceSearchKeywords = keywords,
                    reasoningLevel = analysisReasoningLevel ?: AiReasoningLevel.OFF,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // 预分析阶段自动选角失败静默，不影响缓存写入。
            }
        }
    }

    private fun reportDegrade(
        onDegrade: (ReadAloudDegradeState) -> Unit,
        reason: SpeechAiDegradeReason,
        chapterIndex: Int,
    ) {
        onDegrade(
            ReadAloudDegradeState(
                aiReason = reason,
                aiDetail = degradeDetail(reason),
                aiChapterIndex = chapterIndex,
            )
        )
    }

    private fun degradeReasonFor(error: Throwable?): SpeechAiDegradeReason = when {
        error == null -> SpeechAiDegradeReason.NotConfigured
        error is TimeoutCancellationException -> SpeechAiDegradeReason.Timeout
        error.message.orEmpty().contains("No AI model", ignoreCase = true) ->
            SpeechAiDegradeReason.NotConfigured

        else -> SpeechAiDegradeReason.Failed
    }

    /** 脱敏固定白名单短描述：绝不透传原始异常 message（防回显 API Key 或正文）。 */
    private fun degradeDetail(reason: SpeechAiDegradeReason): String = when (reason) {
        SpeechAiDegradeReason.None -> ""
        SpeechAiDegradeReason.NotConfigured -> "未配置 AI 分析模型，已使用基础规则"
        SpeechAiDegradeReason.Timeout -> "AI 分析超时，已使用基础规则"
        SpeechAiDegradeReason.Failed -> "AI 分析暂不可用，已使用基础规则"
    }
}

/**
 * 纯规则分段的分析标识。
 *
 * 内容划分方式会改变切分结果，必须参与版本号，否则切换划分方式后会命中旧划分的分析缓存。
 */
fun ruleResolverVersion(policy: ContentSplitPolicy): String =
    "${RuleBasedSpeechSegmenter.VERSION}:${policy.identifier}"

/** 判断某个解析器版本是否就是该划分方式下的纯规则分段。 */
fun isRuleResolverVersion(resolverVersion: String, policy: ContentSplitPolicy): Boolean =
    resolverVersion == ruleResolverVersion(policy)

/**
 * 多角色朗读开启且已配置 AI 模型时自动联动启用 AI 角色识别（RuleWithAi），
 * 无 AI 配置或关闭多角色时平滑降级为纯规则；用户显式选择的更强 AI 理解模式保持不变。
 */
internal fun resolveEffectiveSpeechAnalysisMode(
    configuredMode: SpeechAnalysisMode,
    useMultiSpeaker: Boolean,
    aiConfigured: Boolean,
): SpeechAnalysisMode = when {
    !useMultiSpeaker || !aiConfigured -> SpeechAnalysisMode.Rule
    configuredMode == SpeechAnalysisMode.Rule -> SpeechAnalysisMode.RuleWithAi
    else -> configuredMode
}
