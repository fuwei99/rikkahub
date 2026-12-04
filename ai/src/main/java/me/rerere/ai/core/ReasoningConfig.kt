package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader

/**
 * 模型级推理参数配置（替代旧的 provider host 硬编码 when(host) + modelId 关键词匹配）。
 *
 * 挂在 [me.rerere.ai.provider.Model.reasoningConfig] 上，随 providers.json 分片同步。
 * 默认 null = 走通用 OpenAI 协议兼容行为（见 [ReasoningConfig.Companion.DEFAULT]）。
 */
@Serializable
data class ReasoningConfig(
    /** 参数风格：决定生成什么样的 JSON 结构。 */
    val style: ReasoningParamStyle = ReasoningParamStyle.OPENAI_EFFORT,
    /** 主参数名（OPENAI_EFFORT / ENABLE_THINKING / BUDGET 时用）。 */
    val key: String = "reasoning_effort",
    /** 档位 → 值映射；未命中的档位回退到 ReasoningLevel.effort。 */
    val effortValues: Map<ReasoningLevel, String> = emptyMap(),
    /** BUDGET / OPENAI_EFFORT_WITH_BUDGET 风格下是否附带 budgetTokens 数值。 */
    val includeBudgetTokens: Boolean = false,
    /** budgetTokens 用的参数名（includeBudgetTokens=true 时生效）。 */
    val budgetKey: String = "thinking_budget",
    /** 哪些档位真的发主参数（AUTO/ON 常常需要静默）。null = 全部。 */
    val applyLevels: List<ReasoningLevel>? = null,
    /** 支持档位白名单；null = 走推理引擎默认全集。 */
    val supportedLevels: List<ReasoningLevel>? = null,
    /** THINKING_OBJECT / REASONING_OBJECT 风格下，disabled 档位发的对象值（默认 {"type":"disabled"}）。 */
    val disabledValue: String = "disabled",
    /** THINKING_OBJECT / REASONING_OBJECT 风格下，enabled 档位发的对象值（默认 {"type":"enabled"}）。 */
    val enabledValue: String = "enabled",
    /** 随推理参数一起注入的额外请求体（按 key 去重，thinking 渲染优先覆盖同 key 的普通 customBody）。 */
    val extraBodies: List<CustomBody> = emptyList(),
    /** 随推理参数一起注入的额外请求头（按 name 去重）。 */
    val extraHeaders: List<CustomHeader> = emptyList(),
) {
    fun shouldApply(level: ReasoningLevel): Boolean = applyLevels?.contains(level) ?: true

    fun valueFor(level: ReasoningLevel): String = effortValues[level] ?: level.effort

    /** 档位显示/可选列表：配置优先，引擎默认兜底。 */
    fun levelsOrDefault(): List<ReasoningLevel> =
        supportedLevels?.takeIf { it.isNotEmpty() } ?: ReasoningLevel.getSupportedLevels(null)

    companion object {
        /**
         * 默认行为 = 旧 else 分支的「自定义 OpenAI / DeepSeek 风格」：
         * OFF/ON 发 thinking:{type:disabled/enabled}，LOW~MAX 发 reasoning_effort，AUTO 静默。
         * 官方 OpenAI 等渠道在 DefaultProviders 里显式配成 OPENAI_EFFORT。
         */
        val DEFAULT = ReasoningConfig(
            style = ReasoningParamStyle.THINKING_OBJECT,
            applyLevels = listOf(
                ReasoningLevel.OFF, ReasoningLevel.ON,
                ReasoningLevel.LOW, ReasoningLevel.MEDIUM,
                ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX,
            ), // AUTO 静默（旧行为：网关自适应）
            effortValues = mapOf(
                ReasoningLevel.LOW to "low", ReasoningLevel.MEDIUM to "medium",
                ReasoningLevel.HIGH to "high", ReasoningLevel.XHIGH to "xhigh",
                ReasoningLevel.MAX to "max",
            ),
        )
    }
}

/** 推理参数渲染风格。 */
@Serializable
enum class ReasoningParamStyle {
    /** {"reasoning_effort": "high"} —— OpenAI / OpenRouter / opencode / 通用网关 */
    @SerialName("effort")
    OPENAI_EFFORT,

    /** {"enable_thinking": true/false} —— dashscope / siliconflow / aiping / 书生 */
    @SerialName("enable_thinking")
    ENABLE_THINKING,

    /** {"thinking": {"type": "enabled"/"disabled"}} —— 火山/智谱/Moonshot/DeepSeek/自定义 OpenAI */
    @SerialName("thinking_object")
    THINKING_OBJECT,

    /** {"reasoning": {"effort": "high"/"enabled":true}} —— OpenRouter */
    @SerialName("reasoning_object")
    REASONING_OBJECT,

    /** {"thinking_budget": N} + enable_thinking —— dashscope 带预算档 */
    @SerialName("budget")
    BUDGET,

    /** 不发任何推理参数 —— Mistral 等明确不支持的 provider */
    @SerialName("none")
    NONE,
}
