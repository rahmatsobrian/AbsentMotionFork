package app.absentmotion.ai.assistant

import org.json.JSONArray
import org.json.JSONObject

internal class ToolSpec(val name: String, val description: String, val parameters: JSONObject)

internal class ToolCall(val id: String, val name: String, val args: JSONObject)

internal class ToolOutput(val call: ToolCall, val text: String, val failed: Boolean)

internal class ImageData(val mime: String, val base64: String)

internal class ModelInfo(val id: String, val label: String)

internal sealed interface Turn {
    class User(val text: String, val images: List<ImageData> = emptyList(), val synthetic: Boolean = false) : Turn
    class Model(val text: String, val calls: List<ToolCall>, val raw: JSONArray? = null) : Turn
    class Results(val outputs: List<ToolOutput>) : Turn
}

internal class ModelReply(val text: String, val calls: List<ToolCall>, val raw: JSONArray?, val cut: Boolean, val finish: String)

internal fun jsonOf(vararg pairs: Pair<String, Any?>): JSONObject {
    val out = JSONObject()
    for ((key, value) in pairs) if (value != null) out.put(key, value)
    return out
}

internal fun jsonListOf(items: List<Any?>): JSONArray {
    val out = JSONArray()
    for (item in items) out.put(item)
    return out
}

internal fun JSONObject.objects(key: String): List<JSONObject> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length()) { array.optJSONObject(it) }.filterNotNull()
}

internal fun argsOf(raw: Any?): JSONObject = when (raw) {
    is JSONObject -> raw
    is String -> if (raw.isBlank()) JSONObject() else try { JSONObject(raw) } catch (e: org.json.JSONException) { JSONObject() }
    else -> JSONObject()
}

internal fun apiMessage(body: String): String {
    val json = try { JSONObject(body) } catch (e: org.json.JSONException) { null }
    if (json != null) {
        val error = json.opt("error")
        if (error is JSONObject) {
            val message = error.optString("message")
            if (message.isNotBlank()) return message
        } else if (error is String && error.isNotBlank()) return error
        val message = json.optString("message")
        if (message.isNotBlank()) return message
    }
    return body.trim().take(300)
}

internal object OpenAiWire {
    fun body(model: String, system: String, turns: List<Turn>, tools: List<ToolSpec>): JSONObject {
        val messages = JSONArray()
        messages.put(jsonOf("role" to "system", "content" to system))
        for (turn in turns) {
            when (turn) {
                is Turn.User -> messages.put(user(turn))
                is Turn.Model -> messages.put(assistant(turn))
                is Turn.Results -> turn.outputs.forEach {
                    messages.put(jsonOf("role" to "tool", "tool_call_id" to it.call.id, "content" to it.text.ifEmpty { "ok" }))
                }
            }
        }
        val body = jsonOf("model" to model, "messages" to messages)
        if (tools.isNotEmpty()) {
            val list = JSONArray()
            for (tool in tools) {
                val function = jsonOf("name" to tool.name, "description" to tool.description, "parameters" to tool.parameters)
                list.put(jsonOf("type" to "function", "function" to function))
            }
            body.put("tools", list)
            body.put("tool_choice", "auto")
        }
        return body
    }

    private fun user(turn: Turn.User): JSONObject {
        if (turn.images.isEmpty()) return jsonOf("role" to "user", "content" to turn.text)
        val parts = JSONArray()
        parts.put(jsonOf("type" to "text", "text" to turn.text))
        for (image in turn.images) {
            val url = "data:${image.mime};base64,${image.base64}"
            parts.put(jsonOf("type" to "image_url", "image_url" to jsonOf("url" to url)))
        }
        return jsonOf("role" to "user", "content" to parts)
    }

    private fun assistant(turn: Turn.Model): JSONObject {
        val message = jsonOf("role" to "assistant", "content" to turn.text)
        if (turn.calls.isNotEmpty()) {
            val calls = JSONArray()
            for (call in turn.calls) {
                val function = jsonOf("name" to call.name, "arguments" to call.args.toString())
                calls.put(jsonOf("id" to call.id, "type" to "function", "function" to function))
            }
            message.put("tool_calls", calls)
        }
        return message
    }

