package com.stroexd.hsdecktracker.core.fusion

data class DecisionWindowAction(val id: String, val epoch: Int, val historical: Boolean,
    val kind: String, val globalTurn: Int?, val sourceLine: Int, val parentEventId: String? = null)
data class DecisionWindowPage(val actions: List<DecisionWindowAction>, val total: Int, val offset: Int)
data class DecisionWindowOpenResult(val status: DecisionWindowStatus, val reason: String,
    val session: DecisionWindowSession? = null)

/** Immutable original-byte session. Index validation is not full window/raw validation. */
class DecisionWindowSession internal constructor(private val decoded: FusedMatch, private val matchId: String,
    val artifactSha256: String, actions: List<DecisionWindowAction>, controllers: List<Int> = emptyList()) {
    internal val actions = java.util.Collections.unmodifiableList(actions.toList())
    val controllerPerspectives: List<Int> = java.util.Collections.unmodifiableList(controllers.toList())

    fun page(globalTurn: Int? = null, includeHistorical: Boolean = false, offset: Int = 0,
        size: Int = 25, check: () -> Unit = {}): DecisionWindowPage {
        require(offset >= 0 && size in 1..50 && (globalTurn == null || globalTurn >= 0))
        val page = mutableListOf<DecisionWindowAction>(); var total = 0
        for (action in actions) {
            check()
            if ((!includeHistorical && action.historical) || (globalTurn != null && action.globalTurn != globalTurn)) continue
            if (total >= offset && page.size < size) page += action
            total++
        }
        return DecisionWindowPage(page, total, offset)
    }

    fun project(actionId: String, controller: Int, allowHistorical: Boolean = false,
        check: () -> Unit = {}): DecisionWindowResult {
        val action = actions.firstOrNull { check(); it.id == actionId }
            ?: return DecisionWindowResult(DecisionWindowStatus.REFUSED_INPUT, "Select an action from this saved artifact")
        return DecisionWindowProjector.projectDecoded(decoded, artifactSha256,
            DecisionWindowSelection(matchId, action.id, action.epoch, controller, allowHistorical), check)
    }
}
