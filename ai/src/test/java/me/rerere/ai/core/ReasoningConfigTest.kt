package me.rerere.ai.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningConfigTest {
    @Test
    fun testDefaultCoversOldCustomOpenAIBehavior() {
        val cfg = ReasoningConfig.DEFAULT
        // OFF/ON 发 thinking 对象；LOW~MAX 补 effort；AUTO 静默
        assertTrue(cfg.shouldApply(ReasoningLevel.OFF))
        assertTrue(cfg.shouldApply(ReasoningLevel.ON))
        assertFalse(cfg.shouldApply(ReasoningLevel.AUTO))
        assertTrue(cfg.shouldApply(ReasoningLevel.HIGH))
        assertEquals(ReasoningParamStyle.THINKING_OBJECT, cfg.style)
        assertEquals("xhigh", cfg.valueFor(ReasoningLevel.XHIGH))
        assertEquals("max", cfg.valueFor(ReasoningLevel.MAX))
    }

    @Test
    fun testEffortOverride() {
        val cfg = ReasoningConfig(
            style = ReasoningParamStyle.OPENAI_EFFORT,
            effortValues = mapOf(ReasoningLevel.XHIGH to "max", ReasoningLevel.OFF to "low"),
        )
        assertEquals("max", cfg.valueFor(ReasoningLevel.XHIGH))
        assertEquals("low", cfg.valueFor(ReasoningLevel.OFF))
        // 未命中回退到 level.effort
        assertEquals("medium", cfg.valueFor(ReasoningLevel.MEDIUM))
    }

    @Test
    fun testApplyLevels() {
        val cfg = ReasoningConfig(applyLevels = listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH))
        assertTrue(cfg.shouldApply(ReasoningLevel.LOW))
        assertFalse(cfg.shouldApply(ReasoningLevel.ON))
        assertFalse(cfg.shouldApply(ReasoningLevel.MEDIUM))
    }

    @Test
    fun testSupportedLevels() {
        val cfg = ReasoningConfig(
            supportedLevels = listOf(ReasoningLevel.OFF, ReasoningLevel.LOW, ReasoningLevel.MAX)
        )
        assertEquals(
            listOf(ReasoningLevel.OFF, ReasoningLevel.LOW, ReasoningLevel.MAX),
            cfg.levelsOrDefault()
        )
        // null 时走引擎默认
        assertEquals(
            ReasoningLevel.getSupportedLevels(null),
            ReasoningConfig(supportedLevels = null).levelsOrDefault()
        )
    }

    @Test
    fun testSerializationRoundTrip() {
        val json = Json { ignoreUnknownKeys = true }
        val cfg = ReasoningConfig(
            style = ReasoningParamStyle.THINKING_OBJECT,
            key = "thinking",
            effortValues = mapOf(ReasoningLevel.HIGH to "high"),
            supportedLevels = listOf(ReasoningLevel.OFF, ReasoningLevel.MAX),
        )
        val blob = json.encodeToString(ReasoningConfig.serializer(), cfg)
        val back = json.decodeFromString(ReasoningConfig.serializer(), blob)
        assertEquals(cfg, back)
        assertTrue(blob.contains("THINKING_OBJECT"))
    }
}
