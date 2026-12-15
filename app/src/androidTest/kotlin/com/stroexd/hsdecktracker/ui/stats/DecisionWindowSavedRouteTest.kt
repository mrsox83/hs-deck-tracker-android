package com.stroexd.hsdecktracker.ui.stats

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.test.platform.app.InstrumentationRegistry
import com.stroexd.hsdecktracker.AppContainer
import com.stroexd.hsdecktracker.MainActivity
import com.stroexd.hsdecktracker.core.fusion.*
import com.stroexd.hsdecktracker.core.stats.*
import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real production saved-file route; all repository state is inside a unique test-only cache directory. */
class DecisionWindowSavedRouteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui = DecisionWindowUiDriver()
    private val logicalId = "4".repeat(32)
    private fun fixture(matchId: String = logicalId): ByteArray {
        fun ref(line: Int) = EvidenceRef("S1", sourceLine = line)
        val entities = (1..2).associate { n ->
            val id = "${n * 10}"
            id to EntityState(id, tagHistory = listOf(TagObservation(10, 10, "T", "CONTROLLER", "$n", ref(10)),
                TagObservation(11, 11, "T", "ZONE", "PLAY", ref(11))))
        }
        val events = (0 until 60).map { n ->
            val line = 100 + n * 20
            CanonicalEvent("A$n", n + 1, line, "PLAY", actorEntityId = "10", activeController = 1, rawTurn = n + 1, evidence = listOf(ref(line)))
        }
        val snapshots = events.flatMap { e ->
            listOf(FusionSnapshot("B${e.id}", e.sourceSequence, "BEFORE_ACTION",
                entityTags = entities.mapValues { (_, entity) -> entity.tagHistory.associate { it.name to it.value } }, evidence = listOf(ref(e.sourceSequence))),
                FusionSnapshot("Z${e.id}", e.sourceSequence + 10, "AFTER_OUTER_ACTION", stateMode = SnapshotStateMode.DELTA,
                    entityTags = emptyMap(), evidence = listOf(ref(e.sourceSequence + 10))))
        }
        val match = FusedMatch(FUSION_SCHEMA, matchId, fusionVersion = "synthetic-route", sources = listOf(
            FusionSource("S1", "a".repeat(64), SourceType.ANDROID_POWER_EVIDENCE, captureMethod = "synthetic",
                sourceLineStart = 1, sourceLineEnd = 20000, complete = true)),
            pairing = PairingDecision(PairingStatus.ACCEPTED, "S1", emptyList(), "Synthetic"), events = events,
            entities = entities, choices = emptyList(), snapshots = snapshots, entityEpochs = listOf(EntityEpoch(0, entities)))
        return AppJson.encodeToString(FusedMatch.serializer(), match).toByteArray()
    }
    private fun snapshot(root: File): Map<String, String> = root.walkTopDown().filter { it.isFile }.associate {
        it.relativeTo(root).invariantSeparatorsPath to EvidenceAdapters.sha256(it.readBytes())
    }
    private inner class SavedRoute(wrongIdentity: Boolean = false, preserveCapture: Boolean = false) : AutoCloseable {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val root = File(instrumentation.targetContext.cacheDir, "hsc016-route-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getApplicationContext(): Context = this
        }
        val container = AppContainer(context)
        val record = MatchRecord(id = "synthetic-route-${UUID.randomUUID()}", timestamp = 1000, deckName = "Synthetic fixture", result = MatchResult.WIN)
        val closed = AtomicInteger()
        val bytes = fixture(if (wrongIdentity) "5".repeat(32) else logicalId)
        val artifact: File
        val before: Map<String, String>
        init {
            // Quiesce this isolated container's initialization jobs before seeding/snapshotting.
            runBlocking { container.appScope.coroutineContext[Job]!!.cancelAndJoin() }
            artifact = File(context.filesDir, "data/fused-matches/$logicalId.json")
            artifact.parentFile!!.mkdirs(); artifact.writeBytes(bytes)
            runBlocking {
                container.fusionImports.begin(record.id, emptyList())
                container.fusionImports.transition(record.id, FusionImportState.FUSED_LOCAL,
                    pairing = PairingDecision(PairingStatus.ACCEPTED, "S1", emptyList(), "Synthetic"),
                    artifactFile = artifact.name, fusedRecordRevision = record.revision, fusedRecordResult = record.result)
            }
            assertEquals(artifact.canonicalFile, container.fusionImports.artifactForExport(record.id))
            if (preserveCapture) {
                container.tracker.restore(com.stroexd.hsdecktracker.core.tracker.TrackerState.empty(123).copy(draftId = "synthetic-stopped"))
                runBlocking { assertNotNull(container.stopTrackingPreservingCapture()) }
            }
            before = snapshot(root)
            instrumentation.runOnMainSync {
                activity.setContent { MaterialTheme {
                    var visible by remember { mutableStateOf(true) }
                    if (visible) PostMatchLogsDialog(container, record, onDismiss = { closed.incrementAndGet(); visible = false })
                    else Button(onClick = { visible = true }) { Text("Reopen synthetic game logs") }
                } }
            }
        }
        fun assertPreserved() {
            assertArrayEquals(bytes, artifact.readBytes())
            assertEquals(before, snapshot(root))
            assertEquals(1, container.fusionImports.entries.value.size)
            assertTrue(container.postMatchCollections.entries.value.isEmpty())
        }
        override fun close() {
            instrumentation.runOnMainSync { activity.finish() }
            // No cleanup/deletion of any shared or user directory. The read-only emulator
            // discards this unique synthetic cache tree on shutdown.
        }
    }
    @Test fun saved_file_coach_exports_include_original_without_controller_selection_or_data_writes() {
        SavedRoute().use { route ->
            val data = File(route.root, "files/data")
            val before = snapshot(data)
            val json = runBlocking { route.container.prepareCoachExport(route.record, zipped = false) }
            val envelope = AppJson.parseToJsonElement(json.first.readText()) as kotlinx.serialization.json.JsonObject
            val encoded = (envelope.getValue("originalFusion") as kotlinx.serialization.json.JsonPrimitive).content
            assertArrayEquals(route.bytes, java.util.Base64.getDecoder().decode(encoded))
            val archive = runBlocking { route.container.prepareCoachExport(route.record, zipped = true) }
            java.util.zip.ZipFile(archive.first).use { zip ->
                assertArrayEquals(route.bytes, zip.getInputStream(zip.getEntry("fusion.json")).use { it.readBytes() })
                assertNotNull(zip.getEntry("decision-evidence.json"))
            }
            assertEquals(before, snapshot(data))
            assertArrayEquals(route.bytes, route.artifact.readBytes())
            assertTrue(json.second.contains("partial"))
        }
    }

    @Test fun fused_game_keeps_capture_recovery_after_repeated_stop_and_reopen() {
        SavedRoute(preserveCapture = true).use { route ->
            val file = route.container.latestStoppedCapture()!!
            val bytes = file.readBytes()
            assertEquals(file, runBlocking { route.container.stopTrackingPreservingCapture() })
            ui.find("Save latest preserved capture for troubleshooting")
            ui.click("Close"); ui.waitUntil("closed") { route.closed.get() == 1 }
            ui.click("Reopen synthetic game logs")
            ui.find("Save latest preserved capture for troubleshooting")
            assertArrayEquals(bytes, file.readBytes()); route.assertPreserved()
        }
    }

    @Test fun actual_stop_waits_for_both_producers_and_cancel_preserves_capture() {
        SavedRoute().use { route -> runBlocking {
            val state = com.stroexd.hsdecktracker.core.tracker.TrackerState.empty(123)
            route.container.tracker.restore(state)
            val closed = CompletableDeferred<Unit>(); val requested = AtomicInteger()
            repeat(2) {
                val token = route.container.recognitionProducers.reserve()!!
                route.container.recognitionProducers.bind(token, object : com.stroexd.hsdecktracker.core.vision.CaptureProducer {
                    override fun requestStop() { requested.incrementAndGet() }
                    override suspend fun awaitStopped() { closed.await(); route.container.recognitionProducers.finished(token) }
                })
            }
            var reads = 0
            val stopping = launch(Dispatchers.Default) { route.container.stopTrackingPreservingCapture(); reads++ }
            ui.waitUntil("both producer stop requests") { requested.get() >= 2 }
            assertEquals(state, route.container.tracker.state.value)
            assertNotNull(route.container.latestStoppedCapture()); assertEquals(0, reads)
            stopping.cancelAndJoin()
            assertEquals(state, route.container.tracker.state.value); assertEquals(0, reads)
            closed.complete(Unit)
            route.container.recognitionProducers.stopAll()
            route.container.stopTrackingPreservingCapture()
            assertNull(route.container.tracker.state.value)
            assertArrayEquals(route.bytes, route.artifact.readBytes())
            assertTrue(route.container.matches.matches.value.isEmpty())
        } }
    }

    @Test fun saved_route_offers_export_without_manual_report_steps() {
        SavedRoute().use { route ->
            ui.find("Save coach ZIP")
            ui.find("Save coach JSON")
            assertTrue(ui.nodes("Diagnostics: inspect one decision window").isEmpty())
            route.assertPreserved()
        }
    }

    @Test fun mismatch_is_disclosed_in_automatic_export() {
        SavedRoute(wrongIdentity = true).use { route ->
            val output = runBlocking { route.container.prepareCoachExport(route.record, true) }
            assertTrue(output.second.contains("MATCH_ID_MISMATCH"))
            assertArrayEquals(route.bytes, route.artifact.readBytes())
        }
    }
}
