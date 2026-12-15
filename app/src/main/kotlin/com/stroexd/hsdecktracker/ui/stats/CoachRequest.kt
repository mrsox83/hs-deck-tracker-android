package com.stroexd.hsdecktracker.ui.stats

import com.stroexd.hsdecktracker.core.fusion.CoachDecisionEvidence
import com.stroexd.hsdecktracker.core.fusion.CoachReadiness
import com.stroexd.hsdecktracker.core.fusion.PostMatchPresentation.FusionConsistency

internal enum class CoachRequest { NONE, START, SAVE }
internal enum class CoachStep { WAIT, SEARCH, EXPORT, REVIEW }

// Consume START before searching. Only a successful strict fusion may enqueue SAVE.
// The repository can publish its entry after the search coroutine returns.
internal fun CoachRequest.nextStep(
    busy: Boolean, ready: Boolean, fused: Boolean, captureOnly: Boolean, consistency: FusionConsistency?,
): CoachStep = when {
    busy || this == CoachRequest.NONE -> CoachStep.WAIT
    fused && (captureOnly || consistency == FusionConsistency.CURRENT) -> CoachStep.EXPORT
    fused -> CoachStep.REVIEW
    this == CoachRequest.START && ready -> CoachStep.SEARCH
    else -> CoachStep.WAIT
}

// Report summary quality independently of provider write success or cloud arrival.
internal fun coachNotice(evidence: CoachDecisionEvidence): String {
    val headline = when (evidence.readiness) {
        CoachReadiness.FAILED -> "No automatic summary"
        CoachReadiness.PARTIAL -> "Only a partial summary"
        CoachReadiness.READY_WITH_LIMITATIONS -> "Summary available with limits"
    }
    val reasons = buildList {
        if (evidence.omissions.any { it.startsWith("COMPANION_DEADLINE_REACHED") } ||
            evidence.message.contains("deadline", ignoreCase = true)) add("Summary timed out.")
        evidence.omissions.firstOrNull { it.startsWith("ENCLOSING_WINDOW_LIMIT:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toIntOrNull()?.let {
                add("The summary limit skipped $it actions.")
            }
        if (evidence.omissions.any { it.startsWith("SAVED_MATCH_") })
            add("Check the saved result against the original before review.")
        if (evidence.savedMatchConsistency == "CAPTURE_ONLY_OUTCOME_UNKNOWN")
            add("Outcome unknown. Excluded from wins and losses.")
    }
    return buildList {
        add(headline)
        addAll(reasons)
        add("Original game data included. Raw logs were not rechecked.")
        if (evidence.readiness != CoachReadiness.READY_WITH_LIMITATIONS)
            add("Keep this file. The coach should check the original before grading missing decisions.")
        add(evidence.message)
    }.joinToString("\n")
}

internal fun savedEvidenceMessage(notice: String?, bytes: Long): String {
    val title = notice?.let { "File written. " + it.substringBefore('\n') } ?: "File written."
    return listOfNotNull(title, notice?.substringAfter('\n', ""),
        "$bytes bytes written. Cloud sync is unverified.").joinToString("\n")
}
