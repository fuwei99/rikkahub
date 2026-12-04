package me.rerere.ai.provider

import kotlinx.serialization.Serializable
import me.rerere.ai.core.ReasoningConfig
import kotlin.uuid.Uuid

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val isReasoningEnabled: Boolean = true,
    /** 推理参数配置（null = 通用 OpenAI 协议兼容行为）。替代旧 provider host 硬编码。 */
    val reasoningConfig: ReasoningConfig? = null,
    /** 该模型输出 token 上限（替代助手级 maxTokens，每种模型不同）。null = 不限制。 */
    val maxTokens: Int? = null,
    /** 该模型出口带内容审核（如 Gemini PROHIBITED_CONTENT / LiteLLM moderation）。
     *  开启后，发往该模型的请求会先经 [MessageSanitizer] 处理（App 层可注入敏感词替换）。 */
    val hasContentModeration: Boolean = false,
    /** 该模型挂载的敏感词库（config/sensitive_words/ 目录下的 .json 文件名，不带后缀）。
     *  开启 [hasContentModeration] 后，仅替换这些词库内的词条；空列表 = 不替换。
     *  按库分类（如 nsfw / politics）便于国内/国外模型分开挂载。 */
    val sensitiveWordLibs: List<String> = emptyList(),
    val toolCallingStrategy: ToolCallingStrategy = ToolCallingStrategy.NATIVE,
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    val imageCapabilities: ImageModelCapabilities = ImageModelCapabilities(),
    /** User-facing note injected into the image-generation tool description to distinguish similar image models. */
    val imageDescription: String = "",
    /** Optional system prompt used by NewAPI chat image models. */
    val imageSystemPrompt: String = "",
    /** Optional model ID routing table, e.g. resolution=4K -> provider-specific 4K model ID. */
    val imageModelIdMappings: List<ImageModelIdMapping> = emptyList(),
    val imageParameters: List<ImageModelParameter> = emptyList(),
    val waveSpeedLoras: List<WaveSpeedLora> = emptyList(),
    /**
     * ComfyUI 专属：本模型的 API 格式工作流模板 JSON（含 ¥%变量%(说明)¥ 占位符）。
     * 空字符串 = 使用 provider 级 workflowTemplate 或内置默认模板。
     */
    val imageWorkflowTemplate: String = "",
)
