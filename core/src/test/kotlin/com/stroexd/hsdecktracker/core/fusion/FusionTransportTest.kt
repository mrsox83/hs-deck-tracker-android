package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.*

class FusionTransportTest {
    private fun fixture(revision: Int = 1, id: String = "synthetic-match") = FusedMatch(FUSION_SCHEMA, id, revision,
        "android-r3/9", listOf(FusionSource("power:synthetic", "a".repeat(64), SourceType.ANDROID_POWER_EVIDENCE,
            captureMethod = "synthetic")), PairingDecision(PairingStatus.PENDING, candidates = emptyList(), reason = "Synthetic"),
        emptyList(), emptyMap(), emptyList(), emptyList())
    private fun json(match: FusedMatch = fixture()) = AppJson.encodeToString(FusedMatch.serializer(), match).toByteArray()
    private fun entries(bytes: ByteArray): List<Pair<String, ByteArray>> = buildList {
        ZipInputStream(bytes.inputStream()).use { zip -> while (true) { val entry = zip.nextEntry ?: break; add(entry.name to zip.readBytes()) } }
    }
    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip -> entries.forEach { (name, data) -> zip.putNextEntry(ZipEntry(name).apply { time = 0 }); zip.write(data); zip.closeEntry() } }
        return out.toByteArray()
    }
    private fun mutateManifest(archive: ByteArray, change: (JsonObject) -> JsonObject): ByteArray = zip(entries(archive).map { (name, data) ->
        name to if (name == "manifest.json") change(AppJson.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject).toString().toByteArray() else data
    })
    private fun fail(bytes: ByteArray, expected: FusionTransportFailure? = null) {
        val error = assertFailsWith<FusionTransportException> { FusionTransport.open(bytes) }
        if (expected != null) assertEquals(expected, error.failure)
    }
    private fun u16(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
    private fun u32(bytes: ByteArray, at: Int) = (0..3).fold(0) { n, i -> n or ((bytes[at + i].toInt() and 255) shl (8 * i)) }
    private fun put32(bytes: ByteArray, at: Int, value: Int) { repeat(4) { i -> bytes[at + i] = (value ushr (8 * i)).toByte() } }
    private fun central(bytes: ByteArray) = u32(bytes, bytes.size - 6)

    @Test fun exactOriginalAndLegacyJsonArePreservedWithSeparateTransportIdentity() {
        val original = json(); val before = original.copyOf()
        val packed = FusionTransport.pack(original)
        assertContentEquals(before, original)
        val plain = FusionTransport.open(original); val extracted = FusionTransport.open(packed)
        assertContentEquals(original, extracted.copyOriginalJson())
        assertEquals(FusionTransportKind.JSON, plain.kind); assertEquals(FusionTransportKind.ZIP, extracted.kind)
        assertEquals(plain.identity, extracted.identity)
        assertEquals(plain.originalSha256, extracted.originalSha256)
        assertNotEquals(extracted.originalSha256, extracted.transportSha256)
        assertEquals(FusionTransportComparison.EXACT_ORIGINAL_NO_NEW_GAME, extracted.compare(plain))
        assertContentEquals(packed, FusionTransport.pack(original))
        val returned = extracted.copyOriginalJson(); returned[0] = 0
        assertContentEquals(original, extracted.copyOriginalJson())
    }

    @Test fun duplicateTransportDoesNotTurnRevisionOrIdentityConflictIntoANewGame() {
        val a = FusionTransport.open(json())
        assertEquals(FusionTransportComparison.SAME_IDENTITY_DIFFERENT_ARTIFACT_REVIEW, FusionTransport.open(json(fixture(2))).compare(a))
        assertEquals(FusionTransportComparison.NEW_CANDIDATE_REVIEW, FusionTransport.open(json(fixture(id = "another-match"))).compare(a))
        fun tracked(id: String) = fixture(id = id).copy(sources = fixture().sources + FusionSource("tracker:synthetic", "b".repeat(64),
            SourceType.ANDROID_TRACKER_JSON, captureMethod = "synthetic", matchAlias = "synthetic-tracker"))
        assertEquals(FusionTransportComparison.IDENTITY_CONFLICT_REVIEW, FusionTransport.open(json(tracked("other"))).compare(FusionTransport.open(json(tracked("one")))))
        val changedPower = fixture().copy(sources = fixture().sources.map { it.copy(artifactSha256 = "c".repeat(64)) })
        assertEquals(FusionTransportComparison.IDENTITY_CONFLICT_REVIEW, FusionTransport.open(json(changedPower)).compare(a))
    }

    @Test fun prettyUnicodeNotesUnknownFieldsAndSourcePointersStayByteIdentical() {
        val match = fixture().copy(unknownFields = mapOf("synthetic-extension" to JsonPrimitive("café 😀\n")))
        val original = AppJson.parseToJsonElement(json(match).toString(Charsets.UTF_8)).toString().replace(",", ",\n").toByteArray()
        assertContentEquals(original, FusionTransport.open(FusionTransport.pack(original)).copyOriginalJson())
    }

    @Test fun incompleteCentralDirectoryAndTruncationAreRejected() {
        val packed = FusionTransport.pack(json())
        for (size in listOf(0, 1, 4, packed.size - 1, packed.size - 22, central(packed))) fail(packed.copyOf(size))
        fail(packed + byteArrayOf(0))
        val changed = packed.copyOf(); put32(changed, changed.size - 10, 0); fail(changed)
    }

    @Test fun unexpectedMultipleAndTraversalEntriesAreRejected() {
        val original = entries(FusionTransport.pack(json()))
        for (name in listOf("../fusion.json", "/fusion.json", "dir/fusion.json", "dir\\fusion.json", "C:\\fusion.json", "FUSION.json"))
            fail(zip(original.map { if (it.first == "fusion.json") name to it.second else it }))
        fail(zip(original + ("extra.json" to json())))
        fail(zip(original.take(1)))
        val packed = zip(original)
        val c = central(packed)
        val second = c + 46 + u16(packed, c + 28) + u16(packed, c + 30)
        val duplicate = packed.copyOf()
        // Point the second central record at the first local record; duplicated/overlap rejected.
        put32(duplicate, second + 42, 0); fail(duplicate)
    }

    @Test fun actualAndDeclaredPayloadSizesAreBounded() {
        assertFailsWith<FusionTransportException> { FusionTransport.pack(ByteArray(FusionTransport.MAX_JSON_BYTES + 1)) }
        fail(ByteArray(FusionTransport.MAX_ARCHIVE_BYTES + 1).apply { this[0] = 0x50; this[1] = 0x4b }, FusionTransportFailure.LIMIT)
        val packed = FusionTransport.pack(json()); val changed = packed.copyOf(); val c = central(changed)
        put32(changed, c + 24, FusionTransport.MAX_MANIFEST_BYTES + 1); fail(changed, FusionTransportFailure.LIMIT)
        val oversized = entries(packed).map { (name, data) -> name to if (name == "manifest.json") ByteArray(FusionTransport.MAX_MANIFEST_BYTES + 1) { 32 } else data }
        fail(zip(oversized), FusionTransportFailure.LIMIT)
    }

    @Test fun manifestHashIdentityAndSchemaMustMatchDecodedOriginal() {
        val packed = FusionTransport.pack(json())
        fail(mutateManifest(packed) { JsonObject(it + ("originalSha256" to JsonPrimitive("0".repeat(64)))) }, FusionTransportFailure.HASH_MISMATCH)
        fail(mutateManifest(packed) { JsonObject(it + ("originalBytes" to JsonPrimitive(1))) }, FusionTransportFailure.IDENTITY_MISMATCH)
        fail(mutateManifest(packed) { root -> JsonObject(root + ("identity" to JsonObject(root.getValue("identity").jsonObject + ("fusedMatchId" to JsonPrimitive("other"))))) }, FusionTransportFailure.IDENTITY_MISMATCH)
        fail(mutateManifest(packed) { JsonObject(it + ("schema" to JsonPrimitive("unsupported/99"))) }, FusionTransportFailure.UNSUPPORTED)
        fail(mutateManifest(packed) { JsonObject(it + ("payloadEntry" to JsonPrimitive("../fusion.json"))) }, FusionTransportFailure.UNSUPPORTED)
        fail(json(fixture().copy(schema = "hs-fused-match/99")), FusionTransportFailure.UNSUPPORTED)
    }

    @Test fun malformedAndAmbiguousJsonAndManifestAreRejected() {
        fail("{".toByteArray(), FusionTransportFailure.MALFORMED_JSON)
        fail(byteArrayOf(0xff.toByte()), FusionTransportFailure.MALFORMED_JSON)
        val original = json().toString(Charsets.UTF_8)
        fail(original.replaceFirst("\"revision\":1", "\"revision\":1,\"revision\":1").toByteArray(), FusionTransportFailure.MALFORMED_JSON)
        fail(original.replaceFirst("\"revision\":1", "\"revision\":\"1\"").toByteArray(), FusionTransportFailure.MALFORMED_JSON)
        fail(original.replaceFirst("\"matchId\":\"synthetic-match\"", "\"matchId\":123").toByteArray(), FusionTransportFailure.MALFORMED_JSON)
        val packed = FusionTransport.pack(json())
        fail(zip(entries(packed).map { (n, b) -> n to if (n == "manifest.json") "{".toByteArray() else b }), FusionTransportFailure.MALFORMED_JSON)
    }

    @Test fun localCentralEncryptionZip64AndChecksumDisagreementsAreRejected() {
        val packed = FusionTransport.pack(json()); val c = central(packed)
        fail(packed.copyOf().apply { this[c + 8] = (this[c + 8].toInt() or 1).toByte() }, FusionTransportFailure.UNSUPPORTED)
        fail(packed.copyOf().apply { put32(this, c + 24, -1) })
        fail(packed.copyOf().apply { this[c + 10] = 99 }, FusionTransportFailure.UNSUPPORTED)
        fail(packed.copyOf().apply { this[8] = 0 })
        fail(packed.copyOf().apply { this[35] = (this[35].toInt() xor 4).toByte() })
    }

    @Test fun cancellationIsNeverConvertedToAnAcceptanceOrOrdinaryParseError() {
        assertFailsWith<CancellationException> { FusionTransport.pack(json()) { throw CancellationException() } }
        assertFailsWith<CancellationException> { FusionTransport.open(json()) { throw CancellationException() } }
        val packed = FusionTransport.pack(json())
        assertFailsWith<CancellationException> { FusionTransport.open(packed) { throw CancellationException() } }
    }

    @Test fun unsupportedManifestExtrasAndDuplicateKeysAreRejected() {
        val packed = FusionTransport.pack(json())
        fail(mutateManifest(packed) { JsonObject(it + ("unknownExtension" to JsonPrimitive(true))) }, FusionTransportFailure.MALFORMED_JSON)
        val duplicate = entries(packed).map { (n, b) -> n to if (n == "manifest.json")
            b.toString(Charsets.UTF_8).replaceFirst("\"schema\":", "\"schema\":\"hs-fusion-transport/1\",\"schema\":").toByteArray() else b }
        fail(zip(duplicate), FusionTransportFailure.MALFORMED_JSON)
    }

    @Test fun actualInflationCannotExceedTheDeclaredBoundEvenWithAConsistentDirectory() {
        val packed = FusionTransport.pack(json())
        val changed = packed.copyOf(); val c1 = central(changed)
        val c2 = c1 + 46 + u16(changed, c1 + 28) + u16(changed, c1 + 30)
        val local = u32(changed, c2 + 42)
        val data = local + 30 + u16(changed, local + 26) + u16(changed, local + 28)
        val descriptor = data + u32(changed, c2 + 20)
        put32(changed, c2 + 24, 1)
        put32(changed, descriptor + 12, 1)
        fail(changed)
    }

    @Test fun olderV1JsonWithoutOptionalArchivesOrNewFieldsRemainsReadableAndUnchanged() {
        val match = fixture().copy(fusionVersion = "android-r3/2")
        val root = AppJson.parseToJsonElement(json(match).toString(Charsets.UTF_8)).jsonObject
        val original = JsonObject(root - setOf("entityEpochs", "unknownFields", "continuations", "revision")).toString().toByteArray()
        val plain = FusionTransport.open(original)
        val packed = FusionTransport.open(FusionTransport.pack(original))
        assertContentEquals(original, packed.copyOriginalJson())
        assertEquals(1, plain.identity.revision)
        assertEquals(FusionTransportComparison.EXACT_ORIGINAL_NO_NEW_GAME, packed.compare(plain))
    }

    @Test fun trackerRevisionAndUnicodeNoteBindToActualPayloadMetadata() {
        val sha = "b".repeat(64)
        val tracker = FusionSource("tracker:$sha", sha, SourceType.ANDROID_TRACKER_JSON, captureMethod = "synthetic", matchAlias = "synthetic-tracker")
        val note = UserNoteAnnotation(UserNoteState.TEXT, "café 😀\nexact text", "synthetic-tracker", 2, sha,
            EvidenceRef(tracker.id, jsonPointer = "/notes", rule = "tracker-user-note/1"))
        val match = fixture().copy(sources = fixture().sources + tracker, userNote = note)
        val original = json(match)
        val packed = FusionTransport.pack(original)
        val extracted = FusionTransport.open(packed)
        assertContentEquals(original, extracted.copyOriginalJson())
        assertEquals("synthetic-tracker", extracted.identity.trackerMatchId)
        assertEquals(2, extracted.identity.trackerRevision)
        fail(json(match.copy(userNote = note.copy(trackerMatchId = "unrelated"))), FusionTransportFailure.IDENTITY_MISMATCH)
        fail(json(match.copy(userNote = note.copy(trackerRevision = 0))), FusionTransportFailure.IDENTITY_MISMATCH)
        fail(mutateManifest(packed) { root -> JsonObject(root + ("identity" to JsonObject(root.getValue("identity").jsonObject + ("trackerRevision" to JsonPrimitive("2"))))) }, FusionTransportFailure.MALFORMED_JSON)
    }

    private fun malformedExtension(value: String) = (json().toString(Charsets.UTF_8).dropLast(1) + ",\"extension\":$value}").toByteArray()

    @Test fun reviewMalformedIgnoredValuesAreRejectedInPlainInput() {
        for (value in listOf("[1,,2]", "{\"a\":}", "truE", "[1,]", "{\"a\":1,}", "01", "1.", "+1", "NaN", "\"bad\nvalue\"", "\"bad\\x00\""))
            fail(malformedExtension(value), FusionTransportFailure.MALFORMED_JSON)
        for (value in listOf("[1,-0,1.25e+2,true,false,null,{\"text\":\"\\u0041\"}]", "{\"array\":[],\"object\":{}}")) {
            val original = malformedExtension(value)
            assertContentEquals(original, FusionTransport.open(FusionTransport.pack(original)).copyOriginalJson())
        }
    }

    @Test fun reviewMalformedIgnoredValuesAreRejectedByPackager() {
        for (value in listOf("[1,,2]", "{\"a\":}", "truE")) {
            val error = assertFailsWith<FusionTransportException> { FusionTransport.pack(malformedExtension(value)) }
            assertEquals(FusionTransportFailure.MALFORMED_JSON, error.failure)
        }
    }

    @Test fun reviewHashCoherentZipStillRejectsMalformedIgnoredJson() {
        val valid = FusionTransport.pack(json())
        for (value in listOf("[1,,2]", "{\"a\":}", "truE")) {
            val bad = malformedExtension(value)
            val changed = entries(valid).map { (name, data) -> name to if (name == "fusion.json") bad else {
                val m = AppJson.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject
                JsonObject(m + mapOf("originalBytes" to JsonPrimitive(bad.size), "originalSha256" to JsonPrimitive(EvidenceAdapters.sha256(bad)))).toString().toByteArray()
            } }
            fail(zip(changed), FusionTransportFailure.MALFORMED_JSON)
        }
    }

    @Test fun reviewPayloadNoteIdentityPrimitiveTypesAreNotCoerced() {
        val sha = "b".repeat(64)
        val tracker = FusionSource("tracker:$sha", sha, SourceType.ANDROID_TRACKER_JSON, captureMethod = "synthetic", matchAlias = "123")
        val note = UserNoteAnnotation(UserNoteState.TEXT, "synthetic", "123", 2, sha,
            EvidenceRef(tracker.id, jsonPointer = "/notes"))
        val match = fixture().copy(sources = fixture().sources + tracker, userNote = note)
        val text = json(match).toString(Charsets.UTF_8)
        fail(text.replace("\"trackerRevision\":2", "\"trackerRevision\":\"2\"").toByteArray(), FusionTransportFailure.MALFORMED_JSON)
        fail(text.replace("\"trackerMatchId\":\"123\"", "\"trackerMatchId\":123").toByteArray(), FusionTransportFailure.MALFORMED_JSON)
        fail(text.replace("\"trackerSha256\":\"$sha\"", "\"trackerSha256\":123").toByteArray(), FusionTransportFailure.MALFORMED_JSON)
    }

    @Test fun reviewActualCrcMustMatchEvenWhenDirectoryAndDescriptorAgreeOnWrongCrc() {
        val changed = FusionTransport.pack(json())
        val c = central(changed)
        val local = u32(changed, c + 42)
        val data = local + 30 + u16(changed, local + 26) + u16(changed, local + 28)
        val descriptor = data + u32(changed, c + 20)
        val fakeCrc = u32(changed, c + 16) xor 1
        put32(changed, c + 16, fakeCrc)
        put32(changed, descriptor + 4, fakeCrc)
        fail(changed, FusionTransportFailure.MALFORMED_ZIP)
    }
}
