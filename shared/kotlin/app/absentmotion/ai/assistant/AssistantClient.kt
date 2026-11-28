package app.absentmotion.ai.assistant

import app.absentmotion.R
import app.absentmotion.i18n.AppText
import kotlinx.coroutines.delay
import org.json.JSONException
import org.json.JSONObject

internal class TestReport(val ok: Boolean, val models: Int?, val millis: Long?, val error: String?, val reply: String?)

internal object AssistantClient {
    private val RETRY = setOf(408, 429, 500, 502, 503, 504, 529)

    private fun root(config: AssistantConfig): String = when (config.provider) {
        AssistantProvider.OpenAi -> config.baseUrl.removeSuffix("/chat/completions").removeSuffix("/models")
        AssistantProvider.Anthropic -> config.baseUrl.removeSuffix("/messages").removeSuffix("/models")
        AssistantProvider.Gemini -> config.baseUrl.substringBefore("/models").trimEnd('/')
    }

    private fun headers(config: AssistantConfig): Map<String, String> = when (config.provider) {
        AssistantProvider.OpenAi -> buildMap {
            put("Content-Type", "application/json")
            if (config.apiKey.isNotBlank()) put("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        AssistantProvider.Anthropic -> mapOf(
            "Content-Type" to "application/json",
            "x-api-key" to config.apiKey.trim(),
            "anthropic-version" to AnthropicWire.VERSION,
        )
        AssistantProvider.Gemini -> mapOf("Content-Type" to "application/json", "x-goog-api-key" to config.apiKey.trim())
    }

    private fun parse(reply: AssistantHttpReply): JSONObject {
        if (!reply.ok) throw AssistantApiError(AppText.get(R.string.assistant_err_http, reply.code.toString(), apiMessage(reply.body)))
        return try {
            JSONObject(reply.body)
        } catch (e: JSONException) {
            throw AssistantApiError(AppText.get(R.string.assistant_err_json, reply.body.trim().take(120)))
        }
    }

    suspend fun models(config: AssistantConfig): List<ModelInfo> {
        if (!config.hasAddress) throw AssistantApiError(AppText.get(R.string.assistant_err_address))
        if (config.keyMissing) throw AssistantApiError(AppText.get(R.string.assistant_err_key))
        val base = root(config)
        val url = when (config.provider) {
            AssistantProvider.OpenAi -> "$base/models"
            AssistantProvider.Anthropic -> "$base/models?limit=1000"
            AssistantProvider.Gemini -> "$base/models?pageSize=1000"
        }
        val json = parse(AssistantHttp.send("GET", url, headers(config), null, 60_000))
        val found = when (config.provider) {
            AssistantProvider.OpenAi -> OpenAiWire.models(json)
            AssistantProvider.Anthropic -> AnthropicWire.models(json)
            AssistantProvider.Gemini -> GeminiWire.models(json)
        }
        return found.distinctBy { it.id }
    }

    suspend fun chat(config: AssistantConfig, system: String, turns: List<Turn>, tools: List<ToolSpec>): ModelReply {
        if (!config.hasAddress) throw AssistantApiError(AppText.get(R.string.assistant_err_address))
        if (config.keyMissing) throw AssistantApiError(AppText.get(R.string.assistant_err_key))
        if (config.model.isBlank()) throw AssistantApiError(AppText.get(R.string.assistant_err_model))
        val base = root(config)
        val model = config.model.trim()
        val (url, body) = when (config.provider) {
            AssistantProvider.OpenAi -> "$base/chat/completions" to OpenAiWire.body(model, system, turns, tools)
            AssistantProvider.Anthropic -> "$base/messages" to AnthropicWire.body(model, system, turns, tools)
            AssistantProvider.Gemini -> "$base/models/${GeminiWire.modelName(model)}:generateContent" to GeminiWire.body(system, turns, tools)
        }
        val text = body.toString()
        var attempt = 0
        while (true) {
            val reply = AssistantHttp.send("POST", url, headers(config), text)
            if (reply.code in RETRY && attempt < 2) {
                attempt++
                delay(1500L * attempt)
                continue
            }
            val json = parse(reply)
            return when (config.provider) {
                AssistantProvider.OpenAi -> OpenAiWire.reply(json)
                AssistantProvider.Anthropic -> AnthropicWire.reply(json)
                AssistantProvider.Gemini -> GeminiWire.reply(json)
            }
        }
    }

    suspend fun test(config: AssistantConfig): TestReport {
        if (!config.hasAddress) return TestReport(false, null, null, AppText.get(R.string.assistant_err_address), null)
        if (config.keyMissing) return TestReport(false, null, null, AppText.get(R.string.assistant_err_key), null)
        var count: Int? = null
        var listError: String? = null
        try {
            count = models(config).size
        } catch (e: java.io.IOException) {
            listError = e.message
        }
        if (config.model.isBlank()) {
            return if (count != null) TestReport(true, count, null, null, null) else TestReport(false, null, null, listError, null)
        }
        val started = System.nanoTime()
        return try {
            val ping = listOf<Turn>(Turn.User("Reply with the single word OK."))
            val reply = chat(config, "You are a connection test. Answer in one word.", ping, emptyList())
            TestReport(true, count, (System.nanoTime() - started) / 1_000_000, null, reply.text.trim().take(80))
        } catch (e: java.io.IOException) {
            TestReport(false, count, null, e.message, null)
        }
    }
}
