package com.stroexd.hsdecktracker.vision

import org.junit.Assert.*
import org.junit.Test

/** Executes the production MediaProjectionSource.stop adapter with faulted platform operations. */
class MediaProjectionShutdownTest {
    private val stages = listOf(ProjectionShutdownStage.VIRTUAL_DISPLAY_RELEASE,
        ProjectionShutdownStage.IMAGE_READER_CLOSE, ProjectionShutdownStage.PROJECTION_STOP)

    @Test fun every_platform_failure_propagates_and_does_not_skip_other_cleanup() {
        for (failedStage in stages) {
            val attempted = mutableListOf<ProjectionShutdownStage>()
            fun operation(stage: ProjectionShutdownStage) {
                attempted += stage
                if (stage == failedStage) throw IllegalStateException("Synthetic private platform detail")
            }
            val source = MediaProjectionSource(ProjectionShutdownActions(
                { operation(stages[0]) }, { operation(stages[1]) }, { operation(stages[2]) }))
            val result = runCatching { source.stop() }
            assertFalse("Real adapter must not acknowledge $failedStage", result.isSuccess)
            val failure = result.exceptionOrNull() as ProjectionShutdownFailure
            assertEquals(listOf(failedStage), failure.failedStages)
            assertEquals(stages, attempted)
            assertFalse(failure.message!!.contains("private platform detail"))
        }
    }

    @Test fun simultaneous_failures_are_all_attempted_and_reported() {
        val attempted = mutableListOf<ProjectionShutdownStage>()
        fun operation(stage: ProjectionShutdownStage) { attempted += stage; throw SecurityException("Synthetic failure") }
        val source = MediaProjectionSource(ProjectionShutdownActions(
            { operation(stages[0]) }, { operation(stages[1]) }, { operation(stages[2]) }))
        val result = runCatching { source.stop() }
        assertFalse(result.isSuccess)
        assertEquals(stages, (result.exceptionOrNull() as ProjectionShutdownFailure).failedStages)
        assertEquals(stages, attempted)
    }

    @Test fun complete_success_is_idempotent() {
        val attempted = mutableListOf<ProjectionShutdownStage>()
        val source = MediaProjectionSource(ProjectionShutdownActions(
            { attempted += stages[0] }, { attempted += stages[1] }, { attempted += stages[2] }))
        source.stop(); source.stop()
        assertEquals(stages, attempted)
    }

    @Test fun failed_attempt_never_latches_success_and_can_be_retried_at_source_boundary() {
        var fail = true; var calls = 0
        val source = MediaProjectionSource(ProjectionShutdownActions(
            { calls++; if (fail) throw IllegalStateException("Synthetic release failure") }, { calls++ }, { calls++ }))
        assertTrue(runCatching { source.stop() }.isFailure)
        assertEquals(3, calls)
        fail = false
        source.stop(); assertEquals(6, calls)
        source.stop(); assertEquals(6, calls)
    }
}
