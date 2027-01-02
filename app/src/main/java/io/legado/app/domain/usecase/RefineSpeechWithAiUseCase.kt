package io.legado.app.domain.usecase

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.CharacterDiscoveryResult
import io.legado.app.domain.gateway.DiscoveredCharacterCandidate
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiMessage
import io.legado.app.domain.model.AiMessageRole
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysisResult
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeakerCharacter
import io.legado.app.help.readaloud.cast.CastVoicePicker
import io.legado.app.help.readaloud.resolve.LocalCharacterSpeakerResolver
import io.legado.app.help.readaloud.segment.AiSpeechAtom
import io.legado.app.help.readaloud.segment.AiSpeechAtomizer
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.fromJsonArray
import kotlinx.coroutines.CancellationException

data class SpeechAnalysisSnapshot(
    val preset: AiTaskPresetConfig,
    val effectiveParams: AiGenerationParams,
    val effectiveReasoning: AiReasoningLevel,
    val policyIdentifier: String,
    val resolverVersion: String,
    val profiles: List<BookCharacterProfile>,
)

class RefineSpeechWithAiUseCase(
    private val aiProfileGateway: AiProfileGateway,
    private val aiTextGateway: AiTextGateway,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val chapterSpeechGateway: ChapterSpeechGateway,
) {

    /** 最近一次 AI 精修产出的新角色语音检索词，供自动选角按 bookUrl#chapterIndex 消费。 */
    private val recentVoiceKeywords =
        java.util.concurrent.ConcurrentHashMap<String, Map<String, List<String>>>()

    internal fun consumeVoiceSearchKeywords(
        bookUrl: String,
        chapterIndex: Int,
    ): Map<String, List<String>> = recentVoiceKeywords.remove("$bookUrl#$chapterIndex").orEmpty()

    /**
     * 一次性解析任务预设、有效推理档位、policy.identifier、角色列表与 resolverVersion；
     * 查缓存、AI 请求与写库全程消费同一份不可变快照，避免中途切换配置/角色造成串缓存。
     */
    internal suspend fun prepareSnapshot(
        bookUrl: String,
        mode: SpeechAnalysisMode,
        policy: ContentSplitPolicy,
        reasoningLevel: AiReasoningLevel?,
    ): SpeechAnalysisSnapshot = buildAnalysisSnapshot(bookUrl, mode, policy, reasoningLevel)

    /** 是否已配置可用 AI 模型（仅解析任务预设，不发网络请求）。 */
    suspend fun isAiConfigured(): Boolean = try {
        resolvePreset()
        true
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        false
    }

    /** 当前章节在指定模式下是否已有可复用的 AI 分析缓存（只读探测，不写库、不发请求）。 */
    suspend fun hasCachedAiAnalysis(
        bookUrl: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        mode: SpeechAnalysisMode,
        policy: ContentSplitPolicy,
        reasoningLevel: AiReasoningLevel? = null,
    ): Boolean {
        if (mode == SpeechAnalysisMode.Rule || paragraphs.isEmpty()) return false
        val snapshot = try {
            buildAnalysisSnapshot(bookUrl, mode, policy, reasoningLevel)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            return false
        }
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val cached = chapterSpeechGateway.getAnalysis(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = snapshot.resolverVersion,
        ) ?: return false
        if (cached.status !in setOf(
                SpeechAnalysisStatus.Success,
                SpeechAnalysisStatus.Partial,
            )
        ) {
            return false
        }
        val cachedSegments = chapterSpeechGateway.getSegments(cached.id)
        if (cachedSegments.isEmpty()) return false
        // 失败/超时/取消可能留下 AI resolverVersion 下的纯规则壳，必须看到真实 AI 产物；
        // 全章无对白/独白且状态 Success 时无角色可解析，规则结果即最终 AI 可复用缓存。
        val hasAiSegment = cachedSegments.any { it.source == SpeechResolutionSource.Ai }
        val noDialogueToResolve = cached.status == SpeechAnalysisStatus.Success &&
            cachedSegments.none {
                it.roleType == SpeechRoleType.Character || it.roleType == SpeechRoleType.Thought
            }
        return hasAiSegment || noDialogueToResolve
    }

    private suspend fun buildAnalysisSnapshot(
        bookUrl: String,
        mode: SpeechAnalysisMode,
        policy: ContentSplitPolicy,
        reasoningLevel: AiReasoningLevel?,
    ): SpeechAnalysisSnapshot {
        val preset = resolvePreset()
        val effectiveParams = speechAnalysisParams(preset, reasoningLevel)
        val effectiveReasoning = effectiveReasoningLevel(preset, reasoningLevel)
        val profiles = activeProfiles(bookUrl).toList()
        val characterRevision = profiles
            .sortedBy(BookCharacterProfile::id)
            .joinToString("|") { "${it.id}:${it.updatedAt}" }
        val promptHash = MD5Utils.md5Encode(systemPrompt(preset, mode))
        val version = listOf(
            // 与纯规则分段共用同一前缀，AI 结果才不会被误判成规则模式
            ruleResolverVersion(policy),
            policy.identifier,
            VERSION,
            mode.storageValue,
            preset.model.id,
            promptHash,
            effectiveReasoning.storageValue,
            MD5Utils.md5Encode(characterRevision),
        ).joinToString(":")
        return SpeechAnalysisSnapshot(
            preset = preset,
            effectiveParams = effectiveParams,
            effectiveReasoning = effectiveReasoning,
            policyIdentifier = policy.identifier,
            resolverVersion = version,
            profiles = profiles,
        )
    }

    suspend fun resolverVersion(
        bookUrl: String,
        mode: SpeechAnalysisMode,
        policy: ContentSplitPolicy,
        reasoningLevel: AiReasoningLevel? = null,
    ): String {
        if (mode == SpeechAnalysisMode.Rule) return ruleResolverVersion(policy)
        return buildAnalysisSnapshot(bookUrl, mode, policy, reasoningLevel).resolverVersion
    }

    suspend operator fun invoke(
        analysisResult: ChapterSpeechAnalysisResult,
        paragraphs: List<CanonicalSpeechParagraph>,
        mode: SpeechAnalysisMode,
        reasoningLevel: AiReasoningLevel? = null,
        policy: ContentSplitPolicy = ContentSplitPolicy.SentenceLevel,
        now: Long = System.currentTimeMillis(),
        /** 情绪语气演绎开关；false 时只在返回/计划边界投影为中性，不污染落库缓存。 */
        enableSpeechEmotion: Boolean = true,
        /** 已进入合成队列的片段 id：这些片段绝不能被 AI 精修覆盖。 */
        queuedSegmentIds: Set<String> = emptySet(),
        /** 实时队列快照提供器（AI 返回后再次采样，确保请求期间新入队的片段也被保护）。 */
        queuedSegmentIdsProvider: (() -> Set<String>)? = null,
        /**
         * true 时跳过缓存直接重新请求 AI 分析（用户点击「AI 重新分析」）；
         * 仍不覆盖 userLocked=true 的锁定段，请求失败时不写库。
         */
        forceRefresh: Boolean = false,
        snapshot: SpeechAnalysisSnapshot? = null,
        /** 仅复用已有 AI 缓存，绝不发起网络请求（首播快路径探测用）。 */
        cacheOnly: Boolean = false,
    ): ChapterSpeechAnalysisResult {
        if (mode == SpeechAnalysisMode.Rule) {
            return analysisResult.copy(
                segments = projectEmotion(analysisResult.segments, enableSpeechEmotion),
            )
        }
        val analysisSnapshot = snapshot ?: buildAnalysisSnapshot(
            bookUrl = analysisResult.analysis.bookUrl,
            mode = mode,
            policy = policy,
            reasoningLevel = reasoningLevel,
        )
        val fullAiCacheHit = !forceRefresh &&
            analysisResult.fromCache &&
            (
                cacheOnly ||
                    (
                        mode == SpeechAnalysisMode.AiUnderstanding &&
                            analysisResult.segments.all {
                                it.userLocked || it.source == SpeechResolutionSource.Ai
                            }
                        )
                )
        val queuedNow = queuedSegmentIdsProvider?.invoke() ?: queuedSegmentIds
        // cacheOnly 命中且无新角色/锁变更时只读返回，不触发 saveAnalysisMerged 写库事务。
        if (cacheOnly && fullAiCacheHit) {
            return analysisResult.copy(
                segments = projectEmotion(analysisResult.segments, enableSpeechEmotion),
                fromCache = true,
            )
        }
        // 全 AI 缓存命中只跳过 AI 网络生成，不跳过下方的权威锁事务合并与情绪边界投影。
        val pending: PendingRefinement? = if (fullAiCacheHit || cacheOnly) {
            null
        } else {
            val profiles = analysisSnapshot.profiles
            val preset = analysisSnapshot.preset
            val effectiveParams = analysisSnapshot.effectiveParams
            // 入队保护只针对 userLocked；已入队片段由下方跨版本合并按范围钉回，
            // 不能因为前几句已入队就退化整章跳过 AI 理解。
            val protected = analysisResult.segments.any(ChapterSpeechSegment::userLocked)
            when (mode) {
                SpeechAnalysisMode.Rule -> null
                SpeechAnalysisMode.RuleWithAi -> completeRuleSegments(
                    analysisResult = analysisResult,
                    profiles = profiles,
                    preset = preset,
                    params = effectiveParams,
                    now = now,
                    queuedSegmentIds = queuedNow,
                    includeAi = forceRefresh,
                )
                SpeechAnalysisMode.AiUnderstanding -> {
                    // 整段/整页划分下不能走原子理解：`AiSpeechAtomizer` 会按句末标点把一段重新
                    // 拆成多个片段，让用户显式选择的「一段 = 一个播放单元」失效。此时只让 AI
                    // 补全说话人与情绪，边界仍由规则分段器提供的整单元保持。
                    // forceRefresh 时即使存在锁定段也重跑原子理解：锁定段由下方跨版本合并按范围
                    // 钉回，绝不覆盖 userLocked=true，同时保证重新分析真的向 AI 发了请求。
                    if (!policy.allowRoleSplits || (protected && !forceRefresh)) {
                        completeRuleSegments(
                            analysisResult, profiles, preset, effectiveParams, now,
                            queuedNow, includeAi = forceRefresh,
                        )
                    } else {
                        understandAtoms(
                            analysisResult, paragraphs, profiles, preset, effectiveParams, now,
                        )
                    }
                }
            }
        }
        // 新角色提交：只锁提交阶段（绝不持锁跨 AI 请求），单一事务内去重/只插不冲突的新档案。
        val discoveredCandidates = pending?.candidates.orEmpty()
        val resolution: CharacterDiscoveryResult? = if (discoveredCandidates.isEmpty()) {
            null
        } else {
            bookKnowledgeGateway.resolveAndCreateCharacters(
                bookUrl = analysisResult.analysis.bookUrl,
                candidates = discoveredCandidates,
                referencedTempIds = pending?.referencedTempIds.orEmpty(),
                now = now,
            )
        }
        // 只要提交后活跃角色集合与快照不同（新建或并发者先建），就升级到 V1，
        // 避免后提交者仍落盘 V0 导致下次进入多耗一次 AI 请求。
        val profilesUpgraded = resolution != null && (
            resolution.newProfiles.isNotEmpty() ||
                profileRevisionFingerprint(resolution.finalProfiles) !=
                profileRevisionFingerprint(analysisSnapshot.profiles)
            )
        val profilesById = (
            analysisSnapshot.profiles + resolution?.finalProfiles.orEmpty()
            ).associateBy(BookCharacterProfile::id)
        val tempIdToProfile = resolution?.tempIdToProfile.orEmpty()
        val refined = if (pending != null) {
            pending.apply(profilesById, tempIdToProfile)
        } else {
            analysisResult.segments
        }
        // 新建了角色必须重算 resolverVersion（V1）与 analysisId / 全部 segmentId（segmentId 含 analysisId），
        // 使二次进入直接命中 V1 缓存，根除 characterRevision 自我作废的死循环。
        val finalSnapshot = if (profilesUpgraded) {
            snapshotWithProfiles(
                snapshot = analysisSnapshot,
                mode = mode,
                policy = policy,
                profiles = resolution!!.finalProfiles,
            )
        } else {
            analysisSnapshot
        }
        val finalAnalysisId = if (profilesUpgraded) {
            SpeechIdentity.analysisId(
                bookUrl = analysisResult.analysis.bookUrl,
                chapterIndex = analysisResult.analysis.chapterIndex,
                contentHash = analysisResult.analysis.contentHash,
                resolverVersion = finalSnapshot.resolverVersion,
            )
        } else {
            analysisResult.analysis.id
        }
        val finalRefined = if (profilesUpgraded) {
            refined.map { segment ->
                segment.copy(
                    id = SpeechIdentity.segmentId(
                        analysisId = finalAnalysisId,
                        paragraphIndex = segment.paragraphIndex,
                        start = segment.start,
                        end = segment.end,
                    ),
                    analysisId = finalAnalysisId,
                )
            }
        } else {
            refined
        }
        val analysisResolverVersion = if (profilesUpgraded) {
            finalSnapshot.resolverVersion
        } else {
            analysisSnapshot.resolverVersion
        }
        // 跨 resolverVersion 事务内合并：同时核查当前 AI 版本、当前 Rule 版本及可查到的
        // 相关/旧 AI 配置版本最新 DB 片段，按正文范围保留最新 userLocked=true 与已入队段。
        val relatedResolverVersions = buildList {
            add(ruleResolverVersion(policy))
            add(analysisSnapshot.resolverVersion)
            if (profilesUpgraded) add(finalSnapshot.resolverVersion)
        }.distinct()
        val status = if (finalRefined.any { segment ->
                segment.characterId == null && segment.roleType in setOf(
                    SpeechRoleType.Character,
                    SpeechRoleType.Thought,
                )
            }) {
            SpeechAnalysisStatus.Partial
        } else {
            SpeechAnalysisStatus.Success
        }
        val analysis = analysisResult.analysis.copy(
            id = finalAnalysisId,
            resolverVersion = analysisResolverVersion,
            characterRevision = if (profilesUpgraded) {
                characterRevisionFor(resolution!!.finalProfiles)
            } else {
                analysisResult.analysis.characterRevision
            },
            status = status,
            error = "",
            updatedAt = now,
        )
        val finalSegments = chapterSpeechGateway.saveAnalysisMerged(
            analysis = analysis,
            segments = finalRefined,
            relatedResolverVersions = relatedResolverVersions,
        ) { latest, related, incoming ->
            val queuedAtMerge = queuedSegmentIdsProvider?.invoke() ?: queuedNow
            mergeCrossVersionSegments(
                incoming = incoming,
                latest = latest,
                related = related,
                original = analysisResult.segments,
                queuedSegmentIds = queuedAtMerge,
                analysisId = analysis.id,
            )
        }
        resolution?.voiceSearchKeywordsByCharacterId
            ?.takeIf { it.isNotEmpty() }
            ?.let { keywords ->
                val activeIds = finalSegments.mapNotNull { it.characterId }.toSet()
                val kept = keywords.filterKeys { it in activeIds }
                if (kept.isNotEmpty()) {
                    recentVoiceKeywords[
                        "${analysisResult.analysis.bookUrl}#${analysisResult.analysis.chapterIndex}"
                    ] = kept
                }
            }
        // 本章新建/归并角色后必须重建角色表演档案，否则离线降级时 BuildSpeechPlan 拿不到
        // 性别/年龄/性格，本地打分与备用音色链会退化。
        val finalCharacterPerformances = if (resolution != null) {
            resolution.finalProfiles
                .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
                .map { profile ->
                    CharacterPerformanceProfile(
                        characterId = profile.id,
                        role = profile.role,
                        voiceGender = profile.voiceGender,
                        voiceAgeBand = profile.voiceAgeBand,
                        personality = profile.personality,
                        updatedAt = profile.updatedAt,
                    )
                }
        } else {
            analysisResult.characterPerformances
        }
        return analysisResult.copy(
            analysis = analysis,
            segments = projectEmotion(finalSegments, enableSpeechEmotion),
            characterPerformances = finalCharacterPerformances,
            fromCache = analysisResult.fromCache && (fullAiCacheHit || cacheOnly),
        )
    }

    private fun profileRevisionFingerprint(profiles: List<BookCharacterProfile>): String =
        profiles.sortedBy(BookCharacterProfile::id)
            .joinToString("|") { "${it.id}:${it.updatedAt}" }

    /** 与 [ResolveLocalSpeakersUseCase] 同口径的角色修订号，保证 V1 落库后二次进入命中本地解析缓存。 */
    private fun characterRevisionFor(profiles: List<BookCharacterProfile>): String {
        val characters = profiles.map { profile ->
            SpeakerCharacter(
                id = profile.id,
                name = profile.name,
                aliases = GSON.fromJsonArray<String>(profile.aliasesJson).getOrNull().orEmpty(),
                role = profile.role,
                voiceGender = profile.voiceGender,
                voiceAgeBand = profile.voiceAgeBand,
                updatedAt = profile.updatedAt,
            )
        }
        return buildString {
            append(LocalCharacterSpeakerResolver.VERSION)
            append(':')
            append(SpeechIdentity.characterRevision(characters))
        }
    }

    private fun snapshotWithProfiles(
        snapshot: SpeechAnalysisSnapshot,
        mode: SpeechAnalysisMode,
        policy: ContentSplitPolicy,
        profiles: List<BookCharacterProfile>,
    ): SpeechAnalysisSnapshot {
        val preset = snapshot.preset
        val characterRevision = profileRevisionFingerprint(profiles)
        val promptHash = MD5Utils.md5Encode(systemPrompt(preset, mode))
        val version = listOf(
            ruleResolverVersion(policy),
            policy.identifier,
            VERSION,
            mode.storageValue,
            preset.model.id,
            promptHash,
            snapshot.effectiveReasoning.storageValue,
            MD5Utils.md5Encode(characterRevision),
        ).joinToString(":")
        return snapshot.copy(resolverVersion = version, profiles = profiles)
    }

    private fun projectEmotion(
        segments: List<ChapterSpeechSegment>,
        enableSpeechEmotion: Boolean,
    ): List<ChapterSpeechSegment> = if (enableSpeechEmotion) {
        segments
    } else {
        segments.map { it.copy(emotion = SpeechEmotion.Neutral.storageValue) }
    }

    private data class SegmentRange(
        val paragraphIndex: Int,
        val start: Int,
        val end: Int,
    )

    private data class ProtectedCandidate(
        val segment: ChapterSpeechSegment,
        val locked: Boolean,
        val sourceRank: Int,
    )

    private fun ChapterSpeechSegment.rangeKey() = SegmentRange(paragraphIndex, start, end)

    /**
     * 跨版本合并（按正文范围而非同 ID 匹配）：
     * - 保留最新 `userLocked = true` 段（Rule/AI 两个版本都查，按 updatedAt 取新，同范围去重）；
     * - 已入队段 id 先在原始段/Rule 版本/当前版本中换算成正文范围，再以该段原样保护；
     * - 与新结果范围重叠的 incoming 段按保护边界切分或移除，保证最终全文覆盖无重叠、不重读；
     * - 跨版本保留段重新挂到当前 AI analysisId（ID 按新范围重算），保证替换写回一致。
     */
    private fun mergeCrossVersionSegments(
        incoming: List<ChapterSpeechSegment>,
        latest: List<ChapterSpeechSegment>,
        related: List<ChapterSpeechSegment>,
        original: List<ChapterSpeechSegment>,
        queuedSegmentIds: Set<String>,
        analysisId: String,
    ): List<ChapterSpeechSegment> {
        val lockedByRange = LinkedHashMap<SegmentRange, ProtectedCandidate>()
        fun addLocked(segment: ChapterSpeechSegment, sourceRank: Int) {
            if (!segment.userLocked) return
            val key = segment.rangeKey()
            val existing = lockedByRange[key]
            if (existing == null ||
                segment.updatedAt > existing.segment.updatedAt ||
                (segment.updatedAt == existing.segment.updatedAt && sourceRank > existing.sourceRank)
            ) {
                lockedByRange[key] = ProtectedCandidate(segment, locked = true, sourceRank = sourceRank)
            }
        }
        latest.forEach { addLocked(it, 2) }
        related.forEach { addLocked(it, 1) }
        original.forEach { addLocked(it, 0) }

        // 队列 id → 正文范围：original（请求开始时计划）→ Rule 版本 → 当前 AI 版本。
        val queuedCandidates = queuedSegmentIds.mapNotNull { id ->
            original.firstOrNull { it.id == id }
                ?: related.firstOrNull { it.id == id }
                ?: latest.firstOrNull { it.id == id }
                ?: incoming.firstOrNull { it.id == id }
        }.distinctBy { it.rangeKey() }
            .map { ProtectedCandidate(it, locked = false, sourceRank = 2) }

        val orderedProtected = (lockedByRange.values + queuedCandidates).sortedWith(
            compareByDescending<ProtectedCandidate> { it.locked }
                .thenByDescending { it.segment.updatedAt }
                .thenByDescending { it.sourceRank },
        )
        val acceptedProtected = ArrayList<ChapterSpeechSegment>()
        for (candidate in orderedProtected) {
            var pieces = listOf(candidate.segment)
            for (protected in acceptedProtected) {
                pieces = pieces.flatMap { piece ->
                    subtractRange(
                        segment = piece,
                        paragraphIndex = protected.paragraphIndex,
                        cutStart = protected.start,
                        cutEnd = protected.end,
                        analysisId = analysisId,
                        forceRekey = false,
                    )
                }
            }
            pieces.forEach { piece ->
                acceptedProtected += rekeyForCurrentAnalysis(piece, analysisId)
            }
        }

        var remaining = incoming
        for (protected in acceptedProtected) {
            remaining = remaining.flatMap { segment ->
                subtractRange(
                    segment = segment,
                    paragraphIndex = protected.paragraphIndex,
                    cutStart = protected.start,
                    cutEnd = protected.end,
                    analysisId = analysisId,
                    forceRekey = false,
                )
            }
        }
        val combined = ArrayList<ChapterSpeechSegment>(acceptedProtected.size + remaining.size)
        combined += acceptedProtected
        combined += remaining
        val sorted = combined.sortedWith(
            compareBy(ChapterSpeechSegment::paragraphIndex, ChapterSpeechSegment::start),
        )
        var previous: ChapterSpeechSegment? = null
        for (segment in sorted) {
            val prev = previous
            if (prev != null && prev.paragraphIndex == segment.paragraphIndex) {
                require(prev.end <= segment.start) {
                    "Refined speech segments overlap at paragraph ${segment.paragraphIndex}: " +
                        "${prev.start}-${prev.end} vs ${segment.start}-${segment.end}"
                }
            }
            previous = segment
        }
        return sorted
    }

    private fun rekeyForCurrentAnalysis(
        segment: ChapterSpeechSegment,
        analysisId: String,
    ): ChapterSpeechSegment {
        if (segment.analysisId == analysisId) return segment
        return segment.copy(
            id = SpeechIdentity.segmentId(
                analysisId = analysisId,
                paragraphIndex = segment.paragraphIndex,
                start = segment.start,
                end = segment.end,
            ),
            analysisId = analysisId,
        )
    }

    private fun subtractRange(
        segment: ChapterSpeechSegment,
        paragraphIndex: Int,
        cutStart: Int,
        cutEnd: Int,
        analysisId: String,
        forceRekey: Boolean,
    ): List<ChapterSpeechSegment> {
        if (segment.paragraphIndex != paragraphIndex ||
            segment.end <= cutStart || segment.start >= cutEnd
        ) {
            return listOf(if (forceRekey) rekeyForCurrentAnalysis(segment, analysisId) else segment)
        }
        val result = ArrayList<ChapterSpeechSegment>(2)
        if (segment.start < cutStart) {
            result += sliceSegment(segment, segment.start, cutStart, analysisId)
        }
        if (segment.end > cutEnd) {
            result += sliceSegment(segment, cutEnd, segment.end, analysisId)
        }
        return result
    }

    private fun sliceSegment(
        segment: ChapterSpeechSegment,
        newStart: Int,
        newEnd: Int,
        analysisId: String,
    ): ChapterSpeechSegment {
        val offsetStart = newStart - segment.start
        val offsetEnd = newEnd - segment.start
        val sameRange = offsetStart == 0 && offsetEnd == segment.text.length
        if (sameRange && segment.analysisId == analysisId) return segment
        return segment.copy(
            id = SpeechIdentity.segmentId(
                analysisId = analysisId,
                paragraphIndex = segment.paragraphIndex,
                start = newStart,
                end = newEnd,
            ),
            analysisId = analysisId,
            start = newStart,
            end = newEnd,
            chapterPosition = segment.chapterPosition + offsetStart,
            text = segment.text.substring(offsetStart, offsetEnd),
        )
    }

    private suspend fun completeRuleSegments(
        analysisResult: ChapterSpeechAnalysisResult,
        profiles: List<BookCharacterProfile>,
        preset: AiTaskPresetConfig,
        params: AiGenerationParams,
        now: Long,
        queuedSegmentIds: Set<String>,
        /** 强制重新分析时把已是 AI 来源的未锁定段也重新交给 AI 决策。 */
        includeAi: Boolean = false,
    ): PendingRefinement {
        val candidates = analysisResult.segments.filter { segment ->
            if (segment.id in queuedSegmentIds || segment.userLocked) return@filter false
            if (!includeAi && segment.source == SpeechResolutionSource.Ai) return@filter false
            includeAi ||
                segment.confidence < HYBRID_CONFIDENCE_THRESHOLD ||
                (segment.characterId == null && segment.roleType in setOf(
                    SpeechRoleType.Character,
                    SpeechRoleType.Thought,
                ))
        }
        if (candidates.isEmpty()) return PendingRefinement(analysisResult.segments)
        val chunks = candidates.chunkByTextLength(MAX_CHUNK_CHARS) { it.text }
        val roots = chunks.map { chunk ->
            val payload = mapOf(
                "characters" to profiles.map { it.toPromptMap() },
                "segments" to chunk.map { segment ->
                    mapOf(
                        "segmentId" to segment.id,
                        "text" to segment.text,
                        "roleType" to segment.roleType.storageValue,
                        "characterId" to segment.characterId,
                        "emotion" to segment.emotion,
                        "confidence" to segment.confidence,
                    )
                },
            )
            parseRoot(generate(preset, SpeechAnalysisMode.RuleWithAi, payload, params))
        }
        // 每个分块是独立 AI 请求，tempId 只在块内有效：统一加上块前缀避免跨块 "tmp_1" 互相覆盖。
        val chunkNewCharacters = ArrayList<List<DiscoveredCharacterCandidate>>(roots.size)
        val chunkTempIdMaps = ArrayList<Map<String, String>>(roots.size)
        roots.forEachIndexed { index, root ->
            val parsed = parseNewCharacters(root).distinctBy { it.tempId }
            val rawToScoped = HashMap<String, String>(parsed.size)
            chunkNewCharacters += parsed.map { candidate ->
                val scopedId = chunkTempId(index, candidate.tempId)
                rawToScoped[candidate.tempId] = scopedId
                candidate.copy(tempId = scopedId)
            }
            chunkTempIdMaps += rawToScoped
        }
        val newCharacters = chunkNewCharacters.flatten()
        val existingIds = profiles.mapTo(HashSet()) { it.id }
        val updates = linkedMapOf<String, AiSegmentDecision>()
        chunks.forEachIndexed { index, chunk ->
            val chunkIds = chunk.map(ChapterSpeechSegment::id).toSet()
            val rawTempIdMap = chunkTempIdMaps[index]
            // 单条级容错：某一条 AI 输出非法（未知 segmentId/characterId、坏 JSON 项）只丢这一条，
            // 其余照常应用、缺的保持规则结果，绝不整章报废。
            parseSegmentDecisions(roots[index]).forEach { decision ->
                if (decision.segmentId !in chunkIds) return@forEach
                val ref = decision.characterId
                val scopedRef = when {
                    ref == null -> null
                    ref in existingIds -> ref
                    else -> rawTempIdMap[ref] ?: return@forEach
                }
                updates[decision.segmentId] = decision.copy(characterId = scopedRef)
            }
        }
        // 混合模式全部 AI 项均无效：显式失败/降级，不静默当成功
        if (updates.isEmpty()) error("AI 未返回有效分析结果")
        val profilesById = profiles.associateBy(BookCharacterProfile::id)
        val referencedTempIds = HashSet<String>()
        val segments = analysisResult.segments.map { segment ->
            if (segment.id !in updates) return@map segment
            val decision = updates.getValue(segment.id)
            val roleType = decision.roleType
            val rawRef = decision.characterId
            val existing = rawRef?.let(profilesById::get)
            if (roleType != SpeechRoleType.Narrator && rawRef != null && rawRef !in existingIds) {
                referencedTempIds += rawRef
            }
            segment.copy(
                roleType = roleType,
                characterId = if (roleType == SpeechRoleType.Narrator) null else rawRef,
                characterName = if (roleType == SpeechRoleType.Narrator) "" else existing?.name.orEmpty(),
                emotion = decision.emotion,
                confidence = decision.confidence,
                source = SpeechResolutionSource.Ai,
                updatedAt = now,
            )
        }
        return PendingRefinement(
            segments = segments,
            candidates = newCharacters,
            referencedTempIds = referencedTempIds,
        )
    }

    /**
     * 原子理解模式：逐组容错。单组非法（未知 atomId / 跨段 / 重复 / 未知 characterId / 坏 roleType）
     * 只丢该组并回退覆盖到的规则片段，不整章抛错；全部组都无效才显式失败。
     */
    private suspend fun understandAtoms(
        analysisResult: ChapterSpeechAnalysisResult,
        paragraphs: List<CanonicalSpeechParagraph>,
        profiles: List<BookCharacterProfile>,
        preset: AiTaskPresetConfig,
        params: AiGenerationParams,
        now: Long,
    ): PendingRefinement {
        val atoms = paragraphs.flatMap(AiSpeechAtomizer::atomize)
        if (atoms.isEmpty()) return PendingRefinement(analysisResult.segments)
        val paragraphsByIndex = paragraphs.associateBy { it.index }
        val chunks = atoms.chunkByTextLength(MAX_CHUNK_CHARS) { it.text }
        val roots = chunks.map { chunk ->
            val payload = mapOf(
                "characters" to profiles.map { it.toPromptMap() },
                "atoms" to chunk.map { atom ->
                    mapOf("atomId" to atom.id, "text" to atom.text)
                },
            )
            parseRoot(generate(preset, SpeechAnalysisMode.AiUnderstanding, payload, params))
        }
        val chunkNewCharacters = ArrayList<List<DiscoveredCharacterCandidate>>(roots.size)
        val chunkTempIdMaps = ArrayList<Map<String, String>>(roots.size)
        roots.forEachIndexed { index, root ->
            val parsed = parseNewCharacters(root).distinctBy { it.tempId }
            val rawToScoped = HashMap<String, String>(parsed.size)
            chunkNewCharacters += parsed.map { candidate ->
                val scopedId = chunkTempId(index, candidate.tempId)
                rawToScoped[candidate.tempId] = scopedId
                candidate.copy(tempId = scopedId)
            }
            chunkTempIdMaps += rawToScoped
        }
        val newCharacters = chunkNewCharacters.flatten()
        val existingIds = profiles.mapTo(HashSet()) { it.id }
        val profilesById = profiles.associateBy(BookCharacterProfile::id)
        val referencedTempIds = HashSet<String>()
        val result = mutableListOf<ChapterSpeechSegment>()
        var anyValidGroup = false
        chunks.forEachIndexed { chunkIndex, chunk ->
            val rawTempIdMap = chunkTempIdMaps[chunkIndex]
            val rawGroups = parseAtomGroups(roots[chunkIndex])
            val chunkOrder = chunk.mapIndexed { index, atom -> atom.id to index }.toMap()
            val covered = HashSet<String>()
            for (group in rawGroups) {
                val scopedRef = when (val ref = group.characterId) {
                    null -> null
                    in existingIds -> ref
                    else -> rawTempIdMap[ref]
                }
                val grouped = runCatching {
                    if (group.atomIds.isEmpty()) error("empty atomIds")
                    // 严格连续相邻：拒绝 [A, C] 这类跳号跨度，避免拼出 A+B+C 后又补 B 重读
                    val indices = group.atomIds.map { id ->
                        chunkOrder[id] ?: error("unknown atomId")
                    }
                    if (indices.zipWithNext().any { (a, b) -> b != a + 1 }) {
                        error("atoms not contiguous")
                    }
                    val list = indices.map { chunk[it] }
                    if (list.map { it.paragraphIndex }.distinct().size != 1) {
                        error("atoms cross paragraphs")
                    }
                    if (list.zipWithNext().any { (a, b) -> a.end > b.start }) error("atoms out of order")
                    if (group.atomIds.any { it in covered }) error("duplicate atom")
                    if (group.characterId != null && scopedRef == null) {
                        error("unknown characterId")
                    }
                    list
                }.getOrNull() ?: continue
                group.atomIds.forEach { covered += it }
                anyValidGroup = true
                val first = grouped.first()
                val last = grouped.last()
                val paragraph = paragraphsByIndex.getValue(first.paragraphIndex)
                val existing = scopedRef?.let(profilesById::get)
                if (group.roleType != SpeechRoleType.Narrator) {
                    if (scopedRef != null && scopedRef !in existingIds) {
                        referencedTempIds += scopedRef
                    }
                }
                result += ChapterSpeechSegment(
                    id = SpeechIdentity.segmentId(
                        analysisId = analysisResult.analysis.id,
                        paragraphIndex = first.paragraphIndex,
                        start = first.start,
                        end = last.end,
                    ),
                    analysisId = analysisResult.analysis.id,
                    bookUrl = analysisResult.analysis.bookUrl,
                    chapterIndex = analysisResult.analysis.chapterIndex,
                    paragraphIndex = first.paragraphIndex,
                    start = first.start,
                    end = last.end,
                    chapterPosition = paragraph.chapterPosition + first.start,
                    text = paragraph.text.substring(first.start, last.end),
                    roleType = group.roleType,
                    characterId = if (group.roleType == SpeechRoleType.Narrator) null else scopedRef,
                    characterName = if (group.roleType == SpeechRoleType.Narrator) "" else existing?.name.orEmpty(),
                    emotion = group.emotion,
                    confidence = group.confidence,
                    source = SpeechResolutionSource.Ai,
                    createdAt = now,
                    updatedAt = now,
                )
            }
            val uncovered = chunk.filter { it.id !in covered }
            if (uncovered.isNotEmpty()) {
                result += fallbackRuleSegments(
                    uncovered, paragraphsByIndex, analysisResult, now,
                )
            }
        }
        if (!anyValidGroup) {
            val singleAtomSplit = atoms.size == 1 &&
                analysisResult.segments.count {
                    it.paragraphIndex == atoms.single().paragraphIndex
                } > 1
            if (!singleAtomSplit) error("AI 未返回有效原子分析结果")
        }
        val sorted = result.sortedWith(
            compareBy(ChapterSpeechSegment::paragraphIndex, ChapterSpeechSegment::start),
        )
        validateAtomicCoverage(sorted, paragraphs)
        return PendingRefinement(
            segments = sorted,
            candidates = newCharacters,
            referencedTempIds = referencedTempIds,
        )
    }

    /** 最终输出前硬校验：全文逐段连续覆盖、无重叠、无重读。 */
    private fun validateAtomicCoverage(
        segments: List<ChapterSpeechSegment>,
        paragraphs: List<CanonicalSpeechParagraph>,
    ) {
        val byParagraph = segments.groupBy { it.paragraphIndex }
        for (paragraph in paragraphs) {
            if (paragraph.text.isEmpty()) continue
            val list = byParagraph[paragraph.index].orEmpty()
                .sortedBy { it.start }
            require(list.isNotEmpty()) {
                "Atomic speech segments miss paragraph ${paragraph.index}"
            }
            var cursor = 0
            for (segment in list) {
                require(segment.start == cursor) {
                    "Atomic speech segments overlap or gap at paragraph ${paragraph.index}: " +
                        "expected start $cursor but was ${segment.start}"
                }
                require(segment.end > segment.start) {
                    "Atomic speech segment is empty at paragraph ${paragraph.index}"
                }
                cursor = segment.end
            }
            require(cursor == paragraph.text.length) {
                "Atomic speech segments do not cover paragraph ${paragraph.index}: " +
                    "$cursor/${paragraph.text.length}"
            }
        }
    }

    /**
     * 原子理解漏组回退：按每个未覆盖原子所属的**原规则段边界**逐段补齐，
     * 连续漏组跨不同规则段时各自保留自己的角色/属性，绝不整段沿用首个规则角色。
     */
    private fun fallbackRuleSegments(
        atoms: List<AiSpeechAtom>,
        paragraphsByIndex: Map<Int, CanonicalSpeechParagraph>,
        analysisResult: ChapterSpeechAnalysisResult,
        now: Long,
    ): List<ChapterSpeechSegment> {
        val ruleSegments = analysisResult.segments
        val result = ArrayList<ChapterSpeechSegment>()
        atoms.groupBy { it.paragraphIndex }.forEach { (paragraphIndex, list) ->
            val paragraph = paragraphsByIndex[paragraphIndex] ?: return@forEach
            val paragraphRules = ruleSegments
                .filter { it.paragraphIndex == paragraphIndex }
                .sortedBy { it.start }
            val sorted = list.sortedBy { it.start }
            // 按未覆盖原子区间与原规则段区间的交集切分/投影：原子可能横跨规则切开的
            // 旁白+对白边界（例如 "张三说：好。" 单原子），每段交集保留各自原规则属性，
            // 再合并相邻且归属同一规则段的交集，严格无重叠、无缺口、不丢字。
            val pieces = ArrayList<Triple<Int, Int, ChapterSpeechSegment?>>()
            for (atom in sorted) {
                val overlaps = paragraphRules.filter {
                    it.start < atom.end && it.end > atom.start
                }
                if (overlaps.isEmpty()) {
                    pieces += Triple(atom.start, atom.end, null)
                } else {
                    overlaps.forEach { rule ->
                        val start = maxOf(atom.start, rule.start)
                        val end = minOf(atom.end, rule.end)
                        if (start < end) pieces += Triple(start, end, rule)
                    }
                }
            }
            val mergedPieces = ArrayList<Triple<Int, Int, ChapterSpeechSegment?>>()
            for (piece in pieces.sortedWith(compareBy({ it.first }, { it.second }))) {
                val last = mergedPieces.lastOrNull()
                if (last != null && last.second == piece.first &&
                    last.third?.id == piece.third?.id
                ) {
                    mergedPieces[mergedPieces.lastIndex] =
                        Triple(last.first, piece.second, last.third)
                } else if (last == null || last.second <= piece.first) {
                    mergedPieces += piece
                }
            }
            for ((start, end, rule) in mergedPieces) {
                result += ChapterSpeechSegment(
                    id = SpeechIdentity.segmentId(
                        analysisId = analysisResult.analysis.id,
                        paragraphIndex = paragraphIndex,
                        start = start,
                        end = end,
                    ),
                    analysisId = analysisResult.analysis.id,
                    bookUrl = analysisResult.analysis.bookUrl,
                    chapterIndex = analysisResult.analysis.chapterIndex,
                    paragraphIndex = paragraphIndex,
                    start = start,
                    end = end,
                    chapterPosition = paragraph.chapterPosition + start,
                    text = paragraph.text.substring(start, end),
                    roleType = rule?.roleType ?: SpeechRoleType.Unknown,
                    characterId = rule?.characterId,
                    characterName = rule?.characterName.orEmpty(),
                    emotion = rule?.emotion.orEmpty(),
                    confidence = rule?.confidence ?: 0.5f,
                    source = SpeechResolutionSource.Rule,
                    createdAt = rule?.createdAt ?: now,
                    updatedAt = now,
                )
            }
        }
        return result
    }

    private suspend fun generate(
        preset: AiTaskPresetConfig,
        mode: SpeechAnalysisMode,
        payload: Any,
        params: AiGenerationParams,
        timeoutMillis: Long = AI_TIMEOUT_MILLIS,
    ): String = aiTextGateway.generate(
        AiGenerateRequest(
            model = preset.model,
            messages = listOf(
                AiMessage(AiMessageRole.SYSTEM, systemPrompt(preset, mode)),
                AiMessage(AiMessageRole.USER, GSON.toJson(payload)),
            ),
            params = params,
            timeoutMillis = timeoutMillis,
        )
    ).getOrThrow().text

    private suspend fun resolvePreset(): AiTaskPresetConfig =
        aiProfileGateway.getTaskPreset(AiTaskType.ANALYZE_SPEECH)
            ?: aiProfileGateway.getTaskPreset(AiTaskType.CHAT)
            ?: error("No AI model configured for speech analysis")

    private suspend fun activeProfiles(bookUrl: String): List<BookCharacterProfile> =
        bookKnowledgeGateway.getCharacterProfiles(bookUrl, 200)
            .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }

    private fun systemPrompt(preset: AiTaskPresetConfig, mode: SpeechAnalysisMode): String {
        val custom = preset.promptTemplate.takeIf {
            preset.taskType == AiTaskType.ANALYZE_SPEECH && it.isNotBlank()
        }
        return buildString {
            append(custom ?: DEFAULT_PROMPT)
            append("\nReturn only one JSON object. Never rewrite text and never invent IDs.")
            append("\nYou may add a top-level \"newCharacters\" array for speakers missing from characters: ")
            append("[{\"tempId\":string,\"name\":string,\"aliases\":[string],")
            append("\"voiceGender\":\"male|female|unknown\",")
            append("\"voiceAgeBand\":\"child|teen|young_adult|adult|elderly|unknown\",")
            append("\"personality\":string,\"voiceSearchKeywords\":[string]}]. ")
            append("Keep personality within 80 characters and voiceSearchKeywords 1-2 Chinese words. ")
            append("A segment characterId may reference an existing characterId or a tempId from ")
            append("newCharacters; never return story text, only IDs and labels.")
            if (mode == SpeechAnalysisMode.RuleWithAi) {
                append("\nReturn {\"segments\":[{\"segmentId\":string,\"roleType\":")
                append("\"narrator|character|thought|unknown\",\"characterId\":string|null,")
                append("\"emotion\":\"neutral|cheerful|sad|angry|fearful|surprised|disgusted|whispering|calm\",")
                append("\"confidence\":number}]}. Return one decision for every input segment.")
            } else {
                append("\nGroup every atom exactly once and in input order. Groups cannot cross paragraphs.")
                append("\nReturn {\"segments\":[{\"atomIds\":[string],\"roleType\":")
                append("\"narrator|character|thought|unknown\",\"characterId\":string|null,")
                append("\"emotion\":\"neutral|cheerful|sad|angry|fearful|surprised|disgusted|whispering|calm\",")
                append("\"confidence\":number}]}.")
            }
        }
    }

    private fun chunkTempId(chunkIndex: Int, tempId: String): String = "$chunkIndex:$tempId"

    private fun parseNewCharacters(root: JsonObject): List<DiscoveredCharacterCandidate> =
        root.get("newCharacters")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
            runCatching {
                val item = element.asJsonObject
                val tempId = item.optionalString("tempId")?.trim().orEmpty()
                val name = item.optionalString("name")?.trim().orEmpty()
                if (tempId.isEmpty() || name.isEmpty()) return@runCatching null
                val confidence = item.get("confidence")?.takeUnless { it.isJsonNull }
                    ?.let { runCatching { it.asFloat }.getOrNull() }
                    ?.coerceIn(0f, 1f) ?: 0.8f
                DiscoveredCharacterCandidate(
                    tempId = tempId,
                    name = name,
                    aliases = item.stringList("aliases"),
                    voiceGender = item.optionalString("voiceGender").orEmpty(),
                    voiceAgeBand = item.optionalString("voiceAgeBand").orEmpty(),
                    personality = item.optionalString("personality").orEmpty(),
                    voiceSearchKeywords = item.stringList("voiceSearchKeywords"),
                    confidence = confidence,
                )
            }.getOrNull()
        }.orEmpty()

    private fun JsonObject.stringList(name: String): List<String> {
        val element = get(name)?.takeUnless { it.isJsonNull } ?: return emptyList()
        return when {
            element.isJsonArray -> element.asJsonArray.mapNotNull { item ->
                runCatching { item.asString }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)
            }
            element.isJsonPrimitive -> listOfNotNull(
                runCatching { element.asString }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)
            )
            else -> emptyList()
        }
    }

    private fun parseSegmentDecisions(root: JsonObject): List<AiSegmentDecision> =
        root.get("segments")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
            // 单条解析失败只丢这一条，不整章报废
            runCatching {
                val item = element.asJsonObject
                AiSegmentDecision(
                    segmentId = item.requiredString("segmentId"),
                    roleType = item.roleType(),
                    characterId = item.optionalString("characterId"),
                    emotion = item.emotion(),
                    confidence = item.confidence(),
                )
            }.getOrNull()
        }.orEmpty()

    private fun parseAtomGroups(root: JsonObject): List<AiAtomGroup> =
        root.get("segments")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
            runCatching {
                val item = element.asJsonObject
                val ids = item.get("atomIds")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.map { atom -> atom.asString } ?: error("missing atomIds")
                AiAtomGroup(
                    atomIds = ids,
                    roleType = item.roleType(),
                    characterId = item.optionalString("characterId"),
                    emotion = item.emotion(),
                    confidence = item.confidence(),
                )
            }.getOrNull()
        }.orEmpty()

    private fun parseRoot(text: String): JsonObject {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        require(start >= 0 && end > start) { "AI response is not a JSON object" }
        val parsed = JsonParser.parseString(text.substring(start, end + 1))
        require(parsed.isJsonObject) { "AI response root is not a JSON object" }
        return parsed.asJsonObject
    }

    private fun JsonObject.roleType(): SpeechRoleType {
        val value = requiredString("roleType")
        require(value in SpeechRoleType.entries.map(SpeechRoleType::storageValue)) {
            "AI response has invalid roleType: $value"
        }
        return SpeechRoleType.fromStorage(value)
    }

    private fun JsonObject.emotion(): String =
        SpeechEmotion.fromStorage(optionalString("emotion").orEmpty()).storageValue

    private fun JsonObject.confidence(): Float =
        get("confidence")?.takeUnless { it.isJsonNull }?.asFloat?.coerceIn(0f, 1f) ?: 0f

    private fun JsonObject.requiredString(name: String): String =
        optionalString(name)?.takeIf(String::isNotBlank) ?: error("AI response misses $name")

    private fun JsonObject.optionalString(name: String): String? =
        get(name)?.takeUnless { it.isJsonNull }?.asString

    private fun BookCharacterProfile.toPromptMap(): Map<String, Any?> = mapOf(
        "characterId" to id,
        "name" to name,
        "aliases" to truncatedPromptAliases(aliasesJson, name),
        "role" to role,
        "voiceGender" to voiceGender,
        "voiceAgeBand" to voiceAgeBand,
        "personality" to personality.trim().take(MAX_PROMPT_PERSONALITY_CHARS),
    )

    private fun truncatedPromptAliases(raw: String, name: String): List<String> {
        val result = ArrayList<String>(MAX_PROMPT_ALIASES)
        var totalChars = 0
        for (alias in CastVoicePicker.parseTags(raw)) {
            if (result.size >= MAX_PROMPT_ALIASES) break
            val cleaned = alias.trim().take(MAX_PROMPT_ALIAS_CHARS)
            if (cleaned.isEmpty() || cleaned == name.trim() || cleaned in result) continue
            if (totalChars + cleaned.length > MAX_PROMPT_ALIAS_TOTAL_CHARS) break
            result += cleaned
            totalChars += cleaned.length
        }
        return result
    }

    private fun <T> List<T>.chunkByTextLength(
        maxLength: Int,
        text: (T) -> String,
    ): List<List<T>> {
        if (isEmpty()) return emptyList()
        val result = mutableListOf<MutableList<T>>()
        var current = mutableListOf<T>()
        var length = 0
        forEach { item ->
            val itemLength = text(item).length
            if (current.isNotEmpty() && length + itemLength > maxLength) {
                result += current
                current = mutableListOf()
                length = 0
            }
            current += item
            length += itemLength
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    private data class AiSegmentDecision(
        val segmentId: String,
        val roleType: SpeechRoleType,
        val characterId: String?,
        val emotion: String,
        val confidence: Float,
    )

    private data class AiAtomGroup(
        val atomIds: List<String>,
        val roleType: SpeechRoleType,
        val characterId: String?,
        val emotion: String,
        val confidence: Float,
    )

    /**
     * AI 精修结果：分段里的 characterId 可能暂时是本次响应的 tempId，等角色提交事务完成后
     * 由 [apply] 统一映射为最终档案 id/name（被拒绝或未建档的 tempId 清空为未知）。
     */
    private data class PendingRefinement(
        val segments: List<ChapterSpeechSegment>,
        val candidates: List<DiscoveredCharacterCandidate> = emptyList(),
        val referencedTempIds: Set<String> = emptySet(),
    ) {
        fun apply(
            profilesById: Map<String, BookCharacterProfile>,
            tempIdToProfile: Map<String, BookCharacterProfile>,
        ): List<ChapterSpeechSegment> = segments.map { segment ->
            if (segment.roleType == SpeechRoleType.Narrator) {
                if (segment.characterId == null && segment.characterName.isEmpty()) segment
                else segment.copy(characterId = null, characterName = "")
            } else {
                val ref = segment.characterId ?: return@map segment
                val profile = profilesById[ref] ?: tempIdToProfile[ref]
                when {
                    profile != null && (segment.characterId != profile.id ||
                        segment.characterName != profile.name) ->
                        segment.copy(characterId = profile.id, characterName = profile.name)
                    profile == null && ref in referencedTempIds ->
                        segment.copy(characterId = null, characterName = "")
                    else -> segment
                }
            }
        }
    }

    companion object {
        const val VERSION = "ai-speech-analysis-v3"
        private const val MAX_CHUNK_CHARS = 6_000
        private const val MAX_PROMPT_ALIASES = 4
        private const val MAX_PROMPT_ALIAS_CHARS = 16
        private const val MAX_PROMPT_ALIAS_TOTAL_CHARS = 48
        private const val MAX_PROMPT_PERSONALITY_CHARS = 80
        private const val HYBRID_CONFIDENCE_THRESHOLD = 0.75f
        private const val AI_TIMEOUT_MILLIS = 90_000L
        private const val DEFAULT_PROMPT =
            "Analyze fiction speech for text-to-speech. Distinguish narration, spoken dialogue, " +
                "internal thought and unknown speech. Resolve speakers only from the supplied " +
                "character IDs, infer emotion conservatively, and use null when uncertain."
    }
}

/**
 * Request params for AI speech analysis.
 *
 * The caller's level wins because the preset/model default (MEDIUM) would otherwise force thinking
 * on for every analysis: models that think by default (Zhipu GLM, DeepSeek) then spend the answer on
 * `reasoning_content` and the strict JSON contract of this task fails. AUTO keeps the presets in
 * charge, mirroring [io.legado.app.domain.usecase.IdentifyBookCharactersUseCase.identifyStream].
 */
internal fun effectiveReasoningLevel(
    preset: AiTaskPresetConfig,
    reasoningLevel: AiReasoningLevel? = null,
): AiReasoningLevel = reasoningLevel
    ?.takeUnless { it == AiReasoningLevel.AUTO }
    ?: preset.params.reasoningLevel

internal fun speechAnalysisParams(
    preset: AiTaskPresetConfig,
    reasoningLevel: AiReasoningLevel? = null,
): AiGenerationParams = preset.params.copy(
    temperature = 0f,
    reasoningLevel = reasoningLevel
        ?.takeUnless { it == AiReasoningLevel.AUTO }
        ?: preset.params.reasoningLevel,
)
