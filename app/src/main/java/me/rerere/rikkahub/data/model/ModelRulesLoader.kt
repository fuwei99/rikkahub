package me.rerere.rikkahub.data.model

import android.content.Context
import kotlinx.serialization.json.Json
import me.rerere.ai.core.ModelRule
import me.rerere.ai.core.ModelRulesFile
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.files.AppPaths
import java.io.File

/**
 * 模型默认配置规则加载器。
 *
 * 规则文件：`/rikkahub-data/config/model_rules.json`（agent 可直接编辑）。
 * - 动态重载：每次匹配时检查文件 mtime，变更即生效（跟 SensitiveWordReplacer 一个套路）；
 * - 匹配：按 priority 降序取第一条命中的规则；
 * - 只用于「新增模型那一刻」的预设（ModelPresetTemplate.applyTo），不回灌已有模型。
 */
class ModelRulesLoader(context: Context) {
    private val file: File = File(AppPaths.filesDir(context), "config/model_rules.json")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var cache: List<ModelRule>? = null
    private var cachedStamp: Long = -1L

    @Synchronized
    private fun load(): List<ModelRule> {
        val stamp = if (file.isFile) file.lastModified() else -1L
        val cached = cache
        if (cached != null && stamp == cachedStamp) return cached
        val rules = runCatching {
            if (!file.isFile) return@runCatching emptyList()
            json.decodeFromString(ModelRulesFile.serializer(), file.readText())
                .rules
                .sortedByDescending { it.priority }
        }.onFailure {
            android.util.Log.w("ModelRulesLoader", "重载规则失败: ${it.message}")
        }.getOrDefault(emptyList())
        cache = rules
        cachedStamp = stamp
        return rules
    }

    /** 按 priority 取第一条命中的规则；没有规则文件返回 null（走原 ModelPresetTemplate 行为）。 */
    fun match(model: Model, provider: ProviderSetting?): ModelRule? {
        val rules = load()
        if (rules.isEmpty()) return null
        val baseUrlHost = (provider as? ProviderSetting.OpenAI)?.baseUrl
            ?.let { it.substringAfter("://", "").substringBefore("/").substringBefore(":") }
        return rules.firstOrNull { rule -> matches(rule.match, model, provider, baseUrlHost) }
    }

    private fun matches(
        m: me.rerere.ai.core.ModelRuleMatch,
        model: Model,
        provider: ProviderSetting?,
        baseUrlHost: String?,
    ): Boolean {
        val mid = model.modelId.lowercase()
        val pname = provider?.name?.lowercase().orEmpty()
        fun anyContains(list: List<String>, value: String) =
            list.any { it.isNotBlank() && value.contains(it.lowercase()) }

        // 所有条件都是「任一命中 AND」，空条件视为「不约束」
        val providerOk = m.providerNames.isEmpty() || anyContains(m.providerNames, pname)
        val hostOk = m.baseUrlHosts.isEmpty() ||
            (baseUrlHost?.let { anyContains(m.baseUrlHosts, it) } == true)
        val containsOk = m.modelIdContains.isEmpty() || anyContains(m.modelIdContains, mid)
        val regexOk = m.modelIdRegex?.let { runCatching { Regex(it, RegexOption.IGNORE_CASE).matches(mid) }.getOrDefault(false) } ?: true
        return providerOk && hostOk && containsOk && regexOk
    }
}
