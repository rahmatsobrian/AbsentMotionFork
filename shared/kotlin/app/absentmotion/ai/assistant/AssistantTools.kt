package app.absentmotion.ai.assistant

import app.absentmotion.editor.EditorState
import app.absentmotion.editor.addAudio
import app.absentmotion.editor.addCamera
import app.absentmotion.editor.addEmptyGroup
import app.absentmotion.editor.addImage
import app.absentmotion.editor.addLight
import app.absentmotion.editor.addNull
import app.absentmotion.editor.addVideo
import app.absentmotion.editor.changeSettings
import app.absentmotion.editor.groupLayers
import app.absentmotion.editor.parented
import app.absentmotion.editor.rename
import app.absentmotion.editor.unparentChildrenOf
import app.absentmotion.model.Easing
import app.absentmotion.model.GradientStyle
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.ShapeCatalog
import app.absentmotion.model.XmlNode
import app.absentmotion.model.addEffect
import app.absentmotion.model.canAnimate
import app.absentmotion.model.copyLayers
import app.absentmotion.model.effects
import app.absentmotion.model.formatColor
import app.absentmotion.model.formatFloats
import app.absentmotion.model.importSvg
import app.absentmotion.model.keyframes
import app.absentmotion.model.mediaUris
import app.absentmotion.model.parseColor
import app.absentmotion.model.pinnedPath
import app.absentmotion.model.removeEffect
import app.absentmotion.model.withContent
import app.absentmotion.model.withEffect
import app.absentmotion.model.withFont
import app.absentmotion.model.withGradient
import app.absentmotion.model.withKeyframes
import app.absentmotion.model.withTextSize
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64

internal class ToolFailure(message: String) : Exception(message)

private fun fail(message: String): Nothing = throw ToolFailure(message)

private fun JSONObject.text(key: String): String? = if (has(key) && !isNull(key)) opt(key).toString() else null

private fun JSONObject.number(key: String): Float? {
    if (!has(key) || isNull(key)) return null
    return when (val value = opt(key)) {
        is Number -> value.toFloat()
        is String -> value.trim().toFloatOrNull()
        else -> null
    }?.takeIf { it.isFinite() }
}

private fun JSONObject.whole(key: String): Int? = number(key)?.toInt()

private fun JSONObject.flag(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return when (val value = opt(key)) {
        is Boolean -> value
        is String -> value.trim().lowercase().let { if (it == "true") true else if (it == "false") false else null }
        else -> null
    }
}

private fun JSONObject.layerId(key: String = "id"): Long {
    if (!has(key) || isNull(key)) fail("Missing '$key'")
    return when (val value = opt(key)) {
        is Number -> value.toLong()
        else -> value.toString().trim().toLongOrNull()
    } ?: fail("'$key' must be a layer id")
}

private fun JSONObject.ids(key: String): List<Long> {
    val array = optJSONArray(key) ?: fail("Missing '$key'")
    return List(array.length()) { index ->
        when (val value = array.opt(index)) {
            is Number -> value.toLong()
            else -> value.toString().trim().toLongOrNull() ?: fail("'$key' must contain layer ids")
        }
    }
}

private fun round(value: Float): Double = Math.round(value * 100.0) / 100.0

private fun color(text: String): Int {
    var hex = text.trim().removePrefix("#")
    if (hex.length == 3) hex = hex.map { "$it$it" }.joinToString("")
    if (hex.length == 6) hex = "ff$hex"
    if (hex.length != 8) fail("Colour must be #RRGGBB or #AARRGGBB, got '$text'")
    return hex.toLongOrNull(16)?.toInt() ?: fail("Colour must be #RRGGBB or #AARRGGBB, got '$text'")
}

private fun numbers(text: String): FloatArray {
    val parts = text.split(',', ' ').filter { it.isNotBlank() }
    return FloatArray(parts.size) { parts[it].toFloatOrNull()?.takeIf { v -> v.isFinite() } ?: fail("Not a number: '${parts[it]}'") }
}

private fun str(description: String, vararg options: String): JSONObject {
    val out = jsonOf("type" to "string", "description" to description)
    if (options.isNotEmpty()) out.put("enum", jsonListOf(options.toList()))
    return out
}

private fun num(description: String) = jsonOf("type" to "number", "description" to description)
private fun bool(description: String) = jsonOf("type" to "boolean", "description" to description)
private fun list(item: JSONObject, description: String) = jsonOf("type" to "array", "items" to item, "description" to description)

private fun shape(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
    val out = JSONObject()
    for ((name, schema) in props) out.put(name, schema)
    val result = jsonOf("type" to "object", "properties" to out)
    if (required.isNotEmpty()) result.put("required", jsonListOf(required))
    return result
}

private val styleFields = arrayOf(
    "color" to str("Fill colour #RRGGBB or #AARRGGBB. For stroke-only shapes (line, arc) this is the stroke colour."),
    "gradient_type" to str("Switch the fill to a gradient.", "linear", "radial", "sweep"),
    "gradient_start" to str("Gradient start colour."),
    "gradient_end" to str("Gradient end colour."),
    "gradient_from" to str("Gradient start point 'x,y' as fractions 0..1 of the layer bounds (0,0 is top-left)."),
    "gradient_to" to str("Gradient end point 'x,y' as fractions 0..1. For radial the distance to the start is the radius."),
    "border_color" to str("Adds or updates a border (or the stroke of stroke-only shapes)."),
    "border_size" to num("Border width in pixels."),
    "border_direction" to str("Where the border sits.", "inside", "outside", "centered"),
    "shadow_color" to str("Adds a drop shadow with this colour."),
    "shadow_opacity" to num("Shadow opacity 0..1."),
    "shadow_size" to num("Shadow blur in pixels."),
    "shadow_x" to num("Shadow offset x in pixels."),
    "shadow_y" to num("Shadow offset y in pixels."),
    "blend" to str("Blend mode id such as normal, multiply, screen, overlay, add."),
    "opacity" to num("Opacity 0..1."),
    "rotation" to num("Rotation in degrees, clockwise."),
    "scale" to num("Uniform scale, 1 = 100%."),
    "label" to str("Layer name."),
)

