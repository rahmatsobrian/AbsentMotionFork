package app.absentmotion.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.absentmotion.R
import app.absentmotion.ai.assistant.AssistantProvider
import app.absentmotion.ai.assistant.AssistantSession
import app.absentmotion.ai.assistant.AssistantStore
import app.absentmotion.ai.assistant.ChatLine
import app.absentmotion.editor.EditorState
import app.absentmotion.platform.BackHandler
import app.absentmotion.platform.LocalContext
import app.absentmotion.ui.home.DialogPill
import app.absentmotion.ui.theme.Am

@Composable
internal fun AssistantHost(state: EditorState) {
    val context = LocalContext.current
    val session = remember(state) { AssistantSession(state, AssistantStore(context), context.cacheDir) }
    var open by remember { mutableStateOf(false) }
    DisposableEffect(session) { onDispose { session.stop() } }
    BackHandler(open) { open = false }
    Box(Modifier.fillMaxSize()) {
        if (!open) {
            Box(
                Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 52.dp, end = 8.dp)
                    .size(40.dp).clip(CircleShape).background(if (session.busy) Am.AccentDeep else Am.Accent).clickable { open = true },
                contentAlignment = Alignment.Center,
            ) { Text(if (session.busy) "…" else "AI", color = Am.OnAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
        }
        if (open) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val side = maxWidth >= 720.dp
                val frame = if (side) Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(400.dp).windowInsetsPadding(WindowInsets.safeDrawing)
                else Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing).height(maxHeight * 0.6f)
                Column(frame.pointerInput(Unit) {}.clip(RoundedCornerShape(topStart = 18.dp, topEnd = if (side) 0.dp else 18.dp)).background(Am.Panel)) {
                    AssistantPanel(session) { open = false }
                }
            }
        }
    }
}

@Composable
private fun AssistantPanel(session: AssistantSession, onClose: () -> Unit) {
    var setup by remember { mutableStateOf(!session.config.ready) }
    var picking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.assistant_title), color = Am.OnDark, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        HeaderAction(stringResource(R.string.assistant_clear), enabled = session.lines.isNotEmpty()) { session.clear() }
        HeaderAction(stringResource(R.string.assistant_settings), highlighted = setup) { setup = !setup; picking = false }
        HeaderAction("✕") { onClose() }
    }
    when {
        picking -> ModelPicker(session) { picking = false }
        setup -> Settings(session, onPick = { picking = true }) { setup = false }
        else -> Chat(session)
    }
}

@Composable
private fun HeaderAction(text: String, enabled: Boolean = true, highlighted: Boolean = false, onClick: () -> Unit) {
    Text(
        text, color = if (!enabled) Am.Inactive else if (highlighted) Am.Accent else Am.OnDarkDim, fontSize = 14.sp,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled) { onClick() }.padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun Field(
    value: String, hint: String, modifier: Modifier = Modifier, secret: Boolean = false, singleLine: Boolean = true,
    maxLines: Int = 1, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit,
) {
    BasicTextField(
        value, onChange, modifier.clip(RoundedCornerShape(10.dp)).background(Am.Field).padding(horizontal = 12.dp, vertical = 10.dp),
        textStyle = TextStyle(color = Am.OnDark, fontSize = 15.sp),
        cursorBrush = SolidColor(Am.Accent), singleLine = singleLine, maxLines = maxLines,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        decorationBox = { inner ->
            Box { if (value.isEmpty()) Text(hint, color = Am.OnDarkDim, fontSize = 15.sp); inner() }
        },
    )
}

@Composable
private fun Chip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Text(
        text, color = if (selected) Am.OnAccent else Am.OnDark, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        modifier = modifier.clip(RoundedCornerShape(16.dp)).background(if (selected) Am.Accent else Am.Field).clickable { onClick() }.padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun Label(text: String) {
    Text(text, color = Am.OnDarkDim, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
}

@Composable
private fun Settings(session: AssistantSession, onPick: () -> Unit, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val config = session.config
    var reveal by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
        Label(stringResource(R.string.assistant_provider))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip(stringResource(R.string.assistant_provider_openai), config.provider == AssistantProvider.OpenAi) { session.switchProvider(AssistantProvider.OpenAi) }
            Chip(stringResource(R.string.assistant_provider_anthropic), config.provider == AssistantProvider.Anthropic) { session.switchProvider(AssistantProvider.Anthropic) }
            Chip(stringResource(R.string.assistant_provider_gemini), config.provider == AssistantProvider.Gemini) { session.switchProvider(AssistantProvider.Gemini) }
        }
        Label(stringResource(R.string.assistant_endpoint))
        Field(config.endpoint, config.provider.defaultEndpoint, Modifier.fillMaxWidth(), keyboard = KeyboardType.Uri) { session.update(config.copy(endpoint = it)) }
        Label(stringResource(if (config.provider.needsKey) R.string.assistant_api_key else R.string.assistant_api_key_optional))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Field(config.apiKey, "sk-…", Modifier.weight(1f), secret = !reveal, keyboard = KeyboardType.Password) { session.update(config.copy(apiKey = it)) }
            HeaderAction(stringResource(if (reveal) R.string.assistant_hide else R.string.assistant_show)) { reveal = !reveal }
        }
        Label(stringResource(R.string.assistant_model))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                config.model.ifBlank { stringResource(R.string.assistant_model_none) },
                color = if (config.model.isBlank()) Am.OnDarkDim else Am.OnDark, fontSize = 15.sp, maxLines = 1,
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(Am.Field).padding(horizontal = 12.dp, vertical = 10.dp),
            )
            Spacer(Modifier.width(8.dp))
            DialogPill(stringResource(R.string.assistant_choose_model), primary = true, editor = true, enabled = config.hasAddress && !config.keyMissing) {
                onPick()
            }
        }
        if (session.fetchError != null) {
            Label(stringResource(R.string.assistant_model_manual))
            Field(config.model, "model-name", Modifier.fillMaxWidth()) { session.update(config.copy(model = it)) }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.assistant_vision), color = Am.OnDark, fontSize = 15.sp)
                Text(stringResource(R.string.assistant_vision_hint), color = Am.OnDarkDim, fontSize = 12.sp)
            }
            Switch(config.vision, { session.update(config.copy(vision = it)) })
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogPill(
                stringResource(if (session.testing) R.string.assistant_testing else R.string.assistant_test),
                primary = false, editor = true, enabled = !session.testing && config.hasAddress,
            ) { session.test(scope) }
            DialogPill(stringResource(R.string.assistant_done), primary = true, editor = true, enabled = config.ready) { onDone() }
        }
        session.testResult?.let {
            Text(it, color = if (session.testOk) Am.Accent else Am.Warning, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
        }
        Text(stringResource(R.string.assistant_privacy), color = Am.OnDarkDim, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp, bottom = 20.dp))
    }
}

