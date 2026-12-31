package io.legado.app.help.readaloud.segment

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechSegmentDraft

/**
 * Performs deterministic, pagination-independent speech segmentation.
 *
 * Every non-empty input paragraph is fully covered by ordered, non-overlapping output ranges.
 * Character identity resolution is intentionally left to a later stage.
 *
 * 输入段落已经是「内容划分方式」切好的朗读单元；[ContentSplitPolicy.allowRoleSplits] 为 false 时
 * （整段/整页划分）不再在单元内按引号与冒号拆出角色片段，保证一个单元就是一个播放片段。
 */
object RuleBasedSpeechSegmenter {

    const val VERSION = "rule-segmenter-v4-content-split"

    private val quotePairs = mapOf(
        '“' to '”',
        '‘' to '’',
        '「' to '」',
        '『' to '』',
        '"' to '"',
        '\'' to '\'',
    )
    private val sentencePunctuation = setOf('。', '！', '？', '…', '!', '?')

    /**
     * 心声动词；`暗道` 前排除「走进/一条」这类名词用法，
     * 避免把「他走进暗道，四周一片漆黑。」误判成心理活动。
     */
    private const val thoughtVerbPattern =
        "(?:心里想|心中暗道|心中暗想|心中默念|心下暗道|心下暗想|心下想|暗暗想|默默想|" +
            "心想|心道|暗想|想道|暗忖|思忖|" +
            "(?<![走进来到穿过入通往向从在出回上的条个座处段有这那见着现])暗道)"
    private val thoughtCueRegex = Regex("$thoughtVerbPattern[，,：:\\s]*$")
    private val unquotedThoughtCueRegex = Regex("$thoughtVerbPattern[，,：:、]")
    private val speechCueRegex = Regex(
        "(?:说|说道|问|问道|答|答道|喊|喊道|叫|叫道|喝道|笑道|低声道|沉声道|怒道|开口道)$"
    )

    /** 说话动词（仅用于紧贴引号前后锚定判档，避免把叙述里的引用语境误判为台词）。 */
    private val speechVerbRegex = Regex(
        "(?:说道|说|问道|问|答道|答|喊道|喊|叫道|叫|喝道|骂道|笑道|吼道|低声道|沉声道|怒道|" +
            "开口道|开口|嘟囔|嘟哝|呢喃|喃喃|低语|嘀咕|冷笑|嗤笑)"
    )

    /** 引用/术语语境：`名为“青锋”`、`小说里的'术语'` 这类引号不是角色台词。 */
    private val termReferenceRegex = Regex(
        "(?:名为|叫做|叫作|所谓|术语|写着|印着|标着|称作|称为|里的|中的|上的|这个词|这几个字|二字)"
    )

    /** 剥离引号前后的标点再判断是不是「说话动词收尾」。 */
    private val cueTrimChars = setOf('：', ':', '，', ',', ' ', '\u3000', '。', '！', '？', '…', '!', '?')

    /** 整段几乎只有这一句引号对白时，句首句尾允许的填充标点。 */
    private val standalonePunctuation = setOf(
        '，', ',', '。', '！', '？', '!', '?', '…', '、', '；', ';', ' ', '\u3000',
    )

    fun segment(paragraphs: List<CanonicalSpeechParagraph>): List<SpeechSegmentDraft> =
        segment(paragraphs, ContentSplitPolicy.SentenceLevel)

