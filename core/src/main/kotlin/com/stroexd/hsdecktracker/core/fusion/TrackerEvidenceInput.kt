package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.cards.HsClass
import com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish
import com.stroexd.hsdecktracker.core.stats.*
import kotlinx.serialization.Serializable

/** Evidence projection only. Captures never enter the completed-match/statistics repositories. */
interface TrackerEvidenceInput {
    val source: FusionSource
    val id: String
    /** Sorting boundary; only endpointKnown permits using it as game-end pairing evidence. */
    val timestamp: Long
    val endpointKnown: Boolean
    val result: MatchResult?
    val wentFirst: Boolean?
    val timeline: List<TimelineEvent>
    val recognitionCoverage: List<RecognitionCoverageInterval>
    val recognitionCoverageTruncated: Boolean
    val playerClass: HsClass
    val opponentClass: HsClass
    val deckName: String
    val savedRecord: MatchRecord?
    val captured: PreservedCaptureFinish? get() = null
    val noteSnapshot: Pair<MatchRecord, UserNoteAnnotation>?
}

@Serializable
data class CapturedGameDocument(val schema: String = "hs-captured-game/1",
    val state: com.stroexd.hsdecktracker.core.tracker.TrackerState,
    val captureStoppedAt: Long,
    /** Exact projection retained at the established fused-reader provenance pointer. */
    val timeline: List<TimelineEvent> = state.timeline,
    val outcome: String = "UNKNOWN", val completion: String = "UNKNOWN",
    val statisticsEligible: Boolean = false)

data class CapturedTrackerEvidence(override val source: FusionSource,
    override val captured: PreservedCaptureFinish) : TrackerEvidenceInput {
    override val id get() = captured.state.draftId
    override val timestamp get() = captured.stoppedAt
    override val endpointKnown = false
    override val result: MatchResult? = null
    override val wentFirst get() = captured.state.wentFirst
    override val timeline get() = captured.state.timeline
    override val recognitionCoverage get() = captured.state.recognitionCoverage
    override val recognitionCoverageTruncated get() = captured.state.recognitionCoverageTruncated
    override val playerClass get() = captured.state.playerClass
    override val opponentClass get() = captured.state.opponentClass
    override val deckName get() = captured.state.deckName
    override val savedRecord: MatchRecord? = null
    override val noteSnapshot: Pair<MatchRecord, UserNoteAnnotation>? = null
}
