package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.stats.MatchResult
import java.time.Duration
import java.time.Instant

data class PowerPairingFacts(
    val match: ReducedPowerMatch,
    val endedAt: Instant?,
    val result: MatchResult? = null,
    val wentFirst: Boolean? = null,
    val anchorCardIds: Set<String> = emptySet(),
    val endEvidence: List<EvidenceRef> = emptyList(),
    val resultEvidence: List<EvidenceRef> = emptyList(),
    val wentFirstEvidence: List<EvidenceRef> = emptyList(),
    val anchorEvidence: Map<String, List<EvidenceRef>> = emptyMap(),
) {
    companion object {
        fun fromReduced(match: ReducedPowerMatch, endedAt: Instant?, localController: Int): PowerPairingFacts {
            val player = match.entities.values.firstOrNull { it.controller.value == localController && "PLAYSTATE" in it.tags }
            val result = when (player?.tags?.get("PLAYSTATE")) {
                "WON" -> MatchResult.WIN
                "LOST" -> MatchResult.LOSS
                "TIED" -> MatchResult.DRAW
                else -> null
            }
            val resultEvidence = player?.tagHistory?.lastOrNull { it.name == "PLAYSTATE" }?.evidence?.let(::listOf).orEmpty()
            val firstRaw = player?.tags?.get("FIRST_PLAYER")
            val wentFirst = firstRaw?.let { it == "1" }
            val firstEvidence = player?.tagHistory?.lastOrNull { it.name == "FIRST_PLAYER" }?.evidence?.let(::listOf).orEmpty()
            val anchors = linkedMapOf<String, MutableList<EvidenceRef>>()
            for (event in match.events) {
                if (event.kind != "PLAY") continue
                val incorporated = setOf(match.source.id) + match.source.parentSourceIds
                val at = event.evidence.map { it.sourceId to it.sourceLine }.distinct().singleOrNull() ?: continue
                val line = at.second?.takeIf { it > 0 } ?: continue
                if (at.first !in incorporated) continue
                val entity = match.entityEpochs.singleOrNull { it.chronologyEpoch == event.chronologyEpoch }
                    ?.entities?.get(event.actorEntityId) ?: continue
                val owners = entity.tagHistory.filter { it.name == "CONTROLLER" && it.evidence.sourceId == at.first &&
                    it.sourceLine == it.evidence.sourceLine && it.sourceLine in 1..line }
                val ownerLine = owners.maxOfOrNull { it.sourceLine } ?: continue
                val owner = owners.filter { it.sourceLine == ownerLine }
                if (owner.map { it.value }.distinct().singleOrNull()?.toIntOrNull() != localController) continue
                val identities = entity.identityHistory.filter { it.evidence.sourceId == at.first &&
                    (it.evidence.sourceLine ?: 0) in 1..line }
                val identityLine = identities.maxOfOrNull { it.evidence.sourceLine!! } ?: continue
                val identity = identities.filter { it.evidence.sourceLine == identityLine }
                val cardId = identity.map { it.cardId }.distinct().singleOrNull()?.takeIf { it.isNotBlank() } ?: continue
                anchors.getOrPut(cardId) { mutableListOf() }.addAll(
                    (event.evidence + identity.map { it.evidence } + owner.map { it.evidence }).distinct())
            }
            return PowerPairingFacts(
                match = match,
                endedAt = endedAt,
                result = result,
                wentFirst = wentFirst,
                anchorCardIds = anchors.keys,
                endEvidence = match.endedEvidence?.let(::listOf).orEmpty(),
                resultEvidence = resultEvidence,
                wentFirstEvidence = firstEvidence,
                anchorEvidence = anchors,
            )
        }
    }
}

object FusionPairing {
    fun decide(tracker: TrackerEvidenceInput, powers: List<PowerPairingFacts>, trackerCardIds: Set<String> = emptySet()): PairingDecision {
        EvidenceAdapters.validateInput(tracker)
        val trackerEnd = Instant.ofEpochMilli(tracker.timestamp)
        val candidates = powers.map { power ->
            val reasons = mutableListOf<String>()
            val rejected = mutableListOf<String>()
            val evidence = mutableListOf<EvidenceRef>()
            var score = 0
            power.endedAt?.takeIf { tracker.endpointKnown }?.let {
                val seconds = kotlin.math.abs(Duration.between(it, trackerEnd).seconds)
                if (seconds <= 120 && power.endEvidence.isNotEmpty()) {
                    score += 2; reasons += "endpoints differ by ${seconds}s"
                    evidence += power.endEvidence
                    evidence += EvidenceRef(tracker.source.id, jsonPointer = "/timestamp", rule = "pairing-endpoint/1")
                }
                else if (seconds <= 120) rejected += "endpoint agreement lacks source evidence"
                else rejected += "endpoint outside 120s window"
            }
            power.result?.takeIf { tracker.result != null }?.let {
                if (it == tracker.result && power.resultEvidence.isNotEmpty()) {
                    score += 2; reasons += "result agrees"; evidence += power.resultEvidence
                    evidence += EvidenceRef(tracker.source.id, jsonPointer = "/result", rule = "pairing-result/1")
                } else if (it == tracker.result) rejected += "result agreement lacks source evidence"
                else rejected += "result conflicts"
            }
            power.wentFirst?.let {
                if (tracker.wentFirst == null) Unit
                else if (it == tracker.wentFirst && power.wentFirstEvidence.isNotEmpty()) {
                    score += 1; reasons += "first-player evidence agrees"; evidence += power.wentFirstEvidence
                    evidence += EvidenceRef(tracker.source.id, jsonPointer = if (tracker.captured != null) "/state/wentFirst" else "/wentFirst", rule = "pairing-first-player/1")
                }
                else if (it == tracker.wentFirst) rejected += "first-player agreement lacks source evidence"
                else rejected += "first-player evidence conflicts"
            }
            val anchors = trackerCardIds intersect power.anchorCardIds
            val evidencedAnchors = anchors.filter { power.anchorEvidence[it].orEmpty().isNotEmpty() }
            if (evidencedAnchors.isNotEmpty()) {
                score += minOf(3, evidencedAnchors.size); reasons += "${evidencedAnchors.size} ordered-card anchor(s) overlap"
                evidencedAnchors.forEach { evidence += power.anchorEvidence.getValue(it) }
            }
            PairingCandidate(power.match.source.id, score, reasons, rejected, evidence.distinct())
        }.sortedByDescending { it.score }

        val viable = candidates.filter { it.rejectedReasons.isEmpty() && it.score >= 4 && it.reasons.size >= 2 }
        if (viable.isEmpty()) return PairingDecision(PairingStatus.PENDING, candidates = candidates, reason = "No candidate has two compatible independent characteristics")
        if (viable.size > 1 && viable[0].score - viable[1].score < 2) {
            return PairingDecision(PairingStatus.CONFLICTED, candidates = candidates, reason = "Top candidates are not uniquely distinguishable")
        }
        return PairingDecision(PairingStatus.ACCEPTED, viable[0].powerSourceId, candidates, "Unique candidate supported by multiple characteristics")
    }

    fun rejectComposite(tracker: TrackerEvidenceInput, powerSourceIds: List<String>): PairingDecision = PairingDecision(
        status = PairingStatus.REJECTED_COMPOSITE,
        candidates = powerSourceIds.map { PairingCandidate(it, 0, emptyList(), listOf("tracker record spans multiple CREATE_GAME segments")) },
        reason = "Tracker ${tracker.id} is composite; duration, result and turns are not assigned wholesale",
    )
}
