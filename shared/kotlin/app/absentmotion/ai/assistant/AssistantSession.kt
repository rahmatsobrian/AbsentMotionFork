package app.absentmotion.ai.assistant

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.i18n.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

sealed class ChatLine {
    class User(val text: String) : ChatLine()
    class Assistant(val text: String) : ChatLine()
    class Notice(val text: String, val error: Boolean) : ChatLine()
    class Tool(val name: String, val detail: String) : ChatLine() {
        var phase by mutableStateOf(0)
        var result by mutableStateOf("")
    }
}

class AssistantSession(private val state: EditorState, private val store: AssistantStore, private val cache: File) {
    val lines = mutableStateListOf<ChatLine>()
    var config by mutableStateOf(store.load())
        private set
    var busy by mutableStateOf(false)
        private set
    var models by mutableStateOf<List<String>>(emptyList())
        private set
    var modelLabels by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var fetching by mutableStateOf(false)
        private set
    var testing by mutableStateOf(false)
        private set
    var testResult by mutableStateOf<String?>(null)
        private set
    var testOk by mutableStateOf(false)
        private set
    var fetchError by mutableStateOf<String?>(null)
        private set

    private val turns = ArrayList<Turn>()
    private var job: Job? = null

    fun update(next: AssistantConfig) {
        val switched = next.provider != config.provider
        val changedTarget = switched || next.endpoint != config.endpoint || next.apiKey != config.apiKey
        config = next
        store.save(next)
        if (changedTarget) {
            models = emptyList()
            modelLabels = emptyMap()
            fetchError = null
            testResult = null
        }
    }

    fun switchProvider(provider: AssistantProvider) {
        if (provider == config.provider) return
        val remembered = store.load(provider)
        update(remembered.copy(vision = config.vision))
    }

    fun fetchModels(scope: CoroutineScope) {
        if (fetching) return
        val current = config
        fetching = true
        fetchError = null
        scope.launch {
            try {
                val found = AssistantClient.models(current)
                models = found.map { it.id }
                modelLabels = found.associate { it.id to it.label }
                if (found.isEmpty()) fetchError = AppText.get(R.string.assistant_models_none)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                fetchError = e.message.orEmpty()
            } finally {
                fetching = false
            }
        }
    }

    fun test(scope: CoroutineScope) {
        if (testing) return
        val current = config
        testing = true
        testResult = null
        scope.launch {
            try {
                val report = AssistantClient.test(current)
                testOk = report.ok
                testResult = when {
                    !report.ok -> AppText.get(R.string.assistant_test_fail, report.error.orEmpty())
                    report.millis != null -> AppText.get(R.string.assistant_test_ok_chat, report.reply.orEmpty(), report.millis.toString())
                    else -> AppText.get(R.string.assistant_test_ok_models, (report.models ?: 0).toString())
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                testing = false
            }
        }
    }

    fun clear() {
        stop()
        lines.clear()
        turns.clear()
    }

    fun stop() {
        job?.cancel()
    }

    fun send(text: String, scope: CoroutineScope) {
        val prompt = text.trim()
        if (busy || prompt.isEmpty()) return
        val current = config
        if (!current.ready) {
            lines.add(ChatLine.Notice(AppText.get(R.string.assistant_setup_needed), true))
            return
        }
        lines.add(ChatLine.User(prompt))
        turns.add(Turn.User(prompt))
        busy = true
        job = scope.launch {
            val box = ToolBox(state, cache, current.vision)
            var seeing = current.vision
            try {
                var steps = 0
                while (true) {
                    if (++steps > MAX_STEPS) {
                        lines.add(ChatLine.Notice(AppText.get(R.string.assistant_limit), false))
                        break
                    }
                    trim()
                    val system = AssistantPrompt.system(state.scene, seeing)
                    val reply = try {
                        AssistantClient.chat(current, system, turns, box.specs)
                    } catch (e: AssistantApiError) {
                        if (!hasImages()) throw e
                        stripImages()
                        seeing = false
                        lines.add(ChatLine.Notice(AppText.get(R.string.assistant_vision_off), false))
                        AssistantClient.chat(current, AssistantPrompt.system(state.scene, false), turns, box.specs)
                    }
                    if (reply.text.isNotBlank()) lines.add(ChatLine.Assistant(reply.text.trim()))
                    if (reply.calls.isEmpty()) {
                        if (reply.text.isBlank()) lines.add(ChatLine.Notice(AppText.get(R.string.assistant_empty, reply.finish.ifEmpty { "-" }), true))
                        else turns.add(Turn.Model(reply.text, emptyList(), reply.raw))
                        if (reply.cut) lines.add(ChatLine.Notice(AppText.get(R.string.assistant_cut), false))
                        break
                    }
                    turns.add(Turn.Model(reply.text, reply.calls, reply.raw))
                    val outputs = ArrayList<ToolOutput>()
                    for (call in reply.calls) {
                        val line = ChatLine.Tool(call.name, brief(call))
                        lines.add(line)
                        val output = box.run(call)
                        line.phase = if (output.failed) 2 else 1
                        line.result = output.text.take(300)
                        outputs.add(output)
                    }
                    turns.add(Turn.Results(outputs))
                    val picture = box.image
                    box.image = null
                    if (picture != null && seeing) {
                        stripImages()
                        turns.add(Turn.User("Rendered preview of the current design.", listOf(picture), synthetic = true))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lines.add(ChatLine.Notice(e.message.orEmpty(), true))
            } catch (e: Exception) {
                lines.add(ChatLine.Notice("${e::class.simpleName}: ${e.message}", true))
            } finally {
                repair()
                box.finish()
                busy = false
            }
        }
    }

    private fun repair() {
        val last = turns.lastOrNull()
        if (last is Turn.Model && last.calls.isNotEmpty()) turns.removeAt(turns.size - 1)
    }

    private fun hasImages(): Boolean = turns.any { it is Turn.User && it.images.isNotEmpty() }

    private fun stripImages() {
        for (i in turns.indices) {
            val turn = turns[i]
            if (turn is Turn.User && turn.images.isNotEmpty()) turns[i] = Turn.User("[earlier preview omitted]", emptyList(), true)
        }
    }

    private fun size(turn: Turn): Int = when (turn) {
        is Turn.User -> turn.text.length + turn.images.sumOf { it.base64.length / 20 }
        is Turn.Model -> turn.text.length + turn.calls.sumOf { it.args.toString().length }
        is Turn.Results -> turn.outputs.sumOf { it.text.length }
    }

    private fun trim() {
        var total = turns.sumOf { size(it) }
        while (total > LIMIT && turns.size > 4) {
            total -= size(turns.removeAt(0))
            while (turns.isNotEmpty() && !(turns[0] is Turn.User && !(turns[0] as Turn.User).synthetic)) {
                total -= size(turns.removeAt(0))
            }
        }
    }

    private fun brief(call: ToolCall): String {
        for (key in listOf("label", "text", "shape", "effect_id", "property", "kind", "id", "ids", "time_ms", "title")) {
            val value = call.args.opt(key)
            if (value != null && !call.args.isNull(key)) return value.toString().replace('\n', ' ').take(48)
        }
        return ""
    }

    companion object {
        private const val MAX_STEPS = 40
        private const val LIMIT = 300_000
    }
}
