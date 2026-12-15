package com.stroexd.hsdecktracker.core.fusion

data class FinishedMatchPreparation(val discovery: PostMatchDiscoveryResult, val fusion: FusionImportResult?)

/** Reuses the discovery engine's timestamp-ranked first-session then three-more plan.
 * No identity inference or manual-review waiver. Confirmation revalidates saved evidence. */
object PostMatchFinishWorkflow {
    suspend fun run(matchId: String,
        search: suspend (PostMatchDiscoveryResult?) -> PostMatchDiscoveryResult,
        confirm: suspend (PostMatchDiscoveryResult) -> FusionImportResult): FinishedMatchPreparation {
        var result = search(null)
        fun validate() {
            require(result.matchId == matchId) { "Search belongs to another game; use manual recovery" }
            require(result.searchedSessions.distinct().size <= 4) { "Search scope exceeds four sessions" }
        }
        validate()
        if (result.pairing.status != PairingStatus.ACCEPTED && result.pendingSessions.isNotEmpty() &&
            result.searchedSessions.size < 4) {
            result = search(result)
            validate()
        }
        val fused = if (result.complete && result.stopReasons.isEmpty() && result.pairing.status == PairingStatus.ACCEPTED)
            confirm(result) else null
        return FinishedMatchPreparation(result, fused)
    }
}
