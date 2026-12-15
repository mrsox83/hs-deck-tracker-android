package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.serialization.Serializable
import java.util.Base64
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
enum class CoachReadiness { READY_WITH_LIMITATIONS, PARTIAL, FAILED }

@Serializable
data class CoachWindow(val actionId: String, val epoch: Int, val controllerPerspective: Int,
    val status: String, val reason: String, val text: String? = null)

/** A companion, never a replacement or mutation of the authoritative fused artifact. */
@Serializable
data class CoachDecisionEvidence(val schema: String = "coach-decision-evidence/1",
    val originalSha256: String, val readiness: CoachReadiness, val message: String,
    val recovery: String, val rawVerification: String = "NOT_RECHECKED",
    val savedMatchConsistency: String = "NOT_CHECKED",
    val knowledge: String = "Numeric source-controller perspectives; human identity and decision-time knowledge NOT_ESTABLISHED",
    val indexComplete: Boolean = false,
    val indexedCurrentActions: Int? = null, val indexedHistoricalActions: Int? = null,
    val attemptedPerspectives: Int = 0, val windows: List<CoachWindow> = emptyList(),
    val omissions: List<String> = emptyList())

@Serializable
private data class CoachJsonEnvelope(val schema: String = "coach-export/1",
    val originalEncoding: String = "base64-utf8-json", val originalFusion: String,
    val decisionEvidence: CoachDecisionEvidence)

class CoachExportSizeFailure(val format: String) : IllegalArgumentException(
    if (format == "JSON") "Coach JSON exceeds the supported 32 MiB outer-file limit. Choose Save coach evidence (ZIP). If that also exceeds the limit, use the legacy original JSON or raw/troubleshooting export. Original bytes and decision evidence were not trimmed."
    else "Coach ZIP exceeds the supported 32 MiB outer-file limit. Use the legacy original JSON or raw/troubleshooting export. The original is retained; no evidence was trimmed and no partial coach package was returned.")

/** Explicit new export contract. Old fusion JSON and strict two-entry transport stay unchanged.
 * Eight enclosing windows, two numeric perspectives, 30 s cooperative total; no cap is raised.
 * The complete original is always retained, including evidence beyond this companion's coverage. */
object CoachEvidenceExport {
    const val MAX_ACTIONS = 8
    const val MAX_OUTER_BYTES = 32 * 1024 * 1024
    private class Deadline : RuntimeException()

    fun withSavedMatch(evidence: CoachDecisionEvidence,
        record: com.stroexd.hsdecktracker.core.stats.MatchRecord, entry: FusionImportEntry): CoachDecisionEvidence {
        require(entry.matchId == record.id)
        val notice = PostMatchPresentation.fusionConsistency(record, entry)
        if (notice.consistency == PostMatchPresentation.FusionConsistency.CURRENT)
            return evidence.copy(savedMatchConsistency = notice.consistency.name)
        return evidence.copy(savedMatchConsistency = notice.consistency.name,
            readiness = if (evidence.readiness == CoachReadiness.FAILED) CoachReadiness.FAILED else CoachReadiness.PARTIAL,
            message = "${evidence.message} Saved-match consistency: ${notice.consistency.name}. ${notice.message}",
            omissions = evidence.omissions + "SAVED_MATCH_${notice.consistency.name}; immutable fusion is not revised by export")
    }

    fun prepare(original: ByteArray, expectedMatchId: String, check: () -> Unit = {}): CoachDecisionEvidence =
        prepareTimed(original, expectedMatchId, check)

