package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.data.*
import com.stroexd.hsdecktracker.core.fusion.*
import com.stroexd.hsdecktracker.core.tracker.*
import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class CoachFinishWorkflowTest {
    private fun result(accepted: Boolean, sessions: List<String>, pending: List<String> = emptyList(), complete: Boolean = true) =
        PostMatchDiscoveryResult("synthetic-match", emptyList(), PairingDecision(
            if (accepted) PairingStatus.ACCEPTED else PairingStatus.PENDING, if (accepted) "S1" else null,
            emptyList(), "Synthetic search"), emptyList(), emptyList(), pendingSessions = pending,
            searchedSessions = sessions, complete = complete)
    private fun fused() = FusionImportResult(FusionImportEntry("synthetic-match", emptyList(), FusionImportState.FUSED_LOCAL, updatedAt = 1))

    @Test fun first_strict_match_is_confirmed_once_without_expansion() = runBlocking<Unit> {
        var searches = 0; var confirmations = 0
        val done = PostMatchFinishWorkflow.run("synthetic-match", { previous ->
            assertNull(previous); searches++; result(true, listOf("ranked-first"), listOf("next"))
        }, { confirmations++; fused() })
        assertEquals(1, searches); assertEquals(1, confirmations); assertNotNull(done.fusion)
    }

    @Test fun expands_once_then_confirms_at_four_sessions() = runBlocking<Unit> {
        val first = result(false, listOf("best"), listOf("second", "third", "fourth"))
        var searches = 0
        val done = PostMatchFinishWorkflow.run("synthetic-match", { previous ->
            searches++
            if (previous == null) first else { assertSame(first, previous); result(true, listOf("best", "second", "third", "fourth")) }
        }, { fused() })
        assertEquals(2, searches); assertNotNull(done.fusion)
    }

    @Test fun incomplete_wrong_game_and_over_scope_never_confirm() = runBlocking<Unit> {
        for (r in listOf(result(true, listOf("best"), complete = false), result(false, listOf("best")))) {
            val done = PostMatchFinishWorkflow.run("synthetic-match", { r }, { error("Must not confirm") })
            assertNull(done.fusion)
        }
        assertFailsWith<IllegalArgumentException> {
            PostMatchFinishWorkflow.run("other-game", { result(true, listOf("best")) }, { error("Must not confirm") })
        }
        assertFailsWith<IllegalArgumentException> {
            PostMatchFinishWorkflow.run("synthetic-match", { result(true, (1..5).map { "S$it" }) }, { error("Must not confirm") })
        }
    }

    @Test fun capture_is_exact_and_preserved_before_stop_without_completed_match() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("synthetic-stop-").toFile()
        val tracker = TrackerController(); val state = TrackerState.empty(123).copy(draftId = "synthetic-draft")
        tracker.restore(state)
        val repository = StoppedCaptureRepository(dir)
        var file: java.io.File? = null
        CaptureStopCoordinator.stop(tracker) { snapshot ->
            assertEquals(state, tracker.state.value)
            file = repository.preserve(snapshot)
        }
        assertNull(tracker.state.value)
        assertEquals(state, AppJson.decodeFromString(TrackerState.serializer(), file!!.readText()))
        assertEquals(file, repository.preserve(state))
        assertEquals(1, java.io.File(dir, "stopped-captures").listFiles()!!.size)
        assertEquals(setOf("stopped-captures"), dir.list()!!.toSet())
    }

    @Test fun failed_persistence_and_concurrent_change_leave_live_capture_intact() = runBlocking<Unit> {
        val tracker = TrackerController(); val original = TrackerState.empty(123)
        tracker.restore(original)
        assertFailsWith<java.io.IOException> {
            CaptureStopCoordinator.stop(tracker) { throw java.io.IOException("Synthetic disk failure") }
        }
        assertEquals(original, tracker.state.value)
        assertFailsWith<IllegalStateException> {
            CaptureStopCoordinator.stop(tracker) { tracker.update { it.copy(turn = 9) } }
        }
        assertEquals(9, tracker.state.value!!.turn)
    }
}
