package com.stroexd.hsdecktracker.core.data

import com.stroexd.hsdecktracker.core.tracker.TrackerState
import com.stroexd.hsdecktracker.core.tracker.TrackerController
import com.stroexd.hsdecktracker.core.util.AppJson
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class PreservedCaptureFinish(val state: TrackerState, val stoppedAt: Long)

/** App-private immutable stop snapshots, independent of completed-match/statistics journals. */
class StoppedCaptureRepository(private val root: File) {
    private fun finishFiles() = File(root, "stopped-captures").listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.finish\\.json")) }
        .sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })

    private fun readFinish(file: File): PreservedCaptureFinish {
        check(file.length() in 1..32L * 1024 * 1024) { "Preserved capture size unsupported; retain troubleshooting evidence." }
        val bytes = file.readBytes()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(file.name == "$hash.finish.json") { "Preserved capture changed; do not finalize it." }
        return AppJson.decodeFromString(PreservedCaptureFinish.serializer(), bytes.decodeToString()).also {
            require(it.state.draftActive && it.stoppedAt >= it.state.startedAt)
        }
    }

    fun latestFinishDraftId(): String? = finishFiles().firstOrNull()?.let { readFinish(it).state.draftId }

    /** Every preserved identity remains selectable; never strand an older unknown behind latest. */
    fun finishes(): List<PreservedCaptureFinish> = finishFiles().map(::readFinish)
        .groupBy { it.state.draftId }.values.map { versions ->
            check(versions.map { it.state }.distinct().size == 1) { "Conflicting capture recovery; retain originals for troubleshooting." }
            versions.maxBy { it.stoppedAt }
        }.sortedByDescending { it.stoppedAt }

    fun finishFor(draftId: String): PreservedCaptureFinish? {
        val matches = finishFiles().map(::readFinish).filter { it.state.draftId == draftId }
        check(matches.map { it.state }.distinct().size <= 1) {
            "Conflicting preserved captures. Retain them and use manual saved-game recovery."
        }
        return matches.maxByOrNull { it.stoppedAt }
    }

    /** New immutable recovery descriptor; does not edit a raw snapshot or completed-match journal. */
    fun preserveFinish(state: TrackerState, stoppedAt: Long): PreservedCaptureFinish {
        require(state.draftActive && stoppedAt >= state.startedAt)
        val existing = finishFor(state.draftId)
        existing?.takeIf { it.state == state }?.let { return it }
        preserve(state)
        check(existing == null) {
            "Live capture differs from the preserved finish. Both snapshots retained; use manual saved-game recovery."
        }
        val request = PreservedCaptureFinish(state, stoppedAt)
        val bytes = AppJson.encodeToString(PreservedCaptureFinish.serializer(), request).toByteArray()
        require(bytes.size <= 32 * 1024 * 1024) { "Capture too large to finalize; original retained." }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(root, "stopped-captures")
        val target = File(dir, "$hash.finish.json")
        if (target.exists()) { check(target.readBytes().contentEquals(bytes)); return request }
        val temp = File.createTempFile("pending-", ".json", dir)
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            // Same atomic-publish primitive as retained raw logs; no replacement option.
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            check(target.readBytes().contentEquals(bytes))
            return request
        } finally { temp.delete() }
    }

    fun latest(): File? = File(root, "stopped-captures").listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.json")) }.maxByOrNull { it.lastModified() }

    fun snapshotFor(draftId: String): File? = File(root, "stopped-captures").listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.json")) }
        .sortedByDescending { it.lastModified() }.firstOrNull { file ->
            check(file.length() in 1..32L * 1024 * 1024)
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(file.name == "$hash.json") { "Preserved capture changed; keep it for troubleshooting." }
            AppJson.decodeFromString(TrackerState.serializer(), bytes.decodeToString()).draftId == draftId
        }

    fun preserve(state: TrackerState): File {
        require(state.draftActive)
        val bytes = AppJson.encodeToString(TrackerState.serializer(), state).toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(root, "stopped-captures")
        check(dir.isDirectory || dir.mkdirs()) { "Capture could not be preserved; tracking remains active" }
        val target = File(dir, "$hash.json")
        if (target.exists()) { check(target.readBytes().contentEquals(bytes)); return target }
        val temp = File.createTempFile("pending-", ".json", dir)
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            check(temp.renameTo(target)) { "Capture could not be preserved; tracking remains active" }
            check(target.readBytes().contentEquals(bytes)) { "Preserved capture verification failed" }
            return target
        } finally { temp.delete() }
    }
}

/** Persist and verify BEFORE clearing live state; a changed capture is never discarded. */
object CaptureStopCoordinator {
    suspend fun stop(tracker: TrackerController, preserve: suspend (TrackerState) -> Unit) {
        val snapshot = tracker.state.value
        if (snapshot?.draftActive == true) preserve(snapshot)
        check(tracker.stopIfUnchanged(snapshot)) {
            "Capture changed while saving. Nothing was cleared; retry stop after recognition settles."
        }
    }
}
