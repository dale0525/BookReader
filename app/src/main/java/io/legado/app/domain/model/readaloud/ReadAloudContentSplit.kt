package io.legado.app.domain.model.readaloud

import io.legado.app.domain.model.readaloud.ContentSplitPolicies.resolve
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode

/**
 * 一个朗读划分单元：在章节语义文本中的绝对位置 + 该位置的原始文本。
 *
 * [chapterPosition] 是模型侧唯一的坐标来源，调用方不得用累加偏移推算，
 * 因为按页切分不引入换行符，累加会漂移。
 */
data class ReadAloudSplitUnit(
    val text: String,
    val chapterPosition: Int,
)

/**
 * 内容划分策略：把使用者选择的划分方式固化成切分所需的最小输入。
 *
 * [allowRoleSplits] 为 false 时表示「一个划分单元内不再按引号/冒号拆成多个片段」，
 * 即整段/整页模式下段落本身就是一个播放单元，多角色朗读也不会在段内产生停顿。
 */
data class ContentSplitPolicy(
    val mode: ReadAloudContentSplitMode,
    val symbols: Set<Char>,
    val allowRoleSplits: Boolean,
) {
    /** 设置或缓存失效用的稳定标识，不参与切分计算。 */
    val identifier: String = buildString {
        append(mode.storageValue)
        append(':')
        append(if (allowRoleSplits) '1' else '0')
        append(':')
        append(symbols.sorted().joinToString(""))
    }

    companion object {
        /**
         * 不指定划分方式时的默认策略：按句末标点划分并允许段内角色切分。
         */
        val SentenceLevel = ContentSplitPolicy(
            mode = ReadAloudContentSplitMode.SmartMerge,
            symbols = ReadAloudSplitSymbol.sentenceEnds,
            allowRoleSplits = true,
        )
    }
}

/**
 * 把使用者选择的划分方式解析成实际切分策略。
 *
 * R2 起只有 SmartMerge / Sentence 两档：两档都按句末标点做句级切分并允许段内角色切分，
 * 区别只在播放队列/合成计划层是否合并同说话人片段，因此不再随多角色开关改变切分粒度。
 */
object ContentSplitPolicies {

    /** 兼容旧调用方：不再按多角色开关切换划分方式。 */
    fun resolve(
        mode: ReadAloudContentSplitMode,
        @Suppress("UNUSED_PARAMETER") useMultiSpeaker: Boolean,
    ): ReadAloudContentSplitMode = mode

    fun forMode(
        mode: ReadAloudContentSplitMode,
        @Suppress("UNUSED_PARAMETER") storedSymbols: Collection<String> = emptySet(),
    ): ContentSplitPolicy = ContentSplitPolicy(
        mode = mode,
        symbols = ReadAloudSplitSymbol.sentenceEnds,
        allowRoleSplits = true,
    )
}

/**
 * 「内容划分方式」设置值的编解码。
 *
 * 旧版本曾用 `方式|标点` 编码；R2 删除标点多选后仍兼容解码旧编码，只保留映射后的两档模式。
 */
object ReadAloudContentSplitSetting {

    private const val SEPARATOR = '|'

    fun encode(
        mode: ReadAloudContentSplitMode,
        @Suppress("UNUSED_PARAMETER") symbols: Collection<Char> = emptyList(),
    ): String = mode.storageValue

    fun decode(value: String): Pair<ReadAloudContentSplitMode, Set<Char>> {
        val modePart = value.substringBefore(SEPARATOR)
        return ReadAloudContentSplitMode.fromStorage(modePart) to emptySet()
    }
}

/**
 * 「按符号」划分方式可选的标点。展示顺序与设置页顺序一致。
 */
enum class ReadAloudSplitSymbol(val symbol: Char, val labelKey: String) {
    FullStop('。', "symbol_period"),
    Exclamation('！', "symbol_exclamation"),
    Question('？', "symbol_question"),
    Ellipsis('…', "symbol_ellipsis"),
    Semicolon('；', "symbol_semicolon"),
    Comma('，', "symbol_comma"),
    EnumerationComma('、', "symbol_enumeration_comma"),
    Colon('：', "symbol_colon"),
    Dot('.', "symbol_halfwidth_period"),
    Bang('!', "symbol_halfwidth_exclamation"),
    QuestionMark('?', "symbol_halfwidth_question"),
    HalfSemicolon(';', "symbol_halfwidth_semicolon"),
    HalfComma(',', "symbol_halfwidth_comma"),
    HalfColon(':', "symbol_halfwidth_colon"),
    ;

