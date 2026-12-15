package com.stroexd.hsdecktracker.core.vision

import kotlinx.coroutines.CompletableDeferred

interface CaptureProducer {
    fun requestStop()
    suspend fun awaitStopped()
}

/** Includes producers still starting, and blocks automatic restarts during finish/export. */
class CaptureProducerRegistry {
    private var paused = false
    private var serial = 0L
    private val pending = linkedMapOf<Long, CompletableDeferred<CaptureProducer>>()
    private val finishLeases = mutableSetOf<Long>()
    /** A foreground finish owner prevents a shortcut/restart racing its stop/search/save. */
    @Synchronized fun acquireFinishLease(): Long = (++serial).also { finishLeases += it }
    @Synchronized fun releaseFinishLease(token: Long) { check(finishLeases.remove(token)) }
    @Synchronized fun acceptsNewProducers(): Boolean = !paused && finishLeases.isEmpty()

    @Synchronized fun reserve(): Long? {
        if (paused || finishLeases.isNotEmpty()) return null
        return (++serial).also { pending[it] = CompletableDeferred() }
    }
    @Synchronized fun bind(token: Long, producer: CaptureProducer) {
        check(pending.getValue(token).complete(producer))
        if (paused) producer.requestStop()
    }
    @Synchronized fun finished(token: Long) { pending.remove(token) }
    @Synchronized fun resumeForUser(): Boolean {
        if (finishLeases.isNotEmpty()) return false
        if (paused && pending.isNotEmpty()) return false
        paused = false
        return true
    }
    suspend fun stopAll() {
        val snapshot = synchronized(this) { paused = true; pending.values.toList() }
        val producers = snapshot.map { it.await() }
        producers.forEach { it.requestStop() }
        producers.forEach { it.awaitStopped() }
        synchronized(this) { check(pending.isEmpty()) { "Recognition producers are still closing; capture retained" } }
    }
}
