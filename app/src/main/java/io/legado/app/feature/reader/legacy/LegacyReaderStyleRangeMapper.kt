package io.legado.app.feature.reader.legacy

import io.legado.app.data.entities.BookContentProcess
import io.legado.app.data.entities.HighlightRule
import io.legado.app.domain.model.BookContentProcessEngine
import io.legado.app.domain.model.TextProcessAnchor
import io.legado.app.domain.model.TextProcessStyle
import io.legado.app.feature.reader.core.semantic.ReaderSemanticLocation
import io.legado.app.feature.reader.core.model.ReaderTextBackgroundImage
import io.legado.app.feature.reader.core.model.ReaderUnderline
import io.legado.app.feature.reader.core.model.withBitmapSize
import io.legado.app.feature.reader.core.source.ReaderChapterSource
import io.legado.app.feature.reader.core.style.ReaderCharacterStyle
import io.legado.app.feature.reader.core.style.ReaderCharacterStyleResolver
import io.legado.app.feature.reader.core.style.ReaderStyleRange
import io.legado.app.feature.reader.core.style.ReaderStyleTarget
import io.legado.app.feature.reader.platform.ReaderTextBackgroundLoader
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.utils.GSON
import io.legado.app.utils.dpToPx
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.spToPx

object LegacyReaderStyleRangeMapper {

    fun map(
        source: ReaderChapterSource,
        rules: List<HighlightRule>,
        processes: List<BookContentProcess>,
        /**
         * 用规则里的哪一套颜色：true = 夜间那套。由调用方按**阅读模式**给（墨水屏是白底，
         * 与白天同一套），不要在这里自己读主题——预览要能单独看夜晚那套。
         */
        isNightTheme: Boolean,
    ): List<ReaderStyleRange> {
        val result = mutableListOf<ReaderStyleRange>()
        val bodyText = source.semanticContent
        val titleText = source.semanticTitle
        rules.filter(HighlightRule::enabled).forEachIndexed { index, rule ->
            val regex = runCatching { Regex(rule.pattern) }.getOrNull() ?: return@forEachIndexed
            val targets = when (rule.targetScope) {
                HighlightRule.TARGET_TITLE -> listOf(titleText to ReaderStyleTarget.TITLE)
                HighlightRule.TARGET_BODY -> listOf(bodyText to ReaderStyleTarget.BODY)
                else -> listOf(titleText to ReaderStyleTarget.TITLE, bodyText to ReaderStyleTarget.BODY)
            }
            targets.forEach { (text, target) ->
                regex.findAll(text).forEach { match ->
                    val start = match.range.first
                    val endExclusive = match.range.last + 1
                    if (start < endExclusive) {
                        result += rule.matchRanges(start, endExclusive, target, index, isNightTheme)
                    }
                }
            }
        }
        processes.asSequence()
            .filter { it.enabled && it.status == BookContentProcess.STATUS_ACTIVE && it.isUserMarking() }
            .forEachIndexed { index, process ->
                val anchor = GSON.fromJsonObject<TextProcessAnchor>(process.anchorJson).getOrNull()
                    ?: return@forEachIndexed
                val markingStyle = GSON.fromJsonObject<TextProcessStyle>(process.styleJson).getOrNull()
                    ?: return@forEachIndexed
                val range = BookContentProcessEngine.resolveRange(bodyText, anchor) ?: return@forEachIndexed
                if (!ReaderSemanticLocation.isValidOffset(bodyText, range.first) ||
                    !ReaderSemanticLocation.isValidOffset(bodyText, range.last + 1)) return@forEachIndexed
                result += ReaderStyleRange(
                    start = range.first,
                    endExclusive = range.last + 1,
                    target = ReaderStyleTarget.BODY,
                    style = markingStyle.toReaderStyle(process.id.removePrefix("mark:")),
                    priority = 10_000 + index,
                )
            }
        return result
    }

    /**
     * 一条规则换算成 core 侧的字符样式（dp→px、九宫格切线、位图尺寸都在这里面）。
     *
     * 角色气泡存的就是「与高亮规则同一套参数」的 [HighlightRule] JSON，平台层装配
     * `ReaderCastOptions.bubbles` 时走这里，不再写第二份换算。命中字距不在
     * [toReaderStyle] 里（它按字拆段时才落到首字/末字上），这里补带过去，
     * 好让 [overriddenBy] 与正文的 [matchRanges] 用同一份口径。
     */
    fun styleOf(rule: HighlightRule, isNightTheme: Boolean): ReaderCharacterStyle =
        rule.toReaderStyle(isNightTheme).copy(
            matchSpacingBeforePx = rule.letterSpacingBefore.dpToPx().takeIf { it > 0f } ?: 0f,
            matchSpacingAfterPx = rule.letterSpacingAfter.dpToPx().takeIf { it > 0f } ?: 0f,
        )

