package io.legado.app.domain.model.readaloud

import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudContentSplitterTest {

    @Test
    fun `both modes split at sentence ends`() {
        val content = "他来了。她走了！你呢？\n下一段"
        ReadAloudContentSplitMode.entries.forEach { mode ->
            val units = ReadAloudContentSplitter.splitLines(
                semanticContent = content,
                policy = ContentSplitPolicies.forMode(mode),
            )
            assertEquals(
                listOf("他来了。", "她走了！", "你呢？", "下一段"),
                units.map { it.text },
            )
            assertEquals(listOf(0, 4, 8, 12), units.map { it.chapterPosition })
        }
    }

    @Test
    fun `closing quotes stay attached to the sentence before them`() {
        val content = "“别出声，有人来了。”\n“好！”\n「走吧。」"
        val units = ReadAloudContentSplitter.splitLines(
            semanticContent = content,
            policy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge),
        )
        assertEquals(
            listOf("“别出声，有人来了。”", "“好！”", "「走吧。」"),
            units.map { it.text },
        )
        assertEquals(listOf(0, 12, 17), units.map { it.chapterPosition })
        assertTrue(units.none { it.text in setOf("”", "」") })
    }

    @Test
    fun `opening ascii quote after a sentence is not absorbed`() {
        val units = ReadAloudContentSplitter.splitLines(
            semanticContent = "他说。\"你好\"",
            policy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence),
        )
        assertEquals(listOf("他说。", "\"你好\""), units.map { it.text })
    }

    @Test
    fun `punctuation is kept at the end of the unit and no text is lost`() {
        val content = "甲乙。丙丁！戊己？庚辛…"
        val units = ReadAloudContentSplitter.splitLines(
            semanticContent = content,
            policy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge),
        )
        assertEquals(listOf("甲乙。", "丙丁！", "戊己？", "庚辛…"), units.map { it.text })
        assertEquals(content, units.joinToString("") { it.text })
    }

    @Test
    fun `consecutive punctuation stays in one unit`() {
        val units = ReadAloudContentSplitter.splitLines(
            semanticContent = "什么？！真的吗",
            policy = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence),
        )
        assertEquals(listOf("什么？！", "真的吗"), units.map { it.text })
    }

    @Test
    fun `role splits are enabled for both modes and stored symbols no longer affect policy`() {
        assertTrue(ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge).allowRoleSplits)
        assertTrue(ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence).allowRoleSplits)
        val policy = ContentSplitPolicies.forMode(
            ReadAloudContentSplitMode.Sentence,
            listOf("，", "。"),
        )
        assertEquals(ReadAloudSplitSymbol.sentenceEnds, policy.symbols)
    }

    @Test
    fun `resolve returns the selected mode regardless of the multi-speaker switch`() {
        ReadAloudContentSplitMode.entries.forEach { mode ->
            assertEquals(mode, ContentSplitPolicies.resolve(mode, useMultiSpeaker = false))
            assertEquals(mode, ContentSplitPolicies.resolve(mode, useMultiSpeaker = true))
        }
    }

    @Test
    fun `policy identifier distinguishes smart merge from sentence mode`() {
        val smart = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge)
        val sentence = ContentSplitPolicies.forMode(ReadAloudContentSplitMode.Sentence)
        assertNotEquals(smart.identifier, sentence.identifier)
    }

    @Test
    fun `setting codec encodes mode only and decodes legacy payloads`() {
        assertEquals(
            "smart_merge",
            ReadAloudContentSplitSetting.encode(
                mode = ReadAloudContentSplitMode.SmartMerge,
                symbols = listOf('，', '。'),
            ),
        )
        assertEquals(
            ReadAloudContentSplitMode.Sentence to emptySet<Char>(),
            ReadAloudContentSplitSetting.decode("sentence|。，"),
        )
        assertEquals(
            ReadAloudContentSplitMode.SmartMerge to emptySet<Char>(),
            ReadAloudContentSplitSetting.decode("default|。，"),
        )
        assertEquals(
            ReadAloudContentSplitMode.SmartMerge to emptySet<Char>(),
            ReadAloudContentSplitSetting.decode("paragraph"),
        )
        assertEquals(
            ReadAloudContentSplitMode.SmartMerge to emptySet<Char>(),
            ReadAloudContentSplitSetting.decode("page"),
        )
        assertEquals(
            ReadAloudContentSplitMode.Sentence to emptySet<Char>(),
            ReadAloudContentSplitSetting.decode("symbols"),
        )
        assertEquals(
            ReadAloudContentSplitMode.SmartMerge to emptySet<Char>(),
            ReadAloudContentSplitSetting.decode("不认识的取值"),
        )
    }

    @Test
    fun `legacy storage values map to the two R2 modes`() {
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage(null))
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage(""))
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage("default"))
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage("paragraph"))
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage("page"))
        assertEquals(ReadAloudContentSplitMode.Sentence, ReadAloudContentSplitMode.fromStorage("symbols"))
        assertEquals(ReadAloudContentSplitMode.Sentence, ReadAloudContentSplitMode.fromStorage("sentence"))
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage("smart_merge"))
        assertEquals(ReadAloudContentSplitMode.SmartMerge, ReadAloudContentSplitMode.fromStorage("unknown"))
    }
}
