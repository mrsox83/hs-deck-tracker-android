package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class FusionTransportFailure { LIMIT, MALFORMED_JSON, MALFORMED_ZIP, UNSUPPORTED, IDENTITY_MISMATCH, HASH_MISMATCH }
class FusionTransportException(val failure: FusionTransportFailure) : IllegalArgumentException("Fusion transport rejected: $failure")
enum class FusionTransportKind { JSON, ZIP }
enum class FusionTransportComparison { EXACT_ORIGINAL_NO_NEW_GAME, SAME_IDENTITY_DIFFERENT_ARTIFACT_REVIEW, IDENTITY_CONFLICT_REVIEW, NEW_CANDIDATE_REVIEW }

@Serializable
data class FusionTransportSource(val id: String, val sha256: String, val type: SourceType)

@Serializable
data class FusionTransportIdentity(
    val fusedMatchId: String,
    val revision: Int,
    val fusionSchema: String,
    val producer: String,
    val sources: List<FusionTransportSource>,
    val trackerMatchId: String? = null,
    val trackerRevision: Int? = null,
)

/** Transport/schema verification only, not raw-source authentication or gameplay admission. */
class VerifiedFusionTransport internal constructor(
    private val original: ByteArray,
    val originalSha256: String,
    val transportSha256: String,
    val kind: FusionTransportKind,
    val identity: FusionTransportIdentity,
) {
    val originalBytes: Int get() = original.size
    fun copyOriginalJson(): ByteArray = original.copyOf()
    fun openOriginalJson() = ByteArrayInputStream(original)

    /** Advice only. This helper never admits games, edits a ledger or updates statistics. */
    fun compare(known: VerifiedFusionTransport): FusionTransportComparison = when {
        originalSha256 == known.originalSha256 && originalBytes == known.originalBytes -> FusionTransportComparison.EXACT_ORIGINAL_NO_NEW_GAME
        identity.fusedMatchId == known.identity.fusedMatchId && (identity.trackerMatchId != known.identity.trackerMatchId ||
            identity.sources.filter { it.type != SourceType.ANDROID_TRACKER_JSON } != known.identity.sources.filter { it.type != SourceType.ANDROID_TRACKER_JSON }) ->
            FusionTransportComparison.IDENTITY_CONFLICT_REVIEW
        identity.fusedMatchId == known.identity.fusedMatchId && identity.trackerMatchId == known.identity.trackerMatchId ->
            FusionTransportComparison.SAME_IDENTITY_DIFFERENT_ARTIFACT_REVIEW
        identity.trackerMatchId != null && identity.trackerMatchId == known.identity.trackerMatchId -> FusionTransportComparison.IDENTITY_CONFLICT_REVIEW
        else -> FusionTransportComparison.NEW_CANDIDATE_REVIEW
    }
}

/** Explicit opt-in, in-memory transport. No call sites in existing exports/imports and no file writes. */
object FusionTransport {
    const val SCHEMA = "hs-fusion-transport/1"
    const val MAX_ARCHIVE_BYTES = 5 * 1024 * 1024
    const val MAX_JSON_BYTES = 32 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 16 * 1024
    private const val JSON_ENTRY = "fusion.json"
    private const val MANIFEST_ENTRY = "manifest.json"
    private const val DEADLINE_NANOS = 30_000_000_000L
    private val strict = Json(AppJson) { isLenient = false; coerceInputValues = false }
    private val manifestJson = Json(strict) { ignoreUnknownKeys = false }

    @Serializable
    private data class Manifest(val schema: String, val payloadEntry: String, val originalBytes: Int,
        val originalSha256: String, val identity: FusionTransportIdentity)

    private class Guard(val check: () -> Unit) {
        private val started = System.nanoTime()
        fun tick() { check(); insist(System.nanoTime() - started <= DEADLINE_NANOS, FusionTransportFailure.LIMIT) }
    }
    private fun insist(ok: Boolean, failure: FusionTransportFailure) { if (!ok) throw FusionTransportException(failure) }

