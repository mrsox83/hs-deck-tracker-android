package com.stroexd.hsdecktracker

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.stroexd.hsdecktracker.core.stats.MatchJsonExport
import com.stroexd.hsdecktracker.core.stats.MatchRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Opaque provider handles keep the production algorithm testable without replacing it. */
internal data class CompletedExportDocument(val handle: String, val name: String)

internal interface CompletedExportDocuments {
    fun list(folder: String): List<CompletedExportDocument>
    fun create(folder: String, name: String): String
    fun openWrite(document: String): OutputStream
    fun openRead(document: String): InputStream
    fun rename(document: String, name: String): String
    fun delete(document: String)
}

/** Writes only to a user-granted document tree; no legacy storage permissions. */
class CompletedMatchExporter internal constructor(private val documents: CompletedExportDocuments) {
    constructor(context: Context) : this(AndroidCompletedExportDocuments(context))

    enum class Result { WRITTEN, ALREADY_PRESENT }

    private val mutex = Mutex()

    suspend fun export(record: MatchRecord, folder: String): Result = withContext(Dispatchers.IO) {
        mutex.withLock {
            val expected = MatchJsonExport.encode(record).toByteArray(Charsets.UTF_8)
            val filename = MatchJsonExport.filename(record)
            val before = documents.list(folder)
            val existing = before.filter { it.name == filename }
            check(existing.size <= 1) { "Multiple matching export documents; verification required" }
            if (existing.isNotEmpty()) {
                verify(existing.single().handle, expected)
                return@withLock Result.ALREADY_PRESENT
            }
            currentCoroutineContext().ensureActive()
            // Do not remove older staging documents: ownership cannot be established after a restart.
            // A unique attempt name also avoids truncating a previous attempt's staging bytes.
            val originalHandles = before.mapTo(mutableSetOf()) { it.handle }
            var ownedDocument = documents.create(folder, "$filename.${UUID.randomUUID()}.part")
            check(ownedDocument !in originalHandles) { "Provider did not create a new export document" }
            try {
                documents.openWrite(ownedDocument).use { it.write(expected) }
                currentCoroutineContext().ensureActive()
                val finalized = documents.rename(ownedDocument, filename)
                check(finalized !in originalHandles) { "Provider returned an existing export document" }
                ownedDocument = finalized
                // Rename may return a different URI. Verify those persisted bytes, not the write buffer.
                verify(ownedDocument, expected)
                Result.WRITTEN
            } catch (e: Exception) {
                // Remove only the document created by this attempt, never existing exports.
                runCatching { documents.delete(ownedDocument) }
                throw e
            }
        }
    }

    private suspend fun verify(document: String, expected: ByteArray) {
        documents.openRead(document).use { input ->
            val buffer = ByteArray(8192)
            var offset = 0
            while (offset < expected.size) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
                check(count > 0) { "Export content could not be verified; original retained for retry" }
                for (i in 0 until count) {
                    check(buffer[i] == expected[offset + i]) {
                        "Export content differs; original retained for retry"
                    }
                }
                offset += count
            }
            currentCoroutineContext().ensureActive()
            check(input.read() == -1) { "Export has extra content; original retained for retry" }
        }
        currentCoroutineContext().ensureActive()
    }
}

private class AndroidCompletedExportDocuments(context: Context) : CompletedExportDocuments {
    private val resolver = context.applicationContext.contentResolver

    override fun list(folder: String): List<CompletedExportDocument> {
        val tree = Uri.parse(folder)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val cursor = resolver.query(children, projection, null, null, null) ?: error("Cannot read export folder")
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    add(CompletedExportDocument(
                        DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(1)).toString(), it.getString(0)))
                }
            }
        }
    }

    override fun create(folder: String, name: String): String {
        val tree = Uri.parse(folder)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return (DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
            ?: error("Cannot create match export")).toString()
    }

    override fun openWrite(document: String): OutputStream =
        resolver.openOutputStream(Uri.parse(document), "w") ?: error("Cannot write match export")

    override fun openRead(document: String): InputStream =
        resolver.openInputStream(Uri.parse(document)) ?: error("Cannot read match export for verification")

    override fun rename(document: String, name: String): String =
        (DocumentsContract.renameDocument(resolver, Uri.parse(document), name)
            ?: error("Cannot finalize match export")).toString()

    override fun delete(document: String) {
        check(DocumentsContract.deleteDocument(resolver, Uri.parse(document))) { "Cannot remove attempt staging document" }
    }
}