    internal fun prepareTimed(original: ByteArray, expectedMatchId: String, check: () -> Unit = {},
        nanoTime: () -> Long = System::nanoTime, onIndexAction: () -> Unit = {}): CoachDecisionEvidence {
        require(original.size <= FusionTransport.MAX_JSON_BYTES) { "Original exceeds coach export envelope; retain raw logs and use troubleshooting export" }
        val started = nanoTime()
        fun tick() { check(); if (nanoTime() - started > 30_000_000_000L) throw Deadline() }
        val hash = EvidenceAdapters.sha256(original)
        val recovery = "Keep this export and original capture. Retry saved evidence; if refused, export raw logs/troubleshooting and use manual session review. Do not clear data or re-fuse an immutable artifact."
        val opened = try { DecisionWindowProjector.open(original.inputStream(), expectedMatchId, ::tick) }
        catch (_: Deadline) { return CoachDecisionEvidence(originalSha256 = hash, readiness = CoachReadiness.FAILED,
            message = "Decision evidence preparation deadline reached; original retained.", recovery = recovery) }
        if (opened.status == DecisionWindowStatus.CANCELLED) throw kotlinx.coroutines.CancellationException()
        val session = opened.session ?: return CoachDecisionEvidence(originalSha256 = hash,
            readiness = CoachReadiness.FAILED, message = opened.reason, recovery = recovery)
        val windows = mutableListOf<CoachWindow>()
        val omissions = mutableListOf<String>()
        var current = 0; var historical = 0; var enclosing = 0; var indexComplete = false
        val candidates = mutableListOf<DecisionWindowAction>()
        try {
            session.actions.forEach { action ->
                    onIndexAction()
                    tick()
                    if (action.historical) historical++ else {
                        current++
                        if (action.parentEventId == null) {
                            enclosing++
                            if (candidates.size < MAX_ACTIONS) candidates += action
                        }
                    }
            }
            indexComplete = true
            if (session.controllerPerspectives.isEmpty()) omissions += "NO_SUPPORTED_NUMERIC_CONTROLLER_PERSPECTIVE"
            for (action in candidates) for (controller in session.controllerPerspectives) {
                tick()
                val result = session.project(action.id, controller, check = ::tick)
                if (result.status == DecisionWindowStatus.CANCELLED) throw kotlinx.coroutines.CancellationException()
                windows += CoachWindow(action.id, action.epoch, controller, result.status.name, result.reason, result.text)
            }
        } catch (_: Deadline) { omissions += "COMPANION_DEADLINE_REACHED; unenumerated totals are UNKNOWN" }
        if (historical > 0) omissions += "HISTORICAL_WINDOWS_NOT_PROJECTED; original chronology retained"
        if (indexComplete && enclosing > candidates.size) omissions += "ENCLOSING_WINDOW_LIMIT: ${enclosing - candidates.size} not projected; original evidence retained"
        val successful = windows.count { it.text != null }
        val partial = omissions.isNotEmpty() || windows.any { it.status != DecisionWindowStatus.COMPLETE_WITH_LIMITATIONS.name }
        val status = if (successful == 0) CoachReadiness.FAILED else if (partial) CoachReadiness.PARTIAL else CoachReadiness.READY_WITH_LIMITATIONS
        return CoachDecisionEvidence(originalSha256 = hash, readiness = status,
            message = when (status) {
                CoachReadiness.FAILED -> "Decision evidence unavailable. Original fused evidence remains included."
                CoachReadiness.PARTIAL -> "Partial decision evidence included. Original fused bytes remain unchanged."
                CoachReadiness.READY_WITH_LIMITATIONS -> "Decision evidence included; source uncertainty remains explicit."
            }, recovery = recovery, indexComplete = indexComplete,
            indexedCurrentActions = if (indexComplete) current else null,
            indexedHistoricalActions = if (indexComplete) historical else null,
            attemptedPerspectives = windows.size, windows = windows, omissions = omissions)
    }

    private fun validate(original: ByteArray, evidence: CoachDecisionEvidence, check: () -> Unit) {
        check()
        require(original.size <= FusionTransport.MAX_JSON_BYTES && evidence.windows.size <= MAX_ACTIONS * 2)
        evidence.windows.forEach { check(); require((it.text?.toByteArray()?.size ?: 0) <= 64 * 1024) }
        require(EvidenceAdapters.sha256(original) == evidence.originalSha256) { "Coach export input changed" }
    }

    fun json(original: ByteArray, evidence: CoachDecisionEvidence, check: () -> Unit = {}): ByteArray =
        jsonBounded(original, evidence, MAX_OUTER_BYTES, check)

    internal fun jsonBounded(original: ByteArray, evidence: CoachDecisionEvidence, maxOuterBytes: Int,
        check: () -> Unit = {}): ByteArray {
        require(maxOuterBytes in 1..MAX_OUTER_BYTES)
        validate(original, evidence, check)
        // Base64 alone is a strict lower bound; avoid allocating an already-unsupported envelope.
        if (4L * ((original.size.toLong() + 2L) / 3L) > maxOuterBytes) throw CoachExportSizeFailure("JSON")
        val bytes = AppJson.encodeToString(CoachJsonEnvelope.serializer(),
            CoachJsonEnvelope(originalFusion = Base64.getEncoder().encodeToString(original), decisionEvidence = evidence)).toByteArray()
        check(); if (bytes.size > maxOuterBytes) throw CoachExportSizeFailure("JSON")
        return bytes
    }

    fun zip(original: ByteArray, evidence: CoachDecisionEvidence, check: () -> Unit = {}): ByteArray =
        zipBounded(original, evidence, MAX_OUTER_BYTES, check)

    internal fun zipBounded(original: ByteArray, evidence: CoachDecisionEvidence, maxOuterBytes: Int,
        check: () -> Unit = {}): ByteArray {
        require(maxOuterBytes in 1..MAX_OUTER_BYTES)
        validate(original, evidence, check)
        val companion = AppJson.encodeToString(CoachDecisionEvidence.serializer(), evidence).toByteArray()
        val buffer = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(value: Int) {
                check(); if (buffer.size() >= maxOuterBytes) throw CoachExportSizeFailure("ZIP")
                buffer.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(); if (length > maxOuterBytes - buffer.size()) throw CoachExportSizeFailure("ZIP")
                buffer.write(bytes, offset, length)
            }
        }
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in listOf("fusion.json" to original, "decision-evidence.json" to companion,
                "README.txt" to "coach-export/1: fusion.json is the unchanged original; decision-evidence.json is a derived companion. Verify originalSha256. NOT_RECHECKED is raw-source verification, separate from readiness. Legacy strict fusion ZIP readers require the original fusion.json or the legacy export.".toByteArray())) {
                check(); zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                var offset = 0
                while (offset < bytes.size) { check(); val n = minOf(8192, bytes.size - offset); zip.write(bytes, offset, n); offset += n }
                zip.closeEntry()
            }
        }
        check()
        return buffer.toByteArray()
    }
}
