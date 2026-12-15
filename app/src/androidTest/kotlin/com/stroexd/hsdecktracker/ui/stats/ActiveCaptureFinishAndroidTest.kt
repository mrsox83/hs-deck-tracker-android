package com.stroexd.hsdecktracker.ui.stats

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.test.platform.app.InstrumentationRegistry
import com.stroexd.hsdecktracker.AppContainer
import com.stroexd.hsdecktracker.MainActivity
import com.stroexd.hsdecktracker.core.stats.MatchResult
import com.stroexd.hsdecktracker.core.tracker.TrackerState
import com.stroexd.hsdecktracker.core.vision.CaptureProducer
import com.stroexd.hsdecktracker.ui.HsTrackerApp
import com.stroexd.hsdecktracker.ui.LocalAppContainer
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Production global dialog, TrackerScreen button and AppContainer against isolated synthetic data. */
class ActiveCaptureFinishAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui = DecisionWindowUiDriver()
    private inner class Route(seedOlder: Boolean = false) : AutoCloseable {
        val root = File(instrumentation.targetContext.cacheDir, "synthetic-active-finish-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getApplicationContext(): Context = this
        }
        val container = AppContainer(context)
        private val trackerRequested = mutableStateOf(true)
        val state = TrackerState.empty(System.currentTimeMillis() - 30_000).copy(draftId = "synthetic-${UUID.randomUUID()}", turn = 3)
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        init {
            if (seedOlder) com.stroexd.hsdecktracker.core.data.StoppedCaptureRepository(File(context.filesDir, "data"))
                .preserveFinish(state.copy(draftId = "synthetic-older", startedAt = state.startedAt - 60_000), state.startedAt - 1)
            container.tracker.restore(state)
            instrumentation.runOnMainSync { activity.setContent { MaterialTheme {
                CompositionLocalProvider(LocalAppContainer provides container) {
                    HsTrackerApp(sharedText = null, onSharedTextHandled = {}, openTracker = trackerRequested.value,
                        onTrackerOpened = { trackerRequested.value = false })
                }
            } } }
            ui.find("Finish & export")
        }
        fun captures() = File(context.filesDir, "data/stopped-captures").listFiles().orEmpty()
            .filter { it.isFile }.associate { it.name to it.readBytes().toList() }
        fun assertNoAdmission() {
            assertTrue(container.matches.matches.value.isEmpty())
            assertTrue(container.postMatchCollections.entries.value.isEmpty())
            assertTrue(container.fusionImports.entries.value.isEmpty())
        }
        override fun close() {
            container.activeCoachFinishTarget.value?.let(container::closeActiveCoachFinish)
            instrumentation.runOnMainSync { activity.finish() }
            runBlocking { container.appScope.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun older_unknown_capture_is_selectable_after_newer_finish_without_replacing_bytes() {
        Route(seedOlder = true).use { route ->
            ui.click("Finish & export"); ui.find("Game logs & export")
            val before = route.captures()
            ui.click("Close"); ui.click("Preserved captures (2)")
            ui.click("ic-older"); ui.find("Game logs & export")
            assertEquals("synthetic-older", route.container.activeCoachFinishTarget.value)
            assertEquals(before, route.captures()); route.assertNoAdmission()
        }
    }

    @Test fun actual_active_button_preserves_unknown_capture_and_reopens_without_a_game() {
        Route().use { route ->
            ui.click("Finish & export"); ui.find("Game logs & export")
            ui.find("Save captured evidence (JSON)")
            assertTrue(ui.nodes("Connect / refresh sessions").isEmpty())
            ui.click("Review logs & recovery")
            ui.find("Connect / refresh sessions")
            ui.click("Hide options")
            assertTrue(ui.nodes("Connect / refresh sessions").isEmpty())
            assertNull(route.container.tracker.state.value)
            route.assertNoAdmission(); val captured = route.captures(); assertEquals(2, captured.size)
            assertFalse(route.container.recognitionProducers.resumeForUser())
            ui.click("Close"); ui.find("Preserved captures (1)")
            assertNull(route.container.activeCoachFinishTarget.value)
            ui.click("Preserved captures (1)"); ui.click(route.state.draftId.takeLast(8)); ui.find("Game logs & export")
            assertEquals(captured, route.captures()); route.assertNoAdmission()
        }
    }

    @Test fun unknown_export_uses_durable_capture_and_never_admits_a_completed_game_on_reopen() {
        Route().use { route ->
            ui.click("Finish & export"); ui.find("Game logs & export")
            val before = route.captures()
            val capture = runBlocking { route.container.preservedCoachCaptures().single() }
            val exported = runBlocking { route.container.exportCapturedGame(capture) }
            val text = exported.readText()
            assertTrue(text.contains("UNKNOWN")); assertTrue(text.contains("hs-captured-game/1"))
            route.assertNoAdmission()
            assertTrue(route.container.postMatchCollections.entries.value.isEmpty()) // No Shizuku on this test emulator.
            ui.click("Close"); ui.find("Preserved captures (1)")
            ui.click("Preserved captures (1)"); ui.click(route.state.draftId.takeLast(8)); ui.find("Game logs & export")
            route.assertNoAdmission()
            assertEquals(before, route.captures())
        }
    }

    @Test fun inflight_recognition_result_commits_before_handoff_and_is_not_recreated() {
        Route().use { route ->
            val token = route.container.recognitionProducers.reserve()!!
            route.container.recognitionProducers.bind(token, object : CaptureProducer {
                override fun requestStop() { route.container.finishGame(MatchResult.LOSS) }
                override suspend fun awaitStopped() { route.container.recognitionProducers.finished(token) }
            })
            ui.click("Finish & export"); ui.find("Game logs & export")
            assertEquals(1, route.container.matches.matches.value.size)
            assertEquals(MatchResult.LOSS, route.container.matches.get(route.state.draftId)!!.result)
            assertNotNull(route.container.latestStoppedCapture())
            assertTrue(ui.nodes("I won").isEmpty())
            assertTrue(route.container.postMatchCollections.entries.value.isEmpty())
        }
    }

    @Test fun background_during_two_producer_drain_cancels_without_clearing_or_reading_and_retry_recovers() {
        Route().use { route -> runBlocking {
            val requested = AtomicInteger(); val cancelled = AtomicInteger(); val released = CompletableDeferred<Unit>()
            repeat(2) {
                val token = route.container.recognitionProducers.reserve()!!
                route.container.recognitionProducers.bind(token, object : CaptureProducer {
                    override fun requestStop() { requested.incrementAndGet() }
                    override suspend fun awaitStopped() {
                        try { released.await() }
                        catch (failure: CancellationException) { cancelled.incrementAndGet(); throw failure }
                        route.container.recognitionProducers.finished(token)
                    }
                })
            }
            ui.click("Finish & export", waitForIdle = false)
            ui.waitUntil("two producer stop requests") { requested.get() >= 2 }
            val before = route.captures(); assertTrue(before.isNotEmpty())
            instrumentation.runOnMainSync { assertTrue(route.activity.moveTaskToBack(true)) }
            ui.waitUntil("foreground finish dismissed") { route.container.activeCoachFinishTarget.value == null }
            ui.waitUntil("producer wait cancelled before release") { cancelled.get() >= 1 }
            assertFalse(route.activity.isFinishing); assertFalse(route.activity.isDestroyed)
            assertEquals(route.state, route.container.tracker.state.value); route.assertNoAdmission()
            released.complete(Unit)
            route.container.recognitionProducers.stopAll()
            assertEquals(route.state, route.container.tracker.state.value)
            instrumentation.runOnMainSync { route.activity.startActivity(Intent(route.activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
            ui.waitUntil("same Activity resumed") {
                route.activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            }
            instrumentation.waitForIdleSync()
            try { ui.click("Finish & export") }
            catch (failure: AssertionError) {
                println("Synthetic recovery hierarchy: " + ui.nodes("").mapNotNull { it.text?.toString() }.distinct().take(80))
                throw failure
            }
            ui.find("Game logs & export")
            for ((name, bytes) in before) assertEquals(bytes, route.captures()[name])
            assertNull(route.container.tracker.state.value); route.assertNoAdmission()
        } }
    }

    @Test fun unconfirmed_stop_has_actionable_recovery_and_preserves_exact_live_capture() {
        Route().use { route ->
            val token = route.container.recognitionProducers.reserve()!!
            route.container.recognitionProducers.bind(token, object : CaptureProducer {
                override fun requestStop() = Unit
                override suspend fun awaitStopped() { throw IllegalStateException("Synthetic unconfirmed stop") }
            })
            ui.click("Finish & export"); ui.find("Not completed")
            ui.find("Retry preserved finish"); ui.find("Save preserved capture (JSON)")
            assertEquals(route.state, route.container.tracker.state.value)
            assertNotNull(route.container.latestStoppedCapture()); route.assertNoAdmission()
        }
    }
}

