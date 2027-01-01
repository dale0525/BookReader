package io.legado.app.help.readaloud.segment

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechSegmentDraft
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleBasedSpeechSegmenterTest {

    @Test
    fun `splits narration and dialogue without losing text`() {
        val paragraph = paragraph(0, "张三停下脚步。“你终于来了！”他看向门口。", 100)

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(
            listOf(SpeechRoleType.Narrator, SpeechRoleType.Character, SpeechRoleType.Narrator),
            result.map { it.roleType },
        )
        assertEquals("“你终于来了！”", result[1].text)
        assertEquals(107, result[1].chapterPosition)
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `keeps short quoted terms in narration`() {
        val paragraph = paragraph(0, "此物名为“青锋”，并非人名。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `recognizes quoted thought from local cue`() {
        val paragraph = paragraph(0, "她心想：“这件事绝不能让他知道。”")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(SpeechRoleType.Thought, result.last().roleType)
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `keeps cross paragraph quotes as character speech`() {
        val paragraphs = listOf(
            paragraph(0, "他说：“第一句话没有结束。"),
            paragraph(1, "第二句话现在结束。”随后众人散去。", 20),
        )

        val result = RuleBasedSpeechSegmenter.segment(paragraphs)

        assertEquals(
            SpeechRoleType.Character,
            result.first { it.paragraphIndex == 0 && it.text.startsWith("“") }.roleType,
        )
        assertEquals(
            SpeechRoleType.Character,
            result.first { it.paragraphIndex == 1 }.roleType,
        )
        assertEquals(SpeechRoleType.Narrator, result.last().roleType)
        assertCoverage(paragraphs, result)
    }

    @Test
    fun `splits colon speech cue from spoken text`() {
        val paragraph = paragraph(0, "张三低声道：不要回头。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf("张三低声道：", "不要回头。"), result.map { it.text })
        assertEquals(
            listOf(SpeechRoleType.Narrator, SpeechRoleType.Character),
            result.map { it.roleType },
        )
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `detects explicit emotion cue for dialogue`() {
        val paragraph = paragraph(0, "张三怒吼：“你立刻给我滚出去！”")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(
            SpeechEmotion.Angry.storageValue,
            result.first { it.roleType == SpeechRoleType.Character }.emotion,
        )
    }

    @Test
    fun `keeps dialogue neutral without explicit evidence`() {
        val paragraph = paragraph(0, "张三说道：“今天我们去城里看看。”")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(
            SpeechEmotion.Neutral.storageValue,
            result.first { it.roleType == SpeechRoleType.Character }.emotion,
        )
    }

    @Test
    fun `returns no segment for empty paragraphs`() {
        val paragraphs = listOf(paragraph(0, ""), paragraph(1, "旁白", 1))

        val result = RuleBasedSpeechSegmenter.segment(paragraphs)

        assertEquals(1, result.size)
        assertEquals(1, result.single().paragraphIndex)
        assertCoverage(paragraphs, result)
    }

    @Test
    fun `does not treat apostrophe inside word as quote`() {
        val paragraph = paragraph(0, "He doesn't know the answer.")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `paragraph policy keeps a paragraph as one untouched unit`() {
        val paragraphs = listOf(
            paragraph(0, "张三停下脚步。“你终于来了！”他看向门口。"),
            paragraph(1, "李四说道：我先走了。", 20),
        )

        val result = RuleBasedSpeechSegmenter.segment(
            paragraphs,
            policy = ContentSplitPolicy(
                mode = ReadAloudContentSplitMode.SmartMerge,
                symbols = emptySet(),
                allowRoleSplits = false,
            ),
        )

        assertEquals(
            listOf(SpeechRoleType.Narrator, SpeechRoleType.Narrator),
            result.map { it.roleType })
        assertEquals(paragraphs.map { it.text }, result.map { it.text })
        assertEquals(paragraphs.map { it.chapterPosition }, result.map { it.chapterPosition })
        assertCoverage(paragraphs, result)
    }

    // ---- 短引号台词修复（T2）----

    @Test
    fun `short exclamation-only dialogue is character`() {
        val paragraph = paragraph(0, "“好！”")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Character), result.map { it.roleType })
        assertEquals("“好！”", result.single().text)
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `short quote after a speech verb is character`() {
        val paragraph = paragraph(0, "张三低声道：“嗯”")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(SpeechRoleType.Character, result.last().roleType)
        assertTrue(result.last().text.contains("嗯"))
        assertEquals(SpeechRoleType.Narrator, result.first().roleType)
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `corner bracket short dialogue is character`() {
        val paragraph = paragraph(0, "他摇头道：「不」")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(SpeechRoleType.Character, result.last().roleType)
        assertTrue(result.last().text.contains("不"))
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `short quoted term embedded in narration stays narrator`() {
        val paragraph = paragraph(0, "此物名为“青锋”，并非人名。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `quoted term in narration is not misclassified as dialogue`() {
        val paragraph = paragraph(0, "小说里的'术语'并不参与对话。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `nearby term-reference context does not suppress explicit speech verb dialogue`() {
        val paragraph = paragraph(0, "他看着手里的剑喊道：'滚！'")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertTrue(
            "明确带紧邻说话动词的台词不能被「里的」压成旁白",
            result.any { it.roleType == SpeechRoleType.Character && it.text == "'滚！'" },
        )
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `quoted term after a speech-like verb mention stays narration`() {
        val paragraph = paragraph(0, "他说过“青锋”这个词。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `allow role splits false keeps short dialogue paragraph as one unit`() {
        val paragraph = paragraph(0, "“滚！”")

        val result = RuleBasedSpeechSegmenter.segment(
            listOf(paragraph),
            policy = ContentSplitPolicy(
                mode = ReadAloudContentSplitMode.SmartMerge,
                symbols = emptySet(),
                allowRoleSplits = false,
            ),
        )

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertEquals(listOf(paragraph.text), result.map { it.text })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `default policy with multi-speaker splits narration and short dialogue`() {
        val policy = ContentSplitPolicies.forMode(
            ContentSplitPolicies.resolve(
                ReadAloudContentSplitMode.SmartMerge,
                useMultiSpeaker = true,
            )
        )
        val paragraphs = listOf(
            paragraph(0, "林墨低声道：“别出声，有人来了。”", 0),
            paragraph(1, "“好！”", 17),
        )

        val result = RuleBasedSpeechSegmenter.segment(paragraphs, policy)

        assertEquals(
            listOf(
                SpeechRoleType.Narrator,
                SpeechRoleType.Character,
                SpeechRoleType.Character,
            ),
            result.map { it.roleType },
        )
        assertEquals("林墨低声道：", result[0].text)
        assertEquals("“别出声，有人来了。”", result[1].text)
        assertEquals("“好！”", result[2].text)
        assertCoverage(paragraphs, result)
    }

    @Test
    fun `r2 default policy keeps sentence and role splits even when multi-speaker is off`() {
        val policy = ContentSplitPolicies.forMode(
            ContentSplitPolicies.resolve(
                ReadAloudContentSplitMode.SmartMerge,
                useMultiSpeaker = false,
            )
        )
        val paragraphs = listOf(
            paragraph(0, "林墨低声道：“别出声，有人来了。”", 0),
            paragraph(1, "“好！”", 17),
        )

        val result = RuleBasedSpeechSegmenter.segment(paragraphs, policy)

        assertEquals(
            listOf(
                SpeechRoleType.Narrator,
                SpeechRoleType.Character,
                SpeechRoleType.Character,
            ),
            result.map { it.roleType },
        )
        assertCoverage(paragraphs, result)
    }

    @Test
    fun `unquoted inner thought with comma cue becomes thought`() {
        val paragraph = paragraph(0, "苏晚心想，难道被发现了？")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf("苏晚心想，", "难道被发现了？"), result.map { it.text })
        assertEquals(
            listOf(SpeechRoleType.Narrator, SpeechRoleType.Thought),
            result.map { it.roleType },
        )
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `unquoted inner thought with colon cue becomes thought`() {
        val paragraph = paragraph(0, "林墨暗道：不好！")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf("林墨暗道：", "不好！"), result.map { it.text })
        assertEquals(
            listOf(SpeechRoleType.Narrator, SpeechRoleType.Thought),
            result.map { it.roleType },
        )
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `common unquoted thought cue variants are recognized as thought`() {
        listOf(
            "苏晚暗想，难道被发现了？",
            "苏晚心里想，难道被发现了？",
            "苏晚心中暗道：难道被发现了？",
            "苏晚心中默念，千万别被发现。",
            "苏晚心下暗道，难道被发现了？",
        ).forEach { text ->
            val paragraph = paragraph(0, text)
            val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

            assertEquals(text, SpeechRoleType.Thought, result.last().roleType)
            assertCoverage(listOf(paragraph), result)
        }
    }

    @Test
    fun `unpunctuated thought-like narration stays narrator`() {
        val paragraph = paragraph(0, "他心想这件事不对。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertEquals(listOf(paragraph.text), result.map { it.text })
        assertCoverage(listOf(paragraph), result)
    }

    @Test
    fun `secret passage noun is not mistaken for inner thought`() {
        val paragraph = paragraph(0, "他走进暗道，四周一片漆黑。")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(listOf(SpeechRoleType.Narrator), result.map { it.roleType })
        assertEquals(listOf(paragraph.text), result.map { it.text })
        assertCoverage(listOf(paragraph), result)
    }

    private fun paragraph(index: Int, text: String, chapterPosition: Int = 0) =
        CanonicalSpeechParagraph(index, text, chapterPosition)

    private fun assertCoverage(
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<SpeechSegmentDraft>,
    ) {
        paragraphs.forEach { paragraph ->
            val paragraphSegments = segments.filter { it.paragraphIndex == paragraph.index }
            assertEquals(paragraph.text, paragraphSegments.joinToString("") { it.text })
            paragraphSegments.zipWithNext().forEach { (left, right) ->
                assertEquals(left.end, right.start)
            }
            paragraphSegments.forEach { segment ->
                assertTrue(segment.start in 0..paragraph.text.length)
                assertTrue(segment.end in segment.start..paragraph.text.length)
                assertEquals(paragraph.text.substring(segment.start, segment.end), segment.text)
            }
        }
    }
}
