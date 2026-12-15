package com.stroexd.hsdecktracker.core.vision

import com.stroexd.hsdecktracker.core.cards.HsClass

/** Opponent nameplate consensus only; reused OCR is not a second observation. */
internal class OpeningClassConsensus {
    private var lastFresh: Long? = null
    private var candidate: HsClass? = null
    private var since = 0L
    var accepted = HsClass.UNKNOWN
        private set

    fun observe(label: HsClass?, now: Long, fresh: Boolean): HsClass? {
        if (!fresh || lastFresh?.let { now <= it } == true) return null
        val interrupted = lastFresh?.let { now - it > 2_500L } == true
        lastFresh = now
        if (interrupted || label == null) candidate = null
        if (label == null) return null
        val previous = accepted
        if (!label.isPlayable) {
            candidate = null
            accepted = HsClass.UNKNOWN
        } else {
            if (accepted.isPlayable && label != accepted) accepted = HsClass.UNKNOWN
            if (candidate != label) { candidate = label; since = now }
            else if (now - since >= 500L) accepted = label
        }
        return accepted.takeIf { it != previous }
    }
}