@Composable
private fun ModelPicker(session: AssistantSession, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { if (session.models.isEmpty()) session.fetchModels(scope) }
    val shown = session.models.filter { query.isBlank() || it.contains(query.trim(), ignoreCase = true) || session.modelLabels[it].orEmpty().contains(query.trim(), ignoreCase = true) }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Field(query, stringResource(R.string.assistant_search_models), Modifier.weight(1f)) { query = it }
            HeaderAction(stringResource(R.string.assistant_back)) { onBack() }
        }
        when {
            session.fetching -> Text(stringResource(R.string.assistant_loading_models), color = Am.OnDarkDim, fontSize = 14.sp, modifier = Modifier.padding(top = 14.dp))
            session.fetchError != null -> {
                Text(session.fetchError.orEmpty(), color = Am.Warning, fontSize = 13.sp, modifier = Modifier.padding(top = 14.dp))
                DialogPill(stringResource(R.string.assistant_retry), Modifier.padding(top = 10.dp), primary = false, editor = true) { session.fetchModels(scope) }
            }
            else -> LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
                items(shown.size) { index ->
                    val id = shown[index]
                    val label = session.modelLabels[id].orEmpty()
                    val chosen = id == session.config.model
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (chosen) Am.Chosen else Color.Transparent)
                            .clickable { session.update(session.config.copy(model = id)); onBack() }.padding(horizontal = 10.dp, vertical = 9.dp),
                    ) {
                        Text(id, color = Am.OnDark, fontSize = 14.sp, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal)
                        if (label.isNotEmpty() && label != id) Text(label, color = Am.OnDarkDim, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun Chat(session: AssistantSession) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    LaunchedEffect(session.lines.size, session.busy) {
        if (session.lines.isNotEmpty()) listState.animateScrollToItem(session.lines.lastIndex)
    }
    val examples = listOf(stringResource(R.string.assistant_example_1), stringResource(R.string.assistant_example_2), stringResource(R.string.assistant_example_3))
    Column(Modifier.fillMaxSize()) {
        if (session.lines.isEmpty()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
                Text(stringResource(R.string.assistant_empty_title), color = Am.OnDarkDim, fontSize = 14.sp, modifier = Modifier.padding(bottom = 10.dp))
                examples.forEach { example ->
                    Text(
                        example, color = Am.OnDark, fontSize = 14.sp,
                        modifier = Modifier.padding(bottom = 8.dp).clip(RoundedCornerShape(12.dp)).background(Am.Field).clickable { input = example }.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp), listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(session.lines.size) { index -> Line(session.lines[index]) }
                if (session.busy) item { Text(stringResource(R.string.assistant_thinking), color = Am.OnDarkDim, fontSize = 13.sp) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(input, stringResource(R.string.assistant_input_hint), Modifier.weight(1f), singleLine = false, maxLines = 4) { input = it }
            if (session.busy) DialogPill(stringResource(R.string.assistant_stop), primary = false, editor = true) { session.stop() }
            else DialogPill(stringResource(R.string.assistant_send), primary = true, editor = true, enabled = input.isNotBlank()) {
                session.send(input, scope)
                input = ""
            }
        }
    }
}

@Composable
private fun Line(line: ChatLine) {
    when (line) {
        is ChatLine.User -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Text(line.text, color = Am.OnAccent, fontSize = 14.sp, modifier = Modifier.padding(start = 40.dp).clip(RoundedCornerShape(14.dp)).background(Am.Accent).padding(horizontal = 12.dp, vertical = 8.dp))
        }
        is ChatLine.Assistant -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
            Text(line.text, color = Am.OnDark, fontSize = 14.sp, modifier = Modifier.padding(end = 40.dp).clip(RoundedCornerShape(14.dp)).background(Am.Field).padding(horizontal = 12.dp, vertical = 8.dp))
        }
        is ChatLine.Notice -> Text(line.text, color = if (line.error) Am.Warning else Am.OnDarkDim, fontSize = 13.sp)
        is ChatLine.Tool -> {
            var expanded by remember { mutableStateOf(false) }
            val tint = when (line.phase) { 2 -> Am.Warning; 1 -> Am.OnDark; else -> Am.OnDarkDim }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 2.dp)) {
                Text("${if (line.phase == 1) "✓" else if (line.phase == 2) "✗" else "…"} ${line.name}  ${line.detail}", color = tint, fontSize = 12.sp, maxLines = 1)
                if (expanded && line.result.isNotEmpty()) Text(line.result, color = Am.OnDarkDim, fontSize = 11.sp, modifier = Modifier.padding(start = 14.dp, top = 2.dp))
            }
        }
    }
}
