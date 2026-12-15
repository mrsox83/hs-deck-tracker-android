package com.stroexd.hsdecktracker.core.fusion

import com.stroexd.hsdecktracker.core.data.CaptureStopCoordinator
import com.stroexd.hsdecktracker.core.data.PreservedCaptureFinish
import com.stroexd.hsdecktracker.core.stats.MatchRecord
import com.stroexd.hsdecktracker.core.stats.MatchResult
import com.stroexd.hsdecktracker.core.stats.MatchSource
import com.stroexd.hsdecktracker.core.tracker.TrackerController
import com.stroexd.hsdecktracker.core.tracker.TrackerState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

data class ActiveCapturePreparation(val savedMatch: MatchRecord?, val capture: PreservedCaptureFinish?)

/** One capture identity throughout stop/recovery. Unknown result creates no MatchRecord.
 * Search/fusion/export remain the existing saved-match pipeline, after a known result is saved. */
class ActiveCaptureFinisher(
    private val tracker: TrackerController,
    private val preserve: suspend (TrackerState) -> Unit,
    private val preserveFinish: suspend (TrackerState, Long) -> PreservedCaptureFinish,
    private val recover: suspend (String) -> PreservedCaptureFinish?,
    private val stopProducers: suspend () -> Unit,
    private val settleJournal: suspend () -> Unit,
    private val savedMatch: (String) -> MatchRecord?,
    private val commit: suspend (MatchRecord) -> MatchRecord,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    private suspend fun <T> exclusive(work: suspend () -> T): T {
        check(mutex.tryLock()) { "Finish is already running. Wait or reopen; capture retained." }
        try { return work() } finally { mutex.unlock() }
    }

    suspend fun prepare(draftId: String): ActiveCapturePreparation = exclusive {
        require(draftId.isNotBlank())
        val initial = tracker.state.value
        check(initial?.draftActive != true || initial.draftId == draftId) {
            "Another capture is active. Nothing was stopped or cleared; choose that capture separately."
        }
        val recovery = recover(draftId)
        check(initial?.draftActive == true || recovery != null || savedMatch(draftId) != null) {
            "This capture is no longer available. Open the saved game or retained troubleshooting capture."
        }
        // Disk failure here must leave producers and the live capture untouched.
        if (initial?.draftActive == true) preserve(initial)
        currentCoroutineContext().ensureActive()
        stopProducers()
        settleJournal()
        currentCoroutineContext().ensureActive()
        val current = tracker.state.value
        check(current?.draftActive != true || current.draftId == draftId) {
            "The active game changed while stopping. Its capture was not cleared; reopen the correct game."
        }
        var retained = recovery
        if (current?.draftActive == true) {
            CaptureStopCoordinator.stop(tracker) { state ->
                check(state.draftId == draftId)
                preserve(state)
                retained = preserveFinish(state, clock())
            }
            settleJournal()
        }
        val saved = savedMatch(draftId)
        check(saved != null || retained != null) { "No finalized capture available; originals retained." }
        ActiveCapturePreparation(saved, retained)
    }

    /** An explicit human result is required only when recognition has not already saved one. */
    suspend fun confirmKnownResult(draftId: String, result: MatchResult): MatchRecord = exclusive {
        check(tracker.state.value?.draftActive != true) {
            "Tracking restarted. Preserve/stop it before confirming this capture; nothing was changed."
        }
        stopProducers()
        settleJournal()
        currentCoroutineContext().ensureActive()
        check(tracker.state.value?.draftActive != true) { "Another capture started; no result was saved." }
        savedMatch(draftId)?.let {
            check(it.result == result) { "A different result is already saved. Open the existing game; it was not overwritten." }
            return@exclusive it
        }
        val capture = checkNotNull(recover(draftId)) { "Preserved capture unavailable; no result was saved." }
        check(capture.state.draftId == draftId)
        val record = capture.state.toMatchRecord(result, capture.stoppedAt, source = MatchSource.TRACKER)
        currentCoroutineContext().ensureActive()
        val saved = commit(record)
        check(saved.id == draftId) { "Saved match identity changed; retained capture remains available." }
        saved
    }
}