    /**
     * 把一条规则的样式按**字面区间**挂上去，不走正则。
     *
     * 两个消费者：①规则编辑弹层的预览——每一项改动都必须看得见，而用户填的正则很可能命中不了
     * 示例句，那样整块预览是死的，所以样式直接钉在示例段上、不迁就正则；
     * ②角色气泡——哪一句归哪个角色由分配表给定，区间是已知的，不需要也不应该再正则一遍。
     * 样式换算与命中段拆分复用正文那一份 [matchRanges]，不另写一套。
     */
    fun rangesForLiteralRange(
        rule: HighlightRule,
        start: Int,
        endExclusive: Int,
        target: ReaderStyleTarget,
        priority: Int,
        isNightTheme: Boolean,
    ): List<ReaderStyleRange> =
        if (start < endExclusive) {
            rule.matchRanges(start, endExclusive, target, priority, isNightTheme)
        } else {
            emptyList()
        }

    /**
     * 一次命中拆成「首字 / 段内 / 末字」三段互不重叠的区间。
     *
     * 命中字距属于命中段与相邻字之间：只有首字那一段带 before、只有末字那一段带 after，
     * 段内一个字都不加——段内也加的话，调的就不是间距而是整段的字号了。行距是行级属性，
     * 三段都带上，由分页那边按整行取较大值（同一行里两条命中也只抬一次）。
     */
    private fun HighlightRule.matchRanges(
        start: Int,
        endExclusive: Int,
        target: ReaderStyleTarget,
        priority: Int,
        isNightTheme: Boolean,
    ): List<ReaderStyleRange> {
        val base = toReaderStyle(isNightTheme)
        val before = letterSpacingBefore.dpToPx().takeIf { it > 0f } ?: 0f
        val after = letterSpacingAfter.dpToPx().takeIf { it > 0f } ?: 0f
        if (endExclusive - start == 1) {
            // 单字命中：它既是首字也是末字，两边都要让。
            return listOf(
                ReaderStyleRange(
                    start = start,
                    endExclusive = endExclusive,
                    target = target,
                    style = base.copy(
                        matchSpacingBeforePx = before,
                        matchSpacingAfterPx = after,
                    ),
                    priority = priority,
                )
            )
        }
        return buildList(3) {
            add(
                ReaderStyleRange(
                    start = start,
                    endExclusive = start + 1,
                    target = target,
                    style = base.copy(matchSpacingBeforePx = before),
                    priority = priority,
                )
            )
            add(
                ReaderStyleRange(
                    start = start + 1,
                    endExclusive = endExclusive - 1,
                    target = target,
                    style = base,
                    priority = priority,
                )
            )
            add(
                ReaderStyleRange(
                    start = endExclusive - 1,
                    endExclusive = endExclusive,
                    target = target,
                    style = base.copy(matchSpacingAfterPx = after),
                    priority = priority,
                )
            )
        }
    }

