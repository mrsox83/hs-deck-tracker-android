package com.stroexd.hsdecktracker

import com.stroexd.hsdecktracker.core.data.CompletedMatchCommitter
import com.stroexd.hsdecktracker.core.data.MatchOutboxRepository
import com.stroexd.hsdecktracker.core.data.MatchOutboxState
import com.stroexd.hsdecktracker.core.data.MatchRepository
import com.stroexd.hsdecktracker.core.data.MatchTransferResult
import com.stroexd.hsdecktracker.core.stats.MatchJsonExport
import com.stroexd.hsdecktracker.core.stats.MatchRecord
import com.stroexd.hsdecktracker.core.stats.MatchResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real exporter/committer logic; only Android document-provider operations are substituted. */
class CompletedMatchExporterTest {
    @get:Rule val temporary = TemporaryFolder()
    private val record = MatchRecord(id = "synthetic-export-\u03bb", timestamp = 1000, result = MatchResult.WIN)
    private val filename get() = MatchJsonExport.filename(record)
    private val expected get() = MatchJsonExport.encode(record).toByteArray(Charsets.UTF_8)

    private class FakeDocuments : CompletedExportDocuments {
        data class Doc(var name: String, var bytes: ByteArray)
        val docs = linkedMapOf<String, Doc>()
        val deleted = mutableListOf<String>()
        val readHandles = mutableListOf<String>()
        var created = 0
        var writes = 0
        var readCloses = 0
        var writeCloses = 0
        var bytesRead = 0
        var sequence = 0
        var failList = false
        var failRead = false
        var failMidRead = false
        var failWrite = false
        var failWriteClose = false
        var failRename = false
        var failDelete = false
        var newRenameHandle = false
        var zeroRead = false
        var readStep = Int.MAX_VALUE
        var createAlias: String? = null
        var renameAlias: String? = null
        var persisted: (ByteArray) -> ByteArray = { it }
        var afterRename: (Doc) -> Unit = {}
        var afterRead: (Int) -> Unit = {}
        var afterWrite: () -> Unit = {}

