package io.legado.app.help.readaloud.cast

import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.CastCharacter
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ReadAloudDegradeState
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.feature.reader.core.cast.CastMarkers
import io.legado.app.ui.config.readConfig.ReadConfig
import org.koin.core.context.GlobalContext

/**
 * 多角色朗读的分配覆盖层：已分配的引号段用那个角色的音色读，其余一律旁白。
 *
 * 归属权威是分配表（`chapter_role_assignments`）注入正文的标记，不是官方规则/AI 分析的结果——
 * 分配表能改到句，朗读就得跟到句。官方链路负责切分，这里只把「谁念哪一段」换成用户的分配。
 * 标记是否送给引擎由朗读服务的 `speechText()` 决定（偏移算完后才去掉，见 [CastMarkers.strip]）。
 *
 * 开关口径：「多角色朗读」决定我们这套分配发不发生效；「多角色分配」决定正文里有没有标记与胶囊。
 * 标记的唯一来源是「多角色分配」注入正文的那份文本，本层只读它、绝不自己补标记——
 * 关掉分配就是没有分配信息可读，整章旁白（引擎侧若认这套标记则另说）。
 */
object CastSpeechOverlay {

    /**
     * 一段已分配对话的朗读范围：章内偏移 [start, end] 之内的句子说这个角色的声音。
     *
     * start 取**开引号**而不是标记：一句对话常被子标点切成多个播放单元，
     * 首单元从引号起算（在标记之前），按标记位置比就会把这句话判成旁白。
     * [ordinal] 是这句对话的分配锚点序号。
     */
    internal data class Span(
        val start: Int,
        val end: Int,
        val name: String,
        val pool: String,
        val ordinal: Int = -1,
    )

