package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.data.*
import com.stroexd.hsdecktracker.core.fusion.*
import com.stroexd.hsdecktracker.core.stats.*
import com.stroexd.hsdecktracker.core.tracker.*
import com.stroexd.hsdecktracker.core.vision.CaptureProducerRegistry
import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.test.*

class ActiveCaptureFinishTest {
    private class Harness {
        val root = Files.createTempDirectory("synthetic-active-finish-").toFile()
        val repository = StoppedCaptureRepository(root)
        val tracker = TrackerController()
        val initial = TrackerState.empty(1000).copy(draftId = "synthetic-active", turn = 3)
        val saved = linkedMapOf<String, MatchRecord>()
        var commits = 0
        var stops = 0
        var stop: suspend () -> Unit = {}
        var settle: suspend () -> Unit = {}
        var beforePreserve: suspend (TrackerState) -> Unit = {}
        var beforeFinish: suspend (TrackerState) -> Unit = {}
        init { tracker.restore(initial) }
        val finisher = ActiveCaptureFinisher(tracker,
            preserve = { beforePreserve(it); repository.preserve(it) },
            preserveFinish = { state, time -> beforeFinish(state); repository.preserveFinish(state, time) },
            recover = { repository.finishFor(it) }, stopProducers = { stops++; stop() },
            settleJournal = { settle() }, savedMatch = saved::get,
            commit = { record -> commits++; check(saved.putIfAbsent(record.id, record) == null); record },
            clock = { 5000 })
        fun bytes() = root.walkTopDown().filter { it.isFile }.associate { it.name to it.readBytes().toList() }
    }

    @Test fun unknown_result_preserves_final_drained_state_without_creating_history() = runBlocking<Unit> {
        val h = Harness()
        h.stop = {
            assertNotNull(h.repository.latest()) // Must exist before producer shutdown starts.
            h.tracker.update { it.copy(turn = 4) }
        }
        val result = h.finisher.prepare(h.initial.draftId)
        assertNull(result.savedMatch); assertNull(h.tracker.state.value)
        assertEquals(4, result.capture!!.state.turn)
        assertEquals(5000L, result.capture!!.stoppedAt)
        assertEquals(0, h.commits); assertTrue(h.saved.isEmpty())
        assertEquals(3, h.bytes().size) // Before and after snapshots plus immutable finish descriptor.
    }

    @Test fun manual_known_result_is_idempotent_and_recovery_keeps_original_bytes_and_identity() = runBlocking<Unit> {
        val h = Harness()
        val first = h.finisher.prepare(h.initial.draftId)
        val before = h.bytes()
        val reopened = h.finisher.prepare(h.initial.draftId)
        assertEquals(first.capture, reopened.capture)
        val record = h.finisher.confirmKnownResult(h.initial.draftId, MatchResult.LOSS)
        assertEquals(h.initial.draftId, record.id); assertEquals(5000L, record.timestamp)
        assertEquals(MatchResult.LOSS, record.result); assertEquals(MatchSource.TRACKER, record.source)
        assertEquals(record, h.finisher.confirmKnownResult(h.initial.draftId, MatchResult.LOSS))
        assertEquals(record, h.finisher.prepare(h.initial.draftId).savedMatch)
        assertEquals(1, h.commits); assertEquals(1, h.saved.size); assertEquals(before, h.bytes())
        assertFailsWith<IllegalStateException> { h.finisher.confirmKnownResult(h.initial.draftId, MatchResult.WIN) }
        assertEquals(record, h.saved[h.initial.draftId])
    }

    @Test fun result_saved_by_inflight_recognition_is_reused_after_journal_barrier() = runBlocking<Unit> {
        val h = Harness()
        val record = h.initial.toMatchRecord(MatchResult.WIN, 4000)
        h.stop = { h.tracker.finishGame(MatchResult.WIN) }
        h.settle = { h.saved[record.id] = record }
        val ready = h.finisher.prepare(h.initial.draftId)
        assertEquals(record, ready.savedMatch); assertEquals(0, h.commits)
        assertNotNull(h.repository.snapshotFor(h.initial.draftId))
    }

    @Test fun disk_failure_before_stop_never_stops_or_clears_and_descriptor_failure_keeps_live_state() = runBlocking<Unit> {
        val h = Harness()
        h.beforePreserve = { throw java.io.IOException("Synthetic disk failure") }
        assertFailsWith<java.io.IOException> { h.finisher.prepare(h.initial.draftId) }
        assertEquals(0, h.stops); assertEquals(h.initial, h.tracker.state.value)
        h.beforePreserve = {}; h.beforeFinish = { throw java.io.IOException("Synthetic descriptor failure") }
        assertFailsWith<java.io.IOException> { h.finisher.prepare(h.initial.draftId) }
        assertEquals(h.initial, h.tracker.state.value); assertTrue(h.saved.isEmpty())
        assertNotNull(h.repository.snapshotFor(h.initial.draftId))
    }