    fun reply(json: JSONObject): ModelReply {
        val error = json.opt("error")
        if (error is JSONObject) throw AssistantApiError(error.optString("message").ifBlank { error.toString() })
        if (error is String && error.isNotBlank()) throw AssistantApiError(error)
        val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: throw AssistantApiError(json.toString().take(300))
        val message = choice.optJSONObject("message") ?: JSONObject()
        val calls = ArrayList<ToolCall>()
        val raw = message.optJSONArray("tool_calls")
        if (raw != null) {
            for (i in 0 until raw.length()) {
                val call = raw.optJSONObject(i) ?: continue
                val function = call.optJSONObject("function") ?: continue
                val name = function.optString("name")
                if (name.isEmpty()) continue
                calls.add(ToolCall(call.optString("id").ifEmpty { "call_$i" }, name, argsOf(function.opt("arguments"))))
            }
        }
        val finish = choice.optString("finish_reason")
        return ModelReply(text(message.opt("content")), calls, null, finish == "length", finish)
    }

    private fun text(content: Any?): String {
        if (content is String) return content
        if (content !is JSONArray) return ""
        val out = StringBuilder()
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            if (part.optString("type") == "text") out.append(part.optString("text"))
        }
        return out.toString()
    }

    fun models(json: JSONObject): List<ModelInfo> {
        val data = json.optJSONArray("data") ?: json.optJSONArray("models") ?: return emptyList()
        val out = ArrayList<ModelInfo>()
        for (i in 0 until data.length()) {
            val item = data.opt(i)
            if (item is JSONObject) {
                val id = item.optString("id").ifEmpty { item.optString("name") }
                if (id.isNotEmpty()) out.add(ModelInfo(id, id))
            } else if (item is String && item.isNotEmpty()) out.add(ModelInfo(item, item))
        }
        return out.sortedBy { it.id.lowercase() }
    }
}

internal object AnthropicWire {
    const val VERSION = "2023-06-01"
    const val MAX_TOKENS = 8192

    fun body(model: String, system: String, turns: List<Turn>, tools: List<ToolSpec>): JSONObject {
        val messages = JSONArray()
        fun add(role: String, blocks: List<JSONObject>) {
            if (blocks.isEmpty()) return
            val last = messages.optJSONObject(messages.length() - 1)
            if (last != null && last.optString("role") == role) {
                val content = last.getJSONArray("content")
                blocks.forEach { content.put(it) }
            } else messages.put(jsonOf("role" to role, "content" to jsonListOf(blocks)))
        }
        for (turn in turns) {
            when (turn) {
                is Turn.User -> {
                    val blocks = ArrayList<JSONObject>()
                    if (turn.text.isNotBlank()) blocks.add(jsonOf("type" to "text", "text" to turn.text))
                    for (image in turn.images) {
                        val source = jsonOf("type" to "base64", "media_type" to image.mime, "data" to image.base64)
                        blocks.add(jsonOf("type" to "image", "source" to source))
                    }
                    add("user", blocks)
                }
                is Turn.Model -> {
                    val blocks = ArrayList<JSONObject>()
                    if (turn.text.isNotBlank()) blocks.add(jsonOf("type" to "text", "text" to turn.text))
                    for (call in turn.calls) blocks.add(jsonOf("type" to "tool_use", "id" to call.id, "name" to call.name, "input" to call.args))
                    add("assistant", blocks)
                }
                is Turn.Results -> add("user", turn.outputs.map {
                    val block = jsonOf("type" to "tool_result", "tool_use_id" to it.call.id, "content" to it.text.ifEmpty { "ok" })
                    if (it.failed) block.put("is_error", true)
                    block
                })
            }
        }
        val body = jsonOf("model" to model, "max_tokens" to MAX_TOKENS, "system" to system, "messages" to messages)
        if (tools.isNotEmpty()) {
            val list = JSONArray()
            for (tool in tools) list.put(jsonOf("name" to tool.name, "description" to tool.description, "input_schema" to tool.parameters))
            body.put("tools", list)
        }
        return body
    }

    fun reply(json: JSONObject): ModelReply {
        if (json.optString("type") == "error") {
            val error = json.optJSONObject("error")
            throw AssistantApiError(error?.optString("message")?.ifBlank { null } ?: json.toString().take(300))
        }
        val content = json.optJSONArray("content") ?: JSONArray()
        val text = StringBuilder()
        val calls = ArrayList<ToolCall>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "text" -> text.append(block.optString("text"))
                "tool_use" -> calls.add(ToolCall(block.optString("id").ifEmpty { "toolu_$i" }, block.optString("name"), block.optJSONObject("input") ?: JSONObject()))
            }
        }
        val finish = json.optString("stop_reason")
        return ModelReply(text.toString(), calls, null, finish == "max_tokens", finish)
    }

    fun models(json: JSONObject): List<ModelInfo> {
        val data = json.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<ModelInfo>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isNotEmpty()) out.add(ModelInfo(id, item.optString("display_name").ifEmpty { id }))
        }
        return out
    }
}