    suspend fun apply(
        bookUrl: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        plan: List<SpeechPlanItem>,
        /** 角色绑定音色不可用、按固定降级链回退时的只读通知（默认空实现保持既有调用方兼容）。 */
        onVoiceFallback: (ReadAloudDegradeState.VoiceFallbackNotice) -> Unit = {},
    ): List<SpeechPlanItem> {
        if (plan.isEmpty()) return plan
        val multiRole = ReadConfig.useMultiSpeaker
        // 提前返回的这几路整章按旁白读，计划会直接当播放队列用：不发声段仍要按同一口径丢掉
        if (!multiRole) return dropSilentUnits(plan).first
        val assignments = if (paragraphs.isEmpty()) {
            emptyMap()
        } else {
            appDb.chapterRoleAssignmentDao.getForChapter(bookUrl, chapterIndex)
                .filter { it.characterName.isNotBlank() && it.characterId.isNotBlank() }
                .associate { it.quoteOrdinal to (it.characterName to it.voicePoolLabel) }
        }
        val spans = spansOf(paragraphs, assignments = assignments)
        if (spans.isEmpty()) {
            val (kept, dropped) = dropSilentUnits(plan)
            AppLog.put(
                "多角色朗读: 第${chapterIndex + 1}章本章未分配角色，整章按旁白读；丢掉 $dropped 个不发声单元"
            )
            return kept
        }
        val gateway = runCatching { GlobalContext.get().get<ReadAloudVoiceGateway>() }
            .getOrNull() ?: return dropSilentUnits(plan).first
        val characters = appDb.castCharacterDao.getByBook(bookUrl)
        val enabledVoices = gateway.getEnabledVoices()
        val voices = enabledVoices.associateBy { it.id }
        val narrator = gateway.bindingVoice(
            bookUrl,
            BookVoiceBinding.SUBJECT_NARRATOR,
            voices,
        )
        val profiles = runCatching {
            appDb.bookKnowledgeDao.getCharacterProfiles(bookUrl, 500)
        }.getOrDefault(emptyList())
        val bindings = gateway.getBindings(bookUrl)
            .associateBy { it.subjectType to it.subjectId }
        val overlayVoiceContext = OverlayCharacterVoiceContext(
            bookUrl = bookUrl,
            bindings = bindings,
            voices = voices,
            traitsById = enabledVoices.associate {
                it.id to CastVoicePicker.parseTraits(it.traitsJson)
            },
            narrator = narrator,
            defaultVoice = null,
            usage = bindings.values
                .filter {
                    it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER &&
                        it.voiceId.isNotBlank()
                }
                .groupingBy { it.voiceId }
                .eachCount(),
        )
        // 官方人物页/AI 识别建的角色可能还没选过音色（没进过配音页）：按声音池就地补一次，
        // 否则那句角色台词会退回旁白音。ensureVoice 幂等，选完落库并镜像绑定。
        val picked = HashMap<String, CastCharacter>()
        var voiced = 0
        val sample = StringBuilder()
        val result = ArrayList<SpeechPlanItem>()

        /** 一个切块 → 一个朗读单元。音色优先级：分配表角色 > 旁白。 */
        suspend fun speechFor(
            item: SpeechPlanItem,
            piece: Piece,
            span: Span?,
        ): SpeechPlanItem {
            val delta = piece.start - item.segment.chapterPosition
            val spoken = piece.text
            val character = span?.let { characters.match(it.name, it.pool) }
            // 播放单元里保留标记原文：偏移要按含标记的正文算，去掉标记是送进引擎前的最后一步
            val segment = item.segment.copy(
                text = spoken,
                start = item.segment.start + delta,
                end = item.segment.start + delta + spoken.length,
                chapterPosition = piece.start,
            )
            if (character == null) {
                return item.copy(
                    segment = segment.copy(
                        roleType = SpeechRoleType.Narrator,
                        characterId = null,
                        characterName = "",
                    ),
                    voice = narrator,
                    fallbackVoices = emptyList(),
                    characterPerformance = null,
                )
            }
            val resolved = picked.getOrPut(character.id) {
                CastVoicePicker.ensureVoice(character)
            }
            val profile = CastVoicePicker.resolveCanonicalProfile(
                resolved.name,
                resolved.id,
                profiles,
            )
            val resolution = resolveOverlayCharacterVoice(
                context = overlayVoiceContext,
                characterId = resolved.id,
                characterName = resolved.name,
                profile = profile,
                mirrorVoiceId = resolved.voiceId,
            )
            val characterVoice = resolution.characterVoice
            if (characterVoice == null) {
                AppLog.put(
                    "多角色朗读: 角色「${resolved.name}」的音色 ${resolved.voiceId} " +
                        "不在启用的音色表里，按固定降级链回退",
                )
            } else {
                voiced++
                if (sample.isEmpty()) {
                    sample.append("${resolved.name}=${characterVoice.displayName}")
                        .append('/').append(characterVoice.engineType)
                        .append('/').append(characterVoice.engineId)
                        .append(" speaker=").append(characterVoice.speakerId.ifBlank { "空" })
                        .append(" 旁白=").append(narrator?.displayName ?: "无")
                        .append('/').append(narrator?.engineType ?: "-")
                }
            }
            resolution.notice?.let(onVoiceFallback)
            return item.copy(
                segment = segment.copy(
                    roleType = SpeechRoleType.Character,
                    characterId = resolved.id,
                    characterName = resolved.name,
                ),
                voice = resolution.voice,
                fallbackVoices = resolution.fallbackVoices,
                characterPerformance = item.characterPerformance?.takeIf {
                    overlayPerformanceMatches(it.characterId, resolved.id, profile?.id)
                },
            )
        }

        plan.forEach { item ->
            // 用户手动锁定的段：归属角色/旁白或心声类型/情绪/来源与锁标记一律原样保留，
            // 正文分配不得改写；只有当前音色缺失或不可用时沿固定降级链保底声音。
            if (item.segment.userLocked) {
                result += lockedSpeechItem(item, voices, narrator)
                return@forEach
            }
            piecesOf(item, spans).forEach { piece ->
                result += speechFor(item, piece, piece.span)
            }
        }
        val (kept, blankDropped) = dropSilentUnits(result)
        AppLog.put(
            "多角色朗读: 本章 ${plan.size} 个朗读单元，$voiced 段用角色音" +
                "；丢掉 $blankDropped 个不发声单元（无可发音字符，无声占位）" +
                "；$sample"
        )
        return kept
    }

