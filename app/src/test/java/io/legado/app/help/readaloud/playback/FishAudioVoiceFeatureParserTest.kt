package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FishAudioVoiceFeatureParserTest {

    @Test
    fun `infers male middle aged narrator with steady timbre`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("男声", "低沉", "磁性"),
            title = "成熟大叔",
            description = "沉稳磁性",
        )

        assertEquals(FishAudioVoiceFeatureParser.GENDER_MALE, config.voiceGender)
        assertEquals(FishAudioVoiceFeatureParser.AGE_MIDDLE, config.ageBand)
        assertTrue(config.timbreTags.containsAll(listOf("低沉", "磁性", "沉稳")))
        assertEquals(90, config.narratorScore)
    }

    @Test
    fun `infers female child and keeps score low`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("女声", "萝莉"),
            title = "小萝莉",
            description = "",
        )

        assertEquals(FishAudioVoiceFeatureParser.GENDER_FEMALE, config.voiceGender)
        assertEquals(FishAudioVoiceFeatureParser.AGE_CHILD, config.ageBand)
        assertTrue(config.timbreTags.isEmpty())
        assertEquals(50, config.narratorScore)
    }

    @Test
    fun `unknown voice falls back to unknown fields`() {
        val config = FishAudioVoiceFeatureParser.parse()

        assertEquals(FishAudioVoiceFeatureParser.GENDER_UNKNOWN, config.voiceGender)
        assertEquals(FishAudioVoiceFeatureParser.AGE_UNKNOWN, config.ageBand)
        assertTrue(config.timbreTags.isEmpty())
        assertEquals(40, config.narratorScore)
        assertNull(config.sampleAudioUrl)
    }

    @Test
    fun `narrator score is clamped to one hundred`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("旁白", "磁性", "男声"),
            title = "中年男声",
            description = "沉稳旁白",
        )

        assertEquals(100, config.narratorScore)
        assertTrue(config.narratorScore in 0..100)
    }

    @Test
    fun `english female tag is not misread as male`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("female", "young"),
            title = "AD学姐",
        )

        assertEquals(FishAudioVoiceFeatureParser.GENDER_FEMALE, config.voiceGender)
        assertEquals(FishAudioVoiceFeatureParser.AGE_YOUTH, config.ageBand)
        assertTrue(config.timbreTags.isEmpty())
    }

    @Test
    fun `english gender and age tags are excluded from timbre tags`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("male", "middle-aged"),
            title = "蒋介石",
        )

        assertEquals(FishAudioVoiceFeatureParser.GENDER_MALE, config.voiceGender)
        assertEquals(FishAudioVoiceFeatureParser.AGE_MIDDLE, config.ageBand)
        assertTrue(config.timbreTags.isEmpty())
    }

    @Test
    fun `female wins even when male tag also present`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("female", "male", "middle-aged"),
            title = "王琨声音模型10.17t1",
        )

        assertEquals(FishAudioVoiceFeatureParser.GENDER_FEMALE, config.voiceGender)
        assertTrue(config.timbreTags.isEmpty())
    }

    @Test
    fun `filterTimbreTags drops persona tokens and keeps real timbre tags`() {
        assertEquals(
            listOf("温柔", "磁性"),
            FishAudioVoiceFeatureParser.filterTimbreTags(
                listOf("female", "温柔", "male", "young", "磁性", "温柔", "middle-aged")
            ),
        )
        assertTrue(
            FishAudioVoiceFeatureParser.filterTimbreTags(
                listOf("middle-aged male", "Female", "young", "童声")
            ).isEmpty()
        )
    }

    @Test
    fun `keeps sample audio url when provided`() {
        val config = FishAudioVoiceFeatureParser.parse(
            tags = listOf("女声"),
            title = "甜美女声",
            sampleAudioUrl = "https://example.com/sample.mp3",
        )

        assertEquals("https://example.com/sample.mp3", config.sampleAudioUrl)
    }
}
