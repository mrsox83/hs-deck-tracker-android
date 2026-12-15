package com.stroexd.hsdecktracker.ui.tracker

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.stroexd.hsdecktracker.AppContainer
import com.stroexd.hsdecktracker.core.fusion.ActiveCapturePreparation
import com.stroexd.hsdecktracker.core.stats.MatchRecord
import com.stroexd.hsdecktracker.core.stats.MatchResult
import com.stroexd.hsdecktracker.overlay.OverlayLauncher
import com.stroexd.hsdecktracker.ui.stats.PostMatchLogsDialog
import kotlinx.coroutines.*

/** Foreground owner only: unknown capture is durable before any result, log read or history write. */
@Composable
fun ActiveCaptureFinishDialog(container: AppContainer, draftId: String, onDismiss: () -> Unit) {
    var record by remember(draftId) { mutableStateOf<MatchRecord?>(null) }
    var preparation by remember(draftId) { mutableStateOf<ActiveCapturePreparation?>(null) }
    var busy by remember(draftId) { mutableStateOf(false) }
    var message by remember(draftId) { mutableStateOf("Preserving capture and stopping recognition. Keep this screen open.") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var operationJob by remember { mutableStateOf<Job?>(null) }
    val owner = LocalLifecycleOwner.current
    var choosingExport by remember { mutableStateOf(false) }

    record?.let { saved ->
        PostMatchLogsDialog(container, saved, prepareOnOpen = true,
            initialMessage = "Capture preserved. Preparing coach export; start Shizuku or authorize the restricted reader if requested.",
            onDismiss = onDismiss)
        return
    }

    preparation?.capture?.let { capture ->
        PostMatchLogsDialog(container, capture, onDismiss)
        return
    }

    fun runOperation(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        operationJob = scope.launch {
            try { work() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                message = "Not completed: ${failure.message ?: "Unable to finish"}. Capture retained. Retry, save troubleshooting, or close and reopen Finish & export."
            } finally { busy = false }
        }
    }
    fun prepare() = runOperation {
        val result = container.prepareActiveCoachFinish(draftId)
        OverlayLauncher.stop(context)
        preparation = result
        record = result.savedMatch
        message = if (record == null)
            "Capture preserved. Outcome and completion remain Unknown; continuing evidence preparation without W/L admission."
        else "Capture preserved; opening coach export."
    }
    val saveCapture = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        choosingExport = false
        if (uri == null) message = "Save cancelled. Preserved capture remains on this device."
        else runOperation {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                val source = container.activeCoachCaptureForTroubleshooting(draftId)
                val output = context.contentResolver.openOutputStream(uri, "w") ?: error("Destination could not be opened")
                output.use { destination -> source.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        job.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        destination.write(buffer, 0, count)
                    }
                    destination.flush()
                } }
            }
            message = "Preserved capture written to selected provider. Original retained; cloud arrival is not verified."
        }
    }
    fun dismiss() { operationJob?.cancel(); onDismiss() }
    DisposableEffect(owner, draftId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !choosingExport) dismiss()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); operationJob?.cancel() }
    }
    LaunchedEffect(draftId) { prepare() }
    AlertDialog(onDismissRequest = ::dismiss, title = { Text("Finish & export") },
        text = {
            Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { prepare() }) { Text("Retry preserved finish") }
                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                    choosingExport = true
                    try { saveCapture.launch("preserved-capture-$draftId.json") }
                    catch (failure: Exception) { choosingExport = false; message = "Save picker unavailable. Original retained; retry after reopening." }
                }) { Text("Save preserved capture (JSON)") }
            }
        }, confirmButton = { TextButton(onClick = ::dismiss) { Text(if (preparation != null) "Leave result unknown" else "Close") } })
}