    fun segment(
        paragraphs: List<CanonicalSpeechParagraph>,
        policy: ContentSplitPolicy?,
    ): List<SpeechSegmentDraft> {
        if (paragraphs.isEmpty()) return emptyList()
        if (policy != null && !policy.allowRoleSplits) {
            return paragraphs.mapNotNull { paragraph ->
                if (paragraph.text.isEmpty()) null
                else paragraph.segment(
                    0,
                    paragraph.text.length,
                    SpeechRoleType.Narrator,
                    0.95f,
                )
            }
        }
        val result = mutableListOf<SpeechSegmentDraft>()
        var openQuote: OpenQuote? = null

        paragraphs.forEach { paragraph ->
            val text = paragraph.text
            if (text.isEmpty()) return@forEach
            var cursor = 0

            openQuote?.let { quote ->
                val close = text.indexOf(quote.close)
                if (close < 0) {
                    result += paragraph.segment(
                        0,
                        text.length,
                        quote.roleType,
                        0.68f,
                        quote.emotion,
                    )
                    return@forEach
                }
                result += paragraph.segment(0, close + 1, quote.roleType, 0.68f, quote.emotion)
                cursor = close + 1
                openQuote = null
            }

            while (cursor < text.length) {
                val openIndex = text.indexOfNextQuote(cursor)
                if (openIndex < 0) {
                    addPlainSegments(result, paragraph, cursor, text.length)
                    break
                }
                addPlainSegments(result, paragraph, cursor, openIndex)
                val open = text[openIndex]
                val closeChar = quotePairs.getValue(open)
                val closeIndex = text.indexOf(closeChar, openIndex + 1)
                val roleType = quoteRole(text, openIndex, closeIndex)
                val context = text.substring((openIndex - 32).coerceAtLeast(0), openIndex)
                val spokenText = text.substring(
                    openIndex + 1,
                    if (closeIndex < 0) text.length else closeIndex,
                )
                val emotion = if (roleType == SpeechRoleType.Narrator) {
                    ""
                } else {
                    SpeechEmotionDetector.detect(spokenText, context).storageValue
                }
                if (closeIndex < 0) {
                    result += paragraph.segment(
                        openIndex,
                        text.length,
                        roleType,
                        0.68f,
                        emotion,
                    )
                    openQuote = OpenQuote(closeChar, roleType, emotion)
                    break
                }
                result += paragraph.segment(
                    openIndex,
                    closeIndex + 1,
                    roleType,
                    0.72f,
                    emotion,
                )
                cursor = closeIndex + 1
            }
        }

        return mergeAdjacent(result)
    }

    private fun addPlainSegments(
        output: MutableList<SpeechSegmentDraft>,
        paragraph: CanonicalSpeechParagraph,
        start: Int,
        end: Int,
    ) {
        if (start >= end) return
        val text = paragraph.text
        val thoughtCueEnd = findUnquotedThoughtCueEnd(text, start, end)
        if (thoughtCueEnd != null) {
            output += paragraph.segment(start, thoughtCueEnd, SpeechRoleType.Narrator, 0.9f)
            output += paragraph.segment(thoughtCueEnd, end, SpeechRoleType.Thought, 0.58f)
            return
        }
        val colon = (start until end).firstOrNull { text[it] == '：' || text[it] == ':' }
        if (colon != null) {
            val cue = text.substring(start, colon).trimEnd()
            if (cue.length in 1..24 && speechCueRegex.containsMatchIn(cue)) {
                output += paragraph.segment(start, colon + 1, SpeechRoleType.Narrator, 0.9f)
                if (colon + 1 < end) {
                    val emotion = SpeechEmotionDetector.detect(
                        text.substring(colon + 1, end),
                        cue,
                    ).storageValue
                    output += paragraph.segment(
                        colon + 1,
                        end,
                        SpeechRoleType.Character,
                        0.58f,
                        emotion,
                    )
                }
                return
            }
        }
        output += paragraph.segment(start, end, SpeechRoleType.Narrator, 0.95f)
    }

    /**
     * 无引号心声引导词的结束位置（含紧随的停顿标点）；
     * 没有引导词或引导后没有内容时返回 null，避免产生空的心理活动段。
     */
    private fun findUnquotedThoughtCueEnd(text: String, start: Int, end: Int): Int? {
        val match = unquotedThoughtCueRegex.find(text.substring(start, end)) ?: return null
        val cueEnd = start + match.range.last + 1
        return cueEnd.takeIf { it < end }
    }

