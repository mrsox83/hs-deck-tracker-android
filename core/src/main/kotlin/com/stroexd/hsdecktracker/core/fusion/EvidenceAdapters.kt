package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.stats.MatchRecord
import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class TrackerEvidence(
    override val source: FusionSource,
    val record: MatchRecord,
    /** Ingestion-only snapshot; copied/edited records must be ingested again before projection. */
    override val noteSnapshot: Pair<MatchRecord, UserNoteAnnotation>? = null,
) : TrackerEvidenceInput {
    override val id get() = record.id
    override val timestamp get() = record.timestamp
    override val endpointKnown = true
    override val result get() = record.result
    override val wentFirst get() = record.wentFirst
    override val timeline get() = record.timeline
    override val recognitionCoverage get() = record.recognitionCoverage
    override val recognitionCoverageTruncated get() = record.recognitionCoverageTruncated
    override val playerClass get() = record.playerClass
    override val opponentClass get() = record.opponentClass
    override val deckName get() = record.deckName
    override val savedRecord get() = record
}

data class ExporterBundleEvidence(
    val artifactSha256: String,
    val schema: String?,
    val matches: List<Pair<FusionSource, JsonObject>>,
    val diagnostics: List<String>,
)

object EvidenceAdapters {
    fun validateInput(input: TrackerEvidenceInput) {
        input.captured?.let { capture ->
            require(input is CapturedTrackerEvidence && input == captured(capture)) {
                "Captured evidence no longer matches its original source bytes; reopen the preserved capture"
            }
        }
    }
    fun tracker(record: MatchRecord): TrackerEvidence = tracker(AppJson.encodeToString(MatchRecord.serializer(), record).toByteArray())

    fun capturedBytes(capture: com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish): ByteArray {
        require(capture.state.draftActive && capture.stoppedAt >= capture.state.startedAt)
        return AppJson.encodeToString(CapturedGameDocument.serializer(), CapturedGameDocument(
            state = capture.state, captureStoppedAt = capture.stoppedAt)).toByteArray()
    }

    fun captured(capture: com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish): CapturedTrackerEvidence {
        val hash = sha256(capturedBytes(capture))
        return CapturedTrackerEvidence(FusionSource("capture:$hash", hash, SourceType.ANDROID_TRACKER_JSON,
            schema = "hs-captured-game/1", captureMethod = "screenshot-recognition-preserved-capture",
            matchAlias = capture.state.draftId, complete = null), capture)
    }
    fun tracker(bytes: ByteArray): TrackerEvidence {
        val hash = sha256(bytes)
        val record = AppJson.decodeFromString(MatchRecord.serializer(), bytes.toString(Charsets.UTF_8))
        val rawNote = AppJson.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject["notes"]
        require(rawNote == null || rawNote == JsonNull || rawNote is JsonPrimitive && rawNote.isString) {
            "Tracker notes must be a string, null or absent"
        }
        val note = UserNoteAnnotation(
            state = when (rawNote) {
                null -> UserNoteState.ABSENT
                JsonNull -> UserNoteState.NULL
                else -> UserNoteState.TEXT
            },
            text = (rawNote as? JsonPrimitive)?.takeIf { it.isString }?.content,
            trackerMatchId = record.id,
            trackerRevision = record.revision,
            trackerSha256 = hash,
            evidence = EvidenceRef("tracker:$hash", jsonPointer = "/notes", rule = "tracker-user-note/1"),
        )
        return TrackerEvidence(
            FusionSource(
                id = "tracker:$hash",
                artifactSha256 = hash,
                type = SourceType.ANDROID_TRACKER_JSON,
                captureMethod = "screenshot-recognition",
                matchAlias = record.id,
                // A completed MatchRecord proves finalization, not continuous screenshot-recognition
                // coverage. Until the tracker persists observable coverage intervals, keep this unknown.
                complete = null,
            ),
            record,
            record to note,
        )
    }

    fun powerDocument(bytes: ByteArray): Pair<FusionSource, JsonObject> {
        return powerDocument(bytes, sha256(bytes), emptyMap())
    }

    fun exporterBundle(bytes: ByteArray): ExporterBundleEvidence = exporterBundle(bytes) {}

