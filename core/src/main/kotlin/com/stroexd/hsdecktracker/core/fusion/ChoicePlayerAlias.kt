package com.stroexd.hsdecktracker.core.fusion

import kotlinx.serialization.json.*

/** Conservative, prospective bridge from one explicit mulligan choice's two player names. */
internal object ChoicePlayerAlias {
    data class Proof(val oldName: String, val newName: String, val controller: Int,
        val start: Int, val confirmation: Int, val ready: Int, val entities: Set<String>)
    private val offered = Regex("id=([0-9]+) Player=(.+) TaskList=[0-9]+ ChoiceType=MULLIGAN CountMin=[0-9]+ CountMax=[0-9]+")
    private val confirmed = Regex("id=([0-9]+) Player=(.+) EntitiesCount=([0-9]+)")
    private val descriptor = Regex("Entities\\[[0-9]+]=\\[entityName=.* id=([0-9]+) zone=[A-Z_]+ zonePos=[0-9]+ cardId=[^ ]* player=([0-9]+)]")
    private fun descriptorMatch(raw: String): MatchResult? {
        if (Regex("(?:^| )id=").findAll(raw).count() != 1 || Regex("(?:^| )player=").findAll(raw).count() != 1) return null
        return descriptor.matchEntire(raw)?.takeIf { it.groupValues[1].toIntOrNull()?.let { id -> id > 0 && id.toString() == it.groupValues[1] } == true }
    }
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

    fun proofs(match: JsonObject): List<Proof> {
        val resets = match["events"]?.jsonArray.orEmpty().mapNotNull { row -> row.jsonObject.let {
            if (it.text("block_type") == "GAME_RESET") it.text("source_line")?.toIntOrNull() else null
        } }
        val choices = match["choices"]?.jsonArray.orEmpty().map { it.jsonObject }
        val duplicateIds = choices.groupBy { it.text("choice_id") }.filterValues { it.size != 1 }.keys
        return choices.mapNotNull { choice ->
            val id = choice.text("choice_id") ?: return@mapNotNull null
            if (id in duplicateIds) return@mapNotNull null
            val rows = choice["evidence"]?.jsonArray.orEmpty().map { it.jsonObject }
            val offers = rows.filter { it.text("method") == "DebugPrintEntityChoices" && it.text("raw")?.startsWith("id=") == true }
            val confirms = rows.filter { it.text("method") == "DebugPrintEntitiesChosen" && it.text("raw")?.startsWith("id=") == true }
            if (offers.size != 1 || confirms.size != 1) return@mapNotNull null
            val a = offered.matchEntire(offers.single().text("raw").orEmpty()) ?: return@mapNotNull null
            val b = confirmed.matchEntire(confirms.single().text("raw").orEmpty()) ?: return@mapNotNull null
            if (a.groupValues[1] != id || b.groupValues[1] != id) return@mapNotNull null
            val start = offers.single().text("source_line")?.toIntOrNull() ?: return@mapNotNull null
            val confirmation = confirms.single().text("source_line")?.toIntOrNull() ?: return@mapNotNull null
            val parts = rows.filter { it.text("method") == "DebugPrintEntitiesChosen" && it.text("raw")?.startsWith("Entities[") == true }
            if (parts.isEmpty() || parts.size != b.groupValues[3].toIntOrNull()) return@mapNotNull null
            val parsed = parts.map { descriptorMatch(it.text("raw").orEmpty()) ?: return@mapNotNull null }
            if (parts.map { it.text("raw")?.substringBefore('=') }.distinct().size != parts.size) return@mapNotNull null
            val owners = parsed.map { it.groupValues[2].toIntOrNull() }.distinct()
            val owner = owners.singleOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val lines = parts.map { it.text("source_line")?.toIntOrNull() ?: return@mapNotNull null }
            val ready = lines.max()
            if (start <= 0 || confirmation <= start || lines.any { it <= confirmation } || resets.any { it in start..ready }) return@mapNotNull null
            val options = rows.filter { it.text("method") == "DebugPrintEntityChoices" && it.text("raw")?.startsWith("Entities[") == true }
            if (options.isEmpty()) return@mapNotNull null
            val optionIds = options.map { row ->
                val d = descriptorMatch(row.text("raw").orEmpty()) ?: return@mapNotNull null
                val line = row.text("source_line")?.toIntOrNull() ?: return@mapNotNull null
                if (d.groupValues[2].toIntOrNull() != owner || line !in (start + 1) until confirmation) return@mapNotNull null
                d.groupValues[1]
            }.toSet()
            if (optionIds.size != options.size || options.map { it.text("raw")?.substringBefore('=') }.distinct().size != options.size) return@mapNotNull null
            val ids = parsed.map { it.groupValues[1] }.toSet()
            if (!optionIds.containsAll(ids) || ids.size != parts.size) return@mapNotNull null
            Proof(a.groupValues[2], b.groupValues[2], owner, start, confirmation, ready, ids)
        }
    }
}