    /**
     * 把一个朗读单元按「谁在说」切成连续片段。
     *
     * 「整段」「整页」划分下一个单元就是一整段，旁白和已分配台词混在里面：只按单元起点判断
     * 归属（早先的做法）会让整段被判给旁白，表现就是划分方式一改整章角色音全丢。
     * 这里在台词边界上切开，每块各用各的声音；句级划分下台词本来就自成一个单元，
     * 切完还是一块，行为不变。同角色的相邻片段合并，不在台词中间制造停顿。
     */
    internal fun piecesOf(item: SpeechPlanItem, spans: List<Span>): List<Piece> {
        val raw = item.segment.text
        // 抹平版只用来判「这块除了标记还剩不剩下可念的字」，等长替换保证下标两边一致
        val blanked = CastMarkers.blank(raw)
        val base = item.segment.chapterPosition
        val end = base + raw.length
        val own = spans.filter { it.start < end && it.end > base }.sortedBy { it.start }
        if (own.isEmpty()) return listOf(Piece(base, raw, null))
        val cuts = buildList {
            add(base)
            own.forEach {
                add(it.start.coerceIn(base, end))
                add(it.end.coerceIn(base, end))
            }
            add(end)
        }.distinct().sorted()
        val pieces = ArrayList<Piece>()
        for (index in cuts.indices.drop(1)) {
            val from = cuts[index - 1]
            val to = cuts[index]
            if (to <= from) continue
            // 取起点最靠后的那条：嵌套引号都分配过时，念的是里层那个角色
            val span = own.filter { it.start <= from && from < it.end }.maxByOrNull { it.start }
            val slice = raw.substring(from - base, to - base)
            val tail = pieces.lastIndex
            if (tail >= 0 && pieces[tail].span === span) {
                pieces[tail] = Piece(pieces[tail].start, pieces[tail].text + slice, span)
            } else {
                pieces.add(Piece(from, slice, span))
            }
        }
        // 只剩标点/空白（含只有标记）的碎片不值得单独成一句
        return pieces.filter {
            blanked.substring(it.start - base, it.start - base + it.text.length).isNotBlank()
        }.ifEmpty { listOf(Piece(base, raw, null)) }
    }

    /** 单元内一段同一说话人的范围：章内绝对起点 [start] + 该范围的文字（标记原样带着）。 */
    internal data class Piece(
        val start: Int,
        val text: String,
        val span: Span?,
    )

    /**
     * 从带标记的正文里量出每段已分配对话的范围。
     *
     * 标记只在开引号后出现一次，而一句对话常被标点切成多段（默认划分方式就切在
     * 「。！？…」，段与段之间还可能是不同的朗读单元），所以范围必须按引号配对算，
     * 且**跨单元共用一个引号栈**：闭引号落在后面的单元里也要能收口，否则对话后半句
     * 会掉回旁白。只有首段带标记，其余段靠落在这对引号之间认领。
     * 收尾引号缺失（漏引号、章末未完）时读到该单元末尾。
     */
    /** 栈里的一对未闭合引号：期望的闭引号、开引号的章内绝对位置、引号内标记坐标、锚点序号、直接分配信息。 */
    private class Open(
        val close: Char,
        val at: Int,
        val marker: Pair<Int, Int>?,
        val ordinal: Int,
        val assignedName: String? = null,
        val assignedPool: String? = null,
    )

