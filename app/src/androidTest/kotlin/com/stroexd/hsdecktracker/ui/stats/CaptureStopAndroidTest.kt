package com.stroexd.hsdecktracker.ui.stats

import android.os.Handler
import androidx.test.platform.app.InstrumentationRegistry
import com.stroexd.hsdecktracker.vision.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class CaptureStopAndroidTest {
    @Test fun real_projection_adapter_failure_cannot_acknowledge_recognizer_shutdown() = runBlocking<Unit> {
        val callbacks = AtomicInteger(); val operations = AtomicInteger()
        val source = MediaProjectionSource(ProjectionShutdownActions(
            { operations.incrementAndGet() }, { operations.incrementAndGet() },
            { operations.incrementAndGet(); throw IllegalStateException("Synthetic projection stop failure") }))
        val recognizer = ScreenRecognizer(InstrumentationRegistry.getInstrumentation().targetContext,
            source, { false }, { null }, { false }, { CapturePacing(1000, 1000) },
            { _, _, _, _, _ -> }, { callbacks.incrementAndGet() })
        recognizer.stop()
        try { withTimeout(10000) { recognizer.awaitStopped() }; fail("Failed real adapter must not acknowledge shutdown") }
        catch (failure: IllegalStateException) { assertTrue(failure.message!!.contains("shutdown was not confirmed")) }
        assertEquals(3, operations.get()); assertEquals(0, callbacks.get())
    }

    @Test fun source_shutdown_failure_is_not_acknowledged_as_stopped() = runBlocking<Unit> {
        val callbacks = AtomicInteger()
        val source = object : FrameSource {
            override fun start(handler: Handler, onStopped: () -> Unit) = Unit
            override fun capture(onCapture: (Capture?) -> Unit) = onCapture(null)
            override fun stop(): Unit = throw IllegalStateException("Synthetic source failure")
        }
        val recognizer = ScreenRecognizer(InstrumentationRegistry.getInstrumentation().targetContext,
            source, { false }, { null }, { false }, { CapturePacing(1000, 1000) },
            { _, _, _, _, _ -> }, { callbacks.incrementAndGet() })
        recognizer.stop()
        try { withTimeout(10000) { recognizer.awaitStopped() }; fail("Shutdown must not be acknowledged") }
        catch (failure: IllegalStateException) { assertTrue(failure.message!!.contains("shutdown was not confirmed")) }
        assertEquals(0, callbacks.get())
    }

    @Test fun recognizer_completion_waits_for_in_flight_worker_before_owner_callback() = runBlocking<Unit> {
        val sourceStops = AtomicInteger(); val callbacks = AtomicInteger()
        val source = object : FrameSource {
            override fun start(handler: Handler, onStopped: () -> Unit) = Unit
            override fun capture(onCapture: (Capture?) -> Unit) = onCapture(null)
            override fun stop() { sourceStops.incrementAndGet() }
        }
        val recognizer = ScreenRecognizer(InstrumentationRegistry.getInstrumentation().targetContext,
            source, { false }, { null }, { false }, { CapturePacing(1000, 1000) },
            { _, _, _, _, _ -> }, { callbacks.incrementAndGet() })
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val field = ScreenRecognizer::class.java.getDeclaredField("worker").apply { isAccessible = true }
        val worker = field.get(recognizer) as ExecutorService
        worker.execute { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            recognizer.stop()
            val done = async(Dispatchers.Default) { recognizer.awaitStopped() }
            withTimeout(5000) { while (sourceStops.get() == 0) delay(10) }
            assertFalse(done.isCompleted); assertEquals(0, callbacks.get())
            release.countDown(); withTimeout(10000) { done.await() }
            assertEquals(1, callbacks.get()); assertEquals(1, sourceStops.get())
            recognizer.stop(); recognizer.awaitStopped(); assertEquals(1, callbacks.get())
        } finally { release.countDown(); recognizer.stop() }
    }
}
