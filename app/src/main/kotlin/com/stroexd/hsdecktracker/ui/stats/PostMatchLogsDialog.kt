package com.stroexd.hsdecktracker.ui.stats

import androidx.compose.foundation.layout.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stroexd.hsdecktracker.AppContainer
import com.stroexd.hsdecktracker.core.fusion.PostMatchPresentation
import com.stroexd.hsdecktracker.core.fusion.FusionImportState
import com.stroexd.hsdecktracker.core.fusion.PostMatchDiscoveryResult
import com.stroexd.hsdecktracker.core.fusion.PairingStatus
import com.stroexd.hsdecktracker.core.stats.MatchRecord
import com.stroexd.hsdecktracker.core.fusion.TrackerEvidenceInput
import com.stroexd.hsdecktracker.core.fusion.EvidenceAdapters
import com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish
import com.stroexd.hsdecktracker.logs.PostMatchLogClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.stroexd.hsdecktracker.overlay.OverlayLauncher
import com.stroexd.hsdecktracker.ui.toast
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Foreground-only log collection. Closing/backgrounding cancels collection and unbinds. */
@Composable
fun PostMatchLogsDialog(container: AppContainer, match: MatchRecord, onDismiss: () -> Unit) =
    PostMatchLogsDialog(container, match, prepareOnOpen = false, onDismiss = onDismiss)

@Composable
fun PostMatchLogsDialog(container: AppContainer, match: MatchRecord, prepareOnOpen: Boolean,
    initialMessage: String? = null, onDismiss: () -> Unit) =
    PostMatchEvidenceDialog(container, EvidenceAdapters.tracker(match), prepareOnOpen, initialMessage, onDismiss)

@Composable
fun PostMatchLogsDialog(container: AppContainer, capture: PreservedCaptureFinish, onDismiss: () -> Unit) =
    PostMatchEvidenceDialog(container, EvidenceAdapters.captured(capture), true,
        "Capture saved on this device.", onDismiss)

