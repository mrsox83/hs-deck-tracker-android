package com.stroexd.hsdecktracker.core

import com.stroexd.hsdecktracker.core.vision.*
import kotlin.test.*

class OcrReuseContextTest {
    private val base = OcrReuseContext(2000,856,2048,856,2520,1080,ScreenBox(80,40,350,810))
    private fun confirm(gate: OcrReuseContextGate, context: OcrReuseContext) =
        gate.freshOcrSucceeded(gate.beginFreshOcr(context))
    private fun confirmed() = OcrReuseContextGate().apply { observe(base); confirm(this, base) }

    @Test fun `newly uncovered changed cells cannot reuse OCR filtered under old mask`() {
        val previous = intArrayOf(-1,-1,-1,-1,-1,-1,-1,100)
        val current = intArrayOf(0,50,100,150,200,250,255,100)
        // The actual legacy comparator considers these similar because it skips the old excluded cells.
        assertTrue(areOcrFingerprintsSimilar(previous,current))
        val gate=confirmed()
        assertFalse(gate.observe(base.copy(mask=ScreenBox(80,40,230,190))))
    }
    @Test fun `mask shrink expand and move each require successful fresh OCR`() {
        val masks=listOf(ScreenBox(80,40,230,190),ScreenBox(70,30,400,820),ScreenBox(180,40,450,810))
        for(mask in masks){
            val gate=confirmed();val next=base.copy(mask=mask)
            assertFalse(gate.observe(next));assertFalse(gate.observe(next))
            confirm(gate,next);assertTrue(gate.observe(next))
        }
    }
    @Test fun `mask appearance and disappearance require fresh OCR`() {
        val gate=confirmed();val unmasked=base.copy(mask=null)
        assertFalse(gate.observe(unmasked));confirm(gate,unmasked)
        assertTrue(gate.observe(unmasked));assertFalse(gate.observe(base))
    }
    @Test fun `content bitmap and reported coordinate dimensions invalidate independently`() {
        val contexts=listOf(base.copy(contentWidth=1800),base.copy(contentHeight=800),base.copy(bitmapWidth=2000),
            base.copy(bitmapHeight=900),base.copy(reportedWidth=2400),base.copy(reportedHeight=1100))
        contexts.forEach{assertFalse(confirmed().observe(it))}
    }
    @Test fun `identical value context retains normal reuse without per-frame OCR`() {
        val gate=confirmed()
        repeat(5){assertTrue(gate.observe(base.copy(mask=base.mask?.copy())))}
    }
    @Test fun `recovery from unknown mapping requires fresh OCR even with same coordinates`() {
        val gate=confirmed();gate.invalidate()
        assertFalse(gate.observe(base));assertFalse(gate.observe(base))
        confirm(gate,base);assertTrue(gate.observe(base))
    }
    @Test fun `failed fresh OCR after changed context cannot reactivate old-context cache`() {
        val gate=confirmed();val changed=base.copy(mask=null)
        assertFalse(gate.observe(changed)) // No success callback: failure leaves this context unconfirmed.
        assertFalse(gate.observe(base));assertFalse(gate.observe(base))
    }
    @Test fun `late success for invalidated or replaced context cannot confirm current cache`() {
        val gate=confirmed();val old=gate.beginFreshOcr(base);val changed=base.copy(contentWidth=1800)
        gate.observe(changed);assertFalse(gate.freshOcrSucceeded(old));assertFalse(gate.observe(changed))
        val current=gate.beginFreshOcr(changed)
        gate.invalidate();assertFalse(gate.freshOcrSucceeded(current));assertFalse(gate.observe(changed))
    }
    @Test fun `invalidated equal context cannot accept old success or old cache writes`() {
        val gate=confirmed();val old=gate.beginFreshOcr(base)
        gate.invalidate();gate.observe(base)
        var writes=0
        assertFalse(gate.freshOcrSucceeded(old){writes++})
        assertEquals(0,writes);assertFalse(gate.observe(base))
        assertTrue(gate.freshOcrSucceeded(gate.beginFreshOcr(base)){writes++})
        assertEquals(1,writes);assertTrue(gate.observe(base))
    }
    @Test fun `A to B to A context cannot accept old A success`() {
        val gate=confirmed();val old=gate.beginFreshOcr(base)
        gate.observe(base.copy(mask=null));gate.observe(base)
        assertFalse(gate.freshOcrSucceeded(old));assertFalse(gate.observe(base))
    }
    @Test fun `new request revokes same context prior ticket and completion is once only`() {
        val gate=confirmed();val old=gate.beginFreshOcr(base);val current=gate.beginFreshOcr(base)
        var writes=0
        assertFalse(gate.freshOcrSucceeded(old){writes++})
        assertTrue(gate.freshOcrSucceeded(current){writes++})
        assertFalse(gate.freshOcrSucceeded(current){writes++})
        assertEquals(1,writes)
    }
    @Test fun `unsuccessful fresh OCR leaves same context cache ineligible`() {
        val gate=confirmed();gate.beginFreshOcr(base)
        assertFalse(gate.observe(base))
    }
    @Test fun `new session starts without successful OCR context`() {
        assertFalse(OcrReuseContextGate().observe(base))
    }
    @Test fun `unchanged fingerprint thresholds and length checks remain`() {
        assertTrue(areOcrFingerprintsSimilar(IntArray(7),IntArray(7){20}))
        assertTrue(areOcrFingerprintsSimilar(IntArray(7),IntArray(7){if(it<6)21 else 0}))
        assertFalse(areOcrFingerprintsSimilar(IntArray(7),IntArray(7){21}))
        assertFalse(areOcrFingerprintsSimilar(intArrayOf(1),intArrayOf(1,2)))
    }
}