    internal fun spansOf(
        paragraphs: List<CanonicalSpeechParagraph>,
        assignments: Map<Int, Pair<String, String>> = emptyMap(),
    ): List<Span> {
        val markers = paragraphs.map { CastMarkers.findMarkers(it.text) }
        val claimed = markers.map { BooleanArray(it.size) }
        val spans = ArrayList<Span>()
        // 与注入/胶囊同一套锚点计数：段级变声器存在分配表里，靠引号序号才认领得到
        val tracker = CastMarkers.CastQuoteTracker()
        // 栈顶 = 未闭合的引号（见 [Open]）
        val stack = ArrayList<Open>()
        paragraphs.forEachIndexed { paragraphIndex, paragraph ->
            val text = paragraph.text
            if (text.isEmpty()) return@forEachIndexed
            val base = paragraph.chapterPosition
            val own = markers[paragraphIndex]
            for ((offset, ch) in text.withIndex()) {
                val isAnchor = tracker.feed(ch)
                // 收口判据与 CastMarkers.CastQuoteTracker.feed 同规则：栈顶等这个闭号就收，
                // 只作闭符号的字符在更下面那层等着也要一路弹过去。内层引号等不到自己的闭号
                // （台词里混进的英文撇号）时不弹，这份镜像栈会永久卡住，之后的台词只能靠章末
                // 兜底收口，范围就错了。
                val top = stack.lastOrNull()
                val closingAt = when {
                    top != null && ch == top.close -> stack.size - 1
                    ch in CastMarkers.CloseOnlyQuotes -> stack.indexOfLast { it.close == ch }
                    else -> -1
                }
                if (closingAt >= 0) {
                    while (stack.size - 1 > closingAt) stack.removeAt(stack.size - 1)
                    val closing = stack.removeAt(stack.size - 1)
                    val located = closing.marker
                    val marker = if (located != null) {
                        val (markerParagraph, markerIndex) = located
                        claimed[markerParagraph][markerIndex] = true
                        markers[markerParagraph][markerIndex]
                    } else null
                    val name = marker?.name ?: closing.assignedName
                    if (name != null) {
                        spans += Span(
                            start = closing.at,
                            // 闭引号算进台词里：整段划分会正好在闭引号处切开范围，
                            // 不含它就等于把句尾那个引号丢给下一个说话人
                            end = base + offset + 1,
                            name = name,
                            pool = marker?.voicePoolLabel ?: closing.assignedPool.orEmpty(),
                            ordinal = closing.ordinal,
                        )
                    }
                    continue
                }
                for ((open, close) in CastMarkers.QuotePairs) {
                    if (ch == open) {
                        val ordinal = if (isAnchor) tracker.lastCastOrdinal else -1
                        val assigned = if (isAnchor) assignments[ordinal] else null
                        stack.add(
                            Open(
                                close = close,
                                at = base + offset,
                                marker = own.indexOfFirst { m -> m.start == offset + 1 }
                                    .takeIf { it >= 0 }
                                    ?.let { paragraphIndex to it },
                                ordinal = ordinal,
                                assignedName = assigned?.first,
                                assignedPool = assigned?.second,
                            ),
                        )
                        break
                    }
                }
            }
        }
        // 到章末仍没配到闭引号的：从开引号读到它所在单元的末尾。
        stack.forEach { open ->
            val located = open.marker
            val marker = if (located != null) {
                val (markerParagraph, markerIndex) = located
                if (!claimed[markerParagraph][markerIndex]) {
                    claimed[markerParagraph][markerIndex] = true
                    markers[markerParagraph][markerIndex]
                } else null
            } else null
            val name = marker?.name ?: open.assignedName ?: return@forEach
            val endParagraph = located?.first ?: paragraphs.indexOfFirst {
                open.at >= it.chapterPosition &&
                    open.at <= it.chapterPosition + it.text.length
            }.takeIf { it >= 0 } ?: paragraphs.lastIndex
            val endParagraphData = paragraphs[endParagraph]
            spans += Span(
                start = open.at,
                end = endParagraphData.chapterPosition + endParagraphData.text.length,
                name = name,
                pool = marker?.voicePoolLabel ?: open.assignedPool.orEmpty(),
                ordinal = open.ordinal,
            )
        }
        markers.forEachIndexed { paragraphIndex, own ->
            val base = paragraphs[paragraphIndex].chapterPosition
            own.forEachIndexed { index, marker ->
                if (!claimed[paragraphIndex][index]) {
                    spans += Span(
                        base + marker.start,
                        base + paragraphs[paragraphIndex].text.length,
                        marker.name,
                        marker.voicePoolLabel,
                    )
                }
            }
        }
        return spans
    }

    private fun List<CastCharacter>.match(name: String, pool: String): CastCharacter? =
        firstOrNull { it.name == name && it.poolLabel == pool }
            ?: firstOrNull { it.name == name }

    /** 配音页给某个主体绑定的音色；旁白的 subjectId 就是它自己。 */
    private suspend fun ReadAloudVoiceGateway.bindingVoice(
        bookUrl: String,
        subjectId: String,
        voices: Map<String, ReadAloudVoice>,
    ): ReadAloudVoice? {
        val subjectType = if (subjectId == BookVoiceBinding.SUBJECT_NARRATOR) {
            BookVoiceBinding.SUBJECT_NARRATOR
        } else {
            BookVoiceBinding.SUBJECT_CHARACTER
        }
        return getBinding(bookUrl, subjectType, subjectId)?.voiceId?.let(voices::get)
    }
}

/** 覆盖层解析角色音色所需的只读音色/绑定快照（一次章节构建内不变）。 */
internal data class OverlayCharacterVoiceContext(
    val bookUrl: String,
    val bindings: Map<Pair<String, String>, BookVoiceBinding>,
    val voices: Map<String, ReadAloudVoice>,
    val traitsById: Map<String, CastVoicePicker.VoiceTraits>,
    val narrator: ReadAloudVoice?,
    val defaultVoice: ReadAloudVoice? = null,
    val usage: Map<String, Int> = emptyMap(),
)