        fun put(name: String, bytes: ByteArray): String = "doc-${++sequence}".also {
            docs[it] = Doc(name, bytes.copyOf())
        }
        override fun list(folder: String): List<CompletedExportDocument> {
            if (failList) throw SecurityException("Synthetic revoked folder access")
            return docs.map { CompletedExportDocument(it.key, it.value.name) }
        }
        override fun create(folder: String, name: String): String {
            created++
            return createAlias ?: put(name, byteArrayOf())
        }
        override fun openWrite(document: String): OutputStream {
            writes++
            return object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (failWrite) {
                        super.write(bytes, offset, length / 2)
                        throw IOException("Synthetic partial write")
                    }
                    super.write(bytes, offset, length)
                }
                override fun close() {
                    writeCloses++
                    docs.getValue(document).bytes = persisted(toByteArray())
                    super.close()
                    afterWrite()
                    if (failWriteClose) throw IOException("Synthetic close failure")
                }
            }
        }
        override fun openRead(document: String): InputStream {
            readHandles += document
            if (failRead) throw SecurityException("Synthetic revoked document access")
            val source = ByteArrayInputStream(docs.getValue(document).bytes)
            return object : InputStream() {
                override fun read(): Int = source.read().also {
                    if (it >= 0) bytesRead++
                    afterRead(if (it < 0) -1 else 1)
                }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    if (failMidRead) throw IOException("Synthetic read failure")
                    if (zeroRead) return 0
                    return source.read(bytes, offset, minOf(length, readStep)).also {
                        if (it > 0) bytesRead += it
                        afterRead(it)
                    }
                }
                override fun close() { readCloses++; source.close() }
            }
        }
        override fun rename(document: String, name: String): String {
            if (failRename) throw IOException("Synthetic rename failure")
            renameAlias?.let { return it }
            val doc = docs.getValue(document)
            doc.name = name
            afterRename(doc)
            return if (newRenameHandle) {
                docs.remove(document)
                "renamed-${++sequence}".also { docs[it] = doc }
            } else document
        }
        override fun delete(document: String) {
            if (failDelete) throw IOException("Synthetic delete failure")
            deleted += document
            docs.remove(document)
        }
    }

    @Test fun healthy_new_export_verifies_persisted_utf8_bytes_and_closes_streams() = runBlocking<Unit> {
        val docs = FakeDocuments()
        assertEquals(CompletedMatchExporter.Result.WRITTEN, CompletedMatchExporter(docs).export(record, "tree"))
        assertEquals(filename, docs.docs.values.single().name)
        assertArrayEquals(expected, docs.docs.values.single().bytes)
        assertEquals(expected.size, docs.bytesRead)
        assertEquals(1, docs.readCloses)
        assertEquals(1, docs.writeCloses)
    }

    @Test fun exact_existing_export_is_read_before_already_present_without_mutation() = runBlocking<Unit> {
        val docs = FakeDocuments()
        val original = docs.put(filename, expected)
        assertEquals(CompletedMatchExporter.Result.ALREADY_PRESENT, CompletedMatchExporter(docs).export(record, "tree"))
        assertEquals(listOf(original), docs.readHandles)
        assertEquals(0, docs.writes)
        assertEquals(0, docs.created)
        assertTrue(docs.deleted.isEmpty())
        assertArrayEquals(expected, docs.docs.getValue(original).bytes)
    }

    @Test fun empty_wrong_short_and_extra_existing_bytes_fail_without_deleting_any_original() = runBlocking<Unit> {
        for (bytes in listOf(byteArrayOf(), "wrong".toByteArray(), expected.dropLast(1).toByteArray(), expected + 0)) {
            val docs = FakeDocuments()
            val original = docs.put(filename, bytes)
            val stale = docs.put("$filename.part", "previous staging".toByteArray())
            assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
            assertArrayEquals(bytes, docs.docs.getValue(original).bytes)
            assertEquals(setOf(original, stale), docs.docs.keys)
            assertEquals(0, docs.created)
            assertEquals(0, docs.writes)
            assertTrue(docs.deleted.isEmpty())
            assertEquals(1, docs.readCloses)
        }
    }

    @Test fun duplicate_names_are_ambiguous_even_if_both_have_exact_bytes() = runBlocking<Unit> {
        val docs = FakeDocuments()
        val first = docs.put(filename, expected)
        val second = docs.put(filename, expected)
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertEquals(setOf(first, second), docs.docs.keys)
        assertTrue(docs.readHandles.isEmpty())
        assertTrue(docs.deleted.isEmpty())
    }

    @Test fun revoked_folder_access_cannot_create_or_acknowledge_export() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { failList = true }
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.exceptionOrNull() is SecurityException)
        assertEquals(0, docs.created)
    }

    @Test fun unreadable_existing_file_is_preserved_and_never_successful() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { failRead = true }
        val original = docs.put(filename, expected)
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertArrayEquals(expected, docs.docs.getValue(original).bytes)
        assertTrue(docs.deleted.isEmpty())
    }

    @Test fun mid_read_failure_and_zero_progress_close_stream_and_fail_closed() = runBlocking<Unit> {
        for (zero in listOf(false, true)) {
            val docs = FakeDocuments().apply { zeroRead = zero; failMidRead = !zero }
            docs.put(filename, expected)
            assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
            assertEquals(1, docs.readCloses)
            assertTrue(docs.deleted.isEmpty())
        }
    }

    @Test fun short_reads_are_supported_and_extra_data_read_is_bounded() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { readStep = 3 }
        docs.put(filename, expected)
        assertEquals(CompletedMatchExporter.Result.ALREADY_PRESENT, CompletedMatchExporter(docs).export(record, "tree"))
        val extra = FakeDocuments().apply { readStep = 7 }
        extra.put(filename, expected + ByteArray(100_000))
        assertTrue(runCatching { CompletedMatchExporter(extra).export(record, "tree") }.isFailure)
        assertEquals(expected.size + 1, extra.bytesRead)
    }

    @Test fun dropped_truncated_extra_or_changed_persisted_output_is_not_successful() = runBlocking<Unit> {
        val transforms: List<(ByteArray) -> ByteArray> = listOf(
            { byteArrayOf() }, { it.dropLast(1).toByteArray() }, { it + 0 }, { "different".toByteArray() })
        for (transform in transforms) {
            val docs = FakeDocuments().apply { persisted = transform }
            val original = docs.put("other.json", "untouched".toByteArray())
            assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
            assertEquals(setOf(original), docs.docs.keys)
            assertEquals("untouched", docs.docs.getValue(original).bytes.decodeToString())
            assertEquals(1, docs.readCloses)
        }
    }

    @Test fun partial_write_and_output_close_failure_preserve_prior_documents() = runBlocking<Unit> {
        for (closeFailure in listOf(false, true)) {
            val docs = FakeDocuments().apply { failWrite = !closeFailure; failWriteClose = closeFailure }
            val stale = docs.put("$filename.part", "old staging".toByteArray())
            assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
            assertEquals(setOf(stale), docs.docs.keys)
            assertEquals("old staging", docs.docs.getValue(stale).bytes.decodeToString())
            assertEquals(1, docs.writeCloses)
        }
    }

    @Test fun rename_failure_removes_only_current_attempt() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { failRename = true }
        val stale = docs.put("$filename.part", "old staging".toByteArray())
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertEquals(setOf(stale), docs.docs.keys)
        assertFalse(docs.deleted.contains(stale))
    }

    @Test fun renamed_document_handle_is_the_one_verified() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { newRenameHandle = true }
        assertEquals(CompletedMatchExporter.Result.WRITTEN, CompletedMatchExporter(docs).export(record, "tree"))
        assertEquals(listOf(docs.docs.keys.single()), docs.readHandles)
        assertTrue(docs.readHandles.single().startsWith("renamed-"))
    }

    @Test fun failure_after_rename_cleans_only_new_returned_handle() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { newRenameHandle = true; failRead = true }
        val original = docs.put("other.json", expected)
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertEquals(setOf(original), docs.docs.keys)
        assertTrue(docs.deleted.single().startsWith("renamed-"))
    }

    @Test fun content_changed_during_rename_is_verified_after_finalization() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { afterRename = { it.bytes = byteArrayOf() } }
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertTrue(docs.docs.isEmpty())
    }

    @Test fun provider_returning_preexisting_handle_never_overwrites_or_deletes_it() = runBlocking<Unit> {
        for (onCreate in listOf(true, false)) {
            val docs = FakeDocuments()
            val original = docs.put("other.json", "original".toByteArray())
            if (onCreate) docs.createAlias = original else docs.renameAlias = original
            assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
            assertEquals("original", docs.docs.getValue(original).bytes.decodeToString())
            assertFalse(docs.deleted.contains(original))
        }
    }

    @Test fun cancellation_after_write_propagates_without_finalizing() = runBlocking<Unit> {
        val job = Job()
        val docs = FakeDocuments().apply { afterWrite = { job.cancel() } }
        val result = runCatching { withContext(job) { CompletedMatchExporter(docs).export(record, "tree") } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(docs.docs.isEmpty())
        assertTrue(docs.readHandles.isEmpty())
    }

    @Test fun cancellation_at_final_verification_boundary_cannot_become_success() = runBlocking<Unit> {
        for (existing in listOf(true, false)) {
            val job = Job()
            val docs = FakeDocuments().apply { afterRead = { if (it == -1) job.cancel() } }
            val original = if (existing) docs.put(filename, expected) else null
            val result = runCatching { withContext(job) { CompletedMatchExporter(docs).export(record, "tree") } }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(1, docs.readCloses)
            if (original != null) {
                assertArrayEquals(expected, docs.docs.getValue(original).bytes)
                assertTrue(docs.deleted.isEmpty())
            } else assertTrue(docs.docs.isEmpty())
        }
    }

    @Test fun unsuccessful_cleanup_does_not_hide_failure_or_delete_other_data() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { persisted = { byteArrayOf() }; failDelete = true }
        val original = docs.put("other.json", expected)
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertArrayEquals(expected, docs.docs.getValue(original).bytes)
        assertEquals(2, docs.docs.size)
        assertTrue(runCatching { CompletedMatchExporter(docs).export(record, "tree") }.isFailure)
        assertEquals(1, docs.created)
    }

    @Test fun retry_after_provider_failure_succeeds_without_changing_original_record() = runBlocking<Unit> {
        val docs = FakeDocuments().apply { persisted = { byteArrayOf() } }
        val exporter = CompletedMatchExporter(docs)
        val root = temporary.newFolder("outbox")
        val matches = MatchRepository(root)
        val outbox = MatchOutboxRepository(root)
        val committer = CompletedMatchCommitter(matches, outbox) {
            when (exporter.export(it, "tree")) {
                CompletedMatchExporter.Result.WRITTEN -> MatchTransferResult.WRITTEN
                CompletedMatchExporter.Result.ALREADY_PRESENT -> MatchTransferResult.ALREADY_PRESENT
            }
        }
        assertEquals(MatchOutboxState.TRANSFER_FAILED, committer.commit(record, true).entry.state)
        assertEquals(record, matches.matches.value.single())
        assertEquals(record, outbox.pending().single().match)
        docs.persisted = { it }
        assertEquals(MatchOutboxState.LOCALLY_EXPORTED, committer.recover(true).single().entry.state)
        assertTrue(outbox.pending().isEmpty())
        assertEquals(record, matches.matches.value.single())
        assertArrayEquals(expected, docs.docs.values.single().bytes)
    }

    @Test fun conflicting_existing_export_keeps_real_outbox_retryable_and_originals_intact() = runBlocking<Unit> {
        val docs = FakeDocuments()
        val original = docs.put(filename, "conflict".toByteArray())
        val exporter = CompletedMatchExporter(docs)
        val root = temporary.newFolder("conflict-outbox")
        val matches = MatchRepository(root)
        val outbox = MatchOutboxRepository(root)
        val committer = CompletedMatchCommitter(matches, outbox) {
            when (exporter.export(it, "tree")) {
                CompletedMatchExporter.Result.WRITTEN -> MatchTransferResult.WRITTEN
                CompletedMatchExporter.Result.ALREADY_PRESENT -> MatchTransferResult.ALREADY_PRESENT
            }
        }
        repeat(2) {
            assertEquals(MatchOutboxState.TRANSFER_FAILED, committer.commit(record, true).entry.state)
            assertEquals(record, outbox.pending().single().match)
            assertEquals(record, matches.matches.value.single())
            assertEquals("conflict", docs.docs.getValue(original).bytes.decodeToString())
        }
        assertEquals(0, docs.created)
    }

    @Test fun old_staging_is_preserved_and_unique_attempts_allow_safe_retry() = runBlocking<Unit> {
        val docs = FakeDocuments()
        val stale = docs.put("$filename.part", "retained".toByteArray())
        assertEquals(CompletedMatchExporter.Result.WRITTEN, CompletedMatchExporter(docs).export(record, "tree"))
        assertEquals("retained", docs.docs.getValue(stale).bytes.decodeToString())
        assertEquals(2, docs.docs.size)
        assertTrue(docs.deleted.isEmpty())
    }

    @Test fun revised_filename_and_bytes_remain_serializer_defined() = runBlocking<Unit> {
        val revised = record.copy(revision = 2)
        val docs = FakeDocuments()
        val old = docs.put(filename, expected)
        assertEquals(CompletedMatchExporter.Result.WRITTEN, CompletedMatchExporter(docs).export(revised, "tree"))
        val new = docs.docs.values.single { it.name == MatchJsonExport.filename(revised) }
        assertArrayEquals(MatchJsonExport.encode(revised).toByteArray(Charsets.UTF_8), new.bytes)
        assertArrayEquals(expected, docs.docs.getValue(old).bytes)
    }

    @Test fun repeated_and_concurrent_requests_on_same_exporter_create_one_verified_file() = runBlocking<Unit> {
        val docs = FakeDocuments()
        val exporter = CompletedMatchExporter(docs)
        val results = (1..8).map { async { exporter.export(record, "tree") } }.awaitAll()
        assertEquals(1, results.count { it == CompletedMatchExporter.Result.WRITTEN })
        assertEquals(7, results.count { it == CompletedMatchExporter.Result.ALREADY_PRESENT })
        assertEquals(1, docs.created)
        assertEquals(1, docs.docs.size)
        assertEquals(CompletedMatchExporter.Result.ALREADY_PRESENT, exporter.export(record, "tree"))
    }
}