    @Test fun failed_stop_cannot_clear_or_create_a_game() = runBlocking<Unit> {
        val h = Harness(); h.stop = { throw IllegalStateException("Synthetic unconfirmed stop") }
        assertFailsWith<IllegalStateException> { h.finisher.prepare(h.initial.draftId) }
        assertEquals(h.initial, h.tracker.state.value); assertNull(h.repository.finishFor(h.initial.draftId))
        assertNotNull(h.repository.latest()); assertEquals(0, h.commits)
    }

    @Test fun cancellation_and_repeated_click_while_stopping_leave_capture_recoverable() = runBlocking<Unit> {
        val h = Harness(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        h.stop = { entered.complete(Unit); release.await() }
        val operation = launch { h.finisher.prepare(h.initial.draftId) }
        entered.await()
        assertFailsWith<IllegalStateException> { h.finisher.prepare(h.initial.draftId) }
        operation.cancelAndJoin()
        assertEquals(h.initial, h.tracker.state.value); assertNotNull(h.repository.latest())
        assertEquals(0, h.commits); assertTrue(h.saved.isEmpty())
        h.stop = {}; assertNotNull(h.finisher.prepare(h.initial.draftId).capture)
    }

    @Test fun another_game_before_or_during_stop_is_never_cleared_or_assigned_the_old_result() = runBlocking<Unit> {
        val h = Harness()
        assertFailsWith<IllegalStateException> { h.finisher.prepare("other-draft") }
        assertEquals(0, h.stops)
        val other = h.initial.copy(draftId = "synthetic-other")
        h.stop = { h.tracker.restore(other) }
        assertFailsWith<IllegalStateException> { h.finisher.prepare(h.initial.draftId) }
        assertEquals(other, h.tracker.state.value); assertTrue(h.saved.isEmpty())
        assertFailsWith<IllegalStateException> { h.finisher.confirmKnownResult(h.initial.draftId, MatchResult.WIN) }
    }

    @Test fun capture_change_during_final_preservation_fails_compare_and_stop_without_dropping_new_state() = runBlocking<Unit> {
        val h = Harness()
        h.beforeFinish = { h.tracker.update { it.copy(turn = 8) } }
        assertFailsWith<IllegalStateException> { h.finisher.prepare(h.initial.draftId) }
        assertEquals(8, h.tracker.state.value!!.turn); assertTrue(h.saved.isEmpty())
    }

    @Test fun immutable_finish_descriptor_detects_tampering_and_creates_no_record() = runBlocking<Unit> {
        val h = Harness(); h.finisher.prepare(h.initial.draftId)
        val descriptor = h.root.walkTopDown().single { it.isFile && it.name.endsWith(".finish.json") }
        descriptor.appendText(" ")
        assertFailsWith<IllegalStateException> { h.finisher.confirmKnownResult(h.initial.draftId, MatchResult.DRAW) }
        assertEquals(0, h.commits)
    }

    @Test fun differing_restored_journal_cannot_supersede_the_verified_preserved_snapshot() = runBlocking<Unit> {
        val h = Harness()
        val first = h.finisher.prepare(h.initial.draftId).capture!!
        val frozen = h.bytes()
        val restored = h.initial.copy(turn = 9)
        h.tracker.restore(restored)
        assertFailsWith<IllegalStateException> { h.finisher.prepare(h.initial.draftId) }
        assertEquals(restored, h.tracker.state.value)
        assertEquals(first, StoppedCaptureRepository(h.root).finishFor(h.initial.draftId))
        for ((name, bytes) in frozen) assertEquals(bytes, h.bytes()[name])
        assertEquals(0, h.commits); assertTrue(h.saved.isEmpty())
    }

    @Test fun foreground_finish_leases_block_explicit_restart_until_every_owner_releases() = runBlocking<Unit> {
        val registry = CaptureProducerRegistry()
        val first = registry.acquireFinishLease(); val second = registry.acquireFinishLease()
        assertFalse(registry.resumeForUser()); assertFalse(registry.acceptsNewProducers()); assertNull(registry.reserve())
        registry.stopAll(); registry.releaseFinishLease(first)
        assertFalse(registry.resumeForUser())
        registry.releaseFinishLease(second)
        assertFalse(registry.acceptsNewProducers()) // Stop remains paused; no automatic restart.
        assertTrue(registry.resumeForUser()); assertNotNull(registry.reserve())
    }
}
