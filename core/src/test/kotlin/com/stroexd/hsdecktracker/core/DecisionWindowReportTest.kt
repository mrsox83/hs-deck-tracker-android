package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.fusion.*
import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.coroutines.CancellationException
import kotlin.test.*

class DecisionWindowReportTest {
    private val source = FusionSource("S1", "a".repeat(64), SourceType.ANDROID_POWER_EVIDENCE,
        captureMethod = "synthetic", sourceLineStart = 1, sourceLineEnd = 1000, complete = true)
    private fun ref(line: Int, rule: String? = null) = EvidenceRef("S1", sourceLine = line, rule = rule)
    private fun tag(id: String, name: String, value: String, line: Int) = TagObservation(line, line, "T$line", name, value, ref(line))
    private fun entity(id: String, controller: Int, zone: String = "PLAY", position: Int = 1): EntityState {
        val tags = listOf(tag(id, "CONTROLLER", "$controller", 10), tag(id, "ZONE", zone, 11), tag(id, "ZONE_POSITION", "$position", 12))
        return EntityState(id, tagHistory = tags, identityHistory = listOf(IdentityObservation("SYNTH_CARD_$id", ref(13))))
    }
    private fun event(id: String, seq: Int, parent: String? = null, kind: String = "TRIGGER", actor: String = "20", target: String? = null,
        epoch: Int = 0, state: ChronologyState = ChronologyState.CURRENT) = CanonicalEvent(id, seq, seq, kind, actor, target,
        parent, 4, 1, 2, listOf(ref(seq)), epoch, state)
    private fun number(n: Int, line: Int, derived: Boolean = false) = Claim(n,
        if (derived) ClaimStatus.DERIVED else ClaimStatus.OBSERVED, Confidence.HIGH,
        "Synthetic observation", listOf(ref(line, if (derived) "synthetic-health/1" else null)))
    private fun snapshot(id: String, seq: Int, phase: String, entities: Map<String, EntityState>, damage: Int = 0,
        mode: SnapshotStateMode = SnapshotStateMode.FULL) = FusionSnapshot(id, seq, phase, mode,
        activeController = 1, rawTurn = 4,
        entityTags = entities.mapValues { (_, entity) -> entity.tagHistory.associate { it.name to it.value } },
        players = mapOf(1 to PlayerSnapshot(1, "P1", Claim(reason = "Unknown hero"), health = number(30, 20),
            damage = number(damage, if (damage == 0) 20 else 180), remainingHealth = number(30 - damage, if (damage == 0) 20 else 180, true))),
        evidence = listOf(ref(seq)))
    private fun fixture(): FusedMatch {
        val entities = mapOf("20" to entity("20", 1), "30" to entity("30", 2))
        return FusedMatch(FUSION_SCHEMA, "synthetic-match", fusionVersion = "synthetic-producer", sources = listOf(source),
            pairing = PairingDecision(PairingStatus.ACCEPTED, "S1", emptyList(), "Synthetic accepted"),
            events = listOf(event("A1", 100, kind = "PLAY", target = "30"), event("T1", 110, "A1")), entities = entities,
            choices = emptyList(), snapshots = listOf(snapshot("B1", 100, "BEFORE_ACTION", entities), snapshot("Z1", 200, "AFTER_OUTER_ACTION", entities, 4)),
            entityEpochs = listOf(EntityEpoch(0, entities)))
    }
    private fun bytes(match: FusedMatch) = AppJson.encodeToString(FusedMatch.serializer(), match).toByteArray()
    private fun selection(id: String = "A1", epoch: Int = 0, historical: Boolean = false) = DecisionWindowSelection("synthetic-match", id, epoch, 1, historical)
    private fun run(match: FusedMatch = fixture(), selection: DecisionWindowSelection = selection()) = DecisionWindowProjector.project(bytes(match), selection)
    private fun good(result: DecisionWindowResult): DecisionWindowReport {
        assertTrue(result.status in setOf(DecisionWindowStatus.COMPLETE_WITH_LIMITATIONS, DecisionWindowStatus.INCOMPLETE), result.reason)
        return assertNotNull(result.report)
    }

