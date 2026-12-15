package com.stroexd.hsdecktracker.ui.stats

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.stroexd.hsdecktracker.core.fusion.*
import kotlinx.coroutines.*

/** Read-only foreground view. The loader owns stream closure; no importer/export/reader calls. */
@Composable
fun DecisionWindowReportDialog(loadArtifact: (check: () -> Unit) -> DecisionWindowOpenResult, onDismiss: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf<DecisionWindowSession?>(null) }
    var message by remember { mutableStateOf("Reading saved fusion…") }
    var loading by remember { mutableStateOf(true) }
    var paging by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    var turn by remember { mutableStateOf("") }
    var historical by remember { mutableStateOf(false) }
    var offset by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf(DecisionWindowPage(emptyList(), 0, 0)) }
    var selected by remember { mutableStateOf<String?>(null) }
    var controller by remember { mutableStateOf<Int?>(null) }
    var result by remember { mutableStateOf<DecisionWindowResult?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var pageRequest by remember { mutableIntStateOf(0) }
    fun clearReport() { generation++; task?.cancel(); task = null; running = false; result = null }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) { task?.cancel(); onDismiss() } }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); task?.cancel() }
    }
    LaunchedEffect(Unit) {
        try {
            val job = currentCoroutineContext()
            val opened = withContext(Dispatchers.IO) { loadArtifact { job.ensureActive() } }
            ensureActive(); session = opened.session; message = opened.reason
        } catch (error: CancellationException) { throw error
        } catch (_: Exception) { message = "Saved fusion could not be opened. Nothing was changed." }
        finally { loading = false }
    }
    LaunchedEffect(session, turn, historical, offset) {
        val current = session ?: return@LaunchedEffect
        val request = ++pageRequest
        paging = true
        try {
            val job = currentCoroutineContext()
            val next = withContext(Dispatchers.Default) { current.page(turn.toIntOrNull(), historical, offset, check = { job.ensureActive() }) }
            ensureActive(); page = next
        } finally { if (pageRequest == request) paging = false }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Decision-window report") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Read-only saved evidence. Raw logs NOT_RECHECKED. Source identity does not establish what a player knew.")
                Text("Closing or backgrounding cancels this view. Slow file-provider reads may take time to return.", style = MaterialTheme.typography.bodySmall)
                Text(message)
                if (loading || paging || running) LinearProgressIndicator(Modifier.fillMaxWidth())
                session?.let { current ->
                    Text("Saved artifact SHA-256: ${current.artifactSha256}", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = turn, onValueChange = {
                        val next = it.filter(Char::isDigit).take(5)
                        if (next != turn) {
                            clearReport(); selected = null; page = DecisionWindowPage(emptyList(), 0, 0); paging = true; offset = 0; turn = next
                        }
                    }, label = { Text("Global turn (optional)") }, singleLine = true, enabled = !running)
                    Row(Modifier.fillMaxWidth().selectable(historical, enabled = !running, role = Role.Checkbox, onClick = {
                        clearReport(); selected = null; page = DecisionWindowPage(emptyList(), 0, 0); paging = true; offset = 0; historical = !historical
                    })) {
                        Checkbox(historical, onCheckedChange = null, enabled = !running)
                        Text("Include historical actions (before a reset)")
                    }
                    Text("Choose your controller explicitly; no player identity is inferred.")
                    Row {
                        for (number in 1..2) Row(Modifier.weight(1f).selectable(controller == number, enabled = !running, role = Role.RadioButton,
                            onClick = { clearReport(); controller = number })) {
                            RadioButton(controller == number, onClick = null, enabled = !running)
                            Text("Controller $number")
                        }
                    }
                    Text("Actions ${if (page.total == 0) 0 else page.offset + 1}–${minOf(page.offset + page.actions.size, page.total)} of ${page.total}. Index only; the chosen window is checked on generation.")
                    if (!paging && page.actions.isEmpty()) Text("No matching actions. Historical evidence is excluded unless selected above.")
                    for (action in page.actions) {
                        // Fixed vocabulary avoids rendering untrusted names/control text in the selector.
                        val kind = when (action.kind) { "PLAY" -> "Play"; "ATTACK" -> "Attack"; "TRIGGER" -> "Trigger"; "GAME_RESET" -> "Reset"; else -> "Recorded event" }
                        val label = "Global turn ${action.globalTurn ?: "unknown"} · $kind · line ${action.sourceLine}" + if (action.historical) " · HISTORICAL" else ""
                        Row(Modifier.fillMaxWidth().selectable(selected == action.id, enabled = !paging && !running,
                            role = Role.RadioButton, onClick = { clearReport(); selected = action.id })) {
                            RadioButton(selected == action.id, onClick = null, enabled = !paging && !running)
                            Text(label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = offset > 0 && !paging && !running, onClick = { clearReport(); selected = null; offset = maxOf(0, offset - 25) }) { Text("Previous") }
                        OutlinedButton(enabled = offset + 25 < page.total && !paging && !running, onClick = { clearReport(); selected = null; offset += 25 }) { Text("Next") }
                    }
                    Button(enabled = selected != null && controller != null && !paging && !running, onClick = {
                        val action = selected ?: return@Button; val player = controller ?: return@Button
                        clearReport(); running = true; message = "Generating from the saved artifact…"
                        val request = generation
                        task = scope.launch {
                            try {
                                val job = currentCoroutineContext()
                                val generated = withContext(Dispatchers.Default) { current.project(action, player, historical) { job.ensureActive() } }
                                ensureActive(); result = generated; message = "${generated.status}: ${generated.reason}"
                            } catch (error: CancellationException) { throw error
                            } catch (_: Exception) { message = "Report could not be generated. Saved evidence is unchanged."
                            } finally { if (generation == request) running = false }
                        }
                    }) { Text("Generate read-only report") }
                    if (running) OutlinedButton(onClick = { clearReport(); message = "Generation cancelled. Nothing was changed." }) { Text("Cancel generation") }
                }
                result?.let { report ->
                    Text("${report.status} · Raw logs NOT_RECHECKED", style = MaterialTheme.typography.titleSmall)
                    if (report.report?.chronologyState == ChronologyState.HISTORICAL) Text("HISTORICAL window — before a reset")
                    report.report?.limitations?.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    report.text?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } })
}
