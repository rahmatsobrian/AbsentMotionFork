package app.absentmotion.ai.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantWireTest {
    private val spec = ToolSpec(
        "add_text", "Adds text",
        JSONObject("""{"type":"object","additionalProperties":false,"properties":{"text":{"type":"string","description":"t","default":"x"},"tags":{"type":"array","items":{"type":"string"}}},"required":["text"]}"""),
    )
    private val call = ToolCall("call_1", "add_text", JSONObject("""{"text":"Hi"}"""))

    private fun history(): List<Turn> = listOf(
        Turn.User("make a title"),
        Turn.Model("working", listOf(call)),
        Turn.Results(listOf(ToolOutput(call, "Added text layer 7", false))),
        Turn.User("preview", listOf(ImageData("image/png", "QUJD")), true),
    )

    @Test fun openAiBodyCarriesToolCallsAndResults() {
        val body = OpenAiWire.body("m", "sys", history(), listOf(spec))
        val messages = body.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val assistant = messages.getJSONObject(2)
        assertEquals("assistant", assistant.getString("role"))
        val function = assistant.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
        assertEquals("add_text", function.getString("name"))
        assertEquals("Hi", JSONObject(function.getString("arguments")).getString("text"))
        val tool = messages.getJSONObject(3)
        assertEquals("tool", tool.getString("role"))
        assertEquals("call_1", tool.getString("tool_call_id"))
        val image = messages.getJSONObject(4).getJSONArray("content").getJSONObject(1)
        assertEquals("data:image/png;base64,QUJD", image.getJSONObject("image_url").getString("url"))
        assertEquals("auto", body.getString("tool_choice"))
    }

    @Test fun openAiReplyReadsStringArguments() {
        val json = JSONObject("""{"choices":[{"finish_reason":"tool_calls","message":{"content":null,"tool_calls":[{"id":"abc","type":"function","function":{"name":"add_text","arguments":"{\"text\":\"Yo\"}"}}]}}]}""")
        val reply = OpenAiWire.reply(json)
        assertEquals(1, reply.calls.size)
        assertEquals("abc", reply.calls[0].id)
        assertEquals("Yo", reply.calls[0].args.getString("text"))
        assertEquals("", reply.text)
    }

    @Test fun openAiReplyReportsErrors() {
        val failure = try { OpenAiWire.reply(JSONObject("""{"error":{"message":"bad key"}}""")); null } catch (e: AssistantApiError) { e.message }
        assertEquals("bad key", failure)
    }

    @Test fun anthropicPutsToolResultsFirstInOneUserMessage() {
        val body = AnthropicWire.body("m", "sys", history(), listOf(spec))
        val messages = body.getJSONArray("messages")
        assertEquals(3, messages.length())
        assertEquals("assistant", messages.getJSONObject(1).getString("role"))
        val last = messages.getJSONObject(2)
        assertEquals("user", last.getString("role"))
        val blocks = last.getJSONArray("content")
        assertEquals("tool_result", blocks.getJSONObject(0).getString("type"))
        assertEquals("call_1", blocks.getJSONObject(0).getString("tool_use_id"))
        assertEquals("image", blocks.getJSONObject(1).getString("type"))
        assertEquals(AnthropicWire.MAX_TOKENS, body.getInt("max_tokens"))
        assertEquals("object", body.getJSONArray("tools").getJSONObject(0).getJSONObject("input_schema").getString("type"))
    }

    @Test fun anthropicReplyReadsToolUse() {
        val json = JSONObject("""{"stop_reason":"tool_use","content":[{"type":"text","text":"ok"},{"type":"tool_use","id":"tu1","name":"add_text","input":{"text":"A"}}]}""")
        val reply = AnthropicWire.reply(json)
        assertEquals("ok", reply.text)
        assertEquals("tu1", reply.calls[0].id)
        assertEquals("A", reply.calls[0].args.getString("text"))
        assertFalse(reply.cut)
    }

    @Test fun geminiSchemaKeepsOnlySupportedKeysAndUpperCasesTypes() {
        val schema = GeminiWire.schema(spec.parameters)
        assertEquals("OBJECT", schema.getString("type"))
        assertFalse(schema.has("additionalProperties"))
        val text = schema.getJSONObject("properties").getJSONObject("text")
        assertEquals("STRING", text.getString("type"))
        assertFalse(text.has("default"))
        assertEquals("STRING", schema.getJSONObject("properties").getJSONObject("tags").getJSONObject("items").getString("type"))
        assertEquals("text", schema.getJSONArray("required").getString(0))
    }

    @Test fun geminiReplyKeepsRawPartsAndEchoesThemBack() {
        val json = JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"thinking","thought":true},{"functionCall":{"name":"add_text","args":{"text":"G"}},"thoughtSignature":"sig"}]}}]}""")
        val reply = GeminiWire.reply(json)
        assertEquals("", reply.text)
        assertEquals(1, reply.calls.size)
        assertTrue(reply.calls[0].id.startsWith(GeminiWire.LOCAL_ID))
        val turns = listOf(Turn.User("go"), Turn.Model(reply.text, reply.calls, reply.raw), Turn.Results(listOf(ToolOutput(reply.calls[0], "done", false))))
        val body = GeminiWire.body("sys", turns, listOf(spec))
        val contents = body.getJSONArray("contents")
        assertEquals("sig", contents.getJSONObject(1).getJSONArray("parts").getJSONObject(1).getString("thoughtSignature"))
        val response = contents.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("add_text", response.getString("name"))
        assertFalse(response.has("id"))
        assertEquals("done", response.getJSONObject("response").getString("result"))
    }

    @Test fun modelListsAreParsed() {
        val openAi = OpenAiWire.models(JSONObject("""{"data":[{"id":"b"},{"id":"a"}]}"""))
        assertEquals(listOf("a", "b"), openAi.map { it.id })
        val anthropic = AnthropicWire.models(JSONObject("""{"data":[{"id":"claude-x","display_name":"Claude X"}]}"""))
        assertEquals("Claude X", anthropic[0].label)
        val gemini = GeminiWire.models(JSONObject("""{"models":[{"name":"models/g-1","displayName":"G1","supportedGenerationMethods":["generateContent"]},{"name":"models/emb","supportedGenerationMethods":["embedContent"]}]}"""))
        assertEquals(listOf("g-1"), gemini.map { it.id })
    }

    @Test fun apiMessagePrefersTheServersOwnText() {
        assertEquals("nope", apiMessage("""{"error":{"message":"nope"}}"""))
        assertEquals("plain", apiMessage("""{"error":"plain"}"""))
        assertEquals("<html>", apiMessage("<html>"))
    }

    @Test fun argumentsMayArriveAsTextOrObject() {
        assertEquals("1", argsOf("""{"a":"1"}""").getString("a"))
        assertEquals("2", argsOf(JSONObject("""{"a":"2"}""")).getString("a"))
        assertEquals(0, argsOf("not json").length())
    }
}
