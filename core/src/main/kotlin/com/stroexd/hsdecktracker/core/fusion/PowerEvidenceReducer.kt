package com.stroexd.hsdecktracker.core.fusion

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object PowerEvidenceReducer {
    private val entityId = Regex("(?:id|entity)=([0-9]+)", RegexOption.IGNORE_CASE)
    private val cardId = Regex("cardId=([^ ]*)", RegexOption.IGNORE_CASE)
    private val inlineTag = Regex("tag=([^ ]+) value=(.*)")
    private val fullEntity = Regex("FULL_ENTITY - Creating ID=([0-9]+) CardID=(.*)")
    private val updatedEntity = Regex("FULL_ENTITY - Updating (.+) CardID=([^ ]*)")
    private val shownEntity = Regex("(?:SHOW_ENTITY|CHANGE_ENTITY) - Updating Entity=(.+) CardID=([^ ]*)")
    private val revealDescriptor = Regex("\\[entityName=.* id=([0-9]+)(?: [^\\[\\]]*)?\\]")

    private fun revealRecipient(text: String): String? {
        val id = if (text.all { it in '0'..'9' }) text
            else revealDescriptor.matchEntire(text)?.let { descriptor ->
                // Reject repeated/ambiguous identifiers instead of choosing a recipient.
                descriptor.groupValues[1].takeIf { entityId.findAll(text).count() == 1 }
            }
        return id?.takeIf { it.toIntOrNull()?.let { value -> value > 0 } == true }
    }
    private val playerEntity = Regex("Player EntityID=([0-9]+) PlayerID=([0-9]+).*")
    private val gameEntity = Regex("GameEntity EntityID=([0-9]+).*")
    private val entityName = Regex("entityName=(.*?) id=([0-9]+)")
    // Only a complete positional descriptor is usable; never fill omitted fields from another epoch.
    private val positionalDescriptor = Regex("\\[entityName=.* id=([0-9]+) zone=([A-Z_]+) zonePos=([0-9]+) cardId=[^ ]* player=([0-9]+)\\]")
    private val descriptorZones = setOf("INVALID", "PLAY", "DECK", "HAND", "GRAVEYARD", "REMOVEDFROMGAME", "SETASIDE", "SECRET")
    private val linkedEntityTags = setOf(
        "CREATOR", "COPIED_FROM_ENTITY_ID", "COPY_OF_ENTITY_ID", "HERO_ENTITY", "HERO_POWER", "ATTACHED", "REWARD_ENTITY",
    )
    private val snapshotCounters = setOf(
        "RESOURCES", "RESOURCES_USED", "TEMP_RESOURCES", "OVERLOAD_OWED", "OVERLOAD_LOCKED",
        "HEALTH", "DAMAGE", "ARMOR", "HERALD_COLOSSAL_AMOUNT", "QUEST_PROGRESS",
        "QUEST_PROGRESS_TOTAL", "NUM_TURNS_IN_PLAY",
    )

    fun reduce(source: FusionSource, document: JsonObject): ReducedPowerMatch {
        val match = document.getValue("match").jsonObject
        val mutableEntities = linkedMapOf<String, MutableEntity>()
        val outputEvents = mutableListOf<CanonicalEvent>()
        val snapshots = mutableListOf<FusionSnapshot>()
        val diagnostics = mutableListOf<String>()
        val descriptorDisagreements = linkedMapOf<String, Pair<Int, Int>>() // count and first raw line
        var unsupportedDescriptors = 0
        var firstUnsupportedDescriptorLine: Int? = null
        val blockStack = ArrayDeque<String>()
        val aliases = linkedMapOf<String, String>()
        val playerTurnIndices = linkedMapOf<Int, Int>()
        val playerNamesByController = document["player_name_mappings"]?.jsonArray.orEmpty().mapNotNull { item ->
            val mapping = item.jsonObject
            val name = mapping.string("name") ?: return@mapNotNull null
            val controller = mapping.int("controller") ?: return@mapNotNull null
            val sourceLine = mapping.int("source_line") ?: return@mapNotNull null
            controller to (name to EvidenceRef(source.id, sourceLine, rule = "power-player-name/1"))
        }.groupBy({ it.first }, { it.second })
        var pendingEntity: String? = null
        var activeController: Int? = null
        var turnIndicesComplete = true
        var rawTurn: Int? = null
        val gameEntityIds = linkedSetOf<String>()
        var gameEntityId: String? = null
        var chronologyEpoch = 0
        val entityEpochs = mutableListOf<EntityEpoch>()
        val resetLines = mutableListOf<Int>()
        var lastEvidence: EvidenceRef? = null
        var previousSnapshotState: SnapshotState? = null
        var pendingPlayer: PlayerRestoration.Pending? = null
        var epochStartLine = 0
        var restoredActive: Int? = null
        val choiceAliasProofs = ChoicePlayerAlias.proofs(match)
        val appliedChoiceAliases = mutableSetOf<ChoicePlayerAlias.Proof>()
        val choiceBoundAliases = mutableMapOf<String, String>()
        val conflictingChoiceAliases = mutableSetOf<String>()
        fun resolveReference(value: String): String? = entityReference(value, aliases)
            ?: choiceBoundAliases[value.trim()]
        val restoredIds = mutableSetOf<String>()
        val quarantinedIds = mutableSetOf<String>()

        fun quarantine(id: String, sequence: Int, line: Int, time: String, evidence: EvidenceRef) {
            quarantinedIds += id
            aliases.entries.removeAll { it.value == id }
            choiceBoundAliases.entries.removeAll { it.value == id }
            mutableEntities[id]?.let { entity ->
                entity.tags.clear()
                entity.tags["RESTORATION_CONFLICT"] = "1"
                entity.links.clear()
                entity.controller = Claim(reason = "Conflicting entity role after player restoration")
                entity.history += TagObservation(sequence, line, time, "CONTROLLER", "UNKNOWN", evidence)
            }
            activeController = null
            restoredActive = null
            turnIndicesComplete = false
            playerTurnIndices.clear()
            // DELTA streams have no tombstones; a FULL baseline must remove the quarantined state.
            previousSnapshotState = null
            diagnostics += "Entity role conflict at source line $line; restored player state quarantined"
        }

        fun captureSnapshot(sequence: Int, phase: String, unresolved: Boolean, evidence: EvidenceRef) {
            val (snapshot, state) = snapshot(
                source, sequence, phase, activeController, rawTurn, playerTurnIndices,
                unresolved, mutableEntities, evidence, previousSnapshotState,
                chronologyEpoch,
            )
            snapshots += snapshot
            previousSnapshotState = state
        }

        for (raw in match["events"]?.jsonArray.orEmpty()) {
            val event = raw.jsonObject
            val sequence = event.int("sequence") ?: continue
            val line = event.int("source_line") ?: continue
            val time = event.string("log_time") ?: ""
            val body = event.string("raw") ?: ""
            val evidence = EvidenceRef(source.id, line, observedTime = time, rule = "power-reducer/1")
            lastEvidence = evidence

            val inlinePlayerTag = inlineTag.matchEntire(body)
            val pending = pendingPlayer
            if (pending != null) {
                if (inlinePlayerTag != null) {
                    pending.add(PlayerRestoration.Tag(inlinePlayerTag.groupValues[1], inlinePlayerTag.groupValues[2], evidence))
                    continue
                }
                pendingPlayer = null
                // A reset is an interruption, not proof that the preceding restoration completed.
                val restored = if (event.string("block_type") == "GAME_RESET") null else pending.finish(evidence)
                val old = restored?.let { mutableEntities[it.id] }
                val aliasConflict = restored?.alias?.let { aliases[it]?.let { id -> id != restored.id } } == true
                val ownerConflict = restored != null && mutableEntities.values.any {
                    it.id != restored.id && it.tags["PLAYER_ID"] == restored.controller.toString()
                }
                if (restored == null || old != null || restored.id in gameEntityIds || aliasConflict || ownerConflict) {
                    activeController = null
                    restoredActive = null
                    diagnostics += "Unassigned FULL_ENTITY header at source line ${pending.header.sourceLine}; player restoration proof rejected"
                } else {
                    restoredIds += restored.id
                    for (tag in restored.tags) observeTag(mutableEntities, restored.id, tag.name, tag.value,
                        sequence, line, time, tag.evidence)
                    restored.alias?.let {
                        aliases[it] = restored.id
                        mutableEntities.getValue(restored.id).observeAlias(it, restored.aliasEvidence)
                    }
                    if (restored.tags.any { it.name == "CURRENT_PLAYER" && it.value == "1" }) {
                        activeController = if (restoredActive == null || restoredActive == restored.controller) restored.controller else null
                        restoredActive = restored.controller
                    }
                    diagnostics += "Player restoration committed at source line $line from header ${pending.header.sourceLine}; earlier checkpoints unchanged"
                }
            }

            val revealed = shownEntity.matchEntire(body)
            val created = fullEntity.matchEntire(body)?.let { it.groupValues[1] to it.groupValues[2] }
                ?: revealed?.let { header -> revealRecipient(header.groupValues[1])?.let { it to header.groupValues[2] } }
            if (created != null) {
                val (id, revealedCard) = created
                if (id in restoredIds && revealedCard.isNotBlank()) {
                    quarantine(id, sequence, line, time, evidence)
                    pendingEntity = null
                } else if (id !in quarantinedIds) {
                    pendingEntity = id
                    val entity = mutableEntities.getOrPut(id) { MutableEntity(id) }
                    entity.observeCard(revealedCard, evidence)
                } else pendingEntity = null
            } else if (body.startsWith("SHOW_ENTITY") || body.startsWith("CHANGE_ENTITY")) {
                pendingEntity = null
                diagnostics += "Unassigned reveal header at source line $line; following inline tags are not attributed to a previous entity"
            } else if (body.startsWith("FULL_ENTITY")) {
                // Rewind restoration uses Updating headers. An unrecognized header MUST clear
                // the old inline-tag recipient, rather than assigning its tags to a prior card.
                pendingEntity = null
                val updated = updatedEntity.matchEntire(body)
                val ids = updated?.groupValues?.get(1)?.let { text -> entityId.findAll(text).map { it.groupValues[1] }.distinct().toList() }.orEmpty()
                val id = ids.singleOrNull()?.takeIf { it.toIntOrNull()?.let { value -> value > 0 } == true }
                if (id != null) {
                    if (id in restoredIds && updated!!.groupValues[2].isNotBlank()) {
                        quarantine(id, sequence, line, time, evidence)
                        pendingEntity = null
                    } else if (id !in quarantinedIds) {
                        pendingEntity = id
                        mutableEntities.getOrPut(id) { MutableEntity(id) }
                            .observeCard(updated!!.groupValues[2], evidence.copy(rule = "power-full-entity-update/1"))
                    }
                } else if (chronologyEpoch > 0 && updated != null && ids.isEmpty() &&
                    updated.groupValues[2].isEmpty() && !updated.groupValues[1].startsWith("[")) {
                    pendingPlayer = PlayerRestoration.Pending(updated.groupValues[1], evidence)
                } else diagnostics += "Unassigned FULL_ENTITY header at source line $line; following inline tags are not attributed to a previous entity"
            }
            playerEntity.matchEntire(body)?.let { player ->
                pendingEntity = player.groupValues[1]
                val controller = player.groupValues[2].toInt()
                observeTag(
                    mutableEntities, pendingEntity!!, "PLAYER_ID", controller.toString(), sequence, line, time, evidence,
                )
            }
            gameEntity.matchEntire(body)?.let { game ->
                pendingEntity = game.groupValues[1]
                val id = pendingEntity!!.takeIf { it.toIntOrNull()?.let { value -> value > 0 } == true }
                if (id in restoredIds) quarantine(id!!, sequence, line, time, evidence)
                if (id != null) gameEntityIds += id
                gameEntityId = gameEntityIds.singleOrNull()
                if (id == null || gameEntityIds.size != 1 || id in quarantinedIds) {
                    gameEntityId = null
                    rawTurn = null
                    diagnostics += "Ambiguous or invalid GameEntity declaration at source line $line; global turn remains unknown"
                }
            }
            // Apply only mappings already observed in this match, never future/session-global names.
            playerNamesByController.flatMap { (controller, mappings) ->
                mappings.map { Triple(controller, it.first, it.second) }
            }.sortedBy { it.third.sourceLine }.forEach { (controller, name, aliasEvidence) ->
                if ((aliasEvidence.sourceLine ?: Int.MAX_VALUE) in epochStartLine..line) {
                    mutableEntities.values.firstOrNull { it.tags["PLAYER_ID"] == controller.toString() }?.let { player ->
                        aliases[name] = player.id
                        player.observeAlias(name, aliasEvidence)
                    }
                }
            }
            val readyProofs = choiceAliasProofs.filter {
                it !in appliedChoiceAliases && it.start >= epochStartLine && it.ready < line
            }.groupBy { it.ready }.toSortedMap()
            for ((_, batch) in readyProofs) {
                appliedChoiceAliases.addAll(batch)
                val eligible = batch.mapNotNull { proof ->
                    val id = aliases[proof.oldName] ?: return@mapNotNull null
                    val player = mutableEntities[id] ?: return@mapNotNull null
                    if (playerNamesByController[proof.controller].orEmpty().none {
                        it.first == proof.oldName && (it.second.sourceLine ?: -1) in epochStartLine..proof.start
                    } || id in quarantinedIds || player.tags["PLAYER_ID"] != proof.controller.toString() ||
                        player.history.none { it.name == "PLAYER_ID" && it.value == proof.controller.toString() && it.sourceLine <= proof.start } ||
                        mutableEntities.values.count { it.tags["PLAYER_ID"] == proof.controller.toString() } != 1 ||
                        proof.entities.any { entity -> mutableEntities[entity]?.controller?.value?.let { it != proof.controller } == true }) null
                    else proof to id
                }
                for ((name, bindings) in eligible.groupBy { it.first.newName }) {
                    if (name in conflictingChoiceAliases) continue
                    val ids = bindings.map { it.second }.distinct()
                    // Explicit source mappings always outrank supplemental choice evidence.
                    if (aliases[name] != null) continue
                    val existing = choiceBoundAliases[name]
                    if (ids.size != 1 || existing != null && existing != ids.single()) {
                        choiceBoundAliases.remove(name)
                        conflictingChoiceAliases += name
                        continue
                    }
                    // An already explicit alias is not owned or revoked by this supplemental bridge.
                    if (existing != null) continue
                    val (proof, id) = bindings.first()
                    choiceBoundAliases[name] = id
                    // Supplemental resolution is local to this epoch. Do not promote it into generic
                    // aliasHistory, which continuation matching treats as cross-segment identity proof.
                    // The original choice records and this source-line receipt retain the bridge proof.
                    diagnostics += "Choice-stage player alias validated prospectively: offered header source line ${proof.start}, confirmation header ${proof.confirmation}, descriptor ${proof.ready}; earlier checkpoints unchanged"
                }
            }
            // A rejected reveal must not establish a name that later TAG_CHANGE lines
            // could use to bypass strict recipient validation.
            if (!(body.startsWith("SHOW_ENTITY") || body.startsWith("CHANGE_ENTITY")) ||
                (created != null && created.first !in quarantinedIds)) observeAlias(body, aliases)

            val tagName = event.string("tag")
            val tagValue = event.string("value")
            val tagEntityText = event.string("entity")
            observeAlias(tagEntityText, aliases)
            // The literal game name is bound only by this epoch's explicit declaration,
            // never by a player/account alias or a guessed numeric ID.
            val tagEntity = if (tagEntityText == "GameEntity") gameEntityId
                else if (tagEntityText != null) resolveReference(tagEntityText) else pendingEntity
            if (tagName != null && tagValue != null && tagEntity != null) {
                val rawPrefix = "TAG_CHANGE Entity=$tagEntityText tag=$tagName value="
                if (tagEntityText != null && body.startsWith(rawPrefix) && body.removePrefix(rawPrefix).trim() == tagValue) {
                    val fields = positionalDescriptor.matchEntire(tagEntityText)?.groupValues
                    if (fields != null && fields[1] == tagEntity && fields[1].toIntOrNull()?.let { it > 0 } == true &&
                        fields[2] in descriptorZones && fields[3].toIntOrNull() != null &&
                        fields[4].toIntOrNull()?.let { it > 0 } == true) {
                        val positionalEvidence = evidence.copy(rule = "power-descriptor-position/1")
                        // A validated descriptor explicitly names this instance now. Preserve that
                        // source observation; do not backfill an earlier checkpoint or reset epoch.
                        observeDescriptor(mutableEntities, tagEntityText,
                            evidence.copy(rule = "power-descriptor-identity/1"), aliases)
                        for ((name, value) in listOf("ZONE" to fields[2], "ZONE_POSITION" to fields[3], "CONTROLLER" to fields[4])) {
                            // The descriptor describes the entity before this change. The named tag wins
                            // on this line, rather than manufacturing two conflicting post-change values.
                            if (name != tagName) {
                                val entity = mutableEntities[tagEntity]
                                if (name in entity?.explicitTags.orEmpty()) {
                                    if (entity?.tags?.get(name) != value) {
                                        val (count, firstLine) = descriptorDisagreements[name] ?: (0 to line)
                                        descriptorDisagreements[name] = (count + 1) to firstLine
                                    }
                                } else if (entity?.tags?.get(name) != value) {
                                    observeTag(mutableEntities, tagEntity, name, value, sequence, line, time, positionalEvidence)
                                }
                            }
                        }
                    } else if (tagEntityText.contains("zonePos=")) {
                        unsupportedDescriptors++
                        if (firstUnsupportedDescriptorLine == null) firstUnsupportedDescriptorLine = line
                    }
                }
                observeTag(mutableEntities, tagEntity, tagName, tagValue, sequence, line, time, evidence)
                if (tagName == "TURN" && gameEntityId != null && tagEntity == gameEntityId)
                    rawTurn = tagValue.toIntOrNull()?.takeIf { it >= 0 }
            } else {
                val inline = inlineTag.matchEntire(body)
                if (inline != null && pendingEntity != null) {
                    observeTag(mutableEntities, pendingEntity!!, inline.groupValues[1], inline.groupValues[2], sequence, line, time, evidence)
                    if (inline.groupValues[1] == "TURN" && gameEntityId != null && pendingEntity == gameEntityId)
                        rawTurn = inline.groupValues[2].toIntOrNull()?.takeIf { it >= 0 }
                }
            }

            if (tagName == "CURRENT_PLAYER" && tagValue == "1") {
                val nextController = tagEntity?.let { mutableEntities[it] }?.let {
                    it.controller.value ?: it.tags["PLAYER_ID"]?.toIntOrNull()
                }
                if (nextController == null) {
                    activeController = null
                    turnIndicesComplete = false
                    playerTurnIndices.clear()
                    diagnostics += "Turn owner unresolved at source line $line; per-player turn indices remain unknown"
                } else {
                    restoredActive = null
                    if (turnIndicesComplete && nextController != activeController)
                        playerTurnIndices[nextController] = (playerTurnIndices[nextController] ?: 0) + 1
                    activeController = nextController
                }
            }

            when {
                body.startsWith("BLOCK_START") -> {
                    val id = "${source.id}:event:$sequence"
                    val kind = event.string("block_type") ?: "BLOCK"
                    val actorText = event.string("actor")
                    val targetText = event.string("target")
                    observeAlias(actorText, aliases)
                    observeAlias(targetText, aliases)
                    val actor = actorText?.let { resolveReference(it) }
                    val target = targetText?.let { resolveReference(it) }
                    observeDescriptor(mutableEntities, actorText, evidence, aliases)
                    observeDescriptor(mutableEntities, targetText, evidence, aliases)
                    if (blockStack.isEmpty()) captureSnapshot(sequence, "BEFORE_ACTION", false, evidence)
                    if (kind == "GAME_RESET") {
                        val actorHistory = actor?.let { mutableEntities[it] }?.history.orEmpty()
                        val rewindObserved = actorHistory.lastOrNull { it.name == "USED_REWIND" }?.let { marker ->
                            marker.value == "1" && marker.logTime == time && sequence - marker.sequence in 1..3 &&
                                ((marker.sequence + 1) until sequence).all { between ->
                                    actorHistory.any { it.sequence == between && it.logTime == time }
                                }
                        } == true
                        if (blockStack.isNotEmpty())
                            diagnostics += "Nested GAME_RESET at source line $line; prior block ancestry was closed at the epoch boundary"
                        outputEvents.replaceAll { prior -> prior.copy(chronologyState = ChronologyState.HISTORICAL) }
                        snapshots.replaceAll { prior -> prior.copy(chronologyState = ChronologyState.HISTORICAL) }
                        chronologyEpoch += 1
                        epochStartLine = line
                        restoredActive = null
                        restoredIds.clear()
                        quarantinedIds.clear()
                        resetLines += line
                        entityEpochs += EntityEpoch(chronologyEpoch - 1, mutableEntities.mapValues { it.value.freeze() })
                        blockStack.clear()
                        activeController = null
                        rawTurn = null
                        gameEntityId = null
                        gameEntityIds.clear()
                        turnIndicesComplete = false
                        playerTurnIndices.clear()
                        previousSnapshotState = null
                        mutableEntities.clear()
                        aliases.clear()
                        choiceBoundAliases.clear()
                        conflictingChoiceAliases.clear()
                        pendingEntity = null
                        diagnostics += if (rewindObserved)
                            "Chronology epoch $chronologyEpoch begins at source line $line after an observed gameplay rewind"
                        else
                            "Chronology epoch $chronologyEpoch begins at source line $line after GAME_RESET; reset cause is unclassified"
                    }
                    outputEvents += CanonicalEvent(
                        id, outputEvents.size + 1, sequence, kind, actor, target,
                        blockStack.lastOrNull(), rawTurn, activeController,
                        activeController?.let { playerTurnIndices[it] }, listOf(evidence), chronologyEpoch,
                    )
                    blockStack.addLast(id)
                }
                body.startsWith("BLOCK_END") -> {
                    if (blockStack.isEmpty()) diagnostics += "Unmatched BLOCK_END at source line $line"
                    else {
                        blockStack.removeLast()
                        if (blockStack.isEmpty()) captureSnapshot(sequence, "AFTER_OUTER_ACTION", false, evidence)
                    }
                }
                tagName == "CURRENT_PLAYER" && tagValue == "1" ->
                    captureSnapshot(sequence, "TURN_SIGNAL", blockStack.isNotEmpty(), evidence)
            }
            if (body.startsWith("SHOW_ENTITY")) {
                // Use the same validated recipient as identity/inline tags, not a permissive
                // fallback or a conflicting pre-parsed entity_id on an unsupported header.
                val id = created?.first
                if (id != null && id !in quarantinedIds) mutableEntities[id]?.observeVisibility(true, evidence)
            } else if (body.startsWith("HIDE_ENTITY")) {
                val id = resolveReference(body)
                if (id != null) mutableEntities.getOrPut(id) { MutableEntity(id) }.observeVisibility(false, evidence)
            }
        }
        pendingPlayer?.let {
            diagnostics += "Unassigned FULL_ENTITY header at source line ${it.header.sourceLine}; EOF does not complete player restoration"
        }
        for ((name, counts) in descriptorDisagreements) {
            diagnostics += "Positional descriptors disagree with explicit $name tags: ${counts.first} observation(s); explicit tags retained; first source line ${counts.second}"
        }
        if (unsupportedDescriptors > 0)
            diagnostics += "Unsupported positional descriptors: $unsupportedDescriptors observation(s); no positional fields imported; first source line $firstUnsupportedDescriptorLine"
        if (blockStack.isNotEmpty()) diagnostics += "${blockStack.size} unterminated block(s); final snapshot is unresolved"
        if (lastEvidence != null) captureSnapshot(Int.MAX_VALUE, "LAST_VALID", blockStack.isNotEmpty(), lastEvidence)

        val choices = match["choices"]?.jsonArray.orEmpty().map { choice(source, it.jsonObject, resetLines) }
        entityEpochs += EntityEpoch(chronologyEpoch, mutableEntities.mapValues { it.value.freeze() })
        val endedEvidence = match["events"]?.jsonArray.orEmpty().asSequence().map { it.jsonObject }.lastOrNull { event ->
            event.string("tag") == "STEP" && event.string("value") == "FINAL_GAMEOVER"
        }?.let { event ->
            EvidenceRef(source.id, event.int("source_line"), observedTime = event.string("log_time"), rule = "power-final-gameover/1")
        }
        return ReducedPowerMatch(
            source = source,
            index = match.int("index") ?: 0,
            startedLogTime = match.string("started_log_time") ?: "",
            endedLogTime = match.string("ended_log_time"),
            endedEvidence = endedEvidence,
            completed = match.boolean("completed") ?: false,
            sourceTruncated = match.boolean("source_truncated") ?: false,
            events = outputEvents,
            entities = mutableEntities.mapValues { it.value.freeze() },
            choices = choices,
            snapshots = snapshots,
            diagnostics = diagnostics,
            entityEpochs = entityEpochs,
        )
    }

    private fun observeTag(
        entities: MutableMap<String, MutableEntity>, id: String, name: String, value: String,
        sequence: Int, line: Int, time: String, evidence: EvidenceRef,
    ) {
        val entity = entities.getOrPut(id) { MutableEntity(id) }
        if (entity.tags["RESTORATION_CONFLICT"] == "1") return
        entity.tags[name] = value
        entity.history += TagObservation(sequence, line, time, name, value, evidence)
        if (evidence.rule != "power-descriptor-position/1") entity.explicitTags += name
        if (name == "CONTROLLER") entity.observeController(value.toIntOrNull(), evidence)
        if (name == "ZONE") entity.observeZone(value, evidence)
        if (name == "ZONE_POSITION") entity.observePosition(value.toIntOrNull(), evidence)
        if (name in linkedEntityTags && value.toIntOrNull() != null) entity.observeLink(name, value, evidence)
    }

    private fun snapshot(
        source: FusionSource, sequence: Int, phase: String, controller: Int?, turn: Int?, turnIndices: Map<Int, Int>, unresolved: Boolean,
        entities: Map<String, MutableEntity>, evidence: EvidenceRef, previous: SnapshotState?, chronologyEpoch: Int,
    ): Pair<FusionSnapshot, SnapshotState> {
        val current = SnapshotState(
            entityTags = entities.mapValues { it.value.tags.toMap() },
            counters = entities.mapValues { (_, entity) ->
            entity.tags.mapNotNull { (name, rawValue) ->
                if (name !in snapshotCounters) return@mapNotNull null
                val value = rawValue.toIntOrNull() ?: return@mapNotNull null
                val observation = entity.history.lastOrNull { it.name == name } ?: return@mapNotNull null
                name to Claim(
                    value = value,
                    status = observation.evidence.observationStatus(),
                    confidence = Confidence.HIGH,
                    reason = if (observation.evidence.isPlayerRestoration) "$name restored from validated player block" else "$name tag observed at snapshot boundary",
                    evidence = listOf(observation.evidence),
                )
            }.toMap()
        }.filterValues { it.isNotEmpty() },
            players = playerSnapshots(entities),
            quests = questSnapshots(entities),
        )
        val isFull = previous == null || phase == "TURN_SIGNAL" || phase == "LAST_VALID"
        val snapshot = FusionSnapshot(
            id = "${source.id}:snapshot:${phase.lowercase()}:$sequence",
            sequence = sequence,
            phase = phase,
            stateMode = if (isFull) SnapshotStateMode.FULL else SnapshotStateMode.DELTA,
            activeController = controller,
            rawTurn = turn,
            playerTurnIndices = turnIndices.toMap(),
            unresolvedBlock = unresolved,
            entityTags = if (isFull) current.entityTags else nestedDelta(current.entityTags, previous!!.entityTags),
            counters = if (isFull) current.counters else nestedDelta(current.counters, previous!!.counters),
            players = if (isFull) current.players else mapDelta(current.players, previous!!.players),
            quests = if (isFull) current.quests else mapDelta(current.quests, previous!!.quests),
            evidence = listOf(evidence),
            chronologyEpoch = chronologyEpoch,
        )
        return snapshot to current
    }

    private fun <K, V> mapDelta(current: Map<K, V>, previous: Map<K, V>): Map<K, V> =
        current.filter { (key, value) -> previous[key] != value }

    private fun <K1, K2, V> nestedDelta(
        current: Map<K1, Map<K2, V>>,
        previous: Map<K1, Map<K2, V>>,
    ): Map<K1, Map<K2, V>> = current.mapNotNull { (outerKey, currentValues) ->
        val changes = currentValues.filter { (key, value) -> previous[outerKey]?.get(key) != value }
        if (changes.isEmpty()) null else outerKey to changes
    }.toMap()

    private fun playerSnapshots(entities: Map<String, MutableEntity>): Map<Int, PlayerSnapshot> = entities.values.mapNotNull { player ->
        val controller = player.controller.value ?: player.tags["PLAYER_ID"]?.toIntOrNull() ?: return@mapNotNull null
        val heroLink = player.links["HERO_ENTITY"] ?: return@mapNotNull null
        val heroId = heroLink.value ?: return@mapNotNull null
        val hero = entities[heroId]
        fun observed(entity: MutableEntity?, name: String): Claim<Int> {
            val value = entity?.tags?.get(name)?.toIntOrNull()
                ?: return Claim(reason = "$name not observed for current hero/player")
            val observation = entity.history.lastOrNull { it.name == name }
                ?: return Claim(reason = "$name has no retained observation")
            return Claim(value, observation.evidence.observationStatus(), Confidence.HIGH,
                if (observation.evidence.isPlayerRestoration) "$name restored from validated player block" else "$name tag observed", listOf(observation.evidence))
        }
        val health = observed(hero, "HEALTH")
        val damage = observed(hero, "DAMAGE")
        val remaining = if (health.value != null && damage.value != null) Claim(
            value = health.value - damage.value,
            status = ClaimStatus.DERIVED,
            confidence = Confidence.HIGH,
            reason = "Current hero HEALTH minus DAMAGE",
            evidence = (health.evidence + damage.evidence).distinct(),
        ) else Claim(reason = "Current hero HEALTH and DAMAGE are both required")
        controller to PlayerSnapshot(
            controller = controller,
            playerEntityId = player.id,
            heroEntityId = heroLink,
            health = health,
            damage = damage,
            remainingHealth = remaining,
            armor = observed(hero, "ARMOR"),
            resources = observed(player, "RESOURCES"),
            resourcesUsed = observed(player, "RESOURCES_USED"),
            temporaryResources = observed(player, "TEMP_RESOURCES"),
            overloadOwed = observed(player, "OVERLOAD_OWED"),
            overloadLocked = observed(player, "OVERLOAD_LOCKED"),
            heraldAmount = observed(player, "HERALD_COLOSSAL_AMOUNT"),
            heraldClass = observed(player, "HERALD_COLOSSAL_CLASS"),
        )
    }.toMap()

    private fun questSnapshots(entities: Map<String, MutableEntity>): Map<String, QuestSnapshot> = entities.values
        .filter { entity -> entity.tags.keys.any { it in setOf("QUEST_PROGRESS", "QUEST_PROGRESS_TOTAL", "QUEST_COMPLETED") } }
        .associate { entity ->
            fun observedInt(name: String): Claim<Int> {
                val value = entity.tags[name]?.toIntOrNull() ?: return Claim(reason = "$name not observed")
                val observation = entity.history.lastOrNull { it.name == name }
                    ?: return Claim(reason = "$name has no retained observation")
                return Claim(value, ClaimStatus.OBSERVED, Confidence.HIGH, "$name tag observed", listOf(observation.evidence))
            }
            val completedValue = entity.tags["QUEST_COMPLETED"]?.toIntOrNull()
            val completedObservation = entity.history.lastOrNull { it.name == "QUEST_COMPLETED" }
            val completed = if (completedValue != null && completedObservation != null) Claim(
                completedValue != 0, ClaimStatus.OBSERVED, Confidence.HIGH,
                "QUEST_COMPLETED tag observed", listOf(completedObservation.evidence),
            ) else Claim(reason = "QUEST_COMPLETED not observed; progress equality is not treated as completion")
            entity.id to QuestSnapshot(
                entityId = entity.id,
                controller = entity.controller,
                progress = observedInt("QUEST_PROGRESS"),
                total = observedInt("QUEST_PROGRESS_TOTAL"),
                completed = completed,
                rewardEntityId = entity.links["REWARD_ENTITY"] ?: Claim(reason = "REWARD_ENTITY not observed"),
            )
        }

    private fun choice(source: FusionSource, value: JsonObject, resetLines: List<Int>): FusedChoice {
        fun stage(field: String, timeField: String, methods: Set<String>): ChoiceStage {
            val refs = value[field]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            val evidence = value["evidence"]?.jsonArray.orEmpty().mapNotNull { item ->
                val obj = item.jsonObject
                if (obj.string("method") !in methods) null else EvidenceRef(
                    source.id, obj.int("source_line"), observedTime = obj.string("log_time"), rule = "power-choice/1",
                )
            }
            val epochs = evidence.mapNotNull { ref -> ref.sourceLine?.let { line -> resetLines.count { it <= line } } }.distinct()
            val epoch = epochs.singleOrNull()?.takeIf { evidence.all { it.sourceLine != null } }
            return ChoiceStage(refs, value.string(timeField), evidence, epoch)
        }
        val id = value.string("choice_id") ?: "unknown"
        return FusedChoice(
            id = "${source.id}:choice:$id",
            type = value.string("choice_type"),
            sourceEntity = value.string("source"),
            offered = stage("options", "log_time", setOf("DebugPrintEntityChoices")),
            submitted = stage("submitted_entities", "submitted_log_time", setOf("SendChoices")),
            confirmed = stage("confirmed_entities", "confirmed_log_time", setOf("DebugPrintEntitiesChosen")),
        )
    }

    private fun entityReference(value: String, aliases: Map<String, String>): String? = entityId.find(value)?.groupValues?.get(1)
        ?: value.trim().takeIf { it != "0" && it.all(Char::isDigit) }
        ?: aliases[value.trim()]

    private fun observeDescriptor(entities: MutableMap<String, MutableEntity>, value: String?, evidence: EvidenceRef, aliases: Map<String, String>) {
        if (value == null) return
        val id = entityReference(value, aliases) ?: return
        val observedCardId = cardId.find(value)?.groupValues?.get(1).orEmpty()
        if (observedCardId.isNotEmpty()) entities.getOrPut(id) { MutableEntity(id) }.observeCard(observedCardId, evidence)
    }

    private fun observeAlias(value: String?, aliases: MutableMap<String, String>) {
        if (value == null) return
        val match = entityName.find(value) ?: return
        aliases[match.groupValues[1]] = match.groupValues[2]
    }

    private class MutableEntity(val id: String) {
        var cardId: Claim<String> = Claim(reason = "Identity not observed")
        var controller: Claim<Int> = Claim(reason = "Controller not observed")
        val tags = linkedMapOf<String, String>()
        // Descriptor fields are supplemental observations, not replacements for explicit tag updates.
        val explicitTags = mutableSetOf<String>()
        val history = mutableListOf<TagObservation>()
        val identities = mutableListOf<IdentityObservation>()
        val zones = mutableListOf<ValueObservation<String>>()
        val positions = mutableListOf<ValueObservation<Int>>()
        val controllers = mutableListOf<ValueObservation<Int>>()
        val visibility = mutableListOf<ValueObservation<Boolean>>()
        val entityAliases = mutableListOf<ValueObservation<String>>()
        val links = linkedMapOf<String, Claim<String>>()

        fun observeCard(value: String, evidence: EvidenceRef) {
            if (tags["RESTORATION_CONFLICT"] == "1") return
            if (value.isNotEmpty()) {
                if (identities.lastOrNull()?.cardId != value) identities += IdentityObservation(value, evidence)
                cardId = Claim(value, ClaimStatus.OBSERVED, Confidence.HIGH, "CardID observed in power record", listOf(evidence))
            }
        }
        fun observeController(value: Int?, evidence: EvidenceRef) {
            if (value != null) {
                if (controllers.lastOrNull()?.value != value) controllers += ValueObservation(value, evidence)
                controller = Claim(value, evidence.observationStatus(), Confidence.HIGH,
                    if (evidence.isPlayerRestoration) "Controller restored from validated player block" else "CONTROLLER tag observed", listOf(evidence))
            }
        }
        fun observeZone(value: String, evidence: EvidenceRef) {
            if (zones.lastOrNull()?.value != value) zones += ValueObservation(value, evidence)
        }
        fun observePosition(value: Int?, evidence: EvidenceRef) {
            if (value != null && positions.lastOrNull()?.value != value) positions += ValueObservation(value, evidence)
        }
        fun observeVisibility(value: Boolean, evidence: EvidenceRef) {
            if (visibility.lastOrNull()?.value != value) visibility += ValueObservation(value, evidence)
        }
        fun observeAlias(value: String, evidence: EvidenceRef) {
            if (entityAliases.none { it.value == value }) entityAliases += ValueObservation(value, evidence)
        }
        fun observeLink(name: String, value: String, evidence: EvidenceRef) {
            links[name] = Claim(value, evidence.observationStatus(), Confidence.HIGH,
                if (evidence.isPlayerRestoration) "$name restored from validated player block" else "$name entity link observed", listOf(evidence))
        }
        fun freeze() = EntityState(
            id, cardId, controller, tags.toMap(), history.toList(), identities.toList(), zones.toList(),
            positions.toList(), controllers.toList(), visibility.toList(), entityAliases.toList(), links.toMap(),
        )
    }

    private data class SnapshotState(
        val entityTags: Map<String, Map<String, String>>,
        val counters: Map<String, Map<String, Claim<Int>>>,
        val players: Map<Int, PlayerSnapshot>,
        val quests: Map<String, QuestSnapshot>,
    )
}

private fun JsonObject.string(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(name: String): Int? = this[name]?.jsonPrimitive?.intOrNull
private fun JsonObject.boolean(name: String): Boolean? = this[name]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())