internal data class OverlayCharacterVoiceResolution(
    /** 实际主音色：角色绑定/镜像音色，绑定不可用时落到固定降级链首位。 */
    val voice: ReadAloudVoice?,
    val fallbackVoices: List<ReadAloudVoice>,
    val notice: ReadAloudDegradeState.VoiceFallbackNotice?,
    /** 角色自己的音色；为空表示原绑定/镜像音色不可用，已走固定降级链。 */
    val characterVoice: ReadAloudVoice?,
)

/**
 * 解析已分配角色的音色：主档 id 与 cast id 双口径查绑定，绑定不可用时复用
 * [BuildSpeechPlanUseCase.fixedFallbackChain]（同性别闲置备用 → 书籍旁白 → 全局默认），
 * 绝不串成其他角色的音色。
 */
internal fun resolveOverlayCharacterVoice(
    context: OverlayCharacterVoiceContext,
    characterId: String,
    characterName: String,
    profile: BookCharacterProfile?,
    mirrorVoiceId: String,
): OverlayCharacterVoiceResolution {
    val profileId = profile?.id?.takeIf { it.isNotBlank() && it != characterId }
    fun bindingVoiceIdOf(subjectId: String): String? =
        context.bindings[BookVoiceBinding.SUBJECT_CHARACTER to subjectId]
            ?.voiceId
            ?.takeIf { it.isNotBlank() }

    val castBindingId = bindingVoiceIdOf(characterId)
    val profileBindingId = profileId?.let(::bindingVoiceIdOf)
    val requestedVoiceId = mirrorVoiceId.takeIf { it.isNotBlank() }
        ?: castBindingId
        ?: profileBindingId
    val characterVoice = requestedVoiceId?.let(context.voices::get)
        ?: castBindingId?.let(context.voices::get)
        ?: profileBindingId?.let(context.voices::get)
    val chain = BuildSpeechPlanUseCase.fixedFallbackChain(
        characterId = characterId,
        gender = profile?.voiceGender,
        bindings = context.bindings,
        voices = context.voices.values.toList(),
        traitsById = context.traitsById,
        narrator = context.narrator,
        defaultVoice = context.defaultVoice,
        usage = context.usage,
        bookUrl = context.bookUrl,
        canonicalName = profile?.name?.takeIf { it.isNotBlank() } ?: characterName,
        excludeId = null,
    )
    val primary = characterVoice ?: chain.firstOrNull()
    val fallbackVoices = chain.filterNot { it.id == primary?.id }
    val notice = if (characterVoice == null && primary != null) {
        ReadAloudDegradeState.VoiceFallbackNotice(
            characterId = characterId,
            requestedVoiceId = requestedVoiceId.orEmpty(),
            requestedName = requestedVoiceId.orEmpty(),
            fallbackVoiceId = primary.id,
            fallbackName = primary.displayName,
            reason = if (requestedVoiceId != null) {
                "角色绑定音色不可用，按固定降级链回退"
            } else {
                "角色无可用权威绑定，按固定降级链回退"
            },
        )
    } else {
        null
    }
    return OverlayCharacterVoiceResolution(
        voice = primary,
        fallbackVoices = fallbackVoices,
        notice = notice,
        characterVoice = characterVoice,
    )
}

/** 演出档案的主档 id 与 cast id 都视为同一个角色，避免两个 ID 不一致时丢演出参数。 */
internal fun overlayPerformanceMatches(
    performanceCharacterId: String?,
    castCharacterId: String,
    profileId: String?,
): Boolean = performanceCharacterId != null &&
    (performanceCharacterId == castCharacterId || performanceCharacterId == profileId)

/**
 * 用户手动锁定的朗读单元：整段归属（roleType/characterId/characterName/emotion/source/userLocked）
 * 与正文一字不改；仅当当前音色缺失或不在启用音色表里时，沿固定降级链
 * （单元自带备用音色 → 书籍旁白）补一个能出声的音色。
 */
internal fun lockedSpeechItem(
    item: SpeechPlanItem,
    voices: Map<String, ReadAloudVoice>,
    narrator: ReadAloudVoice?,
): SpeechPlanItem {
    val current = item.voice
    if (current != null && voices.containsKey(current.id)) return item
    val fallback = item.fallbackVoices.firstOrNull { voices.containsKey(it.id) }
        ?: narrator?.takeIf { voices.containsKey(it.id) }
        ?: return item
    return item.copy(
        voice = fallback,
        fallbackVoices = item.fallbackVoices.filterNot { it.id == fallback.id },
    )
}
