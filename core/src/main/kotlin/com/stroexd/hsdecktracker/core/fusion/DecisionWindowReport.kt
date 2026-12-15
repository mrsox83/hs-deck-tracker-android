package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.io.IOException
import java.io.InputStream

/** In-memory consumer only. No FusedMatch schema, importer, journal or file-writing changes. */
data class DecisionWindowSelection(
    val matchId: String,
    val actionId: String,
    val epoch: Int,
    /** Explicit requested perspective, not an inferred player identity or certified audience. */
    val playerController: Int,
    val allowHistorical: Boolean = false,
)

enum class DecisionWindowStatus { COMPLETE_WITH_LIMITATIONS, INCOMPLETE, REFUSED_INPUT, REFUSED_LIMIT, CANCELLED }

data class DecisionWindowRow(
    val section: String,
    val label: String,
    val value: String?,
    val status: ClaimStatus,
    val evidence: List<EvidenceRef> = emptyList(),
    val eventOrCheckpoint: String? = null,
    val reason: String = "Source-derived export observation; raw not rechecked",
    val confidence: Confidence = Confidence.LOW,
    val alternatives: List<String> = emptyList(),
)

data class DecisionWindowReport(
    val key: String,
    val matchId: String,
    val revision: Int,
    val artifactSha256: String,
    val producer: String,
    val selection: DecisionWindowSelection,
    val sources: List<FusionSource>,
    val rows: List<DecisionWindowRow>,
    val limitations: List<String>,
    val chronologyState: ChronologyState,
    val incomplete: Boolean,
    val rawVerification: String = "NOT_RECHECKED",
)

data class DecisionWindowResult(
    val status: DecisionWindowStatus,
    val reason: String,
    val report: DecisionWindowReport? = null,
    val text: String? = null,
)

/** Independent input/lexical and semantic-work ceilings; lower budgets support boundary tests. */
internal data class DecisionWindowLimits(
    // Same envelope as opt-in transport, without depending on that queued helper.
    val inputBytes: Int = 32 * 1024 * 1024,
    val lexicalWork: Int = 4_000_000,
    val work: Int = 250_000,
    val events: Int = 100_000,
    val entities: Int = 10_000,
    val snapshots: Int = 10_000,
    val chain: Int = 256,
    val relevantEntities: Int = 64,
    val stateRows: Int = 256,
    val textBytes: Int = 64 * 1024,
)

object DecisionWindowProjector {
    const val CONTRACT = "decision-window/1"
    private val json = Json(AppJson) { isLenient = false; coerceInputValues = false }

    /** Caller closes the stream. Holds one immutable bounded artifact for browsing and
     * generation, so a later file replacement cannot change the selected report's input. */
    fun open(input: InputStream, expectedMatchId: String? = null, check: () -> Unit = {}): DecisionWindowOpenResult = try {
        val limits = DecisionWindowLimits()
        val (copy, match) = decodeOriginal(FusionTransportIO.read(input, limits.inputBytes, check), limits, check)
        inputCheck(expectedMatchId == null || match.matchId == expectedMatchId, "MATCH_ID_MISMATCH", "Open the matching saved game; export the original and troubleshooting bundle for review.")
        val adapter = Adapter(match, DecisionWindowSelection(match.matchId, "", 0, 1), limits, Budget(limits.work, check))
        val actions = adapter.actionIndex()
        val hash = sha(copy)
        DecisionWindowOpenResult(DecisionWindowStatus.COMPLETE_WITH_LIMITATIONS,
            "Action index only; each selected window is validated on generation. Raw sources NOT_RECHECKED",
            DecisionWindowSession(match, match.matchId, hash, actions, adapter.controllerIndex()))
    } catch (_: CancellationException) {
        DecisionWindowOpenResult(DecisionWindowStatus.CANCELLED, "Cancelled")
    } catch (_: Limit) {
        DecisionWindowOpenResult(DecisionWindowStatus.REFUSED_LIMIT, "Saved artifact exceeds browsing limits")
    } catch (failure: FusionTransportException) {
        DecisionWindowOpenResult(if (failure.failure == FusionTransportFailure.LIMIT) DecisionWindowStatus.REFUSED_LIMIT
            else DecisionWindowStatus.REFUSED_INPUT, "Saved artifact is too large or unsupported")
    } catch (_: IOException) {
        DecisionWindowOpenResult(DecisionWindowStatus.REFUSED_INPUT, "Saved artifact could not be read")
    } catch (failure: InputFault) {
        DecisionWindowOpenResult(DecisionWindowStatus.REFUSED_INPUT, failure.message.orEmpty())
    } catch (_: IllegalArgumentException) {
        DecisionWindowOpenResult(DecisionWindowStatus.REFUSED_INPUT, "INPUT_VALIDATION_FAILED. Keep the original and export troubleshooting evidence for review. No decision report was certified. NOT_RECHECKED is a separate raw-source disclosure.")
    }