    @Test fun coach_export_preserves_exact_original_and_separates_raw_disclosure() {
        val input = bytes(fixture()); val before = input.copyOf()
        val evidence = CoachEvidenceExport.prepare(input, "synthetic-match")
        assertTrue(evidence.readiness != CoachReadiness.FAILED, evidence.message)
        assertEquals("NOT_RECHECKED", evidence.rawVerification)
        assertTrue(evidence.windows.isNotEmpty())
        assertTrue(evidence.windows.all { it.controllerPerspective == 1 })
        val envelope = AppJson.parseToJsonElement(CoachEvidenceExport.json(input, evidence).decodeToString()) as kotlinx.serialization.json.JsonObject
        val encoded = (envelope.getValue("originalFusion") as kotlinx.serialization.json.JsonPrimitive).content
        assertContentEquals(input, java.util.Base64.getDecoder().decode(encoded))
        val entries = mutableMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(CoachEvidenceExport.zip(input, evidence).inputStream()).use { zip ->
            while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes() }
        }
        assertEquals(setOf("fusion.json", "decision-evidence.json", "README.txt"), entries.keys)
        assertContentEquals(input, entries.getValue("fusion.json"))
        assertContentEquals(before, input)
        assertFailsWith<IllegalArgumentException> { CoachEvidenceExport.zip(input + byteArrayOf(32), evidence) }
        // New coach ZIP is explicit; the strict legacy transport is not silently broadened.
        assertFailsWith<FusionTransportException> { FusionTransport.open(CoachEvidenceExport.zip(input, evidence)) }
        assertContentEquals(input, FusionTransport.open(FusionTransport.pack(input)).copyOriginalJson())
        val record = com.stroexd.hsdecktracker.core.stats.MatchRecord(id = "tracker-synthetic", timestamp = 1,
            result = com.stroexd.hsdecktracker.core.stats.MatchResult.WIN)
        val entry = FusionImportEntry(record.id, emptyList(), FusionImportState.FUSED_LOCAL, updatedAt = 1,
            fusedRecordRevision = record.revision, fusedRecordResult = com.stroexd.hsdecktracker.core.stats.MatchResult.LOSS)
        val conflicted = CoachEvidenceExport.withSavedMatch(evidence, record, entry)
        assertEquals(CoachReadiness.PARTIAL, conflicted.readiness)
        assertEquals("RESULT_CONFLICT", conflicted.savedMatchConsistency)
        assertEquals(evidence.originalSha256, conflicted.originalSha256)
    }

    @Test fun coach_export_refusal_is_specific_and_original_still_available() {
        val input = bytes(fixture())
        val failed = CoachEvidenceExport.prepare(input, "other-match")
        assertEquals(CoachReadiness.FAILED, failed.readiness)
        assertTrue(failed.message.contains("MATCH_ID_MISMATCH"))
        assertTrue(failed.message.contains("separate disclosure"))
        assertTrue(failed.windows.isEmpty())
        assertTrue(CoachEvidenceExport.zip(input, failed).isNotEmpty())
        val unpaired = fixture().copy(pairing = PairingDecision(PairingStatus.REJECTED_COMPOSITE, null, emptyList(), "Synthetic refusal"))
        assertTrue(CoachEvidenceExport.prepare(bytes(unpaired), "synthetic-match").message.contains("PAIRING_NOT_ACCEPTED"))
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            CoachEvidenceExport.prepare(input, "synthetic-match") { throw kotlinx.coroutines.CancellationException() }
        }
    }

    @Test fun coach_window_limit_discloses_omissions_and_retains_every_original_event() {
        val f = fixture()
        val events = (1..12).map { event("A$it", 20 + it * 10, kind = "PLAY") }
        val input = bytes(f.copy(events = events, snapshots = emptyList()))
        val evidence = CoachEvidenceExport.prepare(input, "synthetic-match")
        assertEquals(12, evidence.indexedCurrentActions)
        assertTrue(evidence.omissions.any { it.startsWith("ENCLOSING_WINDOW_LIMIT: 4") })
        assertTrue(evidence.readiness != CoachReadiness.READY_WITH_LIMITATIONS)
        assertEquals(8, evidence.attemptedPerspectives)
    }

    @Test fun coach_deadline_during_index_has_unknown_structured_totals_and_no_second_scan() {
        var now = 0L; var visited = 0
        val evidence = CoachEvidenceExport.prepareTimed(bytes(fixture()), "synthetic-match", nanoTime = { now },
            onIndexAction = { visited++; if (visited == 2) now = 31_000_000_000L })
        assertFalse(evidence.indexComplete)
        assertNull(evidence.indexedCurrentActions); assertNull(evidence.indexedHistoricalActions)
        assertEquals(2, visited)
        assertTrue(evidence.omissions.any { it.contains("totals are UNKNOWN") })
        assertTrue(evidence.omissions.none { it.startsWith("ENCLOSING_WINDOW_LIMIT:") })
        val wire = AppJson.encodeToString(CoachDecisionEvidence.serializer(), evidence)
        assertTrue(wire.contains("\"indexComplete\":false"))
        assertFalse(wire.contains("\"indexedCurrentActions\":1"))
    }

    @Test fun legacy_reset_delta_refuses_missing_full_base_but_full_restart_passes() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val afterReset = listOf(snapshot("B2", 240, "BEFORE_ACTION", emptyMap(), mode = SnapshotStateMode.DELTA).copy(players = emptyMap()),
            snapshot("Z2", 280, "AFTER_OUTER_ACTION", emptyMap(), mode = SnapshotStateMode.DELTA).copy(players = emptyMap()))
        val match = f.copy(events = f.events + listOf(event("RESET", 220, kind = "GAME_RESET"), event("A2", 240, kind = "PLAY")),
            snapshots = f.snapshots + afterReset)
        val input = bytes(match); val pinned = input.copyOf()
        val refused = DecisionWindowProjector.project(input, selection("A2", epoch = 1))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, refused.status)
        assertTrue(refused.reason.contains("RESET_DELTA_BASE_UNAVAILABLE"))
        assertNull(refused.report)
        assertContentEquals(pinned, input)
        good(DecisionWindowProjector.project(input, selection(historical = true)))
        val corrected = match.copy(snapshots = f.snapshots + afterReset.mapIndexed { i, s ->
            if (i == 0) s.copy(stateMode = SnapshotStateMode.FULL) else s
        })
        val current = good(run(corrected, selection("A2", epoch = 1)))
        assertTrue(current.rows.none { it.value == "26" && it.label.contains("remainingHealth") })
    }

    @Test fun valid_large_original_refuses_oversize_coach_json_and_preserves_zip_fallback() {
        val small = bytes(fixture())
        val original = small.copyOf(25 * 1024 * 1024).also { it.fill(32.toByte(), small.size) }
        val hash = EvidenceAdapters.sha256(original)
        assertEquals("synthetic-match", FusionTransport.open(original).identity.fusedMatchId)
        val companion = CoachDecisionEvidence(originalSha256 = hash, readiness = CoachReadiness.FAILED,
            message = "Synthetic packaging-only size fixture", recovery = "Original retained")
        val failure = assertFailsWith<CoachExportSizeFailure> { CoachEvidenceExport.json(original, companion) }
        assertEquals("JSON", failure.format); assertTrue(failure.message!!.contains("ZIP"))
        val archive = CoachEvidenceExport.zip(original, companion)
        assertTrue(archive.size <= CoachEvidenceExport.MAX_OUTER_BYTES)
        java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
            assertEquals("fusion.json", zip.nextEntry.name)
            assertEquals(hash, EvidenceAdapters.sha256(zip.readBytes()))
        }
        assertEquals(hash, EvidenceAdapters.sha256(original))
    }

    @Test fun outer_export_exact_boundary_is_accepted_and_one_byte_less_is_refused() {
        val original = bytes(fixture()); val hash = EvidenceAdapters.sha256(original)
        val companion = CoachEvidenceExport.prepare(original, "synthetic-match")
        val json = CoachEvidenceExport.json(original, companion)
        assertContentEquals(json, CoachEvidenceExport.jsonBounded(original, companion, json.size))
        assertFailsWith<CoachExportSizeFailure> { CoachEvidenceExport.jsonBounded(original, companion, json.size - 1) }
        val zip = CoachEvidenceExport.zip(original, companion)
        assertContentEquals(zip, CoachEvidenceExport.zipBounded(original, companion, zip.size))
        val failure = assertFailsWith<CoachExportSizeFailure> { CoachEvidenceExport.zipBounded(original, companion, zip.size - 1) }
        assertEquals("ZIP", failure.format); assertTrue(failure.message!!.contains("legacy original JSON"))
        assertEquals(hash, EvidenceAdapters.sha256(original))
        assertFailsWith<IllegalArgumentException> {
            CoachEvidenceExport.zipBounded(original, companion, CoachEvidenceExport.MAX_OUTER_BYTES + 1)
        }
    }

    @Test fun no_supported_outer_package_fails_explicitly_without_dropping_evidence() {
        val original = bytes(fixture()); val pinned = original.copyOf()
        val companion = CoachEvidenceExport.prepare(original, "synthetic-match")
        assertFailsWith<CoachExportSizeFailure> { CoachEvidenceExport.jsonBounded(original, companion, 16) }
        val failure = assertFailsWith<CoachExportSizeFailure> { CoachEvidenceExport.zipBounded(original, companion, 16) }
        assertTrue(failure.message!!.contains("original is retained"))
        assertContentEquals(pinned, original)
        assertFailsWith<CancellationException> {
            CoachEvidenceExport.zip(original, companion) { throw CancellationException() }
        }
    }

    @Test fun dw01_basic_deterministic_and_unknown_is_not_zero() {
        val input = bytes(fixture()); val original = input.copyOf()
        val a = DecisionWindowProjector.project(input, selection()); val b = DecisionWindowProjector.project(input, selection())
        val report = good(a)
        assertEquals(a, b); assertContentEquals(original, input)
        assertEquals("NOT_RECHECKED", report.rawVerification)
        assertTrue(report.rows.any { it.label == "controller1 armor" && it.value == null && it.status == ClaimStatus.UNKNOWN })
        assertTrue(report.rows.any { it.label == "controller1 remainingHealth" && it.value == "26" && it.status == ClaimStatus.DERIVED })
        assertTrue(report.rows.filter { it.status == ClaimStatus.OBSERVED }.all { it.evidence.isNotEmpty() })
    }

    @Test fun dw02_nested_triggers_and_aliases_do_not_duplicate_events_or_transitions() {
        val f = fixture()
        val changed = f.entityEpochs.single().entities.toMutableMap()
        val obs = tag("20", "DAMAGE", "2", 150)
        changed["20"] = changed.getValue("20").copy(tagHistory = changed.getValue("20").tagHistory + listOf(obs, obs))
        val report = good(run(f.copy(sources = listOf(source.copy(artifactAliases = listOf("COPY_A", "COPY_B"))),
            events = listOf(event("A1", 100, kind = "PLAY"), event("T1", 110, "A1"), event("T2", 120, "T1"), event("T3", 130, "A1")),
            entityEpochs = listOf(EntityEpoch(0, changed)))))
        assertEquals(listOf("A1", "T1", "T2", "T3"), report.rows.filter { it.label == "event" }.map { it.eventOrCheckpoint })
        assertEquals(1, report.rows.count { it.value?.contains("DAMAGE=2") == true })
        assertTrue(report.rows.first { it.label == "event" && it.eventOrCheckpoint == "T2" }.value!!.contains("parent=T1"))
    }

    @Test fun dw03_assembled_payload_is_unknown_while_two_distinct_observations_remain() {
        val f = fixture(); val e = f.entities.toMutableMap()
        e["40"] = entity("40", 2).copy(tagHistory = entity("40", 2).tagHistory + tag("40", "ZONE", "GRAVEYARD", 145))
        e["50"] = entity("50", 2).copy(tagHistory = entity("50", 2).tagHistory + tag("50", "ZONE", "GRAVEYARD", 155))
        val report = good(run(f.copy(events = listOf(event("A1", 100, kind = "PLAY"), event("T1", 110, "A1"), event("T2", 120, "A1")), entityEpochs = listOf(EntityEpoch(0, e)))))
        assertEquals(2, report.rows.count { it.label == "enclosing action observation; causal link UNKNOWN" })
        assertTrue(report.rows.any { it.value?.contains("entity40 ZONE=GRAVEYARD") == true })
        assertTrue(report.rows.any { it.value?.contains("entity50 ZONE=GRAVEYARD") == true })
        assertTrue(report.rows.single { it.label.startsWith("effective payload") }.value == null)
        assertTrue(report.limitations.contains("EXACT_EFFECTIVE_PAYLOAD_UNKNOWN"))
    }

    @Test fun dw04_future_identity_and_transform_do_not_leak_to_before_view() {
        val f = fixture(); val e = f.entities.toMutableMap()
        e["20"] = e.getValue("20").copy(identityHistory = listOf(IdentityObservation("FUTURE_REVEAL", ref(120)), IdentityObservation("FUTURE_TRANSFORM", ref(140))),
            cardId = Claim("FINAL_ID", ClaimStatus.OBSERVED, Confidence.HIGH, "Final", listOf(ref(190))))
        val result = run(f.copy(entityEpochs = listOf(EntityEpoch(0, e))))
        good(result)
        assertFalse(result.text!!.contains("FUTURE_REVEAL")); assertFalse(result.text!!.contains("FUTURE_TRANSFORM")); assertFalse(result.text!!.contains("FINAL_ID"))
    }

    @Test fun dw05_historical_selection_is_explicit_and_epoch_identity_does_not_inherit() {
        val f = fixture(); val historical = f.copy(events = f.events.map { it.copy(chronologyState = ChronologyState.HISTORICAL) } +
            event("RESET", 220, kind = "GAME_RESET", epoch = 1),
            snapshots = f.snapshots.map { it.copy(chronologyState = ChronologyState.HISTORICAL) },
            entityEpochs = f.entityEpochs + EntityEpoch(1, mapOf("20" to entity("20", 2).copy(identityHistory = listOf(IdentityObservation("LATER_EPOCH_SECRET", ref(230)))))))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(historical).status)
        val result = run(historical, selection(historical = true)); good(result)
        assertFalse(result.text!!.contains("LATER_EPOCH_SECRET"))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(events = listOf(event("A1", 100, epoch = 0), event("T1", 110, "A1", epoch = 1)))).status)
    }

    @Test fun dw06_actor_controller_is_separate_from_active_and_conflicts_are_unknown() {
        val f = fixture(); val e = f.entities.toMutableMap()
        e["20"] = e.getValue("20").copy(tagHistory = listOf(tag("20", "CONTROLLER", "2", 90)))
        val r = good(run(f.copy(entityEpochs = listOf(EntityEpoch(0, e)))))
        assertTrue(r.rows.any { it.label.contains("controller at cutoff") && it.value == "2" })
        assertTrue(r.rows.any { it.label == "turn" && it.value!!.contains("activeController=1") })
        e["20"] = e.getValue("20").copy(tagHistory = listOf(tag("20", "CONTROLLER", "1", 90), tag("20", "CONTROLLER", "2", 90)))
        val conflict = good(run(f.copy(entityEpochs = listOf(EntityEpoch(0, e)))))
        assertTrue(conflict.rows.any { it.status == ClaimStatus.CONFLICTED && it.value == null })
    }

    @Test fun dw07_generic_target_and_choice_do_not_become_selected_damage_intent() {
        val f = fixture(); val choice = FusedChoice("C1", sourceEntity = "20", submitted = ChoiceStage(listOf("30"), evidence = listOf(ref(115)), chronologyEpoch = 0))
        val r = good(run(f.copy(choices = listOf(choice))))
        assertTrue(r.rows.any { it.label == "target reference; role UNKNOWN" })
        assertTrue(r.rows.any { it.label.contains("submitted; causal link UNKNOWN") })
        assertTrue(r.rows.single { it.label.startsWith("effective payload") }.status == ClaimStatus.UNKNOWN)
    }

    @Test fun dw08_hidden_opponent_identity_is_withheld_even_if_final_or_visible() {
        val f = fixture(); val e = f.entities.toMutableMap()
        e["30"] = e.getValue("30").copy(identityHistory = listOf(IdentityObservation("OPPONENT_PRIVATE", ref(15))), visibilityHistory = listOf(ValueObservation(true, ref(16))))
        val result = run(f.copy(entityEpochs = listOf(EntityEpoch(0, e)))); good(result)
        assertFalse(result.text!!.contains("OPPONENT_PRIVATE"))
        assertTrue(result.text!!.contains("human knowledge NOT_ESTABLISHED"))
        assertTrue(result.text!!.contains("SYNTH_CARD_20"))
    }

    @Test fun dw09_nested_boundary_is_enclosing_and_delta_requires_full_baseline() {
        val f = fixture(); val delta = f.copy(snapshots = listOf(f.snapshots[0], f.snapshots[1].copy(stateMode = SnapshotStateMode.DELTA)))
        val r = good(run(delta, selection("T1")))
        assertTrue(r.limitations.contains("ONLY_ENCLOSING_ACTION_BOUNDARIES; IMMEDIATE_TRIGGER_STATE_UNKNOWN"))
        assertTrue(r.rows.any { it.label.contains("enclosing A1") })
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(snapshots = f.snapshots.map { it.copy(stateMode = SnapshotStateMode.DELTA) })).status)
    }

    @Test fun dw10_partial_block_is_incomplete_not_failed_or_zero_outcome() {
        val result = run(fixture().copy(sources = listOf(source.copy(complete = false)), snapshots = fixture().snapshots.take(1)))
        val r = good(result)
        assertEquals(DecisionWindowStatus.INCOMPLETE, result.status)
        assertTrue(r.limitations.contains("AFTER_BOUNDARY_UNKNOWN; OUTCOME_NOT_FAILURE"))
        assertTrue(r.rows.single { it.label.startsWith("effective payload") }.value == null)
    }

    @Test fun dw11_contiguous_hand_positions_do_not_prove_completeness() {
        val f = fixture(); val e = f.entities + (1..8).associate { "$it" to entity("$it", 1, "HAND", it) }
        val r = good(run(f.copy(entities = e, entityEpochs = listOf(EntityEpoch(0, e)), snapshots = listOf(snapshot("B1", 100, "BEFORE_ACTION", e), snapshot("Z1", 200, "AFTER_OUTER_ACTION", e)))))
        assertEquals(8, r.rows.count { it.section == "Before enclosing action" && it.label.startsWith("observed hand position") })
        assertTrue(r.rows.filter { it.label.startsWith("total hand") }.all { it.value == null })
        assertFalse(r.rows.any { it.value == "9" && it.label.contains("hand") })
    }

    @Test fun dw12_choice_stages_remain_separate_and_unknown_epoch_is_not_associated() {
        val f = fixture()
        fun stage(id: String, line: Int) = ChoiceStage(listOf(id), evidence = listOf(ref(line)), chronologyEpoch = 0)
        val c = FusedChoice("C1", sourceEntity = "20", offered = stage("21", 111), submitted = stage("22", 112), confirmed = stage("23", 113))
        val r = good(run(f.copy(choices = listOf(c, c.copy(id = "UNLOCATED", offered = c.offered.copy(chronologyEpoch = null), submitted = ChoiceStage(), confirmed = ChoiceStage())))))
        assertEquals(3, r.rows.count { it.label.startsWith("choice C1") })
        assertFalse(r.rows.any { it.label.contains("UNLOCATED") })
    }

    @Test fun dw13_bad_ids_cycles_hashes_games_and_sources_refuse_without_raw_authentication_claim() {
        val f = fixture()
        val variants = listOf(f.copy(events = f.events + f.events[0]),
            f.copy(events = listOf(event("A1", 100, "T1"), event("T1", 110, "A1"))),
            f.copy(sources = listOf(source.copy(artifactSha256 = "bad"))),
            f.copy(matchId = "foreign-match"), f.copy(schema = "unsupported/99"),
            f.copy(pairing = f.pairing.copy(status = PairingStatus.PENDING)),
            f.copy(events = listOf(f.events[0].copy(evidence = listOf(EvidenceRef("OTHER", sourceLine = 100))))))
        variants.forEach { assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(it).status) }
        assertEquals("NOT_RECHECKED", good(run()).rawVerification)
    }

    @Test fun dw14_input_work_output_text_and_cancellation_are_bounded() {
        val b = bytes(fixture())
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT, DecisionWindowProjector.projectBounded(b, selection(), DecisionWindowLimits(inputBytes = 10)).status)
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT, DecisionWindowProjector.projectBounded(b, selection(), DecisionWindowLimits(work = 10)).status)
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT, DecisionWindowProjector.project(("[".repeat(65) + "]".repeat(65)).toByteArray(), selection()).status)
        val clipped = DecisionWindowProjector.projectBounded(b, selection(), DecisionWindowLimits(textBytes = 1024, chain = 1, stateRows = 1))
        good(clipped); assertEquals(DecisionWindowStatus.INCOMPLETE, clipped.status); assertTrue(clipped.text!!.toByteArray().size <= 1024)
        assertTrue(clipped.text!!.contains("omitted total UNKNOWN"))
        assertEquals(DecisionWindowStatus.CANCELLED, DecisionWindowProjector.project(b, selection()) { throw CancellationException() }.status)
        val malicious = run(fixture().copy(fusionVersion = "<script>\n[link]`\u202e"))
        good(malicious); assertFalse(malicious.text!!.contains("<script>")); assertFalse(malicious.text!!.contains('\u202e'))
    }

    @Test fun dw15_older_json_stays_unchanged_and_revision_changes_report_not_game_identity() {
        val f = fixture(); val original = bytes(f); val saved = original.copyOf()
        val a = good(DecisionWindowProjector.project(original, selection()))
        val b = good(run(f.copy(revision = 2)))
        assertContentEquals(saved, original); assertNotEquals(a.key, b.key); assertEquals(a.matchId, b.matchId)
        assertTrue(a.rows.none { it.label.contains("note") })
        assertEquals(f, AppJson.decodeFromString(FusedMatch.serializer(), original.toString(Charsets.UTF_8)))
    }

    @Test fun review_nested_identity_is_retrospective_not_root_before_knowledge() {
        val f = fixture(); val entities = f.entities.toMutableMap()
        entities["20"] = entities.getValue("20").copy(identityHistory = listOf(IdentityObservation("LATER_WITHIN_ACTION", ref(105))))
        val r = good(run(f.copy(entityEpochs = listOf(EntityEpoch(0, entities)))))
        assertFalse(r.rows.any { it.section == "Before selected action" && it.value == "LATER_WITHIN_ACTION" })
        assertTrue(r.rows.any { it.section == "Retrospective context before nested event" && it.value == "LATER_WITHIN_ACTION" })
    }

    @Test fun review_duplicate_checkpoint_after_selected_prefix_is_rejected() {
        val f = fixture()
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(snapshots = f.snapshots + f.snapshots.last().copy(sequence = 300))).status)
    }

    @Test fun review_reasons_confidence_and_flat_supporting_witnesses_survive_rendering() {
        val f = fixture(); val after = f.snapshots.last(); val p = after.players.getValue(1)
        val proof = ref(180, "synthetic-health/1").copy(supportingEvidence = listOf(SupportingEvidenceRef("S1", 170, "origin")))
        val changed = after.copy(players = mapOf(1 to p.copy(remainingHealth = p.remainingHealth.copy(reason = "Auditable subtraction", evidence = listOf(proof)))))
        val result = run(f.copy(snapshots = listOf(f.snapshots.first(), changed))); val r = good(result)
        assertTrue(r.rows.any { it.reason == "Auditable subtraction" && it.confidence == Confidence.HIGH })
        assertTrue(result.text!!.contains("supporting S1:line170;role=origin"))
    }

    @Test fun review_long_rendered_reason_and_surrogates_obey_utf8_limit_and_cancellation() {
        val report = good(run())
        val huge = report.copy(rows = listOf(DecisionWindowRow("Synthetic", "Unicode", "😀".repeat(50_000), ClaimStatus.UNKNOWN,
            reason = "<".repeat(200_000))))
        var checks = 0
        val rendered = DecisionWindowRenderer.render(huge, 1024) { checks++ }
        assertTrue(rendered.truncated); assertTrue(rendered.text.toByteArray().size <= 1024); assertTrue(checks < 2000)
        assertFailsWith<CancellationException> { DecisionWindowRenderer.render(huge, 64 * 1024) { throw CancellationException() } }
    }

    @Test fun review_future_state_claim_and_foreign_epoch_history_are_refused() {
        val f = fixture(); val before = f.snapshots.first(); val p = before.players.getValue(1)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(snapshots = listOf(before.copy(players = mapOf(1 to p.copy(health = number(42, 150)))) , f.snapshots.last()))).status)
        val reset = event("R1", 220, kind = "GAME_RESET", epoch = 1)
        val next = event("A2", 240, kind = "PLAY", epoch = 1)
        val bad = f.copy(events = f.events.map { it.copy(chronologyState = ChronologyState.HISTORICAL) } + listOf(reset, next),
            entityEpochs = f.entityEpochs + EntityEpoch(1, f.entities))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(bad, selection("A2", 1)).status)
    }

    @Test fun review_expanded_delta_work_and_unsupported_arithmetic_do_not_claim_success() {
        val f = fixture(); val p = f.snapshots.last().players.getValue(1)
        val wrong = f.snapshots.last().copy(players = mapOf(1 to p.copy(remainingHealth = number(999, 180, true))))
        val r = good(run(f.copy(snapshots = listOf(f.snapshots.first(), wrong))))
        assertTrue(r.rows.any { it.label == "controller1 remainingHealth" && it.value == null })
        val many = f.copy(snapshots = f.snapshots.take(1) + (101..199).map { n -> snapshot("D$n", n, "MID", f.entities, mode = SnapshotStateMode.DELTA) } + f.snapshots.last())
        // Repeated updates cost their stored entries, not an ever-growing expanded prefix.
        good(DecisionWindowProjector.projectBounded(bytes(many), selection(), DecisionWindowLimits(work = 30_000)))
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT, DecisionWindowProjector.projectBounded(bytes(many), selection(), DecisionWindowLimits(work = 1000)).status)
    }

    @Test fun review_duplicate_json_keys_invalid_utf8_and_oversized_scalars_refuse() {
        val b = bytes(fixture()).toString(Charsets.UTF_8)
        val duplicate = b.replaceFirst("\"matchId\":\"synthetic-match\"", "\"matchId\":\"synthetic-match\",\"matchId\":\"synthetic-match\"")
        assertNotEquals(b, duplicate)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, DecisionWindowProjector.project(duplicate.toByteArray(), selection()).status)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, DecisionWindowProjector.project(byteArrayOf(0xFF.toByte()), selection()).status)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(fixture().copy(fusionVersion = "x".repeat(257))).status)
    }

    @Test fun review_epoch_one_state_cannot_reuse_pre_reset_claims() {
        val f = fixture(); val reset = event("R1", 220, kind = "GAME_RESET", epoch = 1)
        val root = event("A2", 240, kind = "PLAY", epoch = 1)
        val staleBefore = f.snapshots.first().copy(id = "B2", sequence = 240, evidence = listOf(ref(240)), chronologyEpoch = 1)
        val staleAfter = f.snapshots.last().copy(id = "Z2", sequence = 280, evidence = listOf(ref(280)), chronologyEpoch = 1)
        val bad = f.copy(events = f.events.map { it.copy(chronologyState = ChronologyState.HISTORICAL) } + listOf(reset, root),
            snapshots = f.snapshots.map { it.copy(chronologyState = ChronologyState.HISTORICAL) } + listOf(staleBefore, staleAfter),
            entityEpochs = listOf(EntityEpoch(0, f.entities), EntityEpoch(1, emptyMap())))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(bad, selection("A2", 1)).status)
    }

    @Test fun review_conflicting_same_line_outcome_is_one_conflict_not_two_transitions() {
        val f = fixture(); val e = f.entities.toMutableMap()
        e["40"] = entity("40", 2).copy(tagHistory = entity("40", 2).tagHistory + listOf(tag("40", "ZONE", "HAND", 150), tag("40", "ZONE", "GRAVEYARD", 150)))
        val after = f.snapshots.last().copy(entityTags = f.snapshots.last().entityTags + ("40" to mapOf("ZONE" to "HAND", "CONTROLLER" to "2")))
        val r = good(run(f.copy(entityEpochs = listOf(EntityEpoch(0, e)), snapshots = listOf(f.snapshots.first(), after))))
        val outcomes = r.rows.filter { it.label == "enclosing action observation; causal link UNKNOWN" }
        assertEquals(1, outcomes.size); assertEquals(ClaimStatus.CONFLICTED, outcomes.single().status)
        assertNull(outcomes.single().value); assertEquals(2, outcomes.single().alternatives.size)
        assertTrue(r.rows.any { it.section == "After enclosing action" && it.label.endsWith("entity40 ZONE") && it.status == ClaimStatus.CONFLICTED && it.alternatives.toSet() == setOf("HAND", "GRAVEYARD") })
    }

    @Test fun capacity_lexical_and_semantic_limits_remain_independent_and_enforced() {
        val b = bytes(fixture())
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT,
            DecisionWindowProjector.projectBounded(b, selection(), DecisionWindowLimits(lexicalWork = 10)).status)
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT,
            DecisionWindowProjector.projectBounded(b, selection(), DecisionWindowLimits(work = 10)).status)
        // Original bytes, not compacted or reconstructed proof. A large linear lexical scan
        // consumes the byte/lexical envelopes without exhausting semantic projection work.
        val large = ByteArray(17 * 1024 * 1024) { 32 } + b
        val result = DecisionWindowProjector.project(large, selection())
        val report = good(result)
        assertEquals(EvidenceAdapters.sha256(large), report.artifactSha256)
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT,
            DecisionWindowProjector.projectBounded(large, selection(), DecisionWindowLimits(inputBytes = large.size - 1)).status)
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT,
            DecisionWindowProjector.project(ByteArray(DecisionWindowLimits().inputBytes + 1), selection()).status)
    }

    @Test fun capacity_incremental_replay_matches_full_snapshots_and_preserves_before_copy() {
        val f = fixture()
        val delta = f.snapshots.last().copy(stateMode = SnapshotStateMode.DELTA,
            entityTags = mapOf("20" to mapOf("ZONE" to "HAND")))
        val full = delta.copy(stateMode = SnapshotStateMode.FULL,
            entityTags = f.snapshots.first().entityTags + ("20" to (f.snapshots.first().entityTags.getValue("20") + ("ZONE" to "HAND"))))
        val a = good(run(f.copy(snapshots = listOf(f.snapshots.first(), delta))))
        val b = good(run(f.copy(snapshots = listOf(f.snapshots.first(), full))))
        assertEquals(a.rows, b.rows)
        assertEquals(a.limitations, b.limitations)
        assertTrue(a.rows.any { it.section == "Before enclosing action" && it.label.endsWith("entity20 ZONE") && it.value == "PLAY" })
        assertTrue(a.rows.any { it.section == "After enclosing action" && it.label.endsWith("entity20 ZONE") && it.status == ClaimStatus.CONFLICTED })
    }

    @Test fun capacity_replay_still_rejects_cutoff_regression_and_epoch_delta() {
        val f = fixture()
        val regressed = f.snapshots.first().copy(id = "BAD", sequence = 90, phase = "MID", evidence = listOf(ref(90)))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(snapshots = listOf(f.snapshots.first(), regressed, f.snapshots.last()))).status)
        val foreign = f.snapshots.first().copy(id = "BAD", chronologyEpoch = 1, stateMode = SnapshotStateMode.DELTA)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(snapshots = listOf(f.snapshots.first(), foreign, f.snapshots.last()))).status)
    }

    @Test fun legacy_single_epoch_uses_observations_without_final_or_future_identity() {
        val f = fixture()
        val changed = f.entities.getValue("20").copy(
            cardId = Claim("FINAL_SECRET", ClaimStatus.OBSERVED, Confidence.HIGH, "Final"),
            tags = mapOf("CONTROLLER" to "2", "ZONE" to "GRAVEYARD"),
            identityHistory = listOf(IdentityObservation("FUTURE_SECRET", ref(210))),
            tagHistory = f.entities.getValue("20").tagHistory + tag("20", "CONTROLLER", "2", 150))
        val result = run(f.copy(fusionVersion = "android-r3/2", entityEpochs = emptyList(), entities = f.entities + ("20" to changed)))
        val r = good(result)
        assertTrue(r.limitations.any { it.startsWith("LEGACY_SINGLE_EPOCH_HISTORIES") })
        assertTrue(r.rows.any { it.section == "Before selected action" && it.label.contains("controller at cutoff") && it.value == "1" })
        assertTrue(r.rows.any { it.label.startsWith("enclosing action observation") && it.value?.endsWith("entity20 CONTROLLER=2") == true })
        assertFalse(result.text!!.contains("FINAL_SECRET")); assertFalse(result.text!!.contains("FUTURE_SECRET"))
    }

    @Test fun legacy_final_tags_without_history_never_supply_observations() {
        val f = fixture()
        val entities = f.entities.mapValues { (_, e) -> EntityState(e.id, tags = mapOf("CONTROLLER" to "1", "ZONE" to "HAND"),
            cardId = Claim("FINAL_SECRET", ClaimStatus.OBSERVED, Confidence.HIGH, "Final")) }
        val result = run(f.copy(fusionVersion = "android-r3/2", entityEpochs = emptyList(), entities = entities))
        val r = good(result)
        assertTrue(r.rows.filter { it.label.contains("controller at cutoff") }.all { it.status == ClaimStatus.UNKNOWN })
        assertFalse(result.text!!.contains("FINAL_SECRET"))
        assertTrue(r.rows.none { it.label.startsWith("observed hand position") })
    }

    @Test fun legacy_reset_or_unknown_producer_never_enables_fallback() {
        val f = fixture().copy(entityEpochs = emptyList())
        val unknown = good(run(f.copy(fusionVersion = "android-r3/99")))
        assertTrue(unknown.limitations.contains("ENTITY_EPOCH_ARCHIVE_UNAVAILABLE"))
        assertTrue(unknown.rows.filter { it.label.contains("controller at cutoff") }.all { it.status == ClaimStatus.UNKNOWN })
        assertEquals(DecisionWindowStatus.REFUSED_INPUT,
            run(f.copy(fusionVersion = "android-r3/2", events = f.events + event("RESET", 220, kind = "GAME_RESET"))).status)
    }

    @Test fun legacy_explicit_reset_partitions_histories_and_requires_historical_selection() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val later = f.entities.getValue("20").copy(identityHistory = f.entities.getValue("20").identityHistory +
            IdentityObservation("POST_RESET_SECRET", ref(230)), tagHistory = f.entities.getValue("20").tagHistory + tag("20", "CONTROLLER", "2", 230))
        val match = f.copy(entities = f.entities + ("20" to later), events = f.events + event("RESET", 220, kind = "GAME_RESET"))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(match).status)
        val result = run(match, selection(historical = true)); val report = good(result)
        assertEquals(ChronologyState.HISTORICAL, report.chronologyState)
        assertTrue(report.limitations.any { it.startsWith("LEGACY_EXPLICIT_RESET_EPOCHS") })
        assertFalse(result.text!!.contains("POST_RESET_SECRET"))
        assertTrue(report.rows.any { it.section == "Before selected action" && it.label.contains("controller at cutoff") && it.value == "1" })
        // Metadata incompatible with /2's absent-epoch contract is not silently normalized.
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(match.copy(events = match.events.map { it.copy(chronologyEpoch = 1) }), selection(historical = true)).status)
    }

    @Test fun legacy_invalid_history_and_future_resource_proof_still_refuse() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val bad = f.entities.getValue("20").copy(tagHistory = listOf(tag("20", "CONTROLLER", "1", 10).copy(evidence = EvidenceRef("FOREIGN", sourceLine = 10))))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(entities = f.entities + ("20" to bad))).status)
        val before = f.snapshots.first(); val p = before.players.getValue(1)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, run(f.copy(snapshots = listOf(before.copy(players = mapOf(1 to p.copy(health = number(42, 150)))), f.snapshots.last()))).status)
    }

    @Test fun session_binds_selection_and_report_to_immutable_original_bytes() {
        val original = bytes(fixture()); val saved = original.copyOf()
        val opened = DecisionWindowProjector.open(original.inputStream(), "synthetic-match")
        val session = assertNotNull(opened.session)
        assertEquals(EvidenceAdapters.sha256(saved), session.artifactSha256)
        original.fill(0)
        val page = session.page()
        assertEquals(listOf("A1", "T1"), page.actions.map { it.id })
        assertEquals(2, page.total)
        assertEquals(DecisionWindowProjector.project(saved, selection()), session.project("A1", 1))
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, session.project("FOREIGN_ACTION", 1).status)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, session.project("A1", 0).status)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, DecisionWindowProjector.open(saved.inputStream(), "foreign-match").status)
    }

    @Test fun one_decoded_session_keeps_perspectives_isolated_and_recovers_after_cancellation() {
        val original = bytes(fixture())
        val session = assertNotNull(DecisionWindowProjector.open(original.inputStream()).session)
        val first = session.project("A1", 1)
        session.project("A1", 2)
        var ticks = 0
        val cancelled = session.project("A1", 1) {
            if (++ticks == 3) throw java.util.concurrent.CancellationException()
        }
        assertEquals(DecisionWindowStatus.CANCELLED, cancelled.status)
        assertEquals(first, session.project("A1", 1))
        assertEquals(DecisionWindowProjector.project(original, selection()), first)
    }

    @Test fun session_paginates_and_filters_without_exposing_final_or_hidden_identity() {
        val session = assertNotNull(DecisionWindowProjector.open(bytes(fixture()).inputStream()).session)
        assertEquals(listOf("A1"), session.page(size = 1).actions.map { it.id })
        assertEquals(listOf("T1"), session.page(offset = 1, size = 1).actions.map { it.id })
        assertEquals(2, session.page(globalTurn = 4).total)
        assertEquals(0, session.page(globalTurn = 99).total)
        assertEquals(emptyList(), session.page(offset = 100).actions)
        assertFailsWith<IllegalArgumentException> { session.page(size = 51) }
        assertFailsWith<IllegalArgumentException> { session.page(offset = -1) }
        assertTrue(session.page().actions.all { it.sourceLine > 0 && it.epoch == 0 && !it.historical })
    }

    @Test fun session_legacy_historical_actions_require_explicit_browse_and_generation_opt_in() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val reset = f.copy(events = f.events + event("RESET", 220, kind = "GAME_RESET"))
        val session = assertNotNull(DecisionWindowProjector.open(bytes(reset).inputStream()).session)
        assertEquals(listOf("RESET"), session.page().actions.map { it.id })
        assertEquals(listOf("A1", "T1", "RESET"), session.page(includeHistorical = true).actions.map { it.id })
        assertEquals(listOf(0, 0, 1), session.page(includeHistorical = true).actions.map { it.epoch })
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, session.project("A1", 1).status)
        assertEquals(ChronologyState.HISTORICAL, good(session.project("A1", 1, true)).chronologyState)
    }

    @Test fun session_rejects_ambiguous_indexes_and_cancellation_without_partial_session() {
        val f = fixture()
        val invalid = listOf(f.copy(events = f.events + f.events.first()),
            f.copy(events = listOf(event("A1", 100, "MISSING"))),
            f.copy(pairing = f.pairing.copy(status = PairingStatus.PENDING)),
            f.copy(events = f.events.map { it.copy(chronologyState = ChronologyState.HISTORICAL) }))
        invalid.forEach {
            val result = DecisionWindowProjector.open(bytes(it).inputStream())
            assertEquals(DecisionWindowStatus.REFUSED_INPUT, result.status); assertNull(result.session)
        }
        val cancelled = DecisionWindowProjector.open(bytes(f).inputStream()) { throw CancellationException() }
        assertEquals(DecisionWindowStatus.CANCELLED, cancelled.status); assertNull(cancelled.session)
        val malformed = DecisionWindowProjector.open(byteArrayOf(0xff.toByte()).inputStream())
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, malformed.status)
    }

    @Test fun session_index_does_not_bypass_window_history_or_state_validation() {
        val f = fixture(); val e = f.entities.getValue("20").copy(tagHistory = listOf(tag("20", "CONTROLLER", "1", 10).copy(evidence = EvidenceRef("FOREIGN", sourceLine = 10))))
        val input = bytes(f.copy(entityEpochs = listOf(EntityEpoch(0, f.entities + ("20" to e)))))
        val session = assertNotNull(DecisionWindowProjector.open(input.inputStream()).session)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, session.project("A1", 1).status)
        assertTrue(session.page().actions.isNotEmpty()) // index validation is explicitly narrower
    }

    @Test fun legacy_single_epoch_unlocated_choices_disclose_coverage_without_inventing_stage_membership() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val choice = FusedChoice("LEGACY", sourceEntity = "20",
            offered = ChoiceStage(listOf("PRIVATE_OPTION"), evidence = listOf(ref(111))),
            submitted = ChoiceStage(listOf("PRIVATE_SELECTED"), evidence = listOf(ref(112))))
        val result = run(f.copy(choices = listOf(choice))); val r = good(result)
        assertEquals(DecisionWindowStatus.COMPLETE_WITH_LIMITATIONS, result.status)
        assertFalse(r.incomplete)
        assertTrue(r.limitations.contains("LEGACY_CHOICE_COVERAGE_UNKNOWN; UNLOCATED_STAGES_NOT_ASSIGNED_TO_WINDOW"))
        assertTrue(result.text!!.contains("LEGACY_CHOICE_COVERAGE_UNKNOWN"))
        assertTrue(r.rows.none { it.label.startsWith("choice ") })
        assertFalse(result.text!!.contains("PRIVATE_OPTION")); assertFalse(result.text!!.contains("PRIVATE_SELECTED"))
        assertTrue(good(run(f.copy(choices = listOf(FusedChoice("EMPTY"))))).limitations.none { it.startsWith("LEGACY_CHOICE_COVERAGE_UNKNOWN") })
    }

    @Test fun provider_stream_short_reads_match_exact_byte_report_and_leave_ownership_to_caller() {
        val original = bytes(fixture())
        var closed = false
        val stream = object : java.io.ByteArrayInputStream(original) {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = super.read(buffer, offset, minOf(length, 3))
            override fun close() { closed = true; super.close() }
        }
        val expected = DecisionWindowProjector.project(original, selection())
        val actual = DecisionWindowProjector.project(stream, selection())
        assertEquals(expected, actual)
        assertEquals(EvidenceAdapters.sha256(original), actual.report!!.artifactSha256)
        assertEquals("NOT_RECHECKED", actual.report!!.rawVerification)
        assertFalse(closed)
        stream.close(); assertTrue(closed)
    }

    @Test fun provider_stream_stops_after_one_overflow_byte_and_honors_exact_limit() {
        val original = bytes(fixture())
        val exact = DecisionWindowProjector.projectBounded(original.inputStream(), selection(), DecisionWindowLimits(inputBytes = original.size))
        good(exact)
        var consumed = 0
        val endless = object : java.io.InputStream() {
            override fun read(): Int { consumed++; return 32 }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                buffer.fill(32, offset, offset + length); consumed += length; return length
            }
        }
        val refused = DecisionWindowProjector.projectBounded(endless, selection(), DecisionWindowLimits(inputBytes = 128))
        assertEquals(DecisionWindowStatus.REFUSED_LIMIT, refused.status)
        assertNull(refused.report); assertNull(refused.text)
        assertEquals(129, consumed)
    }

    @Test fun provider_stream_cancellation_prevents_reads_or_stops_between_chunks_without_closing() {
        var reads = 0; var closed = false
        val input = object : java.io.InputStream() {
            override fun read(): Int { reads++; return 32 }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int { reads++; buffer[offset] = 32; return 1 }
            override fun close() { closed = true }
        }
        assertEquals(DecisionWindowStatus.CANCELLED, DecisionWindowProjector.project(input, selection()) { throw CancellationException() }.status)
        assertEquals(0, reads)
        var checks = 0
        val result = DecisionWindowProjector.project(input, selection()) { if (++checks == 3) throw CancellationException() }
        assertEquals(DecisionWindowStatus.CANCELLED, result.status)
        assertEquals(2, reads); assertFalse(closed)
    }

    @Test fun provider_stream_failures_are_sanitized_and_produce_no_partial_report() {
        var closed = false; var failedReads = 0
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("PRIVATE_PROVIDER_URI")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (++failedReads == 1) { buffer[offset] = 123; return 1 }
                throw java.io.IOException("PRIVATE_PROVIDER_URI")
            }
            override fun close() { closed = true }
        }
        val failed = DecisionWindowProjector.project(broken, selection())
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, failed.status)
        assertFalse(failed.reason.contains("PRIVATE_PROVIDER_URI"))
        assertNull(failed.report); assertNull(failed.text); assertFalse(closed)
        assertEquals(2, failedReads)
        var reads = 0
        val stalled = object : java.io.InputStream() {
            override fun read(): Int = error("Must not fall back to unbounded per-byte reading")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int { reads++; return 0 }
        }
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, DecisionWindowProjector.project(stalled, selection()).status)
        assertEquals(1, reads)
        assertEquals(DecisionWindowStatus.REFUSED_INPUT, DecisionWindowProjector.project(byteArrayOf(0xff.toByte()).inputStream(), selection()).status)
    }

    @Test fun legacy_choice_spanning_reset_discloses_unknown_coverage_in_both_windows() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val before = f.snapshots.first().copy(id = "B2", sequence = 240, evidence = listOf(ref(240)), players = emptyMap())
        val after = before.copy(id = "Z2", sequence = 280, phase = "AFTER_OUTER_ACTION", evidence = listOf(ref(280)))
        val choice = FusedChoice("SPANNING", sourceEntity = "20", confirmed = ChoiceStage(listOf("CROSS_RESET_SECRET"),
            evidence = listOf(ref(115), ref(250))))
        val match = f.copy(events = f.events + listOf(event("RESET", 220, kind = "GAME_RESET"), event("A2", 240, kind = "PLAY")),
            snapshots = f.snapshots + listOf(before, after), choices = listOf(choice))
        for (select in listOf(selection(historical = true), selection("A2", 1))) {
            val result = run(match, select); val r = good(result)
            assertTrue(r.limitations.contains("LEGACY_CHOICE_COVERAGE_UNKNOWN; UNLOCATED_STAGES_NOT_ASSIGNED_TO_WINDOW"))
            assertTrue(r.rows.none { it.label.startsWith("choice ") })
            assertFalse(result.text!!.contains("CROSS_RESET_SECRET"))
        }
    }

    @Test fun legacy_post_reset_never_restores_pre_reset_identity_controller_or_state() {
        val f = fixture().copy(fusionVersion = "android-r3/2", entityEpochs = emptyList())
        val before = f.snapshots.first().copy(id = "B2", sequence = 240, evidence = listOf(ref(240)), players = emptyMap())
        val after = before.copy(id = "Z2", sequence = 280, phase = "AFTER_OUTER_ACTION", evidence = listOf(ref(280)))
        val match = f.copy(events = f.events + listOf(event("RESET", 220, kind = "GAME_RESET"), event("A2", 240, kind = "PLAY")),
            snapshots = f.snapshots + listOf(before, after))
        val result = run(match, selection("A2", 1)); val r = good(result)
        assertEquals(ChronologyState.CURRENT, r.chronologyState)
        assertTrue(r.rows.filter { it.label.contains("controller at cutoff") }.all { it.status == ClaimStatus.UNKNOWN })
        assertFalse(result.text!!.contains("SYNTH_CARD_20"))
        assertTrue(r.rows.filter { it.label.endsWith("entity20 CONTROLLER") }.all { it.status == ClaimStatus.UNKNOWN })
        assertEquals(DecisionWindowStatus.REFUSED_INPUT,
            run(match.copy(snapshots = f.snapshots + listOf(before.copy(stateMode = SnapshotStateMode.DELTA), after)), selection("A2", 1)).status)
    }

    @Test fun capacity_hand_projection_retains_conflicts_cutoffs_and_original_rules() {
        val f = fixture(); val hand = entity("40", 1, "HAND", 1).copy(tagHistory = entity("40", 1, "HAND", 1).tagHistory +
            tag("40", "ZONE_POSITION", "2", 12) + tag("40", "ZONE", "GRAVEYARD", 210))
        val entities = f.entities + ("40" to hand)
        val before = snapshot("B1", 100, "BEFORE_ACTION", entities).copy(entityTags = f.snapshots.first().entityTags +
            ("40" to mapOf("CONTROLLER" to "1", "ZONE" to "HAND", "ZONE_POSITION" to "1")))
        val match = f.copy(entities = entities, entityEpochs = listOf(EntityEpoch(0, entities)), snapshots = listOf(before, before.copy(id = "Z1", sequence = 200, phase = "AFTER_OUTER_ACTION", evidence = listOf(ref(200)))))
        val expected = DecisionHandProjector.project(match, "B1", setOf(1))
        assertTrue(expected.hands.single().slots.isEmpty())
        val r = good(run(match))
        assertTrue(r.rows.none { it.label.startsWith("observed hand position") })
        assertTrue(r.limitations.contains("HAND_SLOT_PROVENANCE_UNESTABLISHED"))
    }
}