    fun pack(originalJson: ByteArray, check: () -> Unit = {}): ByteArray = safe(FusionTransportFailure.MALFORMED_JSON) {
        val guard = Guard(check)
        insist(originalJson.size in 1..MAX_JSON_BYTES, FusionTransportFailure.LIMIT)
        val original = originalJson.copyOf()
        val identity = validateJson(original, guard)
        val manifest = manifestJson.encodeToString(Manifest.serializer(), Manifest(SCHEMA, JSON_ENTRY, original.size, hash(original, guard), identity)).toByteArray()
        insist(manifest.size <= MAX_MANIFEST_BYTES, FusionTransportFailure.LIMIT)
        val buffer = ByteArrayOutputStream()
        val bounded = object : OutputStream() {
            override fun write(b: Int) { guard.tick(); insist(buffer.size() < MAX_ARCHIVE_BYTES, FusionTransportFailure.LIMIT); buffer.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                guard.tick(); insist(len <= MAX_ARCHIVE_BYTES - buffer.size(), FusionTransportFailure.LIMIT); buffer.write(b, off, len)
            }
        }
        ZipOutputStream(bounded).use { zip ->
            zip.setLevel(9)
            for ((name, data) in listOf(MANIFEST_ENTRY to manifest, JSON_ENTRY to original)) {
                guard.tick()
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                var offset = 0
                while (offset < data.size) { guard.tick(); val count = minOf(8192, data.size - offset); zip.write(data, offset, count); offset += count }
                zip.closeEntry()
            }
        }
        buffer.toByteArray()
    }

