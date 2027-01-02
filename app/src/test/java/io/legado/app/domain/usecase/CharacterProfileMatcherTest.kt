package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.DiscoveredCharacterCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CharacterProfileMatcherTest {

    @Test
    fun `cleanName trims collapses whitespace strips quotes and rejects generic or long names`() {
        assertEquals("张三", CharacterProfileMatcher.cleanName("  “张三”  "))
        assertEquals("张 三", CharacterProfileMatcher.cleanName("张\u3000\u3000三"))
        assertNull(CharacterProfileMatcher.cleanName("   "))
        assertNull(CharacterProfileMatcher.cleanName("“”，。！？"))
        assertNull(CharacterProfileMatcher.cleanName("旁白"))
        assertNull(CharacterProfileMatcher.cleanName("众人"))
        assertNull(CharacterProfileMatcher.cleanName("他"))
        assertNull(CharacterProfileMatcher.cleanName("未知"))
        assertNull(CharacterProfileMatcher.cleanName("咱"))
        assertNull(CharacterProfileMatcher.cleanName("叙述者"))
        assertNull(CharacterProfileMatcher.cleanName("说".repeat(33)))
        assertEquals("说".repeat(32), CharacterProfileMatcher.cleanName("说".repeat(32)))
    }

    @Test
    fun `matches existing active profile by alias and never bumps updatedAt`() {
        val existing = profile(
            id = "c1",
            name = "张三",
            aliasesJson = "[\"小张\"]",
            updatedAt = 123L,
        )
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(
                candidate(
                    tempId = "tmp-1",
                    name = "“小张”",
                    aliases = listOf("张哥"),
                    keywords = listOf("青年男声"),
                ),
            ),
            existingProfiles = listOf(existing),
            referencedTempIds = setOf("tmp-1"),
            now = 999L,
            idGenerator = { error("must not generate id") },
        )

        assertTrue(resolution.newProfiles.isEmpty())
        assertEquals(existing, resolution.tempIdToProfile["tmp-1"])
        assertEquals(123L, resolution.tempIdToProfile.getValue("tmp-1").updatedAt)
        assertEquals(listOf("青年男声"), resolution.voiceSearchKeywordsByCharacterId["c1"])
    }

    @Test
    fun `disabled draft and deleted profiles are not revived and map to null`() {
        val disabled = profile(
            id = "c1", name = "李四", status = BookCharacterProfile.STATUS_DISABLED,
        )
        val draft = profile(
            id = "c2", name = "王五", status = BookCharacterProfile.STATUS_DRAFT,
        )
        val deleted = profile(
            id = "c3", name = "赵六", status = BookCharacterProfile.STATUS_DELETED,
        )
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(
                candidate("t1", "李四"),
                candidate("t2", "王五"),
                candidate("t3", "赵六"),
            ),
            existingProfiles = listOf(disabled, draft, deleted),
            referencedTempIds = setOf("t1", "t2", "t3"),
            now = 999L,
        )

        assertTrue(resolution.newProfiles.isEmpty())
        assertTrue(resolution.tempIdToProfile.isEmpty())
    }

    @Test
    fun `active alias wins over deleted main name while ordinary deleted stays dropped`() {
        val deletedSource = profile(
            id = "source",
            name = "公子",
            status = BookCharacterProfile.STATUS_DELETED,
        )
        val activeTarget = profile(
            id = "target",
            name = "张三",
            aliasesJson = "[\"公子\"]",
            status = BookCharacterProfile.STATUS_ACTIVE,
        )
        val ordinaryDeleted = profile(
            id = "deleted",
            name = "赵六",
            status = BookCharacterProfile.STATUS_DELETED,
        )
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(
                candidate("t1", "公子"),
                candidate("t2", "赵六"),
            ),
            existingProfiles = listOf(deletedSource, activeTarget, ordinaryDeleted),
            referencedTempIds = setOf("t1", "t2"),
            now = 999L,
            idGenerator = { error("must not generate id") },
        )

        assertTrue(resolution.newProfiles.isEmpty())
        assertEquals("target", resolution.tempIdToProfile["t1"]?.id)
        assertNull(resolution.tempIdToProfile["t2"])
    }

    @Test
    fun `orphan candidates not referenced by any segment are dropped`() {
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(candidate("t1", "张三"), candidate("t2", "李四")),
            existingProfiles = emptyList(),
            referencedTempIds = setOf("t1"),
            now = 100L,
            idGenerator = { "new-id" },
        )

        assertEquals(listOf("张三"), resolution.newProfiles.map { it.name })
        assertEquals("new-id", resolution.tempIdToProfile["t1"]?.id)
        assertNull(resolution.tempIdToProfile["t2"])
    }

    @Test
    fun `within batch duplicates merge aliases and keywords into first canonical profile`() {
        var nextId = 0
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(
                candidate(
                    tempId = "t1",
                    name = "张三",
                    aliases = listOf("小张"),
                    keywords = listOf("青年男声"),
                ),
                candidate(
                    tempId = "t2",
                    name = "小张",
                    aliases = listOf("张哥"),
                    keywords = listOf("温柔男声", "青年男声"),
                ),
            ),
            existingProfiles = emptyList(),
            referencedTempIds = setOf("t1", "t2"),
            now = 100L,
            idGenerator = { "id-${++nextId}" },
        )

        assertEquals(1, resolution.newProfiles.size)
        val created = resolution.newProfiles.single()
        assertEquals("张三", created.name)
        assertEquals(listOf("小张", "张哥"), io.legado.app.help.readaloud.cast.CastVoicePicker.parseTags(created.aliasesJson))
        assertEquals("id-1", resolution.tempIdToProfile["t1"]?.id)
        assertEquals("id-1", resolution.tempIdToProfile["t2"]?.id)
        assertEquals(listOf("青年男声", "温柔男声"), resolution.voiceSearchKeywordsByCharacterId["id-1"])
    }

    @Test
    fun `within batch reverse alias matches earlier profile main name`() {
        var nextId = 0
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(
                candidate(tempId = "t1", name = "小张", keywords = listOf("青年男声")),
                candidate(
                    tempId = "t2",
                    name = "张三",
                    aliases = listOf("小张"),
                    keywords = listOf("温柔男声"),
                ),
            ),
            existingProfiles = emptyList(),
            referencedTempIds = setOf("t1", "t2"),
            now = 100L,
            idGenerator = { "id-${++nextId}" },
        )

        assertEquals(1, resolution.newProfiles.size)
        val created = resolution.newProfiles.single()
        assertEquals("小张", created.name)
        assertEquals(
            listOf("张三"),
            io.legado.app.help.readaloud.cast.CastVoicePicker.parseTags(created.aliasesJson),
        )
        assertEquals("id-1", resolution.tempIdToProfile["t1"]?.id)
        assertEquals("id-1", resolution.tempIdToProfile["t2"]?.id)
        assertEquals(
            listOf("青年男声", "温柔男声"),
            resolution.voiceSearchKeywordsByCharacterId["id-1"],
        )
    }

    @Test
    fun `new profile is active ai sourced with normalized gender age and truncated personality`() {
        val resolution = CharacterProfileMatcher.resolve(
            bookUrl = "book",
            candidates = listOf(
                candidate(
                    tempId = "t1",
                    name = "  “林晚” ",
                    voiceGender = "female",
                    voiceAgeBand = "young_adult",
                    personality = "温婉坚韧".repeat(30),
                    confidence = 0.93f,
                ),
            ),
            existingProfiles = emptyList(),
            referencedTempIds = setOf("t1"),
            now = 555L,
            idGenerator = { "id-1" },
        )

        val created = resolution.newProfiles.single()
        assertEquals("林晚", created.name)
        assertEquals("book", created.bookUrl)
        assertEquals(BookCharacterProfile.STATUS_ACTIVE, created.status)
        assertEquals(BookCharacterProfile.SOURCE_AI, created.source)
        assertEquals(BookCharacterProfile.VOICE_GENDER_FEMALE, created.voiceGender)
        assertEquals(BookCharacterProfile.VOICE_AGE_YOUNG_ADULT, created.voiceAgeBand)
        assertEquals(CharacterProfileMatcher.MAX_PERSONALITY_LENGTH, created.personality.length)
        assertEquals(0.93f, created.confidence, 0.0001f)
        assertEquals(1, created.schemaVersion)
        assertEquals(555L, created.createdAt)
        assertEquals(555L, created.updatedAt)
        assertFalse(created.aliasesJson.contains("林晚"))
    }

    private fun candidate(
        tempId: String,
        name: String,
        aliases: List<String> = emptyList(),
        voiceGender: String = "unknown",
        voiceAgeBand: String = "unknown",
        personality: String = "",
        keywords: List<String> = emptyList(),
        confidence: Float = 0.8f,
    ) = DiscoveredCharacterCandidate(
        tempId = tempId,
        name = name,
        aliases = aliases,
        voiceGender = voiceGender,
        voiceAgeBand = voiceAgeBand,
        personality = personality,
        voiceSearchKeywords = keywords,
        confidence = confidence,
    )

    private fun profile(
        id: String,
        name: String,
        aliasesJson: String = "[]",
        status: Int = BookCharacterProfile.STATUS_ACTIVE,
        updatedAt: Long = 1L,
    ) = BookCharacterProfile(
        id = id,
        bookUrl = "book",
        name = name,
        aliasesJson = aliasesJson,
        status = status,
        updatedAt = updatedAt,
    )
}