    /**
     * 判断一对引号是角色对白（Character）还是叙述里的引用词（Narrator）。
     *
     * 短台词（`“好！”`、`“滚！”`、`“嗯”`、`「不」`）不能只按长度判旁白：结合说话动词、
     * 句末标点与「整段就是一句对白」的对话上下文，才把它们正确识别为角色对白；
     * `此物名为“青锋”` 这类真正嵌在叙述里的短引用词仍判旁白。
     */
    private fun quoteRole(text: String, openIndex: Int, closeIndex: Int): SpeechRoleType {
        val contextBefore = text.substring((openIndex - 24).coerceAtLeast(0), openIndex)
        if (thoughtCueRegex.containsMatchIn(contextBefore)) return SpeechRoleType.Thought
        if (closeIndex < 0) return SpeechRoleType.Character
        val inner = text.substring(openIndex + 1, closeIndex).trim()
        if (inner.isEmpty()) return SpeechRoleType.Narrator
        val contextAfter = text.substring(closeIndex + 1, (closeIndex + 25).coerceAtMost(text.length))
        val hasTerminal = inner.any(sentencePunctuation::contains)
        val termContext = termReferenceRegex.containsMatchIn(contextBefore) ||
            termReferenceRegex.containsMatchIn(contextAfter)
        // 明确紧邻引号的说话动词优先于「里的/中的」这类弱引用语境：
        // 「他看着手里的剑喊道：“滚！”」必须判对白，不能被「里的」压掉。
        val hasSpeechVerb = speechVerbBefore(contextBefore) || speechVerbAfter(contextAfter)
        val standalone = isStandaloneQuote(text, openIndex, closeIndex)
        return if (standalone || hasSpeechVerb || hasTerminal && !termContext ||
            inner.length >= 6 && !termContext
        ) {
            SpeechRoleType.Character
        } else {
            SpeechRoleType.Narrator
        }
    }

    /** 引号前紧邻的说话动词必须贴着引号收尾（限定长度窗口，不做全文任意匹配）。 */
    private fun speechVerbBefore(contextBefore: String): Boolean {
        val stripped = contextBefore.trimEnd { it in cueTrimChars }
        if (stripped.isEmpty() || stripped.length > 12) return false
        if (stripped.last() in speechVerbEndings) return true
        val match = speechVerbRegex.find(stripped) ?: return false
        return match.range.last == stripped.lastIndex
    }

    /** 引号后紧邻的说话动词必须以引号结束处开头（允许标点/空白间隔）。 */
    private fun speechVerbAfter(contextAfter: String): Boolean {
        val leading = contextAfter.trimStart { it in cueTrimChars }
        if (leading.isEmpty()) return false
        val match = speechVerbRegex.find(leading) ?: return false
        return match.range.first == 0
    }

    /** 整段除标点/空白外几乎只有这一句引号对白。 */
    private fun isStandaloneQuote(text: String, openIndex: Int, closeIndex: Int): Boolean {
        val before = text.substring(0, openIndex).trim { it.isWhitespace() }
        val after = text.substring(closeIndex + 1).trim { it.isWhitespace() }
        return before.all { it in standalonePunctuation } && after.all { it in standalonePunctuation }
    }

    /** 说话动词的常见收尾字。用单字收尾是为了兜住「摇头道」「咬牙道」这类固定搭配。 */
    private val speechVerbEndings = setOf('道', '说', '问', '答', '喊', '叫')

    private fun String.indexOfNextQuote(start: Int): Int {
        var index = start
        while (index < length) {
            val value = this[index]
            if (value in quotePairs && !isWordApostrophe(index)) return index
            index++
        }
        return -1
    }

    private fun String.isWordApostrophe(index: Int): Boolean {
        if (this[index] != '\'') return false
        return getOrNull(index - 1)?.isLetterOrDigit() == true &&
            getOrNull(index + 1)?.isLetterOrDigit() == true
    }

    private fun CanonicalSpeechParagraph.segment(
        start: Int,
        end: Int,
        roleType: SpeechRoleType,
        confidence: Float,
        emotion: String = "",
    ) = SpeechSegmentDraft(
        paragraphIndex = index,
        start = start,
        end = end,
        chapterPosition = chapterPosition + start,
        text = text.substring(start, end),
        roleType = roleType,
        confidence = confidence,
        emotion = emotion,
    )

    private fun mergeAdjacent(segments: List<SpeechSegmentDraft>): List<SpeechSegmentDraft> {
        if (segments.size < 2) return segments
        val result = mutableListOf<SpeechSegmentDraft>()
        segments.forEach { segment ->
            val previous = result.lastOrNull()
            if (
                previous != null &&
                previous.paragraphIndex == segment.paragraphIndex &&
                previous.end == segment.start &&
                previous.roleType == segment.roleType &&
                previous.source == segment.source &&
                previous.emotion == segment.emotion
            ) {
                result[result.lastIndex] = previous.copy(
                    end = segment.end,
                    text = previous.text + segment.text,
                    confidence = minOf(previous.confidence, segment.confidence),
                )
            } else {
                result += segment
            }
        }
        return result
    }

    private data class OpenQuote(
        val close: Char,
        val roleType: SpeechRoleType,
        val emotion: String,
    )
}
