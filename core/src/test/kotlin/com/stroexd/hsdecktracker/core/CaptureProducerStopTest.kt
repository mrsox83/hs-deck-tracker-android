package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.vision.*
import com.stroexd.hsdecktracker.core.tracker.*
import kotlinx.coroutines.*
import java.util.concurrent.*
import kotlin.test.*

class CaptureProducerStopTest {
    @Test fun both_producers_and_a_pending_start_must_quiesce_before_stop_returns() = runBlocking<Unit> {
        val registry = CaptureProducerRegistry()
        val first = registry.reserve()!!; val second = registry.reserve()!!
        val closed = CompletableDeferred<Unit>(); var requests = 0
        fun producer(token: Long) = object : CaptureProducer {
            override fun requestStop() { requests++ }
            override suspend fun awaitStopped() { closed.await(); registry.finished(token) }
        }
        registry.bind(first, producer(first))
        val stopping = async(start = CoroutineStart.UNDISPATCHED) { registry.stopAll() }
        assertNull(registry.reserve()); assertFalse(registry.resumeForUser()); assertFalse(stopping.isCompleted)
        registry.bind(second, producer(second))
        yield()
        assertTrue(requests >= 2); assertFalse(stopping.isCompleted)
        closed.complete(Unit); stopping.await()
        assertTrue(registry.resumeForUser()); assertNotNull(registry.reserve())
    }

    @Test fun cancellation_does_not_allow_restart_or_claim_shutdown_complete() = runBlocking<Unit> {
        val registry = CaptureProducerRegistry(); val token = registry.reserve()!!
        val closed = CompletableDeferred<Unit>()
        registry.bind(token, object : CaptureProducer {
            override fun requestStop() = Unit
            override suspend fun awaitStopped() { closed.await(); registry.finished(token) }
        })
        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { registry.stopAll() }
        stopping.cancelAndJoin()
        assertNull(registry.reserve()); assertFalse(registry.resumeForUser())
        closed.complete(Unit); registry.stopAll(); assertTrue(registry.resumeForUser())
    }

    @Test fun concurrent_update_cannot_reinstall_stale_capture_after_compare_and_stop() {
        val tracker = TrackerController(); val initial = TrackerState.empty(1)
        tracker.restore(initial)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val update = pool.submit { tracker.update { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); it.copy(turn = 9) } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stop = pool.submit<Boolean> { tracker.stopIfUnchanged(initial) }
            assertFailsWith<TimeoutException> { stop.get(100, TimeUnit.MILLISECONDS) }
            release.countDown(); update.get(5, TimeUnit.SECONDS)
            assertFalse(stop.get(5, TimeUnit.SECONDS)); assertEquals(9, tracker.state.value!!.turn)
            assertTrue(tracker.stopIfUnchanged(tracker.state.value))
            tracker.update { it.copy(turn = 12) }; assertNull(tracker.state.value)
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