    private fun decodeOriginal(bytes: ByteArray, limits: DecisionWindowLimits, check: () -> Unit): Pair<ByteArray, FusedMatch> {
        limit(bytes.size <= limits.inputBytes)
        val copy = bytes.copyOf()
        preflight(copy, Budget(limits.lexicalWork, check))
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(copy)).toString()
        return copy to json.decodeFromString(FusedMatch.serializer(), text)
    }

    /** Hashes and decodes the same private byte snapshot. Never authenticates declared raw hashes. */
    fun project(bytes: ByteArray, selection: DecisionWindowSelection, check: () -> Unit = {}): DecisionWindowResult =
        projectBounded(bytes, selection, DecisionWindowLimits(), check)

    /** Foreground/provider integration boundary. Reads at most the fixed byte envelope
     * plus one overflow byte before projection; caller owns and closes the stream.
     * This buffers bounded original bytes, not a streaming decoder or raw authentication.
     * Cancellation is checked between reads; blocking provider I/O still needs caller
     * lifecycle/dispatcher management. No artifact, repository or destination is written. */
    fun project(input: InputStream, selection: DecisionWindowSelection, check: () -> Unit = {}): DecisionWindowResult =
        projectBounded(input, selection, DecisionWindowLimits(), check)

    internal fun projectBounded(input: InputStream, selection: DecisionWindowSelection,
        limits: DecisionWindowLimits, check: () -> Unit = {}): DecisionWindowResult = try {
        projectBounded(FusionTransportIO.read(input, limits.inputBytes, check), selection, limits, check)
    } catch (_: CancellationException) {
        DecisionWindowResult(DecisionWindowStatus.CANCELLED, "Cancelled")
    } catch (failure: FusionTransportException) {
        DecisionWindowResult(if (failure.failure == FusionTransportFailure.LIMIT) DecisionWindowStatus.REFUSED_LIMIT
            else DecisionWindowStatus.REFUSED_INPUT, "Input stream exceeds report envelope or is unsupported")
    } catch (_: IOException) {
        DecisionWindowResult(DecisionWindowStatus.REFUSED_INPUT, "Input stream could not be read")
    } catch (_: IllegalArgumentException) {
        DecisionWindowResult(DecisionWindowStatus.REFUSED_INPUT, "Input stream is unsupported or made no progress")
    }

    internal fun projectBounded(bytes: ByteArray, selection: DecisionWindowSelection,
        limits: DecisionWindowLimits, check: () -> Unit = {}): DecisionWindowResult {
        return guardedProjection(selection, limits, check) {
            val (copy, match) = decodeOriginal(bytes, limits, check)
            match to sha(copy)
        }
    }

    // Reuse only the private snapshot decoded and hashed by open(). Every view
    // still gets its own validation, budget, adapter, renderer and cancellation.
    internal fun projectDecoded(match: FusedMatch, hash: String, selection: DecisionWindowSelection,
        check: () -> Unit): DecisionWindowResult =
        guardedProjection(selection, DecisionWindowLimits(), check) { match to hash }

    private fun guardedProjection(selection: DecisionWindowSelection, limits: DecisionWindowLimits,
        check: () -> Unit, input: () -> Pair<FusedMatch, String>): DecisionWindowResult {
        return try {
            check()
            val budget = Budget(limits.work, check)
            val (match, hash) = input()
            val adapter = Adapter(match, selection, limits, budget)
            val report = adapter.build(hash)
            val rendered = DecisionWindowRenderer.render(report, limits.textBytes, check)
            val incomplete = adapter.incomplete || rendered.truncated
            DecisionWindowResult(if (incomplete) DecisionWindowStatus.INCOMPLETE else DecisionWindowStatus.COMPLETE_WITH_LIMITATIONS,
                if (incomplete) "Bounded or partial report; omitted totals may be UNKNOWN" else "Export-derived observations only; raw sources NOT_RECHECKED",
                report, rendered.text)
        } catch (_: CancellationException) {
            DecisionWindowResult(DecisionWindowStatus.CANCELLED, "Cancelled")
        } catch (_: Limit) {
            DecisionWindowResult(DecisionWindowStatus.REFUSED_LIMIT, "Input or prerequisite work exceeds report budget")
        } catch (_: CharacterCodingException) {
            DecisionWindowResult(DecisionWindowStatus.REFUSED_INPUT, "Input is not valid UTF-8")
        } catch (failure: InputFault) {
            DecisionWindowResult(DecisionWindowStatus.REFUSED_INPUT, failure.message.orEmpty())
        } catch (_: IllegalArgumentException) {
            // Never echo input text, raw paths or decoder exception messages.
            DecisionWindowResult(DecisionWindowStatus.REFUSED_INPUT, "WINDOW_VALIDATION_FAILED. Keep the original export and raw-log troubleshooting bundle for review; no decision report was certified. NOT_RECHECKED is separate from this refusal.")
        }
    }

    private class InputFault(code: String, recovery: String) : IllegalArgumentException("$code. $recovery Raw verification NOT_RECHECKED is a separate disclosure, not this refusal's cause.")
    private fun inputCheck(ok: Boolean, code: String, recovery: String) { if (!ok) throw InputFault(code, recovery) }
    private class Limit : IllegalArgumentException()
    private fun limit(ok: Boolean) { if (!ok) throw Limit() }
    private class Budget(private var left: Int, val check: () -> Unit) {
        fun use(count: Int = 1) { check(); limit(count >= 0 && count <= left); left -= count }
    }

    private fun preflight(bytes: ByteArray, budget: Budget) {
        data class Frame(val objectMode: Boolean, var keyExpected: Boolean = true, val keys: MutableSet<String> = hashSetOf())
        val stack = mutableListOf<Frame>()
        var depth = 0
        var quoted = false
        var escaped = false
        var stringStart = 0
        bytes.forEachIndexed { index, byte ->
            if (index % 1024 == 0) budget.use()
            val c = byte.toInt().toChar()
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') {
                    quoted = false
                    val frame = stack.lastOrNull()
                    if (frame?.objectMode == true && frame.keyExpected) {
                        // Duplicate map keys would otherwise disappear during JSON decoding.
                        limit(index - stringStart <= 1538) // accommodates escaped 256-character keys
                        val key = json.decodeFromString(String.serializer(), bytes.copyOfRange(stringStart, index + 1).toString(Charsets.UTF_8))
                        inputCheck(key.length <= 256 && frame.keys.add(key), "AMBIGUOUS_JSON_KEYS", "Keep the original export for troubleshooting; do not repair or remove fields by hand.")
                        frame.keyExpected = false
                    }
                }
            } else when (c) {
                '"' -> { quoted = true; stringStart = index; budget.use() }
                '{', '[' -> { depth++; limit(depth <= 64); budget.use(); stack += Frame(c == '{') }
                '}', ']' -> { depth--; require(depth >= 0); stack.removeAt(stack.lastIndex) }
                ',' -> { budget.use(); stack.lastOrNull()?.let { if (it.objectMode) it.keyExpected = true } }
            }
        }
        require(!quoted && depth == 0)
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class Adapter(input: FusedMatch, val selected: DecisionWindowSelection,
        val limits: DecisionWindowLimits, val budget: Budget) {
        private var match = input
        private var legacyArchive: Map<String, EntityState>? = null
        val sources = linkedMapOf<String, FusionSource>()
        val events = linkedMapOf<String, CanonicalEvent>()
        val locations = mutableMapOf<String, Pair<String, Int>>()
        val rows = mutableListOf<DecisionWindowRow>()
        val warnings = linkedSetOf("SOURCE_DERIVED_EXPORT_NOT_RAW_AUTHENTICATED", "HUMAN_DECISION_TIME_KNOWLEDGE_NOT_ESTABLISHED",
            "EXACT_EFFECTIVE_PAYLOAD_UNKNOWN", "SELECTED_INTENT_AND_CAUSAL_MECHANISM_NOT_INFERRED", "HAND_COMPLETENESS_UNKNOWN")
        var incomplete = false
        lateinit var incorporated: Set<String>
        lateinit var archive: Map<String, EntityState>
        lateinit var root: CanonicalEvent
        lateinit var at: Pair<String, Int>
        private var stateCount = 0
        private var epochStart = 1
        private var epochEnd = Int.MAX_VALUE

        private fun validateIndex(histories: Boolean = true) {
            inputCheck(match.schema == FUSION_SCHEMA, "UNSUPPORTED_FUSION_SCHEMA", "Use the preserved original export and a compatible reader; do not edit its schema.")
            inputCheck(match.pairing.status == PairingStatus.ACCEPTED, "PAIRING_NOT_ACCEPTED", "Use manual session review or export raw logs/troubleshooting; no decision evidence is certified.")
            inputCheck(match.matchId == selected.matchId && match.matchId.isNotBlank(), "MATCH_ID_MISMATCH", "Open the matching saved game and preserve the original export for review.")
            inputCheck(match.revision > 0, "INVALID_REVISION", "Keep the original export and include troubleshooting evidence.")
            short(match.matchId); short(match.fusionVersion); short(selected.actionId)
            require(selected.epoch >= 0 && selected.playerController > 0)
            limit(match.events.size <= limits.events && match.entities.size <= limits.entities && match.snapshots.size <= limits.snapshots)
            match.sources.forEach { source ->
                budget.use()
                short(source.id)
                inputCheck(source.id.isNotBlank() && source.artifactSha256.matches(Regex("[0-9a-f]{64}")), "INVALID_SOURCE_REFERENCE", "Export the preserved original and troubleshooting evidence; declared provenance cannot be used.")
                inputCheck(sources.put(source.id, source) == null, "DUPLICATE_SOURCE_ID", "Use manual evidence review; preserve both original inputs.")
            }
            val accepted = sources[match.pairing.acceptedSourceId] ?: throw InputFault("ACCEPTED_SOURCE_MISSING", "Export the original and troubleshooting evidence; do not select a substitute source.")
            require(accepted.type == SourceType.ANDROID_POWER_EVIDENCE || accepted.type == SourceType.DERIVED_FUSION)
            incorporated = (listOf(accepted.id) + accepted.parentSourceIds).toSet()
            require(incorporated.all { it in sources })
            if (incorporated.any { sources.getValue(it).complete != true }) { incomplete = true; warnings += "SOURCE_COMPLETENESS_NOT_ESTABLISHED" }
            legacyView(histories)
            var sequence = -1
            val lastBySource = mutableMapOf<String, Pair<Int, Int>>()
            match.events.forEach { event ->
                budget.use()
                short(event.id); short(event.kind); event.actorEntityId?.let(::short); event.targetEntityId?.let(::short)
                require(event.id.isNotBlank() && events.put(event.id, event) == null && event.sequence > sequence)
                sequence = event.sequence
                require(event.chronologyEpoch >= 0 && event.sourceSequence >= 0)
                require(event.activeController == null || event.activeController > 0)
                require(event.rawTurn == null || event.rawTurn >= 0)
                require(event.playerTurnIndex == null || event.playerTurnIndex >= 0)
                val loc = location(event.evidence)
                val prior = lastBySource[loc.first]
                require(prior == null || (event.sourceSequence > prior.first && loc.second >= prior.second))
                lastBySource[loc.first] = event.sourceSequence to loc.second
                locations[event.id] = loc
                event.parentEventId?.let { parent ->
                    val p = events[parent] ?: errorInput()
                    require(p !== event && p.chronologyEpoch == event.chronologyEpoch && p.sourceSequence < event.sourceSequence)
                    require(locations.getValue(parent).first == loc.first)
                }
            }
            if (histories) {
                root = events[selected.actionId] ?: errorInput()
                require(root.chronologyEpoch == selected.epoch)
                if (root.chronologyState == ChronologyState.HISTORICAL) require(selected.allowHistorical)
                at = locations.getValue(root.id)
            }
            val finalEpoch = match.events.maxOfOrNull { budget.use(); it.chronologyEpoch } ?: 0
            match.events.forEach { event ->
                budget.use()
                require(event.chronologyState == if (event.chronologyEpoch < finalEpoch) ChronologyState.HISTORICAL else ChronologyState.CURRENT)
                if (histories) {
                    if (event.chronologyEpoch == selected.epoch && event.kind == "GAME_RESET" && locations.getValue(event.id).first == at.first)
                        epochStart = locations.getValue(event.id).second
                    if (event.chronologyEpoch > selected.epoch && locations.getValue(event.id).first == at.first)
                        epochEnd = minOf(epochEnd, locations.getValue(event.id).second - 1)
                }
            }
            if (histories) require(selected.epoch == 0 || epochStart > 1)
        }

        fun controllerIndex(): List<Int> {
            val ids = sortedSetOf<Int>()
            match.snapshots.forEach { snapshot ->
                budget.use()
                snapshot.players.keys.forEach { budget.use(); if (it > 0) ids += it }
            }
            match.events.forEach { budget.use(); it.activeController?.takeIf { id -> id > 0 }?.let { id -> ids += id } }
            // Source numeric perspectives only. Never map these to a human, class or turn parity.
            return if (ids.size in 1..2) ids.toList() else emptyList()
        }

        fun actionIndex(): List<DecisionWindowAction> {
            validateIndex(histories = false)
            return events.values.map { e ->
                budget.use()
                DecisionWindowAction(e.id, e.chronologyEpoch, e.chronologyState == ChronologyState.HISTORICAL,
                      e.kind, e.rawTurn, locations.getValue(e.id).second, e.parentEventId)
            }
        }

        fun build(hash: String): DecisionWindowReport {
            validateIndex()
            val archives = match.entityEpochs.filter { budget.use(); it.chronologyEpoch == selected.epoch }
            require(archives.size <= 1)
            archive = archives.singleOrNull()?.entities.orEmpty()
            if (archives.isEmpty()) legacyArchive?.let { archive = it }
            limit(archive.size <= limits.entities)
            if (archives.isEmpty() && archive.isEmpty()) warnings += "ENTITY_EPOCH_ARCHIVE_UNAVAILABLE"
            validateHistories()
            // Root and descendants only. Earlier-parent validation above makes this linear, cycle-free.
            val included = hashSetOf(root.id)
            val chain = mutableListOf(root)
            match.events.forEach { event ->
                budget.use()
                if (event.id != root.id && event.parentEventId in included) {
                    included += event.id
                    if (chain.size < limits.chain) chain += event else { incomplete = true; warnings += "CHAIN_OUTPUT_LIMIT; OMITTED_TOTAL_UNKNOWN" }
                }
            }
            val relevant = linkedSetOf<String>()
            chain.forEach { event ->
                budget.use()
                row("Observed action and nested events", "event", "${event.id} kind=${event.kind} parent=${event.parentEventId ?: "NONE"}; RECORDED_CONTAINMENT, not proven causality",
                    ClaimStatus.OBSERVED, event.evidence, event.id)
                row("Observed action and nested events", "turn", "global=${event.rawTurn ?: "UNKNOWN"}; player=${event.playerTurnIndex ?: "UNKNOWN"}; activeController=${event.activeController ?: "UNKNOWN"}",
                    ClaimStatus.OBSERVED, event.evidence, event.id)
                for ((role, id) in listOf("actor" to event.actorEntityId, "target reference; role UNKNOWN" to event.targetEntityId)) {
                    if (id == null) row("Observed action and nested events", role, null, ClaimStatus.UNKNOWN, eventId = event.id)
                    else {
                        if (id !in relevant && relevant.size >= limits.relevantEntities) { incomplete = true; warnings += "ENTITY_OUTPUT_LIMIT"; continue }
                        relevant += id
                        row("Observed action and nested events", role, entityKey(id), ClaimStatus.OBSERVED, event.evidence, event.id)
                        val loc = locations.getValue(event.id)
                        entityAt(id, loc.second - 1, if (event.id == root.id) "Before selected action" else "Retrospective context before nested event", event.id)
                    }
                }
            }
            val outer = outer(root)
            val boundaries = boundaries(outer)
            // Consequences can affect entities never named as a canonical block actor/target.
            // Discover only bounded in-window raw tag observations, never infer their mechanism.
            boundaries.second?.let { after ->
                val end = location(after.evidence)
                val start = locations.getValue(outer.id)
                archive.forEach { (id, entity) ->
                    budget.use()
                    val affected = entity.tagHistory.any { tag ->
                        budget.use()
                        tag.evidence.sourceId == start.first && tag.sourceLine in (start.second + 1)..end.second && tag.name in outcomeTags
                    }
                    if (affected && id !in relevant) {
                        if (relevant.size < limits.relevantEntities) relevant += id
                        else { incomplete = true; warnings += "AFFECTED_ENTITY_OUTPUT_LIMIT; OMITTED_TOTAL_UNKNOWN" }
                    }
                }
            }
            if (outer.id != root.id) warnings += "ONLY_ENCLOSING_ACTION_BOUNDARIES; IMMEDIATE_TRIGGER_STATE_UNKNOWN"
            boundaries.first?.let { state(it, "Before enclosing action", relevant) } ?: run { warnings += "BEFORE_BOUNDARY_UNKNOWN"; incomplete = true }
            boundaries.second?.let { state(it, "After enclosing action", relevant) } ?: run { warnings += "AFTER_BOUNDARY_UNKNOWN; OUTCOME_NOT_FAILURE"; incomplete = true }
            outcomes(outer, boundaries.second, relevant)
            choices(included, boundaries.second)
            row("Observed outcomes", "effective payload / selected intent / success or failure reason", null, ClaimStatus.UNKNOWN, eventId = root.id)
            return DecisionWindowReport(sha("$CONTRACT|$hash|${selected.epoch}|${selected.actionId}|${selected.playerController}".toByteArray()),
                match.matchId, match.revision, hash, match.fusionVersion, selected, incorporated.sorted().map { sources.getValue(it) }, rows, warnings.toList(), root.chronologyState, incomplete)
        }

        private fun errorInput(): Nothing = throw IllegalArgumentException()
        private fun short(text: String) { require(text.length <= 256) }

        /** /2 has no epoch wire fields. Explicit GAME_RESET line boundaries are sufficient
         * to partition observations, never to infer restored identity/state. This view is
         * private to the report; the artifact, hash and serialized schema remain unchanged. */
        private fun legacyView(histories: Boolean) {
            if (match.fusionVersion != "android-r3/2" || match.entityEpochs.isNotEmpty()) return
            // Legacy choice stages can aggregate observations across a reset. A source
            // line on one witness cannot locate the entire offered/submitted/confirmed
            // stage. Disclose this unavailable coverage without assigning an epoch or
            // presenting its options as belonging to the selected decision window.
            match.choices.forEach { choice ->
                budget.use()
                for (stage in listOf(choice.offered, choice.submitted, choice.confirmed)) {
                    budget.use()
                    if (stage.chronologyEpoch == null && (stage.entityRefs.isNotEmpty() || stage.evidence.isNotEmpty()))
                        warnings += "LEGACY_CHOICE_COVERAGE_UNKNOWN; UNLOCATED_STAGES_NOT_ASSIGNED_TO_WINDOW"
                }
            }
            require(match.events.all { budget.use(); it.chronologyEpoch == 0 && it.chronologyState == ChronologyState.CURRENT })
            require(match.snapshots.all { budget.use(); it.chronologyEpoch == 0 && it.chronologyState == ChronologyState.CURRENT })
            val accepted = match.pairing.acceptedSourceId
            fun line(refs: List<EvidenceRef>): Int {
                val loc = location(refs)
                require(loc.first == accepted)
                return loc.second
            }
            val resets = match.events.filter { budget.use(); it.kind == "GAME_RESET" }.map { line(it.evidence) }
            require(resets.zipWithNext().all { (a, b) -> budget.use(); a < b })
            fun epoch(at: Int): Int {
                var low = 0; var high = resets.size
                while (low < high) { budget.use(); val mid = (low + high) ushr 1; if (resets[mid] <= at) low = mid + 1 else high = mid }
                return low
            }
            fun chronology(n: Int) = if (n < resets.size) ChronologyState.HISTORICAL else ChronologyState.CURRENT
            match = match.copy(events = match.events.map { e ->
                budget.use(); val n = epoch(line(e.evidence)); e.copy(chronologyEpoch = n, chronologyState = chronology(n))
            }, snapshots = match.snapshots.map { s ->
                budget.use(); val n = epoch(line(s.evidence)); s.copy(chronologyEpoch = n, chronologyState = chronology(n))
            })
            require(selected.epoch in 0..resets.size)
            if (!histories) return
            fun inEpoch(evidence: EvidenceRef): Boolean {
                ref(evidence)
                require(evidence.sourceId == accepted)
                // A delayed derivation cannot import a witness from another reset epoch.
                val n = epoch(evidence.sourceLine!!)
                evidence.supportingEvidence.forEach { budget.use(); require(epoch(it.sourceLine) == n) }
                return n == selected.epoch
            }
            legacyArchive = match.entities.mapValues { (_, e) ->
                budget.use()
                // Validate every legacy history reference before selecting an epoch. A bad
                // foreign/future witness is not silently discarded by the adapter.
                e.copy(tagHistory = e.tagHistory.filter { tag ->
                    budget.use(); short(tag.name); short(tag.value)
                    require(tag.sourceLine > 0 && tag.sourceLine == tag.evidence.sourceLine)
                    inEpoch(tag.evidence)
                }, identityHistory = e.identityHistory.filter { budget.use(); short(it.cardId); inEpoch(it.evidence) },
                    controllerHistory = e.controllerHistory.filter { budget.use(); inEpoch(it.evidence) })
            }
            warnings += if (resets.isEmpty()) "LEGACY_SINGLE_EPOCH_HISTORIES; FINAL_ENTITY_VALUES_NOT_USED"
                else "LEGACY_EXPLICIT_RESET_EPOCHS; NO_RESTORATION_INFERRED; FINAL_ENTITY_VALUES_NOT_USED"
        }
        private fun row(section: String, label: String, value: String?, status: ClaimStatus,
            refs: List<EvidenceRef> = emptyList(), eventId: String? = null,
            reason: String = "Source-derived export observation; raw not rechecked", confidence: Confidence = Confidence.LOW,
            alternatives: List<String> = emptyList()) {
            budget.use()
            if (rows.size >= 4096) { incomplete = true; warnings += "ROW_OUTPUT_LIMIT; OMITTED_TOTAL_UNKNOWN"; return }
            rows += DecisionWindowRow(section, label, value, status, refs.distinct(), eventId, reason, confidence, alternatives)
        }

        private fun ref(ref: EvidenceRef) {
            budget.use()
            val source = sources[ref.sourceId] ?: errorInput()
            ref.rule?.let(::short)
            require(ref.sourceId in incorporated)
            // The selected Power view uses line evidence. Arbitrary JSON pointers cannot certify it.
            require((ref.sourceLine ?: 0) > 0)
            require(source.sourceLineStart == null || ref.sourceLine!! >= source.sourceLineStart)
            require(source.sourceLineEnd == null || ref.sourceLine!! <= source.sourceLineEnd)
            ref.supportingEvidence.forEach { witness ->
                budget.use(); require(witness.sourceId == ref.sourceId && witness.sourceLine in 1..ref.sourceLine!!)
            }
        }

        private fun location(refs: List<EvidenceRef>): Pair<String, Int> {
            require(refs.isNotEmpty())
            refs.forEach(::ref)
            return refs.map { it.sourceId to it.sourceLine!! }.distinct().singleOrNull() ?: errorInput()
        }

        private fun validateHistories() {
            archive.forEach { (id, entity) ->
                budget.use(); short(id); require(entity.id == id)
                fun epochRef(evidence: EvidenceRef) {
                    ref(evidence)
                    if (evidence.sourceId == at.first) require(evidence.sourceLine!! in epochStart..epochEnd)
                    evidence.supportingEvidence.forEach { witness -> budget.use(); if (witness.sourceId == at.first) require(witness.sourceLine in epochStart..epochEnd) }
                }
                entity.tagHistory.forEach { tag -> budget.use(); short(tag.name); short(tag.value); epochRef(tag.evidence); require(tag.sourceLine == tag.evidence.sourceLine && tag.sourceLine > 0) }
                entity.identityHistory.forEach { budget.use(); short(it.cardId); epochRef(it.evidence) }
                entity.controllerHistory.forEach { budget.use(); epochRef(it.evidence) }
                // Other histories are not used to establish truth here, but still charge their size.
                budget.use(entity.zoneHistory.size + entity.positionHistory.size + entity.visibilityHistory.size + entity.aliasHistory.size)
            }
        }

        private fun entityKey(id: String) = "${at.first}/epoch${selected.epoch}/entity$id"

        private fun entityAt(id: String, cutoff: Int, section: String, eventId: String) {
            val entity = archive[id]
            val tags = entity?.tagHistory.orEmpty().filter { budget.use(); it.evidence.sourceId == at.first && it.sourceLine <= cutoff }
            val controllers = tags.filter { it.name == "CONTROLLER" }
            val max = controllers.maxOfOrNull { it.sourceLine }
            val latest = controllers.filter { it.sourceLine == max }
            val values = latest.map { it.value }.distinct()
            val status = when (values.size) { 0 -> ClaimStatus.UNKNOWN; 1 -> ClaimStatus.OBSERVED; else -> ClaimStatus.CONFLICTED }
            row(section, "${entityKey(id)} controller at cutoff $cutoff", values.singleOrNull(), status, latest.map { it.evidence }, eventId,
                alternatives = if (values.size > 1) values else emptyList())
            val identities = entity?.identityHistory.orEmpty().filter { budget.use(); it.evidence.sourceId == at.first && it.evidence.sourceLine!! <= cutoff }
            val newest = identities.maxOfOrNull { it.evidence.sourceLine!! }
            val ids = identities.filter { it.evidence.sourceLine == newest }
            val distinct = ids.map { it.cardId }.distinct()
            val own = values.singleOrNull()?.toIntOrNull() == selected.playerController
            row(section, "${entityKey(id)} source-known identity; human knowledge NOT_ESTABLISHED",
                if (own) distinct.singleOrNull() else null,
                if (own && distinct.size == 1) ClaimStatus.OBSERVED else if (own && distinct.size > 1) ClaimStatus.CONFLICTED else ClaimStatus.UNKNOWN,
                if (own) ids.map { it.evidence } else emptyList(), eventId,
                alternatives = if (own && distinct.size > 1) distinct else emptyList())
        }

        private fun outer(event: CanonicalEvent): CanonicalEvent {
            var current = event
            while (current.parentEventId != null) { budget.use(); current = events.getValue(current.parentEventId!!) }
            return current
        }

        private fun boundaries(outer: CanonicalEvent): Pair<FusionSnapshot?, FusionSnapshot?> {
            val loc = locations.getValue(outer.id)
            val before = mutableListOf<FusionSnapshot>()
            val after = mutableListOf<FusionSnapshot>()
            val next = match.events.firstOrNull { budget.use(); it.parentEventId == null && it.sourceSequence > outer.sourceSequence && locations[it.id]?.first == loc.first }
            val nextLine = next?.let { locations.getValue(it.id).second } ?: Int.MAX_VALUE
            val seenIds = hashSetOf<String>()
            match.snapshots.forEach { snap ->
                budget.use()
                short(snap.id); require(seenIds.add(snap.id))
                if (snap.chronologyEpoch != outer.chronologyEpoch) return@forEach
                val here = location(snap.evidence)
                if (here.first != loc.first) return@forEach
                require(here.second in epochStart..epochEnd)
                if (snap.phase == "BEFORE_ACTION" && snap.sequence == outer.sourceSequence && here.second == loc.second) before += snap
                if (snap.phase == "AFTER_OUTER_ACTION" && snap.sequence > outer.sourceSequence && here.second in (loc.second + 1) until nextLine) after += snap
            }
            require(before.size <= 1 && after.size <= 1)
            if (before.singleOrNull()?.unresolvedBlock == true || after.singleOrNull()?.unresolvedBlock == true) {
                warnings += "UNRESOLVED_BLOCK"; return null to null
            }
            return before.singleOrNull() to after.singleOrNull()
        }

        private val materializedStates = mutableMapOf<String, FusionSnapshot>()

        /** One mutable replay, copying only the two requested boundaries. Charge stored rows
         * and actual copies, not a growing hypothetical expanded prefix at every DELTA. */
        private fun materializeBoundaries() {
            val pair = boundaries(outer(root))
            val requested = listOfNotNull(pair.first, pair.second).map { it.id }.toSet()
            if (requested.isEmpty()) return
            var previous: FusionSnapshot? = null
            var previousAt: Pair<String, Int>? = null
            val tags = linkedMapOf<String, MutableMap<String, String>>()
            val counters = linkedMapOf<String, MutableMap<String, Claim<Int>>>()
            val players = linkedMapOf<Int, PlayerSnapshot>()
            val quests = linkedMapOf<String, QuestSnapshot>()
            fun <K, V> merge(target: MutableMap<K, MutableMap<String, V>>, changes: Map<K, Map<String, V>>) {
                for ((id, values) in changes) {
                    budget.use()
                    val entry = target.getOrPut(id) { linkedMapOf() }
                    for ((key, value) in values) { budget.use(); entry[key] = value }
                }
            }
            fun <K, V> freeze(input: Map<K, Map<String, V>>): Map<K, Map<String, V>> = input.mapValues { (_, values) ->
                budget.use(); values.mapValues { (_, value) -> budget.use(); value }
            }
            for (snap in match.snapshots) {
                budget.use()
                val loc = location(snap.evidence)
                val prior = previous
                inputCheck(prior != null || snap.stateMode == SnapshotStateMode.FULL, "DELTA_BASE_UNAVAILABLE", "This saved snapshot chain has no FULL base. Preserve the original and export raw logs/troubleshooting for independent review; retrying the same bytes cannot add the missing base.")
                if (prior != null) {
                    require(snap.chronologyEpoch >= prior.chronologyEpoch)
                    if (loc.first != previousAt!!.first || snap.chronologyEpoch != prior.chronologyEpoch)
                        inputCheck(snap.stateMode == SnapshotStateMode.FULL,
                            if (snap.chronologyEpoch != prior.chronologyEpoch) "RESET_DELTA_BASE_UNAVAILABLE" else "SOURCE_DELTA_BASE_UNAVAILABLE",
                            "A DELTA crosses a reset/source boundary without a FULL base. Earlier state cannot be carried across. Preserve the original and export raw logs/troubleshooting for independent review; retrying the same bytes cannot add the missing base.")
                    else require(loc.second >= previousAt!!.second)
                }
                if (snap.stateMode == SnapshotStateMode.FULL) {
                    // Clearing is real work too. No state survives a FULL/epoch/source boundary.
                    budget.use(tags.size + counters.size + players.size + quests.size)
                    tags.clear(); counters.clear(); players.clear(); quests.clear()
                }
                merge(tags, snap.entityTags); merge(counters, snap.counters)
                for ((id, player) in snap.players) { budget.use(); players[id] = player }
                for ((id, quest) in snap.quests) { budget.use(); quests[id] = quest }
                previous = snap; previousAt = loc
                if (snap.id in requested) {
                    budget.use(players.size + quests.size)
                    materializedStates[snap.id] = snap.copy(stateMode = SnapshotStateMode.FULL,
                        entityTags = freeze(tags), counters = freeze(counters), players = players.toMap(), quests = quests.toMap())
                    if (materializedStates.keys.containsAll(requested)) break
                }
            }
            require(materializedStates.keys.containsAll(requested))
        }

        private fun state(selectedSnapshot: FusionSnapshot, section: String, relevant: Set<String>) {
            if (materializedStates.isEmpty()) materializeBoundaries()
            val materialized = materializedStates.getValue(selectedSnapshot.id)
            val cutoff = location(materialized.evidence).second
            fun stateRow(label: String, value: String?, status: ClaimStatus, refs: List<EvidenceRef>,
                reason: String = "Source-derived export observation; raw not rechecked", confidence: Confidence = Confidence.LOW,
                alternatives: List<String> = emptyList()) {
                if (stateCount++ >= limits.stateRows) { incomplete = true; warnings += "STATE_OUTPUT_LIMIT"; return }
                row(section, label, value, status, refs, materialized.id, reason, confidence, alternatives)
            }
            stateRow("checkpoint ${materialized.phase}; enclosing ${outer(root).id}", materialized.id,
                ClaimStatus.OBSERVED, materialized.evidence)
            val controllers = materialized.players.keys + materialized.entityTags.values.mapNotNull { budget.use(); it["CONTROLLER"]?.toIntOrNull()?.takeIf { n -> n > 0 } } + selected.playerController
            limit(controllers.size <= 2)
            if (controllers.size < 2) stateRow("other player resources", null, ClaimStatus.UNKNOWN, emptyList())
            controllers.sorted().forEach { controller ->
                budget.use()
                val player = materialized.players[controller]
                require(player == null || (controller == player.controller && controller > 0))
                if (player == null) {
                    stateRow("controller$controller health/armor/resources", null, ClaimStatus.UNKNOWN, emptyList())
                    return@forEach
                }
                val claims = linkedMapOf("health" to player.health, "damage" to player.damage, "remainingHealth" to player.remainingHealth,
                    "armor" to player.armor, "resources" to player.resources, "resourcesUsed" to player.resourcesUsed,
                    "temporaryResources" to player.temporaryResources, "overloadOwed" to player.overloadOwed, "overloadLocked" to player.overloadLocked)
                claims.forEach { (field, claim) ->
                    budget.use()
                    val safe = claim.status in setOf(ClaimStatus.OBSERVED, ClaimStatus.DERIVED) && claim.value != null
                    if (claim.evidence.isNotEmpty()) claim.evidence.forEach {
                        ref(it); require(it.sourceId == at.first && it.sourceLine!! in epochStart..cutoff)
                        it.supportingEvidence.forEach { witness -> budget.use(); require(witness.sourceLine in epochStart..cutoff) }
                    }
                    require(!safe || claim.evidence.isNotEmpty())
                    val remainingSupported = field == "remainingHealth" && player.health.status == ClaimStatus.OBSERVED &&
                        player.damage.status == ClaimStatus.OBSERVED && player.health.value != null && player.damage.value != null &&
                        player.health.value.toLong() - player.damage.value.toLong() == claim.value?.toLong()
                    if (claim.status == ClaimStatus.DERIVED && (claim.evidence.none { it.rule != null } || !remainingSupported)) {
                        stateRow("controller$controller $field", null, ClaimStatus.UNKNOWN, emptyList())
                    } else stateRow("controller$controller $field", if (safe) claim.value.toString() else null, claim.status, claim.evidence, claim.reason, claim.confidence)
                }
            }
            for (id in relevant.sorted()) {
                val tags = materialized.entityTags[id].orEmpty()
                for (name in listOf("ZONE", "CONTROLLER", "ZONE_POSITION", "HEALTH", "DAMAGE", "ARMOR", "ATK")) {
                    budget.use()
                    val value = tags[name] ?: continue
                    val observed = archive[id]?.tagHistory.orEmpty().filter { budget.use(); it.name == name && it.evidence.sourceId == at.first && it.sourceLine <= cutoff }
                    val max = observed.maxOfOrNull { it.sourceLine }
                    val latest = observed.filter { it.sourceLine == max }
                    val consistent = latest.isNotEmpty() && latest.map { it.value }.distinct() == listOf(value)
                    stateRow("${entityKey(id)} $name", if (consistent) value else null,
                        if (consistent) ClaimStatus.OBSERVED else if (latest.isNotEmpty()) ClaimStatus.CONFLICTED else ClaimStatus.UNKNOWN, latest.map { it.evidence },
                        alternatives = if (consistent || latest.isEmpty()) emptyList() else (latest.map { it.value } + value).distinct())
                }
            }
            // Reuse the position-only projector with a single FULL, validated snapshot and archive.
            // The hand projector only reads three tag histories for own HAND entities.
            // Narrow by that exact predicate, retaining ALL observations (including conflicts
            // and future rows) for those tags; its original cutoff logic remains authoritative.
            val handEntities = linkedMapOf<String, EntityState>()
            materialized.entityTags.forEach { (id, tags) ->
                budget.use()
                if (tags["ZONE"] == "HAND" && tags["CONTROLLER"]?.toIntOrNull() == selected.playerController) {
                    archive[id]?.let { entity ->
                        val history = entity.tagHistory.filter { budget.use(); it.name in handTags }
                        budget.use(history.size * 6)
                        handEntities[id] = EntityState(id, tagHistory = history)
                    }
                }
            }
            budget.use(materialized.entityTags.size * 2)
            val slim = match.copy(snapshots = listOf(materialized), entityEpochs = listOf(EntityEpoch(selected.epoch, handEntities)))
            val hands = DecisionHandProjector.project(slim, materialized.id, setOf(selected.playerController), budget.check)
            hands.hands.forEach { hand ->
                for (slot in hand.slots) stateRow("observed hand position ${slot.position}", entityKey(slot.entityId), ClaimStatus.OBSERVED, slot.evidence)
                hand.diagnostics.forEach { warnings += it.substringBefore(':') }
            }
            stateRow("total hand / available slots / completeness", null, ClaimStatus.UNKNOWN, emptyList())
        }

        private fun outcomes(outer: CanonicalEvent, after: FusionSnapshot?, relevant: Set<String>) {
            val end = after?.evidence?.let(::location) ?: return
            val start = locations.getValue(outer.id)
            // These are observations inside an outer boundary, not invented nested event membership.
            val observations = linkedMapOf<String, Pair<String, MutableList<TagObservation>>>()
            for (id in relevant.sorted()) archive[id]?.tagHistory.orEmpty().forEach { tag ->
                budget.use()
                if (tag.evidence.sourceId == start.first && tag.sourceLine in (start.second + 1)..end.second &&
                    tag.name in outcomeTags) {
                    val key = "$id|${tag.sourceLine}|${tag.name}"
                    observations.getOrPut(key) { id to mutableListOf() }.second += tag
                }
            }
            observations.values.sortedWith(compareBy({ it.second.first().sourceLine }, { it.second.first().sequence }, { it.first }, { it.second.first().name })).forEach { (id, tags) ->
                val tag = tags.first()
                val alternatives = tags.map { "${entityKey(id)} ${it.name}=${it.value}" }.distinct()
                row("Observed outcomes", "enclosing action observation; causal link UNKNOWN",
                    alternatives.singleOrNull(), if (alternatives.size == 1) ClaimStatus.OBSERVED else ClaimStatus.CONFLICTED,
                    tags.map { it.evidence }, outer.id, alternatives = if (alternatives.size > 1) alternatives else emptyList())
            }
        }

        private val outcomeTags = setOf("ZONE", "CONTROLLER", "DAMAGE", "HEALTH", "ARMOR", "RESOURCES", "RESOURCES_USED", "TEMP_RESOURCES")
        private val handTags = setOf("ZONE", "CONTROLLER", "ZONE_POSITION")

        private fun choices(included: Set<String>, after: FusionSnapshot?) {
            val end = after?.evidence?.let(::location)?.second ?: return
            val start = locations.getValue(outer(root).id).second
            val actors = included.mapNotNull { events[it]?.actorEntityId }.toSet()
            val ids = hashSetOf<String>()
            match.choices.forEach { choice ->
                budget.use()
                short(choice.id); require(ids.add(choice.id))
                if (choice.sourceEntity !in actors) return@forEach
                for ((name, stage) in listOf("offered" to choice.offered, "submitted" to choice.submitted, "confirmed" to choice.confirmed)) {
                    budget.use()
                    if (stage.chronologyEpoch != selected.epoch || stage.evidence.isEmpty()) continue
                    val loc = location(stage.evidence)
                    if (loc.first == at.first && loc.second in start..end) {
                        if (stage.entityRefs.size > 64) { incomplete = true; warnings += "CHOICE_OUTPUT_LIMIT" }
                        val refs = stage.entityRefs.take(64).map { budget.use(); short(it); entityKey(it) }
                        row("Observed outcomes", "choice ${choice.id} $name; causal link UNKNOWN",
                            refs.joinToString(), ClaimStatus.OBSERVED, stage.evidence, root.id)
                    }
                }
            }
        }
    }
}