    fun exporterBundle(bytes: ByteArray, check: () -> Unit): ExporterBundleEvidence {
        val artifactHash = sha256(bytes)
        val matchEntries = linkedMapOf<String, ByteArray>()
        val contentHashes = linkedMapOf<String, String>()
        val truncationLines = linkedMapOf<String, Int>()
        val playerNames = linkedMapOf<String, List<PlayerNameMapping>>()
        var manifest: JsonObject? = null
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                check()
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                when {
                    entry.name == "manifest.json" -> manifest = AppJson.parseToJsonElement(zip.readBytes().toString(Charsets.UTF_8)).jsonObject
                    entry.name.endsWith("/Power.log") -> {
                        val raw = zip.readBytes()
                        contentHashes[entry.name] = sha256(raw)
                        val session = entry.name.substringBefore('/')
                        var markerLine: Int? = null
                        val mappings = mutableListOf<PlayerNameMapping>()
                        raw.toString(Charsets.UTF_8).lineSequence().forEachIndexed { index, line ->
                            check()
                            if (markerLine == null && line.contains("Truncating log, which has reached the size limit")) markerLine = index + 1
                            val match = playerNameLine.find(line)
                            if (match != null) {
                                val name = match.groupValues[2].trim()
                                mappings += PlayerNameMapping(name, match.groupValues[1].toInt(), index + 1)
                            }
                        }
                        if (markerLine != null) truncationLines[session] = markerLine!!
                        if (mappings.isNotEmpty()) playerNames[session] = mappings.toList()
                    }
                    entry.name.matches(Regex(".*/match-[0-9]+\\.json")) -> matchEntries[entry.name] = zip.readBytes()
                }
            }
        }
        val diagnostics = mutableListOf<String>()
        if (manifest == null) diagnostics += "Bundle has no manifest.json"
        val declared = manifest?.get("sessions")?.let { sessions ->
            sessions.jsonArray.associate { session ->
                val obj = session.jsonObject
                (obj["session"]?.jsonPrimitive?.content ?: "") to (obj["source_sha256"]?.jsonPrimitive?.content ?: "")
            }
        }.orEmpty()
        for ((name, actual) in contentHashes) {
            val session = name.substringBefore('/')
            val expected = declared[session]
            if (expected != null && !expected.equals(actual, ignoreCase = true)) diagnostics += "Power.log hash mismatch for $session"
        }
        for ((session, line) in truncationLines) diagnostics += "Source truncation marker observed for $session at line $line"
        val lastMatchBySession = matchEntries.keys.groupBy { it.substringBefore('/') }
            .mapValues { (_, names) -> names.maxOrNull() }
        val matches = matchEntries.map { (name, data) ->
            val relevantHash = contentHashes.filterKeys { it.substringBefore('/') == name.substringBefore('/') }
            val parsed = powerDocument(data, artifactHash, relevantHash)
            val session = name.substringBefore('/')
            val truncationLine = truncationLines[session]
            val root = parsed.second
            val rootFields = root.toMutableMap()
            playerNames[session]?.let { mappings ->
                val lines = root["match"]?.jsonObject?.get("events")?.jsonArray.orEmpty()
                    .mapNotNull { it.jsonObject["source_line"]?.jsonPrimitive?.content?.toIntOrNull() }
                val first = lines.minOrNull()
                val last = lines.maxOrNull()
                // Controllers are match-local: later games can reuse/swap the same player names.
                val scoped = mappings.filter { first != null && last != null && it.sourceLine in first..last }
                rootFields["player_name_mappings"] = kotlinx.serialization.json.JsonArray(scoped.map { mapping ->
                    JsonObject(mapOf(
                        "name" to JsonPrimitive(mapping.name),
                        "controller" to JsonPrimitive(mapping.controller),
                        "source_line" to JsonPrimitive(mapping.sourceLine),
                    ))
                })
            }
            if (truncationLine != null && lastMatchBySession[session] == name) {
                val match = root.getValue("match").jsonObject
                val patchedMatch = JsonObject(match + mapOf(
                    "source_truncated" to JsonPrimitive(true),
                    "truncation_source_line" to JsonPrimitive(truncationLine),
                ))
                rootFields["match"] = patchedMatch
            }
            parsed.first to JsonObject(rootFields)
        }
        val verified = if (diagnostics.any { it.startsWith("Power.log hash mismatch") }) matches
            else CompletedMatchEquivalence.attach(bytes, matches, check)
        return ExporterBundleEvidence(artifactHash, manifest?.get("schema")?.jsonPrimitive?.contentOrNull, verified, diagnostics)
    }

    private fun powerDocument(bytes: ByteArray, artifactHash: String, contentHashes: Map<String, String>): Pair<FusionSource, JsonObject> {
        val root = AppJson.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        val documentHash = sha256(bytes)
        val match = root["match"]?.jsonObject ?: error("Power evidence has no match object")
        val index = match["index"]?.jsonPrimitive?.content ?: "unknown"
        val sourceContentHash = contentHashes.entries.firstOrNull { it.key.endsWith("/Power.log") }?.value ?: documentHash
        val source = FusionSource(
            id = "power:$sourceContentHash:$index",
            artifactSha256 = artifactHash,
            type = SourceType.ANDROID_POWER_EVIDENCE,
            schema = root["schema"]?.jsonPrimitive?.content,
            captureMethod = "power-log-shizuku",
            sessionAlias = root["source_session"]?.jsonPrimitive?.content,
            matchAlias = index,
            complete = match["completed"]?.jsonPrimitive?.content?.toBooleanStrictOrNull(),
            contentSha256 = contentHashes + ("match-document" to documentHash),
            artifactAliases = listOf(artifactHash),
        )
        return source to root
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

private data class PlayerNameMapping(val name: String, val controller: Int, val sourceLine: Int)
private val playerNameLine = Regex("PlayerID=([0-9]+), PlayerName=(.*)$")
