package io.legado.app.feature.reader.legacy

import android.app.Application
import io.legado.app.data.entities.HighlightRule
import io.legado.app.feature.reader.core.model.ReaderTextBackgroundImage
import io.legado.app.feature.reader.core.source.ReaderChapterSource
import io.legado.app.feature.reader.core.source.ReaderChapterSourceBlock
import io.legado.app.feature.reader.core.source.ReaderChapterSourceParser
import io.legado.app.feature.reader.core.style.ReaderCharacterStyle
import io.legado.app.feature.reader.core.style.ReaderStyleTarget
import io.legado.app.utils.dpToPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

/**
 * 命中排版的分段口径：字距属于「命中段与相邻字之间」，所以只有段首那一个字让出 before、
 * 段末那一个字让出 after，段内一个字都不加；行距是行级属性，三段都带上，由分页按整行取较大值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LegacyReaderStyleRangeMapperTest {
    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
    }

    /** 「张三：“我是李四。”他惊了！」里 我=4 是=5 李=6 四=7。 */
    private fun body(text: String): ReaderChapterSource = ReaderChapterSourceParser.parse(
        chapterIndex = 0,
        title = "",
        paragraphs = listOf(text),
        includeTitle = false,
        adaptSpecialStyle = false,
    )

    private fun rangesFor(
        rule: HighlightRule,
        isNightTheme: Boolean = false,
    ) = LegacyReaderStyleRangeMapper.map(
        source = body("张三：“我是李四。”他惊了！"),
        rules = listOf(rule),
        processes = emptyList(),
        isNightTheme = isNightTheme,
    )

    @Test
    fun hitLetterSpacingSplitsIntoHeadBodyAndTail() {
        val ranges = rangesFor(
            HighlightRule(
                pattern = "我是李四",
                targetScope = HighlightRule.TARGET_BODY,
                letterSpacingBefore = 6f,
                letterSpacingAfter = 8f,
                lineSpacingTop = 2f,
                lineSpacingBottom = 3f,
            )
        )

        // 三段互不重叠：首字 4、段内 5..6、末字 7。
        assertEquals(listOf(4, 5, 7), ranges.map { it.start })
        assertEquals(listOf(5, 7, 8), ranges.map { it.endExclusive })
        assertEquals(listOf(6f, 0f, 0f), ranges.map { it.style.matchSpacingBeforePx })
        assertEquals(listOf(0f, 0f, 8f), ranges.map { it.style.matchSpacingAfterPx })
        // 行距三段都带：同一行里两条命中也只抬一次，谁大用谁。
        assertEquals(listOf(2f, 2f, 2f), ranges.map { it.style.linePadTopPx })
        assertEquals(listOf(3f, 3f, 3f), ranges.map { it.style.linePadBottomPx })
    }

    @Test
    fun aSingleCharacterHitCarriesBothSides() {
        val ranges = rangesFor(
            HighlightRule(
                pattern = "李",
                targetScope = HighlightRule.TARGET_BODY,
                letterSpacingBefore = 6f,
                letterSpacingAfter = 8f,
            )
        )

        // 它既是段首也是段尾，两边都要让，所以合成一段而不是三段。
        assertEquals(1, ranges.size)
        assertEquals(6, ranges.first().start)
        assertEquals(7, ranges.first().endExclusive)
        assertEquals(6f, ranges.first().style.matchSpacingBeforePx)
        assertEquals(8f, ranges.first().style.matchSpacingAfterPx)
    }

    @Test
    fun unsetSpacingLeavesTheStyleAtZero() {
        val ranges = rangesFor(
            HighlightRule(pattern = "我是李四", targetScope = HighlightRule.TARGET_BODY)
        )

        assertEquals(listOf(4, 5, 7), ranges.map { it.start })
        ranges.forEach {
            assertEquals(0f, it.style.matchSpacingBeforePx)
            assertEquals(0f, it.style.matchSpacingAfterPx)
            assertEquals(0f, it.style.linePadTopPx)
            assertEquals(0f, it.style.linePadBottomPx)
        }
    }

    /**
     * 预览与角色气泡走字面区间：样式照样拆成首字/段内/末字三段，但完全不问正则命没命中、
     * 规则有没有停用、原本作用于标题还是正文——那三条都不该让一块预览变成死的。
     */
    @Test
    fun literalRangeAppliesTheStyleWithoutConsultingThePattern() {
        val rule = HighlightRule(
            pattern = "这个词不会出现在示例句里",
            enabled = false,
            targetScope = HighlightRule.TARGET_TITLE,
            letterSpacingBefore = 6f,
            letterSpacingAfter = 8f,
        )

        val ranges = LegacyReaderStyleRangeMapper.rangesForLiteralRange(
            rule = rule,
            start = 3,
            endExclusive = 8,
            target = ReaderStyleTarget.BODY,
            priority = 0,
            isNightTheme = false,
        )

        assertEquals(listOf(3, 4, 7), ranges.map { it.start })
        assertEquals(listOf(4, 7, 8), ranges.map { it.endExclusive })
        assertEquals(listOf(6f, 0f, 0f), ranges.map { it.style.matchSpacingBeforePx })
        assertEquals(listOf(0f, 0f, 8f), ranges.map { it.style.matchSpacingAfterPx })
        assertTrue(ranges.all { it.target == ReaderStyleTarget.BODY })
        // 空区间什么都不产出，调用方可以据此退回按正则命中
        assertTrue(
            LegacyReaderStyleRangeMapper
                .rangesForLiteralRange(rule, 5, 5, ReaderStyleTarget.BODY, 0, isNightTheme = false)
                .isEmpty(),
        )
    }

    /**
     * 深浅两套颜色：夜间那一栏没设就跟随白天（老规则行为逐字节不变），设了只在夜间那套生效。
     * 墨水屏由调用方判成白天，这里只负责「给哪一套用哪一套」。
     */
    @Test
    fun nightColorsOnlyApplyInNightModeAndOtherwiseFallBackToDayColors() {
        val rule = HighlightRule(
            pattern = "我是李四",
            targetScope = HighlightRule.TARGET_BODY,
            textColor = 0xFF8B0000.toInt(),
            bgColor = 0x20FFEB3B,
            underlineMode = 1,
            underlineColor = 0xFF8B0000.toInt(),
        )

        val dayColors = rangesFor(rule, isNightTheme = false)
        assertEquals(0xFF8B0000.toInt(), dayColors.first().style.colorArgb)
        assertEquals(0x20FFEB3B, dayColors.first().style.backgroundArgb)
        assertEquals(0xFF8B0000.toInt(), dayColors.first().style.underline?.colorArgb)

        // 夜间栏为空：仍是白天那套，与加夜间色之前一模一样
        val nightFallback = rangesFor(rule, isNightTheme = true)
        assertEquals(0xFF8B0000.toInt(), nightFallback.first().style.colorArgb)
        assertEquals(0x20FFEB3B, nightFallback.first().style.backgroundArgb)

        val withNight = rule.copy(
            textColorNight = 0xFFFFB6C1.toInt(),
            bgColorNight = 0x33FFB6C1,
            underlineColorNight = 0xFFFFB6C1.toInt(),
        )
        // 白天那套不受夜间值影响
        assertEquals(
            0xFF8B0000.toInt(),
            rangesFor(withNight, isNightTheme = false).first().style.colorArgb,
        )
        // 夜间按夜间那套画，四栏各归各的
        val nightColors = rangesFor(withNight, isNightTheme = true)
        assertEquals(0xFFFFB6C1.toInt(), nightColors.first().style.colorArgb)
        assertEquals(0x33FFB6C1, nightColors.first().style.backgroundArgb)
        assertEquals(0xFFFFB6C1.toInt(), nightColors.first().style.underline?.colorArgb)
    }

    /** 边框三件套按 dp→px 原样进样式；没设颜色时粗细与圆角不许单独跑出来。 */
    @Test
    fun borderTripletMapsToTheStyleInPixels() {
        val ranges = rangesFor(
            HighlightRule(
                pattern = "我是李四",
                targetScope = HighlightRule.TARGET_BODY,
                borderColor = 0xFF63C37D.toInt(),
                borderWidth = 2f,
                borderRadius = 6f,
            )
        )
        ranges.forEach {
            assertEquals(0xFF63C37D.toInt(), it.style.borderColorArgb)
            assertEquals(2f.dpToPx(), it.style.borderWidthPx)
            assertEquals(6f.dpToPx(), it.style.borderRadiusPx)
        }

        val unset = rangesFor(
            HighlightRule(pattern = "我是李四", targetScope = HighlightRule.TARGET_BODY)
        )
        unset.forEach {
            assertEquals(null, it.style.borderColorArgb)
            assertEquals(0f, it.style.borderWidthPx)
            assertEquals(0f, it.style.borderRadiusPx)
        }
    }


}
