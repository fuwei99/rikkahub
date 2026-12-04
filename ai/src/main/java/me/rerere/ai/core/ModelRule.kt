package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ToolCallingStrategy

/**
 * 模型默认配置规则（agent 可编辑：/rikkahub-data/config/model_rules.json）。
 *
 * 语义：新增模型时按优先级匹配第一条命中的规则，把 [patch] 套到 Model 上一次性落盘
 * （setting-json/providers.json）。之后用户手动改模型配置就是最终值，不再回灌。
 *
 * 这就是替代旧 provider host 硬编码 when(host) + modelId 关键词匹配的「if else 逻辑」——
 * 规则写在 data 目录，agent 直接改 JSON 即可，不用动代码、不用发版。
 */
@Serializable
data class ModelRulesFile(
    val rules: List<ModelRule> = emptyList(),
)

@Serializable
data class ModelRule(
    val id: String = "",
    /** 优先级，越大越先匹配。同优先级按文件顺序。 */
    val priority: Int = 0,
    /** 匹配条件（全部为空 = 兜底规则，匹配一切）。 */
    val match: ModelRuleMatch = ModelRuleMatch(),
    /** 命中后套到 Model 上的配置补丁（只覆盖非 null 字段）。 */
    val patch: ModelPatch = ModelPatch(),
)

@Serializable
data class ModelRuleMatch(
    /** provider 名称关键词（ignoreCase contains），任一命中即可。 */
    val providerNames: List<String> = emptyList(),
    /** provider baseUrl 的 host 关键词（ignoreCase contains）。 */
    val baseUrlHosts: List<String> = emptyList(),
    /** modelId 关键词（ignoreCase contains）。 */
    val modelIdContains: List<String> = emptyList(),
    /** modelId 正则（完整匹配，ignoreCase）。 */
    val modelIdRegex: String? = null,
)

/** 可套到 Model 上的配置补丁。null 字段 = 不改动，保留原值。 */
@Serializable
data class ModelPatch(
    val inputModalities: List<Modality>? = null,
    val outputModalities: List<Modality>? = null,
    val isReasoningEnabled: Boolean? = null,
    val reasoningConfig: ReasoningConfig? = null,
    val maxTokens: Int? = null,
    val toolCallingStrategy: ToolCallingStrategy? = null,
    val customHeaders: List<CustomHeader>? = null,
    val customBodies: List<CustomBody>? = null,
)
