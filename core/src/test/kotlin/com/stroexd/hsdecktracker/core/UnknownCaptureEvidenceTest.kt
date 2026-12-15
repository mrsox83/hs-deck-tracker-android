package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.data.*
import com.stroexd.hsdecktracker.core.fusion.*
import com.stroexd.hsdecktracker.core.stats.*
import com.stroexd.hsdecktracker.core.tracker.TrackerState
import com.stroexd.hsdecktracker.core.util.AppJson
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class UnknownCaptureEvidenceTest {
    @Test fun real_discovery_import_and_reopen_keep_unknown_evidence_out_of_completed_history() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("synthetic-unknown-discovery-").toFile()
        val captured = capture().copy(stoppedAt = Instant.parse("2026-10-13T12:00:10Z").toEpochMilli())
        val preserved = StoppedCaptureRepository(dir).preserveFinish(captured.state, captured.stoppedAt)
        val tracker = EvidenceAdapters.captured(preserved)
        val lines = mutableListOf("CREATE_GAME", "Player EntityID=2 PlayerID=1 GameAccountId=[hi=1 lo=2]",
            "TAG_CHANGE Entity=[entityName=Player id=2 zone=PLAY] tag=CONTROLLER value=1",
            "TAG_CHANGE Entity=[entityName=Player id=2 zone=PLAY] tag=PLAYSTATE value=PLAYING",
            "TAG_CHANGE Entity=[entityName=Player id=2 zone=PLAY] tag=FIRST_PLAYER value=1")
        listOf("A", "B", "C").forEachIndexed { index, card ->
            val id = 10 + index
            lines += "FULL_ENTITY - Creating ID=$id CardID=$card"
            lines += "    tag=CONTROLLER value=1"
            lines += "BLOCK_START BlockType=PLAY Entity=[entityName=$card id=$id zone=HAND] EffectCardId= Target=0 SubOption=-1"
            lines += "BLOCK_END"
        }
        val raw = lines.mapIndexed { index, line -> "D 12:00:${index.toString().padStart(2, '0')}.0000000 GameState.DebugPrintPower() - $line" }
            .joinToString("\n").toByteArray()
        val zone = ZoneId.of("UTC")
        val discovery = PostMatchDiscovery(PostMatchCollectionRepository(dir), zone).searchEvidence(tracker,
            listOf("Hearthstone_2026_10_13_12_00_00"), setOf("A", "B", "C")) { name, _ ->
                PostMatchLogSnapshot.read(name, raw.size.toLong(), { raw.inputStream() })
            }
        assertEquals(PairingStatus.ACCEPTED, discovery.pairing.status, discovery.pairing.toString())
        val repository = FusionImportRepository(dir)
        val imported = FusionImporter(repository, zone).importEvidence(tracker,
            discovery.bundles.map { it.file.readBytes() }, setOf("A", "B", "C"), discovery.pairing.acceptedSourceId)
        assertEquals(FusionImportState.FUSED_LOCAL, imported.entry.state, imported.entry.toString())
        assertNull(imported.entry.fusedRecordResult); assertNull(imported.entry.fusedRecordRevision)
        assertTrue("CAPTURE_ONLY_OUTCOME_UNKNOWN" in imported.entry.coverageWarnings)
        val artifact = repository.artifactForExport(tracker.id)
        val original = artifact.readBytes()
        assertContentEquals(original, FusionTransport.open(original).copyOriginalJson())
        val envelope = CoachEvidenceExport.json(original, CoachEvidenceExport.prepare(original, tracker.id))
        assertTrue(envelope.isNotEmpty())
        val known = MatchRecord(id = tracker.id, timestamp = tracker.timestamp, result = MatchResult.WIN)
        val retried = FusionImporter(FusionImportRepository(dir), zone).import(known, discovery.bundles.map { it.file.readBytes() })
        assertEquals(imported.entry, retried.entry)
        assertContentEquals(original, artifact.readBytes())
        assertTrue(PostMatchPresentation.fusionConsistency(known, retried.entry).title.contains("unknown"))
        assertTrue(MatchRepository(dir).matches.value.isEmpty())
        assertTrue(MatchOutboxRepository(dir).entries.value.isEmpty())
        assertEquals(preserved, StoppedCaptureRepository(dir).finishFor(tracker.id))
    }
    private fun capture(id: String = "synthetic-capture") = PreservedCaptureFinish(
        TrackerState.empty(1000).copy(draftId = id, wentFirst = true,
            timeline = listOf("A", "B", "C").map { TimelineEvent(1, TimelineType.PLAYER_PLAY, cardId = it) }), 5000)
    private fun power() = ReducedPowerMatch(FusionSource("power", "a".repeat(64), SourceType.ANDROID_POWER_EVIDENCE,
        captureMethod = "synthetic", complete = false), 1, "00:00:01", completed = false,
        sourceTruncated = false, events = emptyList(), entities = emptyMap(), choices = emptyList(), snapshots = emptyList())
    private fun facts(anchors: Set<String> = setOf("A", "B", "C"), first: Boolean? = true) = PowerPairingFacts(
        power(), Instant.ofEpochMilli(5000), result = MatchResult.LOSS, wentFirst = first, anchorCardIds = anchors,
        endEvidence = listOf(EvidenceRef("power", 100)), resultEvidence = listOf(EvidenceRef("power", 101)),
        wentFirstEvidence = listOf(EvidenceRef("power", 2)), anchorEvidence = anchors.associateWith { listOf(EvidenceRef("power", 50)) })

    @Test fun captured_export_is_explicit_unknown_and_cannot_deserialize_as_completed_match() {
        val captured = capture(); val bytes = EvidenceAdapters.capturedBytes(captured)
        val doc = AppJson.decodeFromString(CapturedGameDocument.serializer(), bytes.decodeToString())
        assertEquals("UNKNOWN", doc.outcome); assertEquals("UNKNOWN", doc.completion); assertFalse(doc.statisticsEligible)
        assertEquals(captured.state, doc.state); assertEquals(5000L, doc.captureStoppedAt)
        assertEquals(captured.state.timeline, doc.timeline)
        assertFails { AppJson.decodeFromString(MatchRecord.serializer(), bytes.decodeToString()) }
        val input = EvidenceAdapters.captured(captured)
        assertNull(input.savedRecord); assertNull(input.result); assertFalse(input.endpointKnown)
        assertNull(input.source.complete); assertNull(input.noteSnapshot)
    }

    @Test fun known_record_schema_and_statistics_remain_unchanged_and_captured_input_has_no_admission_path() {
        val known = MatchRecord(id = "synthetic-known", timestamp = 5, result = MatchResult.WIN)
        val bytes = AppJson.encodeToString(MatchRecord.serializer(), known).toByteArray()
        val adapted = EvidenceAdapters.tracker(known)
        assertEquals(EvidenceAdapters.sha256(bytes), adapted.source.artifactSha256)
        assertEquals(known, adapted.record); assertTrue(adapted.endpointKnown)
        assertFalse(bytes.decodeToString().contains("statisticsEligible")); assertFalse(bytes.decodeToString().contains("hs-captured-game"))
        assertEquals(WinRate(wins = 1), StatsCalculator.overall(listOf(known)))
        val dir = Files.createTempDirectory("synthetic-unknown-stats-").toFile()
        StoppedCaptureRepository(dir).preserveFinish(capture().state, 5000)
        assertTrue(MatchRepository(dir).matches.value.isEmpty())
        assertTrue(MatchOutboxRepository(dir).entries.value.isEmpty())
    }

    @Test fun unknown_does_not_score_or_conflict_on_result_or_capture_stop_but_other_evidence_can_pair() {
        val input = EvidenceAdapters.captured(capture())
        val paired = FusionPairing.decide(input, listOf(facts()), setOf("A", "B", "C"))
        assertEquals(PairingStatus.ACCEPTED, paired.status)
        assertEquals(4, paired.candidates.single().score)
        assertFalse(paired.candidates.single().reasons.any { it.contains("result") || it.contains("endpoint") })
        assertTrue(paired.candidates.single().rejectedReasons.isEmpty())
        assertTrue(paired.candidates.single().evidence.any { it.jsonPointer == "/state/wentFirst" })
        assertEquals(PairingStatus.PENDING, FusionPairing.decide(input,
            listOf(facts(first = null)), setOf("A", "B", "C")).status)
        assertEquals(PairingStatus.PENDING, FusionPairing.decide(input,
            listOf(facts(anchors = emptySet())), emptySet()).status)
    }

    @Test fun unknown_fusion_and_coach_zip_preserve_bytes_without_fabricated_terminal_or_outcome() {
        val input = EvidenceAdapters.captured(capture())
        val decision = FusionPairing.decide(input, listOf(facts()), setOf("A", "B", "C"))
        val fused = FusionCoordinator.assemble(input, listOf(power()), decision)
        assertTrue(fused.events.isEmpty()); assertNull(fused.sources.single { it.type == SourceType.ANDROID_TRACKER_JSON }.complete)
        assertEquals("/timeline", fused.trackerTimeline!!.evidence.jsonPointer)
        assertTrue(fused.diagnostics.any { it.startsWith("CAPTURE_ONLY:") })
        val original = AppJson.encodeToString(FusedMatch.serializer(), fused).toByteArray()
        assertEquals(fused, FusionArtifactCodec.decode(original.decodeToString()))
        assertContentEquals(original, FusionTransport.open(original).copyOriginalJson())
        val companion = CoachEvidenceExport.prepare(original, fused.matchId)
        val zip = CoachEvidenceExport.zip(original, companion)
        java.util.zip.ZipInputStream(zip.inputStream()).use { archive ->
            assertEquals("fusion.json", archive.nextEntry.name)
            assertContentEquals(original, archive.readBytes())
        }
        assertEquals(0, fused.events.count { it.kind.contains("END") })
    }

    @Test fun changed_capture_source_binding_is_refused_and_cannot_fake_endpoint_for_continuation() {
        val input = EvidenceAdapters.captured(capture())
        val changed = input.copy(captured = capture().copy(stoppedAt = 6000))
        assertFailsWith<IllegalArgumentException> { FusionPairing.decide(changed, listOf(facts()), setOf("A", "B", "C")) }
        assertFailsWith<IllegalArgumentException> { FusionCoordinator.assemble(changed, emptyList(), PairingDecision(PairingStatus.PENDING, candidates = emptyList(), reason = "Synthetic")) }
        val continuation = PowerContinuationStitcher.evaluate(power(), power(), input, java.time.ZoneId.of("UTC"))
        assertEquals(ContinuationStatus.REJECTED, continuation.status)
        assertTrue(continuation.reasons.any { it.contains("capture stop is not") })
    }

    @Test fun all_older_unknown_captures_remain_selectable_after_newer_capture_and_repository_reopen() {
        val dir = Files.createTempDirectory("synthetic-capture-list-").toFile()
        val repo = StoppedCaptureRepository(dir)
        val first = repo.preserveFinish(capture("synthetic-older").state, 5000)
        val original = dir.walkTopDown().filter { it.isFile }.associate { it.name to it.readBytes().toList() }
        repo.preserveFinish(capture("synthetic-newer").state, 6000)
        val reopened = StoppedCaptureRepository(dir)
        assertEquals(listOf("synthetic-newer", "synthetic-older"), reopened.finishes().map { it.state.draftId })
        assertEquals(first, reopened.finishFor("synthetic-older"))
        for ((name, bytes) in original) assertEquals(bytes, dir.walkTopDown().single { it.name == name }.readBytes().toList())
        assertTrue(MatchRepository(dir).matches.value.isEmpty())
    }
}
