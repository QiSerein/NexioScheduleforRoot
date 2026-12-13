package com.haooz.chedule.data.ai

import com.haooz.chedule.data.storage.AppStorage

/**
 * 用户选择的模型服务商与本地配置。
 *
 * 只存在本机偏好里、只在客户端直连供应商时使用：**apikey 不上传服务器**，
 * 服务端配置里的 key 与这里互不影响。默认 [AiProviders.DEEPSEEK]（fork 不提供免费额度）。
 */
data class AiByokConfig(
    /** [AiProviders.presets] 里的 id；默认 DeepSeek */
    val provider: String = AiProviders.DEEPSEEK,
    val enabled: Boolean = true,
    val baseUrl: String = AiProviders.DEFAULT_BASE_URL_HINT,
    val model: String = AiProviders.DEFAULT_MODEL_HINT,
    val apiKey: String = "",
) {
    /** 选了非免费服务商且三项都填了才算真正可用。 */
    val isUsable: Boolean
        get() = enabled
            && !AiProviders.isFree(provider)
            && baseUrl.isNotBlank()
            && model.isNotBlank()
            && apiKey.isNotBlank()
}

/** BYOK 配置的读写入口。偏好名改了就等同于清空用户已填的 key，不要动。 */
object AiByokStore {

    private const val PREFS = "ai_byok_prefs"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_MODEL = "model"
    private const val KEY_API_KEY = "api_key"

    /** AppStorage 未初始化（预览 / 测试环境）时返回默认值，不抛异常。 */
    fun load(): AiByokConfig {
        if (!AppStorage.isReady) return AiByokConfig()
        val prefs = AppStorage.store(PREFS)
        val enabled = prefs.getBoolean(KEY_ENABLED, true)
        val savedProvider = prefs.getString(KEY_PROVIDER, "")
        // fork 版没有免费额度：未存档或存档仍是 free 时，一律落到默认服务商（DeepSeek）
        val provider = when {
            savedProvider.isNotEmpty() &&
                AiProviders.presets.any { it.id == savedProvider } &&
                !AiProviders.isFree(savedProvider) -> savedProvider
            enabled -> AiProviders.DEEPSEEK
            else -> AiProviders.DEEPSEEK
        }
        val preset = AiProviders.byId(provider)
        return AiByokConfig(
            provider = provider,
            enabled = enabled,
            // 地址/模型没存过时用预设兜底，用户只需填 key
            baseUrl = prefs.getString(KEY_BASE_URL, "").ifBlank { preset.baseUrl },
            model = prefs.getString(KEY_MODEL, "").ifBlank { preset.defaultModel },
            apiKey = prefs.getString(KEY_API_KEY, ""),
        )
    }

    fun save(config: AiByokConfig) {
        if (!AppStorage.isReady) return
        // fork 版不提供免费额度，free 视为未选择
        val provider = config.provider
            .ifBlank { AiProviders.DEEPSEEK }
            .takeUnless { AiProviders.isFree(it) }
            ?: AiProviders.DEEPSEEK
        AppStorage.store(PREFS).edit {
            putString(KEY_PROVIDER, provider)
            putBoolean(KEY_ENABLED, config.enabled)
            putString(KEY_BASE_URL, config.baseUrl.trim())
            putString(KEY_MODEL, config.model.trim())
            putString(KEY_API_KEY, config.apiKey.trim())
        }
    }

    fun clear() = save(AiByokConfig())
}
