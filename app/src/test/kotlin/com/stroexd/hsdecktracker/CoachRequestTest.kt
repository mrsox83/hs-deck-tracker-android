package com.stroexd.hsdecktracker.ui.stats

import com.stroexd.hsdecktracker.core.fusion.PostMatchPresentation.FusionConsistency
import org.junit.Assert.assertEquals
import org.junit.Test
import com.stroexd.hsdecktracker.core.fusion.CoachDecisionEvidence
import com.stroexd.hsdecktracker.core.fusion.CoachReadiness
import org.junit.Assert.assertTrue

class CoachRequestTest {
    @Test fun requiresExplicitActionAndReaderForSearch() {
        assertEquals(CoachStep.WAIT, CoachRequest.NONE.nextStep(false, true, false, false, null))
        assertEquals(CoachStep.WAIT, CoachRequest.START.nextStep(false, false, false, false, null))
        assertEquals(CoachStep.SEARCH, CoachRequest.START.nextStep(false, true, false, false, null))
    }

    @Test fun pendingSaveNeverRestartsSearch() {
        assertEquals(CoachStep.WAIT, CoachRequest.SAVE.nextStep(false, true, false, false, null))
        assertEquals(CoachStep.EXPORT, CoachRequest.SAVE.nextStep(false, false, true, false, FusionConsistency.CURRENT))
    }

    @Test fun savedFusionSkipsReaderButRequiresReviewIfEditedOrUnverified() {
        for (state in FusionConsistency.entries) {
            val expected = if (state == FusionConsistency.CURRENT) CoachStep.EXPORT else CoachStep.REVIEW
            assertEquals(expected, CoachRequest.START.nextStep(false, false, true, false, state))
        }
    }

    @Test fun busyOrConsumedRequestCannotReopenPicker() {
        for (request in CoachRequest.entries)
            assertEquals(CoachStep.WAIT, request.nextStep(true, true, true, true, null))
        assertEquals(CoachStep.WAIT, CoachRequest.NONE.nextStep(false, true, true, true, null))
    }

    @Test fun preservedCaptureCanExportWithoutAResult() {
        assertEquals(CoachStep.EXPORT, CoachRequest.SAVE.nextStep(false, false, true, true, FusionConsistency.UNKNOWN_LEGACY))
    }

    @Test fun timeoutAndCapSurviveSuccessfulSave() {
        val e = CoachDecisionEvidence(originalSha256 = "a".repeat(64), readiness = CoachReadiness.PARTIAL,
            message = "Partial evidence", recovery = "Keep original", omissions = listOf(
                "COMPANION_DEADLINE_REACHED; unenumerated totals are UNKNOWN",
                "ENCLOSING_WINDOW_LIMIT: 291 not projected; original evidence retained"))
        val text = savedEvidenceMessage(coachNotice(e), 123)
        assertTrue(text.substringBefore('\n').contains("partial"))
        assertTrue(text.contains("timed out"))
        assertTrue(text.contains("291 actions"))
        assertTrue(text.contains("Cloud sync is unverified"))
        assertTrue(text.contains("Original game data included"))
    }

    @Test fun failureAndUnknownCaptureAreDistinctFromFileWrite() {
        val e = CoachDecisionEvidence(originalSha256 = "b".repeat(64), readiness = CoachReadiness.FAILED,
            message = "MATCH_ID_MISMATCH", recovery = "Review original",
            savedMatchConsistency = "CAPTURE_ONLY_OUTCOME_UNKNOWN")
        val text = savedEvidenceMessage(coachNotice(e), 123)
        assertTrue(text.startsWith("File written. No automatic summary"))
        assertTrue(text.contains("Outcome unknown"))
        assertTrue(text.contains("MATCH_ID_MISMATCH"))
        assertEquals("File written.\n123 bytes written. Cloud sync is unverified.", savedEvidenceMessage(null,123))
    }
}