    /** Legacy JSON remains supported; this does not change automatic production intake routing. */
    fun open(input: ByteArray, check: () -> Unit = {}): VerifiedFusionTransport = safe(FusionTransportFailure.MALFORMED_ZIP) {
        val guard = Guard(check)
        val zip = input.size >= 4 && input[0] == 0x50.toByte() && input[1] == 0x4b.toByte()
        insist(input.size in 1..if (zip) MAX_ARCHIVE_BYTES else MAX_JSON_BYTES, FusionTransportFailure.LIMIT)
        val bytes = input.copyOf()
        if (!zip) {
            val identity = validateJson(bytes, guard)
            val sha = hash(bytes, guard)
            return@safe VerifiedFusionTransport(bytes, sha, sha, FusionTransportKind.JSON, identity)
        }
        val expected = validateZipLayout(bytes, guard)
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { stream ->
            repeat(2) {
                guard.tick()
                val entry = stream.nextEntry ?: throw FusionTransportException(FusionTransportFailure.MALFORMED_ZIP)
                val meta = expected[entry.name] ?: throw FusionTransportException(FusionTransportFailure.MALFORMED_ZIP)
                insist(entry.name !in entries && !entry.isDirectory && entry.method == meta.method, FusionTransportFailure.MALFORMED_ZIP)
                val result = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    guard.tick(); val count = stream.read(chunk)
                    if (count < 0) break
                    insist(count <= meta.size - result.size(), FusionTransportFailure.LIMIT)
                    result.write(chunk, 0, count)
                }
                insist(result.size() == meta.size, FusionTransportFailure.MALFORMED_ZIP)
                insist(entry.crc == meta.crc && entry.size == meta.size.toLong() && entry.compressedSize == meta.compressed.toLong(), FusionTransportFailure.MALFORMED_ZIP)
                stream.closeEntry() // ZipInputStream also verifies actual CRC/data descriptor.
                entries[entry.name] = result.toByteArray()
            }
            insist(stream.nextEntry == null, FusionTransportFailure.MALFORMED_ZIP)
        }
        val manifestBytes = entries.getValue(MANIFEST_ENTRY)
        scanJson(manifestBytes, guard, manifest = true)
        val manifest = safe(FusionTransportFailure.MALFORMED_JSON) {
            manifestJson.decodeFromString(Manifest.serializer(), utf8(manifestBytes))
        }
        insist(manifest.schema == SCHEMA && manifest.payloadEntry == JSON_ENTRY, FusionTransportFailure.UNSUPPORTED)
        val original = entries.getValue(JSON_ENTRY)
        insist(manifest.originalBytes == original.size, FusionTransportFailure.IDENTITY_MISMATCH)
        val sha = hash(original, guard)
        insist(manifest.originalSha256 == sha, FusionTransportFailure.HASH_MISMATCH)
        val identity = validateJson(original, guard)
        insist(manifest.identity == identity, FusionTransportFailure.IDENTITY_MISMATCH)
        VerifiedFusionTransport(original, sha, hash(bytes, guard), FusionTransportKind.ZIP, identity)
    }

    private fun validateJson(bytes: ByteArray, guard: Guard): FusionTransportIdentity = safe(FusionTransportFailure.MALFORMED_JSON) {
        scanJson(bytes, guard)
        val match = strict.decodeFromString(FusedMatch.serializer(), utf8(bytes))
        insist(match.schema == FUSION_SCHEMA, FusionTransportFailure.UNSUPPORTED)
        // Do not re-run gameplay derivations here: consumers retain their existing provenance
        // validation. Transport cannot authenticate raw claims or authorize game admission.
        guard.tick()
        fun token(value: String) { insist(value.isNotBlank() && value.length <= 256, FusionTransportFailure.IDENTITY_MISMATCH) }
        token(match.matchId); token(match.fusionVersion)
        insist(match.revision > 0, FusionTransportFailure.IDENTITY_MISMATCH)
        val sources = match.sources.map { source ->
            guard.tick(); token(source.id)
            insist(source.artifactSha256.matches(Regex("[0-9a-f]{64}")), FusionTransportFailure.IDENTITY_MISMATCH)
            FusionTransportSource(source.id, source.artifactSha256, source.type)
        }.sortedBy { it.id }
        insist(sources.map { it.id }.distinct().size == sources.size, FusionTransportFailure.IDENTITY_MISMATCH)
        val trackers = match.sources.filter { it.type == SourceType.ANDROID_TRACKER_JSON }
        insist(trackers.size <= 1, FusionTransportFailure.IDENTITY_MISMATCH)
        val tracker = trackers.singleOrNull()?.matchAlias
        tracker?.let(::token)
        match.userNote?.let { note ->
            insist(note.trackerRevision > 0 && tracker != null && note.trackerMatchId == tracker, FusionTransportFailure.IDENTITY_MISMATCH)
        }
        FusionTransportIdentity(match.matchId, match.revision, match.schema, match.fusionVersion,
            java.util.Collections.unmodifiableList(sources), tracker, match.userNote?.trackerRevision)
    }

    private fun utf8(bytes: ByteArray) = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()

    private enum class JsonGrammarState { FIRST_KEY, KEY, COLON, FIRST_VALUE, VALUE, END }

    /** Validate even ignored extension values: serializer skip logic is not full JSON validation. */
    private fun validateJsonGrammar(bytes: ByteArray, guard: Guard) {
        data class Frame(val objectMode: Boolean, var state: JsonGrammarState)
        val frames = mutableListOf<Frame>()
        var index = 0
        var checkedAt = -4096
        var rootRead = false
        fun tick() { if (index - checkedAt >= 4096) { guard.tick(); checkedAt = index } }
        fun bad(): Nothing = throw FusionTransportException(FusionTransportFailure.MALFORMED_JSON)
        fun current(): Char { if (index >= bytes.size) bad(); return (bytes[index].toInt() and 255).toChar() }
        fun white() { while (index < bytes.size && current() in " \t\r\n") { tick(); index++ } }
        fun boundary() { if (index < bytes.size && current() !in " \t\r\n,]}") bad() }
        fun string() {
            if (current() != '"') bad()
            index++
            while (index < bytes.size) {
                tick()
                val c = current(); index++
                if (c == '"') return
                if (c.code < 32) bad()
                if (c == '\\') {
                    val escaped = current(); index++
                    if (escaped == 'u') repeat(4) {
                        if (current() !in "0123456789abcdefABCDEF") bad()
                        index++
                    } else if (escaped !in "\"\\/bfnrt") bad()
                }
            }
            bad()
        }
        fun number() {
            if (current() == '-') index++
            when (current()) {
                '0' -> index++
                in '1'..'9' -> while (index < bytes.size && current() in '0'..'9') { tick(); index++ }
                else -> bad()
            }
            fun digits() {
                if (index >= bytes.size || current() !in '0'..'9') bad()
                while (index < bytes.size && current() in '0'..'9') { tick(); index++ }
            }
            if (index < bytes.size && current() == '.') { index++; digits() }
            if (index < bytes.size && current() in "eE") {
                index++
                if (index < bytes.size && current() in "+-") index++
                digits()
            }
            boundary()
        }
        fun literal(expected: String) { for (c in expected) { if (current() != c) bad(); index++ }; boundary() }
        fun value(parent: Frame?) {
            parent?.state = JsonGrammarState.END
            if (parent == null) rootRead = true
            when (current()) {
                '{', '[' -> {
                    val objectMode = current() == '{'; index++
                    frames += Frame(objectMode, if (objectMode) JsonGrammarState.FIRST_KEY else JsonGrammarState.FIRST_VALUE)
                    insist(frames.size <= 64, FusionTransportFailure.LIMIT)
                }
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> number()
                else -> bad()
            }
        }
        while (true) {
            tick(); white()
            val frame = frames.lastOrNull()
            if (frame == null) {
                if (rootRead) { if (index != bytes.size) bad(); break }
                if (index == bytes.size) bad()
                value(null)
                continue
            }
            when (frame.state) {
                JsonGrammarState.FIRST_KEY, JsonGrammarState.KEY -> {
                    if (frame.state == JsonGrammarState.FIRST_KEY && current() == '}') { index++; frames.removeAt(frames.lastIndex) }
                    else { string(); frame.state = JsonGrammarState.COLON }
                }
                JsonGrammarState.COLON -> { if (current() != ':') bad(); index++; frame.state = JsonGrammarState.VALUE }
                JsonGrammarState.FIRST_VALUE -> {
                    if (current() == ']') { index++; frames.removeAt(frames.lastIndex) } else value(frame)
                }
                JsonGrammarState.VALUE -> value(frame)
                JsonGrammarState.END -> when (current()) {
                    ',' -> { index++; frame.state = if (frame.objectMode) JsonGrammarState.KEY else JsonGrammarState.VALUE }
                    if (frame.objectMode) '}' else ']' -> { index++; frames.removeAt(frames.lastIndex) }
                    else -> bad()
                }
            }
        }
        guard.tick()
    }

    /** Bounded grammar, duplicate-key and identity-type checks before typed decoding. */
    private fun scanJson(bytes: ByteArray, guard: Guard, manifest: Boolean = false) = safe(FusionTransportFailure.MALFORMED_JSON) {
        insist(bytes.size in 1..MAX_JSON_BYTES, FusionTransportFailure.LIMIT)
        validateJsonGrammar(bytes, guard)
        data class Frame(val objectMode: Boolean, var keyExpected: Boolean = true, val keys: MutableSet<String> = hashSetOf(),
            var key: String? = null, var valueExpected: Boolean = false)
        val frames = mutableListOf<Frame>()
        var quoted = false; var escaped = false; var start = 0; var units = 0
        var openKeyChars = 0
        bytes.forEachIndexed { index, value ->
            if (index % 4096 == 0) guard.tick()
            val c = value.toInt().toChar()
            val frameAtValue = frames.lastOrNull()
            if (!quoted && frameAtValue?.valueExpected == true && c !in " \t\r\n:") {
                val rule = when {
                    frames.size == 1 && manifest -> when (frameAtValue.key) {
                        "schema", "payloadEntry", "originalSha256" -> 's'
                        "originalBytes" -> 'i'
                        "identity" -> '{'
                        else -> null
                    }
                    frames.size == 1 && !manifest -> when (frameAtValue.key) {
                        "schema", "matchId", "fusionVersion" -> 's'
                        "revision" -> 'i'
                        "sources", "events", "choices", "snapshots" -> '['
                        "entities", "pairing" -> '{'
                        "userNote" -> 'O'
                        else -> null
                    }
                    manifest && frames.size == 2 && frames.first().key == "identity" -> when (frameAtValue.key) {
                        "fusedMatchId", "fusionSchema", "producer" -> 's'
                        "revision" -> 'i'
                        "trackerRevision" -> 'I'
                        "trackerMatchId" -> 'S'
                        "sources" -> '['
                        else -> null
                    }
                    !manifest && frames.size == 3 && frames.first().key == "sources" && !frames[1].objectMode -> when (frameAtValue.key) {
                        "id", "artifactSha256", "type" -> 's'
                        "matchAlias" -> 'S'
                        else -> null
                    }
                    !manifest && frames.size == 2 && frames.first().key == "userNote" -> when (frameAtValue.key) {
                        "trackerRevision" -> 'i'
                        "trackerMatchId", "trackerSha256", "state" -> 's'
                        "text" -> 'S'
                        else -> null
                    }
                    manifest && frames.size == 4 && frames.first().key == "identity" && frames[1].key == "sources" && !frames[2].objectMode -> when (frameAtValue.key) {
                        "id", "sha256", "type" -> 's'
                        else -> null
                    }
                    else -> null
                }
                val valid = when (rule) {
                    null -> true
                    's' -> c == '"'
                    'S' -> c == '"' || c == 'n'
                    'i' -> c == '-' || c in '0'..'9'
                    'I' -> c == 'n' || c == '-' || c in '0'..'9'
                    'O' -> c == 'n' || c == '{'
                    else -> c == rule
                }
                insist(valid, FusionTransportFailure.MALFORMED_JSON)
                frameAtValue.valueExpected = false
            }
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') {
                    quoted = false
                    val frame = frames.lastOrNull()
                    if (frame?.objectMode == true && frame.keyExpected) {
                        insist(index - start <= 1538, FusionTransportFailure.LIMIT)
                        val key = strict.decodeFromString(String.serializer(), utf8(bytes.copyOfRange(start, index + 1)))
                        insist(key.length <= 256 && frame.keys.add(key), FusionTransportFailure.MALFORMED_JSON)
                        openKeyChars += key.length
                        insist(frame.keys.size <= 16_384 && openKeyChars <= 1_048_576, FusionTransportFailure.LIMIT)
                        frame.keyExpected = false
                        frame.key = key
                    }
                }
            } else when (c) {
                '"' -> { quoted = true; start = index; units++ }
                '{', '[' -> { frames += Frame(c == '{'); units++; insist(frames.size <= 64, FusionTransportFailure.LIMIT) }
                '}', ']' -> {
                    insist(frames.isNotEmpty(), FusionTransportFailure.MALFORMED_JSON)
                    val frame = frames.removeAt(frames.lastIndex)
                    insist(frame.objectMode == (c == '}'), FusionTransportFailure.MALFORMED_JSON)
                    openKeyChars -= frame.keys.sumOf { it.length }
                }
                ',' -> { units++; frames.lastOrNull()?.let { if (it.objectMode) it.keyExpected = true } }
                ':' -> frames.lastOrNull()?.let { if (it.objectMode) it.valueExpected = true }
            }
            insist(units <= 4_000_000, FusionTransportFailure.LIMIT)
        }
        insist(!quoted && frames.isEmpty(), FusionTransportFailure.MALFORMED_JSON)
        guard.tick()
    }

    private fun hash(bytes: ByteArray, guard: Guard): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0
        while (offset < bytes.size) { guard.tick(); val count = minOf(8192, bytes.size - offset); digest.update(bytes, offset, count); offset += count }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private data class Entry(val name: String, val method: Int, val flags: Int, val crc: Long, val compressed: Int,
        val size: Int, val local: Int)

    /** Require a complete, single-disk non-ZIP64 archive, not merely readable local headers. */
    private fun validateZipLayout(bytes: ByteArray, guard: Guard): Map<String, Entry> {
        fun range(at: Int, count: Int) { insist(at >= 0 && count >= 0 && at <= bytes.size - count, FusionTransportFailure.MALFORMED_ZIP) }
        fun u16(at: Int): Int { range(at, 2); return (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8) }
        fun u32(at: Int): Long { range(at, 4); return (0..3).fold(0L) { v, i -> v or ((bytes[at + i].toLong() and 255) shl (i * 8)) } }
        fun number(at: Int): Int { val v = u32(at); insist(v <= Int.MAX_VALUE, FusionTransportFailure.MALFORMED_ZIP); return v.toInt() }
        fun extras(at: Int, length: Int) {
            range(at, length); var p = at
            while (p < at + length) { guard.tick(); range(p, 4); val tag = u16(p); val n = u16(p + 2); insist(tag != 1 && n <= at + length - p - 4, FusionTransportFailure.UNSUPPORTED); p += 4 + n }
        }
        val end = bytes.size - 22
        insist(end >= 0 && u32(end) == 0x06054b50L, FusionTransportFailure.MALFORMED_ZIP)
        insist(u16(end + 4) == 0 && u16(end + 6) == 0 && u16(end + 8) == 2 && u16(end + 10) == 2 && u16(end + 20) == 0,
            FusionTransportFailure.MALFORMED_ZIP)
        val central = number(end + 16)
        insist(number(end + 12).toLong() + central == end.toLong(), FusionTransportFailure.MALFORMED_ZIP)
        var p = central
        val records = mutableListOf<Entry>()
        repeat(2) {
            guard.tick(); range(p, 46); insist(u32(p) == 0x02014b50L, FusionTransportFailure.MALFORMED_ZIP)
            val flags = u16(p + 8); val method = u16(p + 10)
            insist(flags and 0xF7F7 == 0 && method in setOf(0, 8) && u16(p + 6) in 10..20, FusionTransportFailure.UNSUPPORTED)
            val n = u16(p + 28); val extra = u16(p + 30); val comment = u16(p + 32)
            range(p + 46, n + extra + comment)
            val name = utf8(bytes.copyOfRange(p + 46, p + 46 + n))
            insist(name in setOf(JSON_ENTRY, MANIFEST_ENTRY) && records.none { it.name == name } && comment == 0 && u16(p + 34) == 0,
                FusionTransportFailure.MALFORMED_ZIP)
            val attrs = u32(p + 38)
            insist(attrs and 0x10L == 0L && (attrs ushr 16) and 0xF000L != 0xA000L, FusionTransportFailure.UNSUPPORTED)
            val size = number(p + 24)
            insist(size in 1..if (name == JSON_ENTRY) MAX_JSON_BYTES else MAX_MANIFEST_BYTES, FusionTransportFailure.LIMIT)
            extras(p + 46 + n, extra)
            records += Entry(name, method, flags, u32(p + 16), number(p + 20), size, number(p + 42))
            p += 46 + n + extra + comment
        }
        insist(p == end && records.map { it.name }.toSet() == setOf(JSON_ENTRY, MANIFEST_ENTRY), FusionTransportFailure.MALFORMED_ZIP)
        var next = 0
        for (entry in records.sortedBy { it.local }) {
            guard.tick(); val at = entry.local
            range(at, 30)
            insist(at == next && u32(at) == 0x04034b50L && u16(at + 4) in 10..20 && u16(at + 6) == entry.flags && u16(at + 8) == entry.method,
                FusionTransportFailure.MALFORMED_ZIP)
            val n = u16(at + 26); val extra = u16(at + 28)
            range(at + 30, n + extra)
            insist(utf8(bytes.copyOfRange(at + 30, at + 30 + n)) == entry.name, FusionTransportFailure.MALFORMED_ZIP)
            extras(at + 30 + n, extra)
            val data = at + 30 + n + extra
            insist(entry.compressed <= central - data, FusionTransportFailure.MALFORMED_ZIP)
            next = data + entry.compressed
            if (entry.flags and 8 != 0) {
                if (u32(next) == 0x08074b50L) next += 4
                insist(u32(next) == entry.crc && number(next + 4) == entry.compressed && number(next + 8) == entry.size, FusionTransportFailure.MALFORMED_ZIP)
                next += 12
                insist(u32(at + 14) in setOf(0L, entry.crc) && number(at + 18) in setOf(0, entry.compressed) && number(at + 22) in setOf(0, entry.size), FusionTransportFailure.MALFORMED_ZIP)
            } else insist(u32(at + 14) == entry.crc && number(at + 18) == entry.compressed && number(at + 22) == entry.size, FusionTransportFailure.MALFORMED_ZIP)
        }
        insist(next == central, FusionTransportFailure.MALFORMED_ZIP)
        return records.associateBy { it.name }
    }

    private inline fun <T> safe(default: FusionTransportFailure, block: () -> T): T = try { block() }
    catch (error: CancellationException) { throw error }
    catch (error: FusionTransportException) { throw error }
    catch (_: Exception) { throw FusionTransportException(default) }
}