internal object GeminiWire {
    const val LOCAL_ID = "local_"

    fun modelName(model: String): String = model.trim().removePrefix("models/")

    fun body(system: String, turns: List<Turn>, tools: List<ToolSpec>): JSONObject {
        val contents = JSONArray()
        for (turn in turns) {
            when (turn) {
                is Turn.User -> {
                    val parts = JSONArray()
                    if (turn.text.isNotBlank()) parts.put(jsonOf("text" to turn.text))
                    for (image in turn.images) parts.put(jsonOf("inlineData" to jsonOf("mimeType" to image.mime, "data" to image.base64)))
                    if (parts.length() > 0) contents.put(jsonOf("role" to "user", "parts" to parts))
                }
                is Turn.Model -> {
                    val parts = turn.raw ?: JSONArray().also { built ->
                        if (turn.text.isNotBlank()) built.put(jsonOf("text" to turn.text))
                        for (call in turn.calls) built.put(jsonOf("functionCall" to jsonOf("name" to call.name, "args" to call.args)))
                    }
                    if (parts.length() > 0) contents.put(jsonOf("role" to "model", "parts" to parts))
                }
                is Turn.Results -> {
                    val parts = JSONArray()
                    for (output in turn.outputs) {
                        val response = jsonOf(if (output.failed) "error" to output.text else "result" to output.text.ifEmpty { "ok" })
                        val function = jsonOf("name" to output.call.name, "response" to response)
                        if (!output.call.id.startsWith(LOCAL_ID)) function.put("id", output.call.id)
                        parts.put(jsonOf("functionResponse" to function))
                    }
                    contents.put(jsonOf("role" to "user", "parts" to parts))
                }
            }
        }
        val body = jsonOf("systemInstruction" to jsonOf("parts" to jsonListOf(listOf(jsonOf("text" to system)))), "contents" to contents)
        if (tools.isNotEmpty()) {
            val declarations = JSONArray()
            for (tool in tools) declarations.put(jsonOf("name" to tool.name, "description" to tool.description, "parameters" to schema(tool.parameters)))
            body.put("tools", jsonListOf(listOf(jsonOf("functionDeclarations" to declarations))))
        }
        return body
    }

    fun schema(source: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in source.keys().asSequence().toList()) {
            when (key) {
                "type" -> out.put("type", source.optString("type").uppercase())
                "items" -> source.optJSONObject("items")?.let { out.put("items", schema(it)) }
                "properties" -> {
                    val from = source.optJSONObject("properties") ?: JSONObject()
                    val props = JSONObject()
                    for (name in from.keys().asSequence().toList()) from.optJSONObject(name)?.let { props.put(name, schema(it)) }
                    out.put("properties", props)
                }
                "description", "enum", "required" -> out.put(key, source.get(key))
            }
        }
        return out
    }

    fun reply(json: JSONObject): ModelReply {
        json.optJSONObject("error")?.let { throw AssistantApiError(it.optString("message").ifBlank { it.toString().take(300) }) }
        val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
        if (candidate == null) {
            val reason = json.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw AssistantApiError(reason.ifBlank { json.toString().take(300) })
        }
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = StringBuilder()
        val calls = ArrayList<ToolCall>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val call = part.optJSONObject("functionCall")
            if (call != null) {
                val name = call.optString("name")
                if (name.isNotEmpty()) calls.add(ToolCall(call.optString("id").ifEmpty { "$LOCAL_ID$i" }, name, call.optJSONObject("args") ?: JSONObject()))
            } else if (!part.optBoolean("thought") && part.has("text")) text.append(part.optString("text"))
        }
        val finish = candidate.optString("finishReason")
        return ModelReply(text.toString(), calls, if (parts.length() > 0) parts else null, finish == "MAX_TOKENS", finish)
    }

    fun models(json: JSONObject): List<ModelInfo> {
        val data = json.optJSONArray("models") ?: return emptyList()
        val out = ArrayList<ModelInfo>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val methods = item.optJSONArray("supportedGenerationMethods")
            if (methods != null && (0 until methods.length()).none { methods.optString(it) == "generateContent" }) continue
            val id = modelName(item.optString("name"))
            if (id.isNotEmpty()) out.add(ModelInfo(id, item.optString("displayName").ifEmpty { id }))
        }
        return out
    }
}
