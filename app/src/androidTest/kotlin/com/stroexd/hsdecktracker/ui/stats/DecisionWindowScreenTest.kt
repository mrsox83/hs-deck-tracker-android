package com.stroexd.hsdecktracker.ui.stats

import android.app.Activity
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.test.platform.app.InstrumentationRegistry
import com.stroexd.hsdecktracker.MainActivity
import com.stroexd.hsdecktracker.core.fusion.*
import com.stroexd.hsdecktracker.core.util.AppJson
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private object Harness {
    val closed = AtomicInteger()
    val waitForCancellation = AtomicBoolean()
    val cancelled = AtomicBoolean()
    val streamClosed = AtomicBoolean()
    val reading = AtomicBoolean()
    val artifact = AtomicReference(ByteArray(0))
    fun bytes(): ByteArray {
        fun ref(line: Int) = EvidenceRef("S1", sourceLine = line)
        val entities = (1..2).associate { number ->
            val id = "${number * 10}"
            id to EntityState(id, tagHistory = listOf(TagObservation(10, 10, "T", "CONTROLLER", "$number", ref(10)),
                TagObservation(11, 11, "T", "ZONE", "PLAY", ref(11))))
        }
        fun snapshot(id: String, line: Int, phase: String) = FusionSnapshot(id, line, phase,
            entityTags = entities.mapValues { (_, e) -> e.tagHistory.associate { it.name to it.value } }, evidence = listOf(ref(line)))
        val match = FusedMatch(FUSION_SCHEMA, "synthetic-ui-match", fusionVersion = "synthetic-producer",
            sources = listOf(FusionSource("S1", "a".repeat(64), SourceType.ANDROID_POWER_EVIDENCE,
                captureMethod = "synthetic", sourceLineStart = 1, sourceLineEnd = 1000, complete = true)),
            pairing = PairingDecision(PairingStatus.ACCEPTED, "S1", emptyList(), "Synthetic"),
            events = listOf(CanonicalEvent("A1", 100, 100, "PLAY", actorEntityId = "10", rawTurn = 4, evidence = listOf(ref(100)))),
            entities = entities, choices = emptyList(), snapshots = listOf(snapshot("B1", 100, "BEFORE_ACTION"), snapshot("Z1", 200, "AFTER_OUTER_ACTION")),
            entityEpochs = listOf(EntityEpoch(0, entities)))
        return AppJson.encodeToString(FusedMatch.serializer(), match).toByteArray()
    }
}

internal class DecisionWindowUiDriver {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    fun waitUntil(description: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < end) { if (condition()) return; SystemClock.sleep(100) }
        fail("Timed out: $description")
    }
    fun nodes(text: String): List<AccessibilityNodeInfo> {
        val automation = instrumentation.uiAutomation
        val info = automation.serviceInfo
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            if (node.text?.contains(text) == true || node.contentDescription?.contains(text) == true) found += node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        // Compose virtual nodes support tree traversal, not the framework's text-search shortcut.
        (automation.windows.mapNotNull { it.root } + listOfNotNull(automation.rootInActiveWindow)).forEach(::visit)
        return found
    }
    fun find(text: String): List<AccessibilityNodeInfo> {
        var found = emptyList<AccessibilityNodeInfo>(); var attempts = 0
        waitUntil(text) {
            found = nodes(text)
            if (found.isNotEmpty()) true else {
                val direction = if (attempts++ % 20 < 10) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                fun scroll(node: AccessibilityNodeInfo): Boolean {
                    if (node.isScrollable && node.performAction(direction)) return true
                    for (i in 0 until node.childCount) if (node.getChild(i)?.let(::scroll) == true) return true
                    return false
                }
                instrumentation.uiAutomation.windows.mapNotNull { it.root }.any(::scroll)
                false
            }
        }
        return found
    }
    fun click(text: String, waitForIdle: Boolean = true) {
        find(text)
        waitUntil("click $text") {
            // Compose may replace a virtual node when selection enables a button.
            // Re-read rather than retrying a stale disabled accessibility snapshot.
            val candidates = nodes(text)
            for (node in candidates) {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                var current: AccessibilityNodeInfo? = node
                repeat(5) {
                    val item = current
                    if (item != null && item.isEnabled && item.isClickable && item.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return@waitUntil true
                    current = item?.parent
                }
            }
            false
        }
        if (waitForIdle) instrumentation.waitForIdleSync()
    }
    fun disabled(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(6) { val item = current ?: return false; if (!item.isEnabled) return true; current = item.parent }
        return false
    }
}

class DecisionWindowScreenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui = DecisionWindowUiDriver()
    private fun waitUntil(description: String, condition: () -> Boolean) = ui.waitUntil(description, condition)
    private fun find(text: String) = ui.find(text)
    private fun click(text: String) = ui.click(text)
    private fun disabled(node: AccessibilityNodeInfo) = ui.disabled(node)
    private fun start(block: Boolean = false, artifact: ByteArray = Harness.bytes()): Activity {
        Harness.closed.set(0); Harness.cancelled.set(false); Harness.waitForCancellation.set(block)
        Harness.streamClosed.set(false); Harness.reading.set(false)
        Harness.artifact.set(artifact)
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        instrumentation.runOnMainSync {
            activity.setContent { MaterialTheme {
                var visible by remember { mutableStateOf(true) }
                if (visible) DecisionWindowReportDialog(loadArtifact = { check ->
                    val stream = object : java.io.ByteArrayInputStream(Harness.artifact.get()) {
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            Harness.reading.set(true)
                            try { while (Harness.waitForCancellation.get()) { check(); Thread.sleep(20) } }
                            catch (error: CancellationException) { Harness.cancelled.set(true); throw error }
                            return super.read(buffer, offset, length)
                        }
                        override fun close() { Harness.streamClosed.set(true); super.close() }
                    }
                    stream.use { DecisionWindowProjector.open(it, "synthetic-ui-match", check) }
                }, onDismiss = { Harness.closed.incrementAndGet(); visible = false })
            } }
        }
        return activity
    }
    @Test fun explicit_selection_generates_read_only_report_and_close_preserves_original() {
        val original = Harness.bytes(); val saved = original.copyOf(); val hash = EvidenceAdapters.sha256(original)
        val activity = start(artifact = original)
        try {
            find("line 100")
            assertTrue(find("Generate read-only report").any(::disabled))
            click("Controller 1")
            assertTrue(find("Generate read-only report").any(::disabled))
            click("line 100")
            click("Generate read-only report")
            find("COMPLETE_WITH_LIMITATIONS")
            assertTrue(find("NOT_RECHECKED").isNotEmpty())
            assertSame(original, Harness.artifact.get())
            assertArrayEquals(saved, original)
            assertEquals(hash, EvidenceAdapters.sha256(original))
            click("Close")
            waitUntil("dismissed") { Harness.closed.get() > 0 }
            assertFalse(activity.isFinishing); assertFalse(activity.isDestroyed)
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
    @Test fun close_during_loading_cancels_stream_with_state_only_dismissal() {
        val activity = start(block = true)
        try {
            waitUntil("provider reading") { Harness.reading.get() }
            click("Close")
            waitUntil("state-only dismissal") { Harness.closed.get() > 0 }
            waitUntil("load cancellation") { Harness.cancelled.get() }
            waitUntil("stream closure") { Harness.streamClosed.get() }
            assertFalse(activity.isFinishing); assertFalse(activity.isDestroyed)
        } finally { Harness.waitForCancellation.set(false); instrumentation.runOnMainSync { activity.finish() } }
    }
    @Test fun backgrounding_cancels_loading_with_activity_kept_alive() {
        val activity = start(block = true)
        try {
            waitUntil("provider reading") { Harness.reading.get() }
            instrumentation.runOnMainSync { activity.moveTaskToBack(true) }
            waitUntil("background dismissal") { Harness.closed.get() > 0 }
            waitUntil("load cancellation") { Harness.cancelled.get() }
            waitUntil("stream closure") { Harness.streamClosed.get() }
            assertFalse(activity.isFinishing); assertFalse(activity.isDestroyed)
        } finally {
            Harness.waitForCancellation.set(false)
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