    /**
     * 一条规则换算成 core 侧的字符样式。
     *
     * 颜色先按**阅读模式**解析（见 [HighlightRule.colorsFor]）：夜间色为空就跟随白天，
     * 老规则因此与加夜间色之前逐字节一致。
     */
    private fun HighlightRule.toReaderStyle(isNightTheme: Boolean): ReaderCharacterStyle {
        val colors = colorsFor(isNightTheme)
        return ReaderCharacterStyle(
            colorArgb = colors.textColor,
            backgroundArgb = colors.bgColor,
            // 边框是一个整体：颜色没给，粗细与圆角就不单独存在，样式里不会出现无主的三件套。
            borderColorArgb = colors.borderColor,
            borderWidthPx = colors.borderColor?.let { borderWidth.dpToPx() } ?: 0f,
            borderRadiusPx = colors.borderColor?.let { borderRadius.dpToPx() } ?: 0f,
            underline = underlineMode.takeIf { it != 0 }?.let {
                ReaderUnderline(
                    mode = it,
                    // 兜底跟随正文色：旧 `TextLine.drawStyledUnderlines` 的
                    // `underlineColor ?: textColor ?: ChapterProvider.renderStyle.textColor`
                    // （即 ReadBookConfig.textColor），不是写死的主题绿。
                    colorArgb = colors.underlineColor ?: colors.textColor ?: ReadBookConfig.textColor,
                    widthPx = underlineWidth.dpToPx(),
                    offsetPx = underlineOffset.dpToPx(),
                    svgPath = underlineSvgPath.orEmpty(),
                    dashOnPx = 8f.dpToPx(),
                    dashOffPx = 5f.dpToPx(),
                    waveAmplitudePx = 3f.dpToPx(),
                    waveLengthPx = 12f.dpToPx(),
                    doubleLineGapPx = 3f.dpToPx(),
                )
            },
            fontPath = fontPath,
            // 400 is the persisted/default "regular" value from the View reader, where an empty
            // font override left the body Paint untouched.  Passing it as an explicit override in
            // the new renderer reset bold/light body text to regular.  Keep it unset so the body
            // style remains the source of truth; non-default weights still override it.
            fontWeight = fontWeight.takeIf { it != 400 },
            italic = isItalic,
            fontSizeOffsetPx = fontSizeOffset.toFloat().spToPx(),
            linePadTopPx = lineSpacingTop.dpToPx().takeIf { it > 0f } ?: 0f,
            linePadBottomPx = lineSpacingBottom.dpToPx().takeIf { it > 0f } ?: 0f,
            backgroundImage = bgImage?.takeIf(String::isNotBlank)?.let {
                val automatic = if (manualNineSlice) null else {
                    ReaderTextBackgroundLoader.nineSliceFractions(it)
                }
                ReaderTextBackgroundImage(
                    source = it,
                    fit = bgImageFit,
                    scale = bgImageScale,
                    ninePatchLeft = automatic?.left ?: npLeft,
                    ninePatchRight = automatic?.right ?: npRight,
                    ninePatchTop = automatic?.top ?: npTop,
                    ninePatchBottom = automatic?.bottom ?: npBottom,
                    lengthOffsetLeftPx = bgLengthOffsetLeft.dpToPx(),
                    lengthOffsetRightPx = bgLengthOffsetRight.dpToPx(),
                ).let { image ->
                    val (width, height) = backgroundImageSize(it)
                    image.withBitmapSize(width, height)
                }
            },
        )
    }

    private fun TextProcessStyle.toReaderStyle(markingId: String) = ReaderCharacterStyle(
        colorArgb = textColor,
        backgroundArgb = bgColor,
        underline = underlineMode.takeIf { it != 0 }?.let {
            ReaderUnderline(
                mode = it,
                // 兜底跟随正文色：旧 `TextLine.drawStyledUnderlines` 的
                // `underlineColor ?: textColor ?: ChapterProvider.renderStyle.textColor`
                // （即 ReadBookConfig.textColor），不是写死的主题绿。
                colorArgb = underlineColor ?: textColor ?: ReadBookConfig.textColor,
                widthPx = underlineWidth.dpToPx(),
                offsetPx = underlineOffset.dpToPx(),
                svgPath = underlineSvgPath.orEmpty(),
                dashOnPx = 8f.dpToPx(),
                dashOffPx = 5f.dpToPx(),
                waveAmplitudePx = 3f.dpToPx(),
                waveLengthPx = 12f.dpToPx(),
                doubleLineGapPx = 3f.dpToPx(),
            )
        },
        markingId = markingId,
    )

    private fun BookContentProcess.isUserMarking(): Boolean =
        kind == BookContentProcess.KIND_USER_UNDERLINE || kind == BookContentProcess.KIND_USER_HIGHLIGHT

    /**
     * 量这张气泡图有多大，并顺手把它解进缓存。
     *
     * 只报尺寸不解图，绘制侧就要等 `produceState` 在 IO 上解完才拿到位图：翻到那一页的
     * 头几帧气泡是空的，下一帧才补上，看上去就是「闪一下」。排版本来就在 IO 上跑，
     * 在这里解一次，首帧就已经是热缓存，画出来的和量出来的还是同一张图。
     */
    private fun backgroundImageSize(path: String): Pair<Int, Int> {
        val bitmap = ReaderTextBackgroundLoader.load(path)
        return if (bitmap == null) {
            ReaderTextBackgroundLoader.dimensions(path)
        } else {
            bitmap.width to bitmap.height
        }
    }
}
