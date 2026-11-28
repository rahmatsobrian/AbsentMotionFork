package app.absentmotion.ai.assistant

import app.absentmotion.platform.Context

enum class AssistantProvider(val id: String, val defaultEndpoint: String, val needsKey: Boolean) {
    OpenAi("openai", "https://api.openai.com/v1", false),
    Anthropic("anthropic", "https://api.anthropic.com/v1", true),
    Gemini("gemini", "https://generativelanguage.googleapis.com/v1beta", true);

    companion object {
        fun of(id: String?): AssistantProvider = entries.firstOrNull { it.id == id } ?: OpenAi
    }
}

data class AssistantConfig(
    val provider: AssistantProvider = AssistantProvider.OpenAi,
    val endpoint: String = provider.defaultEndpoint,
    val apiKey: String = "",
    val model: String = "",
    val vision: Boolean = true,
) {
    val baseUrl: String get() = endpoint.trim().trimEnd('/')
    val hasAddress: Boolean get() = baseUrl.startsWith("https://") || baseUrl.startsWith("http://")
    val keyMissing: Boolean get() = provider.needsKey && apiKey.isBlank()
    val ready: Boolean get() = hasAddress && model.isNotBlank() && !keyMissing
}

class AssistantStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): AssistantConfig = load(AssistantProvider.of(prefs.getString("provider", null)))

    fun load(provider: AssistantProvider): AssistantConfig = AssistantConfig(
        provider = provider,
        endpoint = prefs.getString("${provider.id}.endpoint", null)?.takeIf { it.isNotBlank() } ?: provider.defaultEndpoint,
        apiKey = prefs.getString("${provider.id}.key", null).orEmpty(),
        model = prefs.getString("${provider.id}.model", null).orEmpty(),
        vision = prefs.getBoolean("vision", true),
    )

    fun save(config: AssistantConfig) {
        prefs.edit()
            .putString("provider", config.provider.id)
            .putString("${config.provider.id}.endpoint", config.endpoint.trim())
            .putString("${config.provider.id}.key", config.apiKey.trim())
            .putString("${config.provider.id}.model", config.model.trim())
            .putBoolean("vision", config.vision)
            .apply()
    }

    companion object {
        const val PREFS = "ai_assistant"
    }
}