@Composable
private fun PostMatchEvidenceDialog(container: AppContainer, match: TrackerEvidenceInput, prepareOnOpen: Boolean,
    initialMessage: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val client = remember { PostMatchLogClient(context) }
    val scope = rememberCoroutineScope()
    var operationJob by remember { mutableStateOf<Job?>(null) }
    val availability by client.availability.collectAsStateWithLifecycle()
    val readerError by client.lastError.collectAsStateWithLifecycle()
    val collections by container.postMatchCollections.entries.collectAsStateWithLifecycle()
    val imports by container.fusionImports.entries.collectAsStateWithLifecycle()
    val fusedEntry = imports.firstOrNull { it.matchId == match.id && it.state == FusionImportState.FUSED_LOCAL }
    val fusionConsistency = fusedEntry?.let { entry -> match.savedRecord?.let { PostMatchPresentation.fusionConsistency(it, entry) }
        ?: PostMatchPresentation.FusionConsistencyNotice(PostMatchPresentation.FusionConsistency.UNKNOWN_LEGACY,
            "Captured evidence: outcome Unknown", "Completion and outcome are unknown. This evidence is excluded from W/L statistics; raw terminal claims remain separate.") }
    var sessions by remember { mutableStateOf(emptyList<String>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var discovery by remember { mutableStateOf<PostMatchDiscoveryResult?>(null) }
    var broadSearch by remember { mutableStateOf<PostMatchDiscoveryResult?>(null) }
    var showAdvanced by remember { mutableStateOf(!prepareOnOpen) }
    var busy by remember { mutableStateOf(false) }
    var confirmedFinished by remember { mutableStateOf(false) }
    var message by remember {
        val saved = container.fusionImports.entries.value.firstOrNull { it.matchId == match.id }
        mutableStateOf(initialMessage ?: if (saved != null)
            PostMatchPresentation.resultText(saved.state, saved.lastError ?: saved.pairing?.reason,
                saved.state == FusionImportState.FUSED_LOCAL, saved.coverageWarnings)
        else "Ready to match this game.")
    }
    var pendingExport by remember { mutableStateOf<File?>(null) }
    var pendingZip by remember { mutableStateOf<ByteArray?>(null) }
    var showStatusDetails by remember { mutableStateOf(false) }
    var choosingExport by remember { mutableStateOf(false) }
    var coachStatus by remember { mutableStateOf<String?>(null) }
    var stoppedCapture by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(showAdvanced) {
        if (showAdvanced && stoppedCapture == null) {
            stoppedCapture = withContext(Dispatchers.IO) { container.latestStoppedCapture() }
        }
    }
    val saveEvidence = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        choosingExport = false
        val source = pendingExport
        val zipBytes = pendingZip
        pendingExport = null
        pendingZip = null
        if (uri == null) {
            busy = false
            message = "Export cancelled. Private evidence remains saved locally; nothing was exported."
            context.toast("Export cancelled")
        } else if (source != null) {
            operationJob = scope.launch {
                try {
                    val copied = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        val output = context.contentResolver.openOutputStream(uri, "w")
                            ?: error("Selected destination could not be opened")
                        output.use { destination ->
                            (zipBytes?.inputStream() ?: source.inputStream()).use { input ->
                                val buffer = ByteArray(64 * 1024)
                                var count = 0L
                                while (true) {
                                    job.ensureActive()
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    destination.write(buffer, 0, read)
                                    count += read
                                }
                                destination.flush()
                                count
                            }
                        }
                    }
                    val notice = coachStatus
                    message = savedEvidenceMessage(notice, copied)
                    showStatusDetails = notice != null
                    context.toast(message.substringBefore('\n'))
                } catch (error: CancellationException) { throw error
                } catch (error: Exception) {
                    message = "Export not completed: ${error.message}. Destination may be partial; private originals retained."
                    context.toast("Fusion evidence export failed; see dialog")
                } finally { busy = false }
            }
        } else { busy = false; message = "Export not completed: source unavailable. Private originals retained." }
    }
    fun exportEvidence(suggestedName: String? = null, zippedFusion: Boolean = false, prepare: suspend () -> File) {
        if (busy) return
        busy = true
        showStatusDetails = false
        message = "Preparing your file…"
        coachStatus = null
        operationJob = scope.launch {
            try {
                pendingExport = prepare()
                if (zippedFusion) pendingZip = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    pendingExport!!.inputStream().use {
                        com.stroexd.hsdecktracker.core.fusion.FusionTransportIO.packJson(it) { job.ensureActive() }
                    }
                }
                currentCoroutineContext().ensureActive()
                choosingExport = true
                saveEvidence.launch(suggestedName ?: "fusion-test-${match.id}-${pendingExport!!.name}")
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) {
                choosingExport = false
                pendingExport = null
                pendingZip = null
                busy = false
                message = "Export not started: ${error.message}. Private originals retained."
            }
        }
    }
    fun dismiss() { operationJob?.cancel(); client.close(); onDismiss() }
    DisposableEffect(client, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { client.close(); if (!choosingExport) dismiss() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); operationJob?.cancel(); client.close() }
    }
    fun runOperation(operation: suspend () -> String) {
        if (busy) return
        busy = true
        message = "Working… Keep this screen open."
        operationJob = scope.launch {
            try { message = operation() }
            catch (timeout: kotlinx.coroutines.TimeoutCancellationException) { message = "The reader timed out. Close and reopen to retry." }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { message = "Not completed: ${error.message ?: error.javaClass.simpleName}. Retained raw logs, if any, remain local." }
            finally { busy = false }
        }
    }
    var request by remember(match.id) { mutableStateOf(if (prepareOnOpen) CoachRequest.START else CoachRequest.NONE) }
    fun saveCoach(zip: Boolean) {
        val extension = if (zip) "zip" else "json"
        exportEvidence("coach-${match.id}.$extension") {
            val (file, status) = container.prepareCoachExport(match, zipped = zip)
            coachStatus = status
            message = status
            file
        }
    }
    fun finishAndPrepare() = runOperation {
        val active = container.tracker.state.value
        require(active?.draftActive != true || active.draftId == match.id) {
            "Another unfinished capture is active. Preserve/stop it below, then choose the correct saved game. Nothing was cleared."
        }
        message = "Preserving the capture…"
        discovery = null
        stoppedCapture = container.stopTrackingPreservingCapture()
        OverlayLauncher.stop(context)
        confirmedFinished = true
        message = "Connecting to Shizuku…"
        client.connect()
        sessions = client.listSessions()
        selected = emptySet()
        broadSearch = null
        val prepared = com.stroexd.hsdecktracker.core.fusion.PostMatchFinishWorkflow.run(match.id,
            search = { previous ->
                message = if (previous == null) "Checking the closest log session…" else "Checking up to three more sessions…"
                container.discoverPostMatchLogs(match, sessions, client::snapshotWithinBudget, previous).also { discovery = it }
            },
            confirm = { result ->
                message = "Verifying and fusing the game…"
                container.confirmDiscoveredMatch(match, result)
            })
        if (prepared.fusion?.entry?.state == FusionImportState.FUSED_LOCAL) {
            request = CoachRequest.SAVE
            "Fusion saved on this device."
        } else {
            showAdvanced = true
            "Couldn’t verify a single game. Review the logs below.\n${prepared.discovery.statusText()}"
        }
    }
    val ready = availability == PostMatchLogClient.Availability.READY || availability == PostMatchLogClient.Availability.CONNECTED
    val next = request.nextStep(busy, ready, fusedEntry != null, match.captured != null, fusionConsistency?.consistency)
    LaunchedEffect(next) {
        if (next == CoachStep.WAIT) return@LaunchedEffect
        request = CoachRequest.NONE
        when (next) {
            CoachStep.SEARCH -> finishAndPrepare()
            CoachStep.EXPORT -> saveCoach(true)
            CoachStep.REVIEW -> message = "Review this older fusion before saving."
            CoachStep.WAIT -> Unit
        }
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("Game logs & export") },
        text = {
            Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${match.playerClass} vs ${match.opponentClass} • ${match.result ?: "Unknown"}",
                    style = MaterialTheme.typography.titleMedium)
                Text(remember(match.timestamp, match.deckName) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(match.timestamp)) + " · " + match.deckName
                }, style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(message.substringBefore('\n').take(160), style = MaterialTheme.typography.bodyMedium)
                        if (!busy && (message.length > 160 || '\n' in message)) {
                            TextButton(onClick = { showStatusDetails = !showStatusDetails }) {
                                Text(if (showStatusDetails) "Hide details" else "Show details")
                            }
                            if (showStatusDetails) Text(if (message.substringBefore('\n').length <= 160) message.substringAfter('\n') else message, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (match.captured != null) Text("Completion and outcome unknown. Excluded from wins and losses.")
                if (fusedEntry != null) {
                    val conflicted = fusionConsistency?.consistency == PostMatchPresentation.FusionConsistency.RESULT_CONFLICT
                    if (match.captured == null && fusionConsistency?.consistency != PostMatchPresentation.FusionConsistency.CURRENT) {
                        Surface(
                            color = if (conflicted) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(fusionConsistency?.title.orEmpty(), style = MaterialTheme.typography.titleSmall)
                                Text(fusionConsistency?.message.orEmpty(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    fusedEntry.coverageWarnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    Button(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = { saveCoach(true) }) {
                        Text(if (conflicted) "Save historical coach ZIP" else "Save coach ZIP")
                    }
                } else {
                    readerError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (availability == PostMatchLogClient.Availability.STOPPED) Text("Start Shizuku, then reopen this game.")
                    if (availability == PostMatchLogClient.Availability.CLOSED) Text("Reader closed while choosing the export destination. Close and reopen this dialog to connect again. Retained export/retry does not need a reader connection.")
                    if (availability == PostMatchLogClient.Availability.NEEDS_PERMISSION) {
                        Button(enabled = !busy, onClick = {
                            try { client.requestPermission() } catch (error: Exception) { message = error.message.orEmpty() }
                        }) { Text("Allow Shizuku log access") }
                    }
                    if (availability == PostMatchLogClient.Availability.LOST) Text("Reader disconnected. Close and reopen to reconnect.")
                    if (ready) Button(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                        request = CoachRequest.START
                    }) { Text("Collect, fuse & save ZIP") }
                    Text("Shizuku reads up to four recent Hearthstone log sessions. Only a verified match is fused.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Text("Choose a folder in Android to save. Files may include account names.", style = MaterialTheme.typography.bodySmall)
                if (fusedEntry == null && !ready) {
                    match.captured?.let { capture ->
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                            exportEvidence("captured-game-${match.id}.json") { container.exportCapturedGame(capture) }
                        }) { Text("Save captured evidence (JSON)") }
                    }
                }
                TextButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                    request = CoachRequest.NONE
                    showAdvanced = !showAdvanced
                }) { Text(if (showAdvanced) "Hide options" else if (fusedEntry != null) "Export options" else "Review logs & recovery") }
                if (showAdvanced) {
                    HorizontalDivider()
                    if (fusedEntry != null || ready) {
                        match.captured?.let { capture ->
                            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                                exportEvidence("captured-game-${match.id}.json") { container.exportCapturedGame(capture) }
                            }) { Text("Save captured evidence (JSON)") }
                        }
                    }
                    if (fusedEntry != null) {
                        val conflicted = fusionConsistency?.consistency == PostMatchPresentation.FusionConsistency.RESULT_CONFLICT
                        FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = { saveCoach(false) }) {
                            Text("Save coach JSON")
                        }
                        Button(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                            exportEvidence { withContext(Dispatchers.IO) { container.fusionImports.artifactForExport(match.id) } }
                        }) { Text(if (conflicted) "Save preserved historical fusion (JSON)" else "Save fused game (JSON) to Drive / folder") }
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                            exportEvidence("fusion-${match.id}-transport.zip", zippedFusion = true) {
                                withContext(Dispatchers.IO) { container.fusionImports.artifactForExport(match.id) }
                            }
                        }) { Text("Optional: save fused game (ZIP)") }
                        Text("ZIP contains the unchanged fused JSON, not troubleshooting logs. Use JSON unless your reader supports Fusion transport ZIP. The same game is not a new match. Existing files stay unchanged.",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                            val date = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(Date(match.timestamp))
                            exportEvidence("HS-game-$date-${match.id.take(8)}-logs.zip") { container.exportFusedGameLogs(match) }
                        }) { Text("Save this game's troubleshooting logs (ZIP)") }
                        Text("ZIP automatically uses this fused game's source hashes, not the newest session. It can include other games from those same sessions and account names. No new Shizuku read. Existing saved artifacts are not regenerated.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (match.captured == null) stoppedCapture?.let { file ->
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                            exportEvidence("stopped-capture.json") { file }
                        }) { Text("Save latest preserved capture for troubleshooting (JSON)") }
                        Text("This capture may belong to another unfinished game. It is retained separately and does not change saved results or statistics.")
                    }
                    if (fusedEntry == null) {
                        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                            runOperation {
                                stoppedCapture = container.stopTrackingPreservingCapture()
                                OverlayLauncher.stop(context)
                                "Tracking stopped after preserving the capture. Confirm the finished-match checkbox separately; no collection started."
                            }
                        }) { Text("Stop tracking") }
                        Row {
                            Checkbox(confirmedFinished, { confirmedFinished = it }, enabled = !busy)
                            Text(if (match.captured == null) "I have finished the match and stopped active tracking."
                                else "Capture stopped; no completion or outcome is asserted.")
                        }
                        Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && confirmedFinished &&
                            availability in listOf(PostMatchLogClient.Availability.READY, PostMatchLogClient.Availability.CONNECTED), onClick = {
                            val requestedSessions = selected.toList()
                            discovery = null
                            broadSearch = null
                            runOperation {
                                client.connect()
                                sessions = client.listSessions()
                                selected = emptySet()
                                val result = container.discoverPostMatchLogs(match,
                                requestedSessions.ifEmpty { sessions }, client::snapshotWithinBudget)
                                discovery = result
                                result.statusText()
                            }
                        }) { Text(if (selected.isEmpty()) "Find matching logs" else "Find match in selected sessions") }
                        Text("Search checks the most likely current session first. If no match is found, Search next 3 expands on request and reuses the saved evidence/results. Total caps: 4 sessions / 64 MiB raw / 24 matches; 60-second cooperative deadline per batch. Closing cancels; slow system reads may take time to return.",
                            style = MaterialTheme.typography.bodySmall)
                        Text("Only inspected sessions support a recommendation, not global uniqueness. If unreadable logs or timeouts block confirmation, review candidate sessions and search an explicitly selected scope.",
                            style = MaterialTheme.typography.bodySmall)
                        discovery?.let { result ->
                            broadSearch?.let { original ->
                                OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                                    discovery = original
                                    broadSearch = null
                                    message = original.statusText()
                                }) { Text("Back to all search candidates") }
                            }
                            if (result.pendingSessions.isNotEmpty() && result.pairing.status != PairingStatus.ACCEPTED) {
                                FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && confirmedFinished &&
                                    availability == PostMatchLogClient.Availability.CONNECTED, onClick = {
                                    runOperation {
                                        val expanded = container.discoverPostMatchLogs(match, sessions, client::snapshotWithinBudget, result)
                                        discovery = expanded
                                        expanded.statusText()
                                    }
                                }) { Text("Search next ${minOf(3, result.pendingSessions.size)}") }
                            }
                            result.stopReasons.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                            Text("Search: ${result.pairing.status.name.lowercase()} — ${result.pairing.reason}")
                            result.candidates.forEach { candidate ->
                                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                                    Column(Modifier.fillMaxWidth().padding(8.dp)) {
                                        Text(candidate.label)
                                        Text((candidate.reasons + candidate.rejected.map { "Not supported: $it" }).joinToString("; "),
                                            style = MaterialTheme.typography.bodySmall)
                                        if (candidate.sessions.size in 1..2) OutlinedButton(modifier = Modifier.fillMaxWidth(),
                                            enabled = !busy && confirmedFinished,
                                            onClick = {
                                            runOperation {
                                                val reviewed = container.reviewDiscoveredCandidate(match, result, candidate.sourceId)
                                                if (broadSearch == null) broadSearch = result
                                                discovery = reviewed
                                                selected = emptySet()
                                                reviewed.statusText()
                                            }
                                        }) {
                                            Text("Review this game's saved logs")
                                        }
                                        Text("Reviews all games in this candidate's saved sessions only; other unreadable/unsearched sessions remain excluded. No new reader connection. Confirm fusion separately.",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && confirmedFinished &&
                                result.complete && result.stopReasons.isEmpty() && result.pairing.status == PairingStatus.ACCEPTED, onClick = {
                                runOperation {
                                    val fused = container.confirmDiscoveredMatch(match, result)
                                    PostMatchPresentation.resultText(fused.entry.state, fused.entry.lastError ?: fused.entry.pairing?.reason,
                                        PostMatchPresentation.EXISTING_ARTIFACT_PRESERVED in fused.diagnostics, fused.entry.coverageWarnings)
                                }
                            }) { Text("Confirm candidate and fuse saved logs") }
                            Text("Confirmation rechecks the saved evidence without a new Shizuku read. Incomplete/ambiguous searches cannot be confirmed; use manual review.", style = MaterialTheme.typography.bodySmall)
                            result.bundles.forEachIndexed { index, bundle ->
                                OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                                    exportEvidence { container.postMatchCollections.buildBundle(bundle.collectionId) }
                                }) {
                                    val names = collections.firstOrNull { it.id == bundle.collectionId }?.logs.orEmpty()
                                        .joinToString(" + ") { PostMatchPresentation.sessionLabel(it.session) }
                                    Text("Save logs ZIP — ${names.ifEmpty { "searched session ${index + 1}" }}")
                                }
                            }
                        }
                        Text("Select one session, or two for a reconnect. Log files may include account names.")
                        OutlinedButton(enabled = !busy && confirmedFinished && availability in listOf(PostMatchLogClient.Availability.READY, PostMatchLogClient.Availability.CONNECTED), onClick = {
                            runOperation { client.connect(); sessions = client.listSessions(); selected = emptySet(); "Select one session, or two for reconnect. Nothing is selected automatically." }
                        }) { Text("Connect / refresh sessions") }
                        sessions.forEach { session ->
                            Row {
                                Checkbox(session in selected, { checked -> selected = if (checked) selected + session else selected - session },
                                    enabled = !busy && (session in selected || selected.size < 2))
                                Column {
                                    Text(PostMatchPresentation.sessionLabel(session))
                                    Text(session, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && confirmedFinished && selected.isNotEmpty() && availability == PostMatchLogClient.Availability.CONNECTED, onClick = {
                            val chosen = selected.sorted()
                            runOperation {
                                val result = container.collectPostMatchLogs(match, chosen, client::snapshot)
                                PostMatchPresentation.resultText(result.entry.state, result.entry.lastError ?: result.entry.pairing?.reason,
                                    coverageWarnings = result.entry.coverageWarnings)
                            }
                        }) { Text("Collect selected logs and fuse") }
                    }
                    collections.lastOrNull { it.matchId == match.id }?.let { retained ->
                        Text("Retained collection: ${retained.logs.size} raw log(s), ${retained.readFailures.size} read failure(s). ${retained.state.name.lowercase()}")
                        retained.readFailures.forEach { (session, error) -> Text("$session: $error") }
                        retained.error?.let { Text(it) }
                        Text("Advanced recovery exports the last collection, which may not be this game's accepted source. Prefer this game's troubleshooting ZIP above after fusion.")
                        FilledTonalButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && retained.logs.isNotEmpty(), onClick = {
                            exportEvidence { container.postMatchCollections.buildBundle(retained.id) }
                        }) { Text("Export saved logs (ZIP)") }
                        Text("Saves the retained logs and decoded evidence. This does not fuse them or confirm Drive arrival.", style = MaterialTheme.typography.bodySmall)
                        if (fusedEntry == null) OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && confirmedFinished && retained.logs.isNotEmpty(), onClick = {
                            runOperation {
                                val result = container.retryCollectedLogs(match, retained.id)
                                PostMatchPresentation.resultText(result.entry.state, result.entry.lastError ?: result.entry.pairing?.reason,
                                    PostMatchPresentation.EXISTING_ARTIFACT_PRESERVED in result.diagnostics,
                                    result.entry.coverageWarnings)
                            }
                        }) { Text("Retry using saved logs") }
                        Text(if (fusedEntry != null) "Already fused: retry is unnecessary. Use the export buttons above."
                            else "Recovery only: reuses the same logs without reading Hearthstone again. It cannot supply missing evidence or correct the selected sessions.", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Use Import fusion bundle for the companion-exporter fallback. Local retention is not Drive upload confirmation.")
                }
            }
        },
        confirmButton = { OutlinedButton(onClick = ::dismiss) { Text(if (busy) "Stop / close" else "Close") } },
    )
}
