package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import java.util.UUID

/**
 * 把用户对单句台词的纠错写成权威锁定段。
 *
 * Rule 分析行（[ruleResolverVersion]）始终保留整章完整分段，并在编辑范围上替换/切分旧段，
 * 因此后续 [AnalyzeChapterSpeechUseCase] 命中规则缓存或 AI 重新分析都不会丢字或重读。
 * 同时把同一锁定段镜像到调用方提供的、已存在的 AI resolverVersion 缓存行，
 * 避免页面展示的 AI 结果在重新分析前仍停留在旧归属。
 *
 * 新建角色统一经 [BookKnowledgeGateway.upsertCharacterProfile]，UI 侧不得直连 DAO。
 */
class SaveLockedSpeechSegmentUseCase(
    private val chapterSpeechGateway: ChapterSpeechGateway,
    private val analyzeChapterSpeech: AnalyzeChapterSpeechUseCase,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
) {

    data class LockEdit(
        val paragraphIndex: Int,
        val start: Int,
        val end: Int,
        val roleType: SpeechRoleType,
        val characterId: String? = null,
        val characterName: String = "",
        val emotion: String = SpeechEmotion.Neutral.storageValue,
    )

    data class Request(
        val bookUrl: String,
        val chapterIndex: Int,
        val paragraphs: List<CanonicalSpeechParagraph>,
        val policy: ContentSplitPolicy = ContentSplitPolicy.SentenceLevel,
        val edit: LockEdit,
        /** 当前页面可能正在展示的 AI resolverVersion；只镜像到真实存在的缓存行。 */
        val mirrorResolverVersions: List<String> = emptyList(),
        val now: Long = System.currentTimeMillis(),
    )

    data class Result(
        val lockedSegment: ChapterSpeechSegment,
        val ruleAnalysis: ChapterSpeechAnalysis,
        val mirroredResolverVersions: List<String> = emptyList(),
        /** 重试后仍失败的镜像版本；非空时调用方必须如实告知用户，不能假报完全同步成功。 */
        val failedMirrorResolverVersions: List<String> = emptyList(),
    )

    suspend operator fun invoke(request: Request): Result {
        val edit = request.edit
        val paragraph = request.paragraphs.firstOrNull { it.index == edit.paragraphIndex }
            ?: error("段落不存在：${edit.paragraphIndex}")
        require(edit.start >= 0 && edit.end > edit.start && edit.end <= paragraph.text.length) {
            "锁定范围越界：${edit.start}-${edit.end}/${paragraph.text.length}"
        }
        val normalized = normalizeRole(edit)
        val roleType = normalized.first
        val characterId = normalized.second
        val rawCharacterName = normalized.third
        val characterName = if (characterId != null && rawCharacterName.isEmpty()) {
            bookKnowledgeGateway.getCharacterProfile(request.bookUrl, characterId)?.name.orEmpty()
        } else {
            rawCharacterName
        }
        val emotion = SpeechEmotion.fromStorage(edit.emotion).storageValue
        val ruleVersion = ruleResolverVersion(request.policy)
        val contentHash = SpeechIdentity.chapterContentHash(request.paragraphs)

        // 先保证 Rule 权威行是整章完整规则分段（无缓存时由 Analyze 生成并落库）。
        val analysisResult = analyzeChapterSpeech(
            bookUrl = request.bookUrl,
            chapterIndex = request.chapterIndex,
            paragraphs = request.paragraphs,
            resolverVersion = ruleVersion,
            policy = request.policy,
            now = request.now,
        )
        val ruleAnalysis = analysisResult.analysis
        val existingSegment = analysisResult.segments.firstOrNull {
            it.paragraphIndex == edit.paragraphIndex && it.start == edit.start && it.end == edit.end
        }
        val lockedSegment = ChapterSpeechSegment(
            id = SpeechIdentity.segmentId(
                analysisId = ruleAnalysis.id,
                paragraphIndex = edit.paragraphIndex,
                start = edit.start,
                end = edit.end,
            ),
            analysisId = ruleAnalysis.id,
            bookUrl = request.bookUrl,
            chapterIndex = request.chapterIndex,
            paragraphIndex = edit.paragraphIndex,
            start = edit.start,
            end = edit.end,
            chapterPosition = paragraph.chapterPosition + edit.start,
            text = paragraph.text.substring(edit.start, edit.end),
            roleType = roleType,
            characterId = characterId,
            characterName = characterName,
            emotion = emotion,
            confidence = 1f,
            source = SpeechResolutionSource.User,
            userLocked = true,
            createdAt = existingSegment?.createdAt ?: request.now,
            updatedAt = request.now,
        )
        val mergedRule = applyLock(
            segments = analysisResult.segments,
            locked = lockedSegment,
            analysisId = ruleAnalysis.id,
        )
        val finalRuleSegments = mergeWithLatestLocks(
            incoming = mergedRule,
            latest = analysisResult.segments,
            related = emptyList(),
            analysisId = ruleAnalysis.id,
        )
        val ruleAnalysisToSave = ruleAnalysis.copy(
            status = statusOf(finalRuleSegments),
            error = "",
            updatedAt = request.now,
        )
        chapterSpeechGateway.saveAnalysisMerged(
            analysis = ruleAnalysisToSave,
            segments = finalRuleSegments,
            relatedResolverVersions = emptyList(),
        ) { latest, related, incoming ->
            mergeWithLatestLocks(
                incoming = incoming,
                latest = latest,
                related = related,
                analysisId = ruleAnalysisToSave.id,
            )
        }

        val mirroredVersions = mutableListOf<String>()
        val failedVersions = mutableListOf<String>()
        val targetVersions = (request.mirrorResolverVersions + ruleVersion)
            .asSequence()
            .filter { it.isNotBlank() && it != ruleVersion }
            .distinct()
            .toList()
        for (version in targetVersions) {
            // ChapterSpeechGateway.saveAnalysisMerged 单次只在一个事务内替换单个 analysis，
            // 跨 analysis 无法与上方 Rule 行合并成同一事务（网关接口不允许修改，且不能拆写边界）。
            // 因此以先提交的 Rule 行为权威源：每个 AI 版本逐个 best-effort 镜像，
            // 失败时重读最新段重算一次（兜底重算）；若重试后仍失败，把该版本记入
            // failedMirrorResolverVersions 交给调用方如实提示，绝不静默假报同步成功。
            // Rule 锁不受影响，下次 AI 重新分析会经 RefineSpeechWithAiUseCase 的跨版本合并
            // 把规则锁自动合回，不留下半残状态。
            val firstAttempt = runCatching {
                mirrorLockToExistingAnalysis(
                    version = version,
                    request = request,
                    lockedSegment = lockedSegment,
                    contentHash = contentHash,
                    ruleVersion = ruleVersion,
                )
            }
            val mirrored = firstAttempt.getOrElse {
                val retry = runCatching {
                    mirrorLockToExistingAnalysis(
                        version = version,
                        request = request,
                        lockedSegment = lockedSegment,
                        contentHash = contentHash,
                        ruleVersion = ruleVersion,
                    )
                }
                if (retry.isFailure) {
                    failedVersions += version
                }
                retry.getOrDefault(false)
            }
            if (mirrored) mirroredVersions += version
        }

        return Result(
            lockedSegment = lockedSegment,
            ruleAnalysis = ruleAnalysisToSave,
            mirroredResolverVersions = mirroredVersions,
            failedMirrorResolverVersions = failedVersions,
        )
    }

    /**
     * 把权威锁镜像到已存在的 AI resolverVersion 缓存行；不存在或无段时跳过。
     * 镜像锁保留旧匹配段的 createdAt，且在事务合并回调里以最新段重算，
     * 避免读取旧快照写出半残段或丢掉历史字段。
     */
    private suspend fun mirrorLockToExistingAnalysis(
        version: String,
        request: Request,
        lockedSegment: ChapterSpeechSegment,
        contentHash: String,
        ruleVersion: String,
    ): Boolean {
        val aiAnalysis = chapterSpeechGateway.getAnalysis(
            bookUrl = request.bookUrl,
            chapterIndex = request.chapterIndex,
            contentHash = contentHash,
            resolverVersion = version,
        ) ?: return false
        val aiSegments = chapterSpeechGateway.getSegments(aiAnalysis.id)
        if (aiSegments.isEmpty()) return false
        val baseAiLock = lockedSegment.copy(
            id = SpeechIdentity.segmentId(
                analysisId = aiAnalysis.id,
                paragraphIndex = lockedSegment.paragraphIndex,
                start = lockedSegment.start,
                end = lockedSegment.end,
            ),
            analysisId = aiAnalysis.id,
            createdAt = mirrorCreatedAt(aiSegments, lockedSegment),
        )
        val initialSegments = mergeWithLatestLocks(
            incoming = applyLock(
                segments = aiSegments,
                locked = baseAiLock,
                analysisId = aiAnalysis.id,
            ),
            latest = aiSegments,
            related = emptyList(),
            analysisId = aiAnalysis.id,
        )
        val aiAnalysisToSave = aiAnalysis.copy(
            status = statusOf(initialSegments),
            error = "",
            updatedAt = request.now,
        )
        chapterSpeechGateway.saveAnalysisMerged(
            analysis = aiAnalysisToSave,
            segments = initialSegments,
            relatedResolverVersions = listOf(ruleVersion),
        ) { latest, related, _ ->
            // 事务内以最新段重算，并保留旧匹配段的 createdAt（而非新建为 now）。
            val freshLock = baseAiLock.copy(
                createdAt = mirrorCreatedAt(latest, lockedSegment),
            )
            val recomputed = applyLock(
                segments = latest,
                locked = freshLock,
                analysisId = aiAnalysis.id,
            )
            mergeWithLatestLocks(
                incoming = recomputed,
                latest = latest,
                related = related,
                analysisId = aiAnalysis.id,
            )
        }
        return true
    }

    /** 镜像锁的 createdAt：优先旧同范围匹配段，其次被切分的重叠旧段，最后才用锁定段自身的创建时间。 */
    private fun mirrorCreatedAt(
        segments: List<ChapterSpeechSegment>,
        locked: ChapterSpeechSegment,
    ): Long = segments.firstOrNull {
        it.paragraphIndex == locked.paragraphIndex &&
            it.start == locked.start &&
            it.end == locked.end
    }?.createdAt ?: segments.firstOrNull {
        it.paragraphIndex == locked.paragraphIndex &&
            it.start < locked.end &&
            it.end > locked.start
    }?.createdAt ?: locked.createdAt

    /**
     * 新建角色并返回权威档案；同名（未删除）角色直接复用，避免重复行撞唯一索引。
     */
    suspend fun createCharacter(
        bookUrl: String,
        rawName: String,
        now: Long = System.currentTimeMillis(),
    ): BookCharacterProfile {
        val name = rawName.trim()
        require(name.isNotEmpty()) { "角色名不能为空" }
        val existing = bookKnowledgeGateway.getCharacterProfiles(bookUrl, 500)
            .firstOrNull { it.name.trim() == name }
        if (existing != null) {
            if (existing.status != BookCharacterProfile.STATUS_DELETED) return existing
            // (bookUrl, name) 有唯一索引，软删角色只能按原 id 复活，不能插入同名的第二个 id。
            val revived = existing.copy(
                status = BookCharacterProfile.STATUS_ACTIVE,
                source = BookCharacterProfile.SOURCE_USER,
                updatedAt = now,
            )
            bookKnowledgeGateway.upsertCharacterProfile(revived)
            return revived
        }
        val profile = BookCharacterProfile(
            id = UUID.randomUUID().toString(),
            bookUrl = bookUrl,
            name = name,
            status = BookCharacterProfile.STATUS_ACTIVE,
            source = BookCharacterProfile.SOURCE_USER,
            confidence = 1f,
            createdAt = now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertCharacterProfile(profile)
        return profile
    }

    private fun normalizeRole(edit: LockEdit): Triple<SpeechRoleType, String?, String> =
        when (edit.roleType) {
            SpeechRoleType.Narrator, SpeechRoleType.Unknown ->
                Triple(edit.roleType, null, "")

            SpeechRoleType.Character, SpeechRoleType.Thought -> {
                val id = edit.characterId?.trim()?.takeIf { it.isNotEmpty() }
                val name = if (id == null) "" else edit.characterName.trim()
                Triple(edit.roleType, id, name)
            }
        }

    private fun statusOf(segments: List<ChapterSpeechSegment>): SpeechAnalysisStatus =
        if (segments.any { segment ->
                segment.characterId == null && segment.roleType in setOf(
                    SpeechRoleType.Character,
                    SpeechRoleType.Thought,
                )
            }
        ) {
            SpeechAnalysisStatus.Partial
        } else {
            SpeechAnalysisStatus.Success
        }

    /**
     * 把 [locked] 范围写入 [segments]：
     * - 完整落在锁定范围内的旧段被移除；
     * - 与锁定范围部分重叠的旧段按边界切分，保留两侧原文与属性；
     * - 锁定段始终按 [analysisId] 重算 id，绝不跨 analysis 混用 id。
     */
    private fun applyLock(
        segments: List<ChapterSpeechSegment>,
        locked: ChapterSpeechSegment,
        analysisId: String,
    ): List<ChapterSpeechSegment> {
        val result = ArrayList<ChapterSpeechSegment>(segments.size + 1)
        for (segment in segments) {
            if (segment.paragraphIndex != locked.paragraphIndex ||
                segment.end <= locked.start || segment.start >= locked.end
            ) {
                result += rekey(segment, analysisId)
            } else {
                if (segment.start < locked.start) {
                    result += slice(segment, segment.start, locked.start, analysisId)
                }
                if (segment.end > locked.end) {
                    result += slice(segment, locked.end, segment.end, analysisId)
                }
            }
        }
        result += rekey(locked, analysisId)
        val sorted = result.sortedWith(
            compareBy(ChapterSpeechSegment::paragraphIndex, ChapterSpeechSegment::start),
        )
        validateNoOverlap(sorted)
        return sorted
    }

    /**
     * 在事务合并回调里保留并发写入的更新锁定段；同范围时保留 updatedAt 更新的一方，
     * 当前正在保存的新锁（updatedAt = now）不会被旧锁覆盖。
     */
    private fun mergeWithLatestLocks(
        incoming: List<ChapterSpeechSegment>,
        latest: List<ChapterSpeechSegment>,
        related: List<ChapterSpeechSegment>,
        analysisId: String,
    ): List<ChapterSpeechSegment> {
        val locksByRange = LinkedHashMap<Triple<Int, Int, Int>, ChapterSpeechSegment>()
        fun consider(segment: ChapterSpeechSegment) {
            if (!segment.userLocked) return
            val key = Triple(segment.paragraphIndex, segment.start, segment.end)
            val current = locksByRange[key]
            if (current == null || segment.updatedAt > current.updatedAt) {
                locksByRange[key] = segment
            }
        }
        latest.forEach(::consider)
        related.forEach(::consider)
        var result = incoming
        for (lock in locksByRange.values.sortedWith(compareBy({ it.paragraphIndex }, { it.start }))) {
            // 本次保存的新锁（或它切出的残留锁）与旧锁重叠且 updatedAt 不旧于旧锁时，
            // 旧锁已被用户这次编辑取代，不能让旧范围反向覆盖新锁。
            val superseded = result.any { candidate ->
                candidate.userLocked &&
                    candidate.paragraphIndex == lock.paragraphIndex &&
                    candidate.start < lock.end &&
                    candidate.end > lock.start &&
                    candidate.updatedAt >= lock.updatedAt
            }
            if (superseded) continue
            result = applyLock(result, rekey(lock, analysisId), analysisId)
        }
        return result
    }

    private fun rekey(segment: ChapterSpeechSegment, analysisId: String): ChapterSpeechSegment {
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

    private fun slice(
        segment: ChapterSpeechSegment,
        newStart: Int,
        newEnd: Int,
        analysisId: String,
    ): ChapterSpeechSegment {
        val offsetStart = newStart - segment.start
        val offsetEnd = newEnd - segment.start
        if (segment.analysisId == analysisId &&
            offsetStart == 0 &&
            offsetEnd == segment.text.length
        ) {
            return segment
        }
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

    private fun validateNoOverlap(sorted: List<ChapterSpeechSegment>) {
        var previous: ChapterSpeechSegment? = null
        for (segment in sorted) {
            val prev = previous
            if (prev != null && prev.paragraphIndex == segment.paragraphIndex) {
                require(prev.end <= segment.start) {
                    "锁定后片段重叠：段落 ${segment.paragraphIndex} " +
                        "${prev.start}-${prev.end} 与 ${segment.start}-${segment.end}"
                }
            }
            previous = segment
        }
    }
}