private val timeFields = arrayOf(
    "start_ms" to num("Layer start in milliseconds. Defaults to 0."),
    "end_ms" to num("Layer end in milliseconds. Defaults to the end of the project."),
)

private val pairField = shape("name" to str("Property name."), "value" to str("Value as text, e.g. '120' or '40,60' or '#ff0000'."), required = listOf("name", "value"))

internal class ToolBox(private val state: EditorState, private val cache: File, private val vision: Boolean) {
    private class Handler(val spec: ToolSpec, val run: suspend (JSONObject) -> String)

    private val key = Any()
    private val handlers = LinkedHashMap<String, Handler>()
    var image: ImageData? = null
    var changed = false

    val specs: List<ToolSpec> get() = handlers.values.map { it.spec }

    fun finish() {
        state.endGesture()
    }

    suspend fun run(call: ToolCall): ToolOutput = try {
        val handler = handlers[call.name] ?: fail("Unknown tool '${call.name}'")
        ToolOutput(call, handler.run(call.args), false)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: ToolFailure) {
        ToolOutput(call, e.message.orEmpty(), true)
    } catch (e: Exception) {
        ToolOutput(call, "${e::class.simpleName}: ${e.message}", true)
    }

    private fun def(name: String, description: String, parameters: JSONObject, run: suspend (JSONObject) -> String) {
        handlers[name] = Handler(ToolSpec(name, description, parameters), run)
    }

    private val scene: Scene get() = state.scene

    private fun edit(change: (Scene) -> Scene): Boolean {
        state.playing = false
        val before = state.scene.node
        state.edit(key) { change(it) }
        val done = state.scene.node !== before
        if (done) changed = true
        return done
    }

    private fun layerOf(id: Long): Layer = scene.layer(id) ?: fail("No layer with id $id in the current scene")

    private fun times(a: JSONObject): Pair<Int, Int> {
        val scene = scene
        val span = scene.totalTime.takeIf { it > 0 } ?: (state.settings.defaultLayerDuration * 1000 - 1)
        val start = scene.frameStart(scene.frameAt((a.whole("start_ms") ?: 0).coerceAtLeast(0)))
        val end = scene.frameEnd(scene.frameAt((a.whole("end_ms") ?: span).coerceAtLeast(start)))
        return start to maxOf(start, end)
    }