    companion object {
        /** 「默认」与「按符号」在未另行选择时的句末标点集合。 */
        val sentenceEnds: Set<Char> = setOf('。', '！', '？', '…')

        private val bySymbol: Map<Char, ReadAloudSplitSymbol> = entries.associateBy { it.symbol }

        fun fromSymbol(symbol: Char): ReadAloudSplitSymbol? = bySymbol[symbol]

        /** 把存储值过滤成合法标点集合；空集合回退到句末标点，避免「按符号」退化成整段。 */
        fun resolveSymbols(stored: Collection<String>): Set<Char> {
            val resolved = stored
                .mapNotNull { it.toCharArray().firstOrNull() }
                .filter { it in bySymbol }
                .toSet()
            return resolved.ifEmpty { sentenceEnds }
        }

        fun storageValues(symbols: Collection<Char>): Set<String> =
            symbols.map { it.toString() }.toSet()
    }
}

/**
 * 按 [policy] 把章节语义文本切成朗读划分单元。
 *
 * 把句末标点切在单元末尾（标点本身保留在单元里，不丢字）。
 */
object ReadAloudContentSplitter {

    fun splitLines(
        semanticContent: String,
        policy: ContentSplitPolicy,
    ): List<ReadAloudSplitUnit> = splitParagraphs(lineParagraphs(semanticContent), policy)

    private fun ContentSplitPolicy.splitsAtSymbols(): Boolean = this.symbols.isNotEmpty()

    fun splitParagraphs(
        paragraphs: List<ReadAloudSplitUnit>,
        policy: ContentSplitPolicy,
    ): List<ReadAloudSplitUnit> {
        if (!policy.splitsAtSymbols()) return paragraphs
        return paragraphs.flatMap { paragraph -> splitAtSymbols(paragraph, policy.symbols) }
    }

    /** 章节语义文本按换行切段，不引入额外字符位置。 */
    fun lineParagraphs(semanticContent: String): List<ReadAloudSplitUnit> = buildList {
        var start = 0
        semanticContent.forEachIndexed { index, character ->
            if (character == '\n') {
                if (index > start) add(
                    ReadAloudSplitUnit(
                        semanticContent.substring(start, index),
                        start
                    )
                )
                start = index + 1
            }
        }
        if (start < semanticContent.length) {
            add(ReadAloudSplitUnit(semanticContent.substring(start), start))
        }
    }

    /** 句末标点后的闭引号/右括弧必须跟着前一句走，不能孤立成行。 */
    private val closingMarks = setOf(
        '”', '’', '」', '』', '）', ')', '》', '】', ']', '〉', '］', '｝', '}', '〕', '〗',
    )

    private fun splitAtSymbols(
        paragraph: ReadAloudSplitUnit,
        symbols: Set<Char>,
    ): List<ReadAloudSplitUnit> {
        val text = paragraph.text
        if (text.isEmpty()) return emptyList()
        val result = mutableListOf<ReadAloudSplitUnit>()
        var start = 0
        var index = 0
        while (index < text.length) {
            if (text[index] !in symbols) {
                index++
                continue
            }
            // 连续标点视为一个整体，切在同一单元末尾
            var end = index + 1
            while (end < text.length && text[end] in symbols) end++
            while (end < text.length && text[end].closesPreviousUnit(text, end)) end++
            result += ReadAloudSplitUnit(
                text = text.substring(start, end),
                chapterPosition = paragraph.chapterPosition + start,
            )
            start = end
            index = end
        }
        if (start < text.length) {
            result += ReadAloudSplitUnit(
                text = text.substring(start),
                chapterPosition = paragraph.chapterPosition + start,
            )
        }
        return result
    }

    /**
     * 判断 [index] 处的字符是否属于前一句的收尾引号/括弧。
     *
     * 成对 directional 引号与右括弧直接按字符判定；ASCII 引号 `"`/`'` 既可开也可闭，
     * 只有前面已有未闭合的同类引号时才算收尾，避免把 `他说。"你好"` 的开引号吸走。
     */
    private fun Char.closesPreviousUnit(text: String, index: Int): Boolean = when (this) {
        in closingMarks -> true
        '"' -> text.substring(0, index).count { it == '"' } % 2 == 1
        '\'' -> text.substring(0, index).count { it == '\'' } % 2 == 1
        else -> false
    }
}
