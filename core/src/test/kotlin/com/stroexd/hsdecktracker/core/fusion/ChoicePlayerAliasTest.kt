package com.stroexd.hsdecktracker.core.fusion

import kotlinx.serialization.json.*
import kotlin.test.*

class ChoicePlayerAliasTest {
    private fun fixture(change: (MutableList<JsonObject>) -> Unit = {}): JsonObject {
        fun row(method: String, line: Int, raw: String) = buildJsonObject {
            put("method", method); put("source_line", line); put("raw", raw)
        }
        val rows = mutableListOf(
            row("DebugPrintEntityChoices", 10, "id=1 Player=Placeholder TaskList=5 ChoiceType=MULLIGAN CountMin=0 CountMax=1"),
            row("DebugPrintEntityChoices", 11, "Entities[0]=[entityName=UNKNOWN ENTITY [cardType=INVALID] id=20 zone=DECK zonePos=0 cardId= player=1]"),
            row("DebugPrintEntitiesChosen", 20, "id=1 Player=Opponent EntitiesCount=1"),
            row("DebugPrintEntitiesChosen", 21, "Entities[0]=[entityName=UNKNOWN ENTITY [cardType=INVALID] id=20 zone=HAND zonePos=2 cardId= player=1]"),
        )
        change(rows)
        return buildJsonObject {
            put("events", JsonArray(emptyList()))
            put("choices", buildJsonArray { add(buildJsonObject {
                put("choice_id", "1"); put("evidence", JsonArray(rows))
            }) })
        }
    }
    private fun replace(row: JsonObject, from: String, to: String) = JsonObject(row + ("raw" to JsonPrimitive(row.getValue("raw").jsonPrimitive.content.replace(from, to))))
    @Test fun validTransitionWaitsForDescriptor() {
        val proof = ChoicePlayerAlias.proofs(fixture()).single()
        assertEquals("Placeholder", proof.oldName); assertEquals("Opponent", proof.newName)
        assertEquals(1, proof.controller); assertEquals(21, proof.ready)
    }
    @Test fun unchangedNamesAreValid() {
        assertEquals("Placeholder", ChoicePlayerAlias.proofs(fixture { it[2] = replace(it[2], "Opponent", "Placeholder") }).single().newName)
    }
    @Test fun missingConfirmationRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it.removeAt(2) }).isEmpty()) }
    @Test fun missingDescriptorRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it.removeAt(3) }).isEmpty()) }
    @Test fun duplicateHeaderRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it.add(it[0]) }).isEmpty()) }
    @Test fun duplicateConfirmationRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it.add(it[2]) }).isEmpty()) }
    @Test fun duplicateOfferedDescriptorRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it.add(it[1]) }).isEmpty()) }
    @Test fun repeatedIdentifierRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it[3] = replace(it[3], " id=20", " id=99 id=20") }).isEmpty()) }
    @Test fun repeatedControllerRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it[3] = replace(it[3], " id=20", " player=2 id=20") }).isEmpty()) }
    @Test fun controllerDisagreementRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it[3] = replace(it[3], "player=1", "player=2") }).isEmpty()) }
    @Test fun unrelatedSelectionRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it[3] = replace(it[3], "id=20", "id=99") }).isEmpty()) }
    @Test fun malformedDescriptorRejected() { assertTrue(ChoicePlayerAlias.proofs(fixture { it[3] = replace(it[3], " player=1", "") }).isEmpty()) }
    @Test fun crossingResetRejected() {
        val m = fixture()
        val reset = buildJsonObject { put("block_type", "GAME_RESET"); put("source_line", 15) }
        assertTrue(ChoicePlayerAlias.proofs(JsonObject(m + ("events" to buildJsonArray { add(reset) }))).isEmpty())
    }
    @Test fun duplicateChoiceIdsRejected() {
        val m = fixture(); val c = m.getValue("choices").jsonArray.single()
        assertTrue(ChoicePlayerAlias.proofs(JsonObject(m + ("choices" to buildJsonArray { add(c); add(c) }))).isEmpty())
    }

    private fun reduce(cutoff: Int = 30, conflict: Boolean = false, ownerConflict: Boolean = false, mappingLine: Int = 1, playerLine: Int = 1, extra: JsonObject? = null, explicitLine: Int? = null, reset: Boolean = false): ReducedPowerMatch {
        val m = fixture()
        val events = buildJsonArray {
            add(buildJsonObject { put("sequence", 1); put("source_line", playerLine); put("raw", "Player EntityID=2 PlayerID=1") })
            if (conflict || extra != null) add(buildJsonObject { put("sequence", 2); put("source_line", 2); put("raw", "Player EntityID=3 PlayerID=2") })
            if (ownerConflict) add(buildJsonObject { put("sequence", 3); put("source_line", 3); put("raw", "TAG_CHANGE Entity=20 tag=CONTROLLER value=2"); put("entity", "20"); put("tag", "CONTROLLER"); put("value", "2") })
            if (reset) {
                add(buildJsonObject { put("sequence", 4); put("source_line", 25); put("raw", "BLOCK_START"); put("block_type", "GAME_RESET") })
                add(buildJsonObject { put("sequence", 5); put("source_line", 26); put("raw", "Player EntityID=4 PlayerID=1") })
            }
            add(buildJsonObject { put("sequence", 4); put("source_line", cutoff); put("raw", "TAG_CHANGE Entity=Opponent tag=CURRENT_PLAYER value=1"); put("entity", "Opponent"); put("tag", "CURRENT_PLAYER"); put("value", "1") })
        }
        val document = buildJsonObject {
            put("schema", "hs-power-evidence/0.3"); put("source_session", "synthetic")
            put("match", JsonObject(m + ("events" to events) + if (extra != null) mapOf("choices" to buildJsonArray { add(m.getValue("choices").jsonArray.single()); add(extra) }) else emptyMap()))
            put("player_name_mappings", buildJsonArray {
                add(buildJsonObject { put("name", "Placeholder"); put("controller", 1); put("source_line", mappingLine) })
                if (conflict) add(buildJsonObject { put("name", "Opponent"); put("controller", 2); put("source_line", 2) })
                if (extra != null) add(buildJsonObject { put("name", "SecondPlaceholder"); put("controller", 2); put("source_line", 2) })
                if (explicitLine != null) add(buildJsonObject { put("name", "Opponent"); put("controller", 2); put("source_line", explicitLine) })
            })
        }
        val (source, parsed) = EvidenceAdapters.powerDocument(document.toString().toByteArray())
        return PowerEvidenceReducer.reduce(source, parsed)
    }
    @Test fun laterTagsBindToPlayerWithAliasProvenance() {
        val p = reduce().entities.getValue("2")
        assertEquals("1", p.tags["CURRENT_PLAYER"])
        assertTrue(p.aliasHistory.none { it.value == "Opponent" })
        assertTrue(reduce().diagnostics.any { it.contains("descriptor 21") })
    }
    @Test fun futureConfirmationDoesNotBackfill() { assertNull(reduce(20).entities.getValue("2").tags["CURRENT_PLAYER"]) }
    @Test fun exactDescriptorBoundaryDoesNotBackfill() { assertNull(reduce(21).entities.getValue("2").tags["CURRENT_PLAYER"]) }
    @Test fun lateMappingCannotBackdateProof() { assertNull(reduce(mappingLine = 25).entities.getValue("2").tags["CURRENT_PLAYER"]) }
    @Test fun latePlayerDeclarationCannotBackdateProof() { assertNull(reduce(playerLine = 25).entities.getValue("2").tags["CURRENT_PLAYER"]) }
    @Test fun existingOtherPlayerAliasIsNotOverwritten() { assertNull(reduce(conflict = true).entities.getValue("2").tags["CURRENT_PLAYER"]) }
    @Test fun observedOwnershipMismatchRejected() { assertNull(reduce(ownerConflict = true).entities.getValue("2").tags["CURRENT_PLAYER"]) }
    private fun secondProof(delay: Int = 0): JsonObject {
        val c = fixture().getValue("choices").jsonArray.single().jsonObject
        return JsonObject(c + ("choice_id" to JsonPrimitive("2")) + ("evidence" to JsonArray(c.getValue("evidence").jsonArray.map { row ->
            val o = row.jsonObject
            val raw = o.getValue("raw").jsonPrimitive.content.replace("id=1 ", "id=2 ").replace("Placeholder", "SecondPlaceholder").replace("id=20", "id=30").replace("player=1", "player=2")
            JsonObject(o + ("raw" to JsonPrimitive(raw)) + ("source_line" to JsonPrimitive(o.getValue("source_line").jsonPrimitive.int + delay)))
        })))
    }
    @Test fun conflictingSameReadyProofsBindNeitherPlayer() {
        val r = reduce(extra = secondProof())
        assertNull(r.entities.getValue("2").tags["CURRENT_PLAYER"])
        assertNull(r.entities.getValue("3").tags["CURRENT_PLAYER"])
        assertTrue(r.entities.values.none { p -> p.aliasHistory.any { it.value == "Opponent" } })
    }
    @Test fun laterConflictingProofDoesNotAffectEarlierCutoff() {
        assertEquals("1", reduce(extra = secondProof(20)).entities.getValue("2").tags["CURRENT_PLAYER"])
        assertNull(reduce(cutoff = 50, extra = secondProof(20)).entities.getValue("2").tags["CURRENT_PLAYER"])
    }
    @Test fun explicitLaterMappingOutranksConflictingSupplementalProof() {
        val r = reduce(cutoff = 50, extra = secondProof(20), explicitLine = 35)
        assertEquals("1", r.entities.getValue("3").tags["CURRENT_PLAYER"])
        assertNull(r.entities.getValue("2").tags["CURRENT_PLAYER"])
    }
    @Test fun resetDoesNotReusePriorBridgeForNewPlayerEntity() {
        val r = reduce(reset = true)
        assertNull(r.entities.getValue("4").tags["CURRENT_PLAYER"])
        assertTrue(r.diagnostics.any { it.startsWith("Turn owner unresolved") })
    }
}