    private fun fontSpec(current: String?, family: String?, weight: Int?, italic: Boolean?): String {
        val query = current.orEmpty().substringAfter("googlefonts?", "")
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val at = pair.indexOf('=')
            if (at > 0) map[pair.substring(0, at)] = pair.substring(at + 1)
        }
        if (family != null) map["name"] = family.trim()
        if (weight != null) map["weight"] = weight.coerceIn(100, 900).toString()
        if (italic == true) map["italic"] = "1" else if (italic == false) map.remove("italic")
        if (!map.containsKey("name")) map["name"] = "Roboto"
        if (!map.containsKey("weight")) map["weight"] = "400"
        return "googlefonts?" + map.entries.joinToString("&") { "${it.key}=${it.value}" }
    }

    private fun valueNode(name: String, value: String) = XmlNode(name, mapOf("value" to value))

    private fun styled(input: Layer, a: JSONObject): Layer {
        var layer = input
        a.text("label")?.let { layer = layer.withLabel(it) }
        val stroked = layer.node.child("path-stroke") != null
        a.text("color")?.let { text ->
            val argb = color(text)
            if (stroked && layer.fillType == "none") {
                layer = Layer(layer.node.copy(children = layer.node.children.map { if (it.name == "path-stroke") it.withChild("color", valueNode("color", formatColor(argb))) else it }), layer.t)
            } else {
                layer = layer.withFill("color", argb)
            }
        }
        a.text("gradient_type")?.let { type ->
            val start = a.text("gradient_start")?.let(::color) ?: layer.fillColor
            val end = a.text("gradient_end")?.let(::color) ?: (start and 0x00ffffff)
            val radial = type != "linear"
            val from = a.text("gradient_from")?.let(::numbers) ?: if (radial) floatArrayOf(0.5f, 0.5f) else floatArrayOf(0.5f, 0f)
            val to = a.text("gradient_to")?.let(::numbers) ?: if (radial) floatArrayOf(1f, 0.5f) else floatArrayOf(0.5f, 1f)
            if (from.size < 2 || to.size < 2) fail("gradient_from and gradient_to need 'x,y'")
            layer = layer.withFill("gradient").withGradient(GradientStyle(type, start, end, from[0], from[1], to[0], to[1]))
        }
        val borderColor = a.text("border_color")
        val borderSize = a.number("border_size")
        if (borderColor != null || borderSize != null) {
            if (stroked && layer.fillType == "none") {
                layer = Layer(layer.node.copy(children = layer.node.children.map {
                    if (it.name != "path-stroke") it else {
                        var next = it
                        borderColor?.let { c -> next = next.withChild("color", valueNode("color", formatColor(color(c)))) }
                        borderSize?.let { s -> next = next.withChild("size", valueNode("size", formatFloats(floatArrayOf(s)))) }
                        next
                    }
                }), layer.t)
            } else {
                val border = XmlNode(
                    "border", mapOf("direction" to (a.text("border_direction") ?: "outside")),
                    listOf(
                        valueNode("color", formatColor(color(borderColor ?: "#ffffff"))),
                        valueNode("size", formatFloats(floatArrayOf(borderSize ?: 4f))),
                    ),
                )
                layer = Layer(layer.node.copy(children = layer.node.children.filterNot { it.name == "border" } + border), layer.t)
            }
        }
        a.text("shadow_color")?.let { text ->
            val shadow = XmlNode(
                "shadow", mapOf("direction" to "outside"),
                listOf(
                    valueNode("color", formatColor(color(text))),
                    valueNode("opacity", formatFloats(floatArrayOf(a.number("shadow_opacity") ?: 0.5f))),
                    valueNode("size", formatFloats(floatArrayOf(a.number("shadow_size") ?: 20f))),
                    valueNode("offset", formatFloats(floatArrayOf(a.number("shadow_x") ?: 0f, a.number("shadow_y") ?: 10f))),
                ),
            )
            layer = Layer(layer.node.copy(children = layer.node.children.filterNot { it.name == "shadow" } + shadow), layer.t)
        }
        a.text("blend")?.let { layer = Layer(layer.node.with("blending", it.takeUnless { id -> id == "normal" }), layer.t) }
        a.number("opacity")?.let { layer = layer.withTransform("opacity", it.coerceIn(0f, 1f)) }
        a.number("rotation")?.let { layer = layer.withRotation(it) }
        a.number("scale")?.let { layer = layer.withTransform("scale", it, it) }
        return layer
    }

    private fun place(layer: Layer, a: JSONObject): Layer {
        val x = a.number("x")
        val y = a.number("y")
        if (x == null && y == null) return layer
        val now = layer.location
        return layer.withTransform("location", x ?: now[0], y ?: now[1], now[2])
    }

    private fun info(layer: Layer): JSONObject {
        val out = jsonOf(
            "id" to layer.id, "kind" to layer.kind, "label" to layer.label.take(60),
            "start_ms" to layer.startTime, "end_ms" to layer.endTime,
        )
        val at = layer.location
        out.put("x", round(at[0])); out.put("y", round(at[1]))
        val scale = layer.scale
        if (scale[0] != 1f || scale.getOrElse(1) { 1f } != 1f) out.put("scale", "${round(scale[0])},${round(scale.getOrElse(1) { scale[0] })}")
        if (layer.rotation != 0f) out.put("rotation", round(layer.rotation))
        if (layer.opacity != 1f) out.put("opacity", round(layer.opacity))
        if (layer.hidden) out.put("hidden", true)
        if (layer.locked) out.put("locked", true)
        layer.node["parent"]?.let { out.put("parent", it) }
        if (layer.shape.isNotEmpty()) out.put("shape", layer.shape)
        if (layer.fillType != "none") out.put("fill", if (layer.fillType == "color") formatColor(layer.fillColor) else layer.fillType)
        if (layer.kind == "text") {
            out.put("text", layer.label.take(120))
            layer.node["size"]?.toFloatOrNull()?.let { out.put("size_px", round(it * 3)) }
            layer.node["font"]?.let { out.put("font", it) }
        }
        layer.prop("size")?.let { if (it.size >= 2) out.put("size_xy_half", "${round(it[0])},${round(it[1])}") }
        val animated = layer.node.child("transform")?.children?.filter { it.keyframes.size > 1 }?.map { it.name }.orEmpty()
        if (animated.isNotEmpty()) out.put("animated", jsonListOf(animated))
        val effects = layer.effects.map { it["id"] }
        if (effects.isNotEmpty()) out.put("effects", jsonListOf(effects))
        return out
    }

    private fun checkMedia(node: XmlNode, scene: Scene) {
        val known = scene.media.map { it.uri }.toSet()
        val unknown = node.mediaUris().filter { it !in known }
        if (unknown.isNotEmpty()) fail("XML references media that is not in the project: ${unknown.first()}. Only existing project media (see list_media) can be used.")
    }

    private fun parseLayer(xml: String, scene: Scene): XmlNode {
        if (xml.length > 200_000) fail("XML is too large")
        val node = XmlNode.parse(xml.trim(), 5000)
        if (node.name !in Scene.LAYER_TAGS) fail("Root element must be a layer tag, one of: ${Scene.LAYER_TAGS.joinToString(", ")}")
        checkMedia(node, scene)
        return node
    }

    private fun setEffectValues(node: XmlNode, values: List<JSONObject>): XmlNode {
        val definition = state.engine.effects.value.find(node["id"].orEmpty()) ?: fail("Unknown effect '${node["id"]}'")
        var next = node
        for (item in values) {
            val name = item.text("name") ?: fail("Each value needs a name")
            val raw = item.text("value") ?: fail("Value for '$name' is missing")
            val param = definition.params.firstOrNull { it.id == name } ?: fail("Effect '${definition.id}' has no parameter '$name'. Use describe_effect.")
            val formatted = when (param.kind) {
                "color" -> formatColor(color(raw))
                "switch" -> (raw.trim().lowercase() in setOf("true", "1", "on", "yes")).toString()
                "text" -> raw
                "point" -> numbers(raw).let { if (it.size < 2) fail("'$name' needs 'x,y'") else formatFloats(it.copyOf(2)) }
                "choice" -> {
                    val index = raw.trim().toIntOrNull() ?: param.options.indexOfFirst { it.equals(raw.trim(), true) }.takeIf { it >= 0 }
                        ?: fail("'$name' must be one of: ${param.options.joinToString(", ")}")
                    formatFloats(floatArrayOf(index.coerceIn(0, (param.options.size - 1).coerceAtLeast(0)).toFloat()))
                }
                else -> formatFloats(floatArrayOf((raw.trim().toFloatOrNull() ?: fail("'$name' must be a number")).coerceIn(param.min, param.max)))
            }
            next = next.copy(children = next.children.map {
                if (it.name == "property" && it["name"] == name) it.copy(children = it.children.filterNot { c -> c.name == "kf" }).with("value", formatted) else it
            })
        }
        return next
    }

    private fun easingText(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "linear") return null
        val preset = mapOf(
            "ease" to "cubicBezier 0.25 0.1 0.25 1",
            "ease_in" to "cubicBezier 0.42 0 1 1",
            "ease_out" to "cubicBezier 0 0 0.58 1",
            "ease_in_out" to "cubicBezier 0.42 0 0.58 1",
            "ease_in_back" to "cubicBezier 0.6 -0.28 0.735 0.045",
            "ease_out_back" to "cubicBezier 0.175 0.885 0.32 1.275",
            "ease_in_out_back" to "cubicBezier 0.68 -0.55 0.265 1.55",
        )[text]
        if (preset != null) return preset
        val parsed = Easing.parse(text)
        if (parsed.type == "linear") fail("Unknown easing '$text'. Use linear, ease, ease_in, ease_out, ease_in_out, ease_in_back, ease_out_back, ease_in_out_back or 'cubicBezier x1 y1 x2 y2'.")
        return text
    }

    private fun resolveProperty(layer: Layer, property: String): Triple<PropRef, String, (String) -> String> {
        val name = property.trim()
        return when {
            name == "location" -> Triple(PropRef.Location, "location") { v ->
                val n = numbers(v)
                if (n.size < 2) fail("location needs 'x,y'")
                formatFloats(floatArrayOf(n[0], n[1], if (n.size > 2) n[2] else layer.location[2]))
            }
            name == "scale" -> Triple(PropRef.Scale, "scale") { v ->
                val n = numbers(v)
                if (n.isEmpty()) fail("scale needs a number or 'sx,sy'")
                formatFloats(floatArrayOf(n[0], if (n.size > 1) n[1] else n[0]))
            }
            name == "rotation" -> Triple(PropRef.Rotation, "rotation") { v ->
                val n = numbers(v)
                if (n.isEmpty()) fail("rotation needs degrees")
                formatFloats(floatArrayOf(-n[0]))
            }
            name == "opacity" -> Triple(PropRef.Opacity, "opacity") { v ->
                val n = numbers(v)
                if (n.isEmpty()) fail("opacity needs 0..1")
                formatFloats(floatArrayOf(n[0].coerceIn(0f, 1f)))
            }
            name == "fillColor" -> Triple(PropRef.FillColor, "fillColor") { v -> formatColor(color(v)) }
            name.startsWith("prop:") -> {
                val prop = name.removePrefix("prop:")
                val element = layer.element(PropRef.shape(prop)) ?: fail("Layer has no shape property '$prop'")
                val type = element["type"]
                Triple(PropRef.shape(prop), prop) { v ->
                    when (type) {
                        "bool" -> v.trim().lowercase()
                        "color" -> formatColor(color(v))
                        else -> formatFloats(numbers(v))
                    }
                }
            }
            name.startsWith("effect:") -> {
                val parts = name.split(':')
                val index = parts.getOrNull(1)?.toIntOrNull() ?: fail("Use effect:INDEX:PARAM")
                val param = parts.getOrNull(2) ?: fail("Use effect:INDEX:PARAM")
                val effect = layer.effects.getOrNull(index) ?: fail("Layer has no effect at index $index")
                val definition = state.engine.effects.value.find(effect["id"].orEmpty())
                val kind = definition?.params?.firstOrNull { it.id == param }?.kind ?: fail("Effect has no parameter '$param'")
                Triple(PropRef.effect(index, param), param) { v ->
                    when (kind) {
                        "color" -> formatColor(color(v))
                        "switch" -> v.trim().lowercase()
                        else -> formatFloats(numbers(v))
                    }
                }
            }
            else -> fail("Unknown property '$property'. Use location, scale, rotation, opacity, fillColor, prop:NAME or effect:INDEX:PARAM.")
        }
    }

    init {
        def(
            "get_project", "Returns canvas size, fps, background, duration, playhead and every layer (bottom to top).",
            shape(),
        ) { _ ->
            val scene = scene
            val out = jsonOf(
                "title" to scene.title, "width" to scene.width, "height" to scene.height, "fps" to scene.fps,
                "background" to formatColor(scene.bgColor), "total_ms" to scene.totalTime, "playhead_ms" to state.timeMs,
            )
            state.selectedId?.let { out.put("selected_id", it) }
            out.put("layers", jsonListOf(scene.layers.map { info(it) }))
            out.toString()
        }

        def(
            "get_layer", "Returns the full XML of one layer so you can copy its structure or edit it.",
            shape("id" to num("Layer id."), required = listOf("id")),
        ) { a ->
            val xml = layerOf(a.layerId()).node.toXml().substringAfter("?>").trim()
            if (xml.length > 24_000) xml.take(24_000) + "\n[truncated]" else xml
        }

        def(
            "list_shapes", "Lists built-in shapes with their ids, names and adjustable properties.",
            shape(),
        ) { _ ->
            val all = ShapeCatalog.all
            if (all.isEmpty()) fail("Shape catalog is not loaded yet")
            jsonListOf(all.map { def ->
                jsonOf(
                    "id" to def.id.ifEmpty { def.outline }, "name" to def.name,
                    "properties" to jsonListOf(def.params.map { "${it.prop}(${it.kind.type})=${it.default}" }),
                )
            }).toString()
        }

        def(
            "list_effects", "Searches the effect catalog. Returns id, name, category and description.",
            shape("query" to str("Words to match in name, id or description."), "category" to str("Category filter.")),
        ) { a ->
            val query = a.text("query")?.lowercase().orEmpty()
            val category = a.text("category")?.lowercase()
            val found = state.engine.effects.value.definitions.filter { d ->
                (query.isEmpty() || d.id.lowercase().contains(query) || d.name.lowercase().contains(query) || d.description.lowercase().contains(query)) &&
                    (category == null || d.category?.lowercase() == category)
            }
            jsonListOf(found.take(60).map { jsonOf("id" to it.id, "name" to it.name, "category" to it.category, "description" to it.description.take(100)) }).toString() +
                if (found.size > 60) "\n[${found.size - 60} more, narrow the query]" else ""
        }

        def(
            "describe_effect", "Returns the parameters (id, kind, default, range, options) of an effect.",
            shape("id" to str("Effect id from list_effects."), required = listOf("id")),
        ) { a ->
            val definition = state.engine.effects.value.find(a.need("id")) ?: fail("Unknown effect")
            jsonOf(
                "id" to definition.id, "name" to definition.name, "description" to definition.description,
                "params" to jsonListOf(definition.params.map { p ->
                    val o = jsonOf("id" to p.id, "kind" to p.kind, "default" to p.default)
                    if (p.min > -1e9f) o.put("min", round(p.min))
                    if (p.max < 1e9f) o.put("max", round(p.max))
                    if (p.options.isNotEmpty()) o.put("options", jsonListOf(p.options))
                    o
                }),
            ).toString()
        }

        def(
            "list_media", "Lists images, videos and audio already imported in the project.",
            shape(),
        ) { _ ->
            jsonListOf(scene.media.map { jsonOf("uri" to it.uri, "type" to it.node["type"], "width" to it.node["width"], "height" to it.node["height"], "duration_ms" to it.node["duration"]) }).toString()
        }

        if (vision) def(
            "render_preview", "Renders the current design to an image and shows it to you. Use it to check your work.",
            shape("time_ms" to num("Time to render. Defaults to the playhead.")),
        ) { a ->
            val project = state.project
            val total = project.totalTime
            val t = (a.whole("time_ms") ?: state.timeMs).coerceIn(0, maxOf(0, total))
            val w = scene.width
            val h = scene.height
            val factor = 768f / maxOf(w, h)
            val rw = (w * factor).toInt().coerceAtLeast(16)
            val rh = (h * factor).toInt().coerceAtLeast(16)
            val file = File(cache, "assistant-${System.nanoTime()}.png")
            try {
                if (!state.engine.stillPng(project.toXml(), t, rw, rh, file) || !file.exists()) fail("Rendering failed")
                image = withContext(Dispatchers.IO) { ImageData("image/png", Base64.getEncoder().encodeToString(file.readBytes())) }
            } finally {
                file.delete()
            }
            "Rendered ${rw}x$rh at $t ms. The image follows."
        }

        def(
            "set_project", "Changes canvas size, fps, background colour or title.",
            shape(
                "width" to num("Canvas width 16..8192."), "height" to num("Canvas height 16..8192."), "fps" to num("Frames per second 1..120."),
                "background" to str("Background colour #RRGGBB or #AARRGGBB."), "title" to str("Project title."),
            ),
        ) { a ->
            val scene = scene
            val w = (a.whole("width") ?: scene.width).coerceIn(16, 8192)
            val h = (a.whole("height") ?: scene.height).coerceIn(16, 8192)
            val fps = (a.whole("fps") ?: scene.fps).coerceIn(1, 120)
            val bg = a.text("background")?.let(::color) ?: scene.bgColor
            state.changeSettings(w, h, fps, bg)
            a.text("title")?.let { state.rename(it) }
            changed = true
            "Project is now ${w}x$h at $fps fps"
        }

        def(
            "add_text", "Adds a text layer. x,y is the centre of the text box in canvas pixels (origin top-left, y down).",
            shape(
                "text" to str("The text."), "x" to num("Centre x."), "y" to num("Centre y."),
                "size_px" to num("Font size in pixels. Default 96."), "font" to str("Google Fonts family name, default Roboto."),
                "weight" to num("100..900, default 400."), "italic" to bool("Italic."),
                "align" to str("Alignment.", "left", "center", "right"), "wrap_width" to num("Text box width in pixels, default canvas width minus margins."),
                *timeFields, *styleFields,
                required = listOf("text"),
            ),
        ) { a ->
            val scene = scene
            val id = scene.freeLayerId()
            val (start, end) = times(a)
            val sizePx = (a.number("size_px") ?: 96f).coerceIn(4f, 2000f)
            val attrs = linkedMapOf(
                "id" to "$id", "label" to (a.text("label") ?: a.need("text").take(40)), "startTime" to "$start", "endTime" to "$end",
                "fillType" to "color", "mediaFillMode" to "fill", "size" to formatFloats(floatArrayOf(sizePx / 3f)),
                "font" to fontSpec(null, a.text("font"), a.whole("weight"), a.flag("italic")),
                "wrapWidth" to "${(a.number("wrap_width") ?: (scene.width * 0.9f)).toInt().coerceAtLeast(10)}",
                "align" to (a.text("align") ?: "center"),
            )
            var layer = Layer(XmlNode("text", attrs))
            layer = layer.withTransform("location", a.number("x") ?: (scene.width / 2f), a.number("y") ?: (scene.height / 2f), 0f)
            layer = layer.withFill("color", a.text("color")?.let(::color) ?: 0xFFFFFFFF.toInt()).withContent(a.need("text"))
            layer = styled(layer, JSONObject(a.toString()).also { it.remove("color") })
            if (!edit { it.add(layer) }) fail("The layer was not added")
            "Added text layer $id"
        }

        def(
            "add_shape", "Adds a built-in shape. Use list_shapes for ids. width/height are full sizes in pixels.",
            shape(
                "shape" to str("Shape id or name from list_shapes, e.g. '.circle' or 'Rectangle'."),
                "x" to num("Centre x."), "y" to num("Centre y."), "width" to num("Full width in pixels."), "height" to num("Full height in pixels."),
                "props" to list(pairField, "Extra shape properties from list_shapes, e.g. cornerRadius."),
                *timeFields, *styleFields,
                required = listOf("shape"),
            ),
        ) { a ->
            val scene = scene
            val wanted = a.need("shape").trim()
            val def = ShapeCatalog.all.firstOrNull { it.id == wanted || it.outline == wanted || it.name.equals(wanted, true) }
                ?: fail("Unknown shape '$wanted'. Use list_shapes.")
            val id = scene.freeLayerId()
            val (start, end) = times(a)
            val attrs = linkedMapOf("id" to "$id", "label" to (a.text("label") ?: def.name), "startTime" to "$start", "endTime" to "$end", "fillType" to def.fillType, "mediaFillMode" to "fill")
            if (def.id.isNotEmpty()) attrs["s"] = def.id
            if (def.outline.isNotEmpty()) attrs["outlineShape"] = def.outline
            var layer = Layer(XmlNode("shape", attrs, def.children))
            layer = layer.withTransform("location", a.number("x") ?: (scene.width / 2f), a.number("y") ?: (scene.height / 2f), 0f)
            if (layer.fillType == "color") layer = layer.withFill("color", a.text("color")?.let(::color) ?: 0xFFFFFFFF.toInt())
            val w = a.number("width")
            val h = a.number("height")
            if (w != null || h != null) {
                val now = layer.prop("size")
                if (now == null) fail("Shape '${def.name}' has no 'size'; set its properties through props instead")
                layer = layer.withProp("size", "vec2", (w ?: now[0] * 2) / 2f, (h ?: now.getOrElse(1) { now[0] } * 2) / 2f)
            }
            a.optJSONArray("props")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val name = item.text("name") ?: continue
                    val value = item.text("value") ?: continue
                    val element = layer.element(PropRef.shape(name)) ?: fail("Shape has no property '$name'")
                    layer = layer.withProp(name, element["type"] ?: "float", if (element["type"] == "bool" || element["type"] == "string") value else formatFloats(numbers(value)))
                }
            }
            val style = JSONObject(a.toString())
            if (layer.fillType == "color") style.remove("color")
            layer = styled(layer, style)
            if (!edit { it.add(layer) }) fail("The layer was not added")
            "Added shape layer $id (${def.name})"
        }

        def(
            "add_svg", "Draws vector art from SVG markup (paths, circles, rects, gradients). Best way to create custom illustrations and icons.",
            shape("svg" to str("Complete <svg>...</svg> markup."), "label" to str("Layer name."), *timeFields, required = listOf("svg")),
        ) { a ->
            val (start, end) = times(a)
            val imported = importSvg(a.need("svg"), a.text("label") ?: "SVG", scene, start, end)
            val layer = imported.layer ?: fail("The SVG contained nothing drawable")
            val before = scene.layers.map { it.id }.toSet()
            if (!edit { it.add(layer) }) fail("The layer was not added")
            val id = scene.layers.firstOrNull { it.id !in before }?.id ?: layer.id
            "Added SVG layer $id"
        }

        def(
            "add_layer_xml", "Adds any layer from raw XML (text, shape, drawing, null, camera, light, embedScene). Full freedom; see get_layer for structure.",
            shape("xml" to str("A single layer element."), "above_id" to num("Insert directly above this layer."), required = listOf("xml")),
        ) { a ->
            val scene = scene
            val id = scene.freeLayerId()
            val node = parseLayer(a.need("xml"), scene)
            var layer = Layer(node).withId(id)
            if (node["startTime"] == null || node["endTime"] == null) {
                val (start, end) = times(a)
                layer = layer.withTimes(start, end)
            }
            val above = a.text("above_id")?.toLongOrNull()
            if (!edit { if (above != null && it.layer(above) != null) it.addAbove(layer, above) else it.add(layer) }) fail("The layer was not added")
            "Added layer $id"
        }

        def(
            "update_layer_xml", "Replaces a layer with new XML (same kind). Use get_layer first, change what you need, send it back.",
            shape("id" to num("Layer id."), "xml" to str("The full replacement layer element."), required = listOf("id", "xml")),
        ) { a ->
            val id = a.layerId()
            val old = layerOf(id)
            val node = parseLayer(a.need("xml"), scene)
            if (node.name != old.kind) fail("Kind must stay '${old.kind}'")
            if (!edit { it.update(id) { Layer(node).withId(id) } }) fail("Nothing changed (layer locked or identical)")
            "Updated layer $id"
        }

        def(
            "modify_layer", "Changes properties of an existing layer. Only send what should change. Static values only; use animate for motion.",
            shape(
                "id" to num("Layer id."), "x" to num("Centre x."), "y" to num("Centre y."),
                "width" to num("Full width (shapes)."), "height" to num("Full height (shapes)."),
                "scale_x" to num("Horizontal scale."), "scale_y" to num("Vertical scale."),
                "text" to str("New text (text layers)."), "size_px" to num("Font size in pixels."), "font" to str("Google Fonts family."),
                "weight" to num("Font weight."), "italic" to bool("Italic."), "align" to str("Alignment.", "left", "center", "right"), "wrap_width" to num("Text box width."),
                "hidden" to bool("Hide or show."), "locked" to bool("Lock or unlock."), "props" to list(pairField, "Shape properties."),
                *timeFields, *styleFields,
                required = listOf("id"),
            ),
        ) { a ->
            val id = a.layerId()
            layerOf(id)
            val change = { first: Layer ->
                var layer = styled(first, a)
                layer = place(layer, a)
                if (a.number("scale_x") != null || a.number("scale_y") != null) {
                    val now = layer.scale
                    layer = layer.withTransform("scale", a.number("scale_x") ?: now[0], a.number("scale_y") ?: now.getOrElse(1) { now[0] })
                }
                val w = a.number("width")
                val h = a.number("height")
                if (w != null || h != null) {
                    val now = layer.prop("size") ?: fail("This layer has no 'size' property")
                    layer = layer.withProp("size", "vec2", (w ?: now[0] * 2) / 2f, (h ?: now.getOrElse(1) { now[0] } * 2) / 2f)
                }
                a.optJSONArray("props")?.let { array ->
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        val name = item.text("name") ?: continue
                        val value = item.text("value") ?: continue
                        val element = layer.element(PropRef.shape(name)) ?: fail("Layer has no property '$name'")
                        layer = layer.withProp(name, element["type"] ?: "float", if (element["type"] == "bool" || element["type"] == "string") value else formatFloats(numbers(value)))
                    }
                }
                if (layer.kind == "text") {
                    a.text("text")?.let { layer = layer.withContent(it) }
                    a.number("size_px")?.let { layer = layer.withTextSize(it.coerceIn(4f, 2000f) / 3f) }
                    if (a.text("font") != null || a.number("weight") != null || a.flag("italic") != null) {
                        layer = layer.withFont(fontSpec(layer.node["font"], a.text("font"), a.whole("weight"), a.flag("italic")))
                    }
                    a.text("align")?.let { layer = Layer(layer.node.with("align", it), layer.t) }
                    a.whole("wrap_width")?.let { layer = Layer(layer.node.with("wrapWidth", "${it.coerceAtLeast(10)}"), layer.t) }
                }
                a.flag("hidden")?.let { layer = layer.withHidden(it) }
                a.flag("locked")?.let { layer = layer.withLock(if (it) "all" else null) }
                if (a.has("start_ms") || a.has("end_ms")) {
                    val (start0, end0) = times(JSONObject().also { o ->
                        o.put("start_ms", a.whole("start_ms") ?: layer.startTime)
                        o.put("end_ms", a.whole("end_ms") ?: layer.endTime)
                    })
                    layer = layer.withTimes(start0, end0)
                }
                layer
            }
            if (!edit { it.update(id) { layer -> change(layer) } }) fail("Nothing changed (layer locked or identical values)")
            "Updated layer $id"
        }

        def(
            "animate", "Sets keyframes on a property. Replaces existing keys of that property. Times are absolute project milliseconds inside the layer's lifetime.",
            shape(
                "id" to num("Layer id."),
                "property" to str("location, scale, rotation, opacity, fillColor, prop:NAME (shape property) or effect:INDEX:PARAM."),
                "keyframes" to list(
                    shape(
                        "time_ms" to num("Absolute time in ms."),
                        "value" to str("location '360,640'; scale '1.2' or '1,1.5'; rotation degrees; opacity 0..1; colour #RRGGBB; numbers for props."),
                        "easing" to str("Easing into this key: linear, ease, ease_in, ease_out, ease_in_out, ease_in_back, ease_out_back, ease_in_out_back or 'cubicBezier x1 y1 x2 y2'."),
                        required = listOf("time_ms", "value"),
                    ),
                    "At least one keyframe.",
                ),
                required = listOf("id", "property", "keyframes"),
            ),
        ) { a ->
            val id = a.layerId()
            val layer = layerOf(id)
            val (ref, label, convert) = resolveProperty(layer, a.need("property"))
            val length = (layer.endTime - layer.startTime).coerceAtLeast(1).toFloat()
            val raw = a.optJSONArray("keyframes") ?: fail("Missing 'keyframes'")
            val keys = ArrayList<Keyframe>()
            for (i in 0 until raw.length()) {
                val item = raw.optJSONObject(i) ?: continue
                val time = item.number("time_ms") ?: fail("Keyframe needs time_ms")
                val t = ((time - layer.startTime) / length).coerceIn(0f, 1f)
                keys.add(Keyframe(t, convert(item.text("value") ?: fail("Keyframe needs value")), easingText(item.text("easing"))))
            }
            if (keys.isEmpty()) fail("No keyframes given")
            val sorted = keys.sortedBy { it.t }.fold(ArrayList<Keyframe>()) { out, next -> if (out.isNotEmpty() && out.last().t == next.t) out[out.size - 1] = next else out.add(next); out }
            val element = layer.element(ref) ?: if (ref.kind == PropRef.Kind.Transform || ref.kind == PropRef.Kind.Child) XmlNode(ref.name) else fail("Property '$label' does not exist on this layer")
            if (!edit { it.update(id) { current -> current.withElement(ref, element.withKeyframes(sorted)) } }) fail("Nothing changed (layer locked)")
            "Animated $label on layer $id with ${sorted.size} keyframes"
        }

        def(
            "clear_animation", "Removes all keyframes of a property and keeps its first value.",
            shape("id" to num("Layer id."), "property" to str("Same names as animate."), required = listOf("id", "property")),
        ) { a ->
            val id = a.layerId()
            val layer = layerOf(id)
            val (ref, label, _) = resolveProperty(layer, a.need("property"))
            val element = layer.element(ref) ?: fail("Property '$label' does not exist")
            val first = element.keyframes.firstOrNull()?.v ?: fail("Property '$label' is not animated")
            val cleared = element.copy(children = element.children.filterNot { it.name == "kf" }).with("value", first)
            if (!edit { it.update(id) { current -> current.withElement(ref, cleared) } }) fail("Nothing changed")
            "Cleared animation of $label"
        }

        def(
            "add_effect", "Adds an effect to a layer, optionally with parameter values. Use list_effects and describe_effect first.",
            shape(
                "id" to num("Layer id."), "effect_id" to str("Effect id."),
                "values" to list(pairField, "Parameter values by parameter id."),
                required = listOf("id", "effect_id"),
            ),
        ) { a ->
            val id = a.layerId()
            val layer = layerOf(id)
            if (!layer.canAnimate) fail("This layer cannot take effects")
            val definition = state.engine.effects.value.find(a.need("effect_id")) ?: fail("Unknown effect. Use list_effects.")
            val node = setEffectValues(definition.instance(), a.objects("values"))
            if (!edit { it.update(id) { current -> current.addEffect(node) } }) fail("Nothing changed (layer locked)")
            "Added effect ${definition.id} as index ${layer.effects.size} on layer $id"
        }

        def(
            "set_effect", "Changes parameter values of an existing effect.",
            shape(
                "id" to num("Layer id."), "index" to num("Effect index on the layer (see get_project)."),
                "values" to list(pairField, "Parameter values."),
                required = listOf("id", "index", "values"),
            ),
        ) { a ->
            val id = a.layerId()
            val index = a.whole("index") ?: fail("Missing 'index'")
            val layer = layerOf(id)
            if (index !in layer.effects.indices) fail("Layer has ${layer.effects.size} effects")
            val values = a.objects("values")
            if (!edit { it.update(id) { current -> current.withEffect(index) { node -> setEffectValues(node, values) } } }) fail("Nothing changed")
            "Updated effect $index on layer $id"
        }

        def(
            "remove_effect", "Removes an effect from a layer.",
            shape("id" to num("Layer id."), "index" to num("Effect index."), required = listOf("id", "index")),
        ) { a ->
            val id = a.layerId()
            val index = a.whole("index") ?: fail("Missing 'index'")
            if (index !in layerOf(id).effects.indices) fail("No such effect")
            if (!edit { it.update(id) { current -> current.removeEffect(index) } }) fail("Nothing changed")
            "Removed effect $index"
        }

        def(
            "delete_layers", "Deletes layers.",
            shape("ids" to list(num("Layer id."), "Layer ids."), required = listOf("ids")),
        ) { a ->
            val ids = a.ids("ids").filter { scene.layer(it) != null }
            if (ids.isEmpty()) fail("None of those layers exist")
            if (!edit { scene -> ids.fold(scene.unparentChildrenOf(ids.toSet(), state.sampleMs)) { acc, id -> acc.remove(id) } }) fail("Nothing deleted (layers locked)")
            "Deleted ${ids.size} layers"
        }

        def(
            "duplicate_layer", "Duplicates a layer one or more times, each copy offset by dx,dy from the previous one.",
            shape(
                "id" to num("Layer id."), "count" to num("Number of copies 1..50, default 1."),
                "dx" to num("Offset x per copy."), "dy" to num("Offset y per copy."), required = listOf("id"),
            ),
        ) { a ->
            val id = a.layerId()
            val count = (a.whole("count") ?: 1).coerceIn(1, 50)
            val dx = a.number("dx") ?: 0f
            val dy = a.number("dy") ?: 0f
            val made = ArrayList<Long>()
            var source = layerOf(id)
            for (n in 1..count) {
                val current = scene
                val copy = copyLayers(listOf(current.pinnedPath(source)), preserveOutsideParents = true, newId = current::freeLayerId).single()
                val at = source.location
                val moved = copy.withTransform("location", at[0] + dx, at[1] + dy, at[2])
                if (!edit { it.addAbove(moved, source.id) }) fail("Nothing duplicated (layer locked)")
                made.add(moved.id)
                source = scene.layer(moved.id) ?: break
            }
            "Created layers ${made.joinToString(", ")}"
        }

        def(
            "reorder_layer", "Changes stacking order. Later layers are drawn on top.",
            shape(
                "id" to num("Layer id."),
                "position" to str("top, bottom, above:ID or below:ID."), required = listOf("id", "position"),
            ),
        ) { a ->
            val id = a.layerId()
            layerOf(id)
            val others = scene.layers.filter { it.id != id }
            val position = a.need("position").trim()
            val index = when {
                position == "top" -> others.size
                position == "bottom" -> 0
                position.startsWith("above:") || position.startsWith("below:") -> {
                    val target = position.substringAfter(':').trim().toLongOrNull() ?: fail("Bad layer id in position")
                    val at = others.indexOfFirst { it.id == target }
                    if (at < 0) fail("Target layer not found")
                    if (position.startsWith("above:")) at + 1 else at
                }
                else -> fail("position must be top, bottom, above:ID or below:ID")
            }
            if (!edit { it.reorder(id, index) }) fail("Nothing changed")
            "Moved layer $id"
        }

        def(
            "group_layers", "Groups layers into a new group layer.",
            shape("ids" to list(num("Layer id."), "Layers to group."), required = listOf("ids")),
        ) { a ->
            val ids = a.ids("ids").filter { scene.layer(it) != null }.toSet()
            if (ids.isEmpty()) fail("None of those layers exist")
            state.endGesture()
            state.groupLayers(ids)
            changed = true
            "Grouped into layer ${state.selectedId}"
        }

        def(
            "set_parent", "Parents a layer to another layer (it inherits movement). Leave parent_id empty to unparent.",
            shape("id" to num("Child layer id."), "parent_id" to num("Parent layer id."), required = listOf("id")),
        ) { a ->
            val id = a.layerId()
            layerOf(id)
            val parent = a.text("parent_id")?.toLongOrNull()?.takeIf { it != 0L }
            if (parent != null && scene.layer(parent) == null) fail("Parent layer not found")
            if (!edit { it.parented(listOf(id), parent, state.sampleMs).first }) fail("Nothing changed (cycle or locked)")
            "Parent set"
        }

        def(
            "add_special", "Adds a camera, light, null object or empty group.",
            shape("kind" to str("Kind.", "camera", "light", "null", "group"), required = listOf("kind")),
        ) { a ->
            state.endGesture()
            when (a.need("kind")) {
                "camera" -> state.addCamera()
                "light" -> state.addLight()
                "null" -> state.addNull()
                "group" -> state.addEmptyGroup()
                else -> fail("kind must be camera, light, null or group")
            }
            changed = true
            "Added layer ${state.selectedId}"
        }

        def(
            "add_media", "Places an image, video or audio that is already in the project (see list_media).",
            shape("uri" to str("Media uri from list_media."), required = listOf("uri")),
        ) { a ->
            val media = scene.media(a.need("uri")) ?: fail("That media is not in the project")
            val type = media.node["type"].orEmpty()
            state.endGesture()
            when {
                type.startsWith("image") -> state.addImage(media)
                type.startsWith("video") -> state.addVideo(media)
                type.startsWith("audio") -> state.addAudio(media)
                else -> fail("Unsupported media type '$type'")
            }
            changed = true
            "Added media layer ${state.selectedId}"
        }

        def(
            "seek", "Moves the playhead.",
            shape("time_ms" to num("Time in milliseconds."), required = listOf("time_ms")),
        ) { a ->
            val frame = scene.frameAt(a.whole("time_ms") ?: fail("Missing 'time_ms'")).coerceIn(0, maxOf(0, scene.lastFrame))
            state.frame = frame
            "Playhead at frame $frame"
        }

        def(
            "undo", "Undoes the last editing steps.",
            shape("steps" to num("Number of steps, default 1.")),
        ) { a ->
            state.endGesture()
            repeat((a.whole("steps") ?: 1).coerceIn(1, 20)) { state.undo() }
            "Undone"
        }
    }

    private fun JSONObject.need(key: String): String = text(key)?.takeIf { it.isNotBlank() } ?: fail("Missing '$key'")
}
