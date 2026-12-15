package com.stroexd.hsdecktracker.core.vision

import kotlin.math.abs

/** Immutable value snapshot of the coordinate domain used to filter the successful OCR result. */
data class OcrReuseContext(
    val contentWidth: Int,
    val contentHeight: Int,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val reportedWidth: Int,
    val reportedHeight: Int,
    val mask: ScreenBox?,
)

/** Confined to the recognizer handler, like its existing OCR cache. */
class OcrReuseContextGate {
    class Ticket internal constructor(internal val context: OcrReuseContext)
    private var observed: OcrReuseContext? = null
    private var confirmed = false
    private var pending: Ticket? = null

    fun observe(context: OcrReuseContext): Boolean {
        if (context != observed) {
            observed = context
            confirmed = false
            pending = null
        }
        return confirmed
    }

    fun beginFreshOcr(context: OcrReuseContext): Ticket {
        check(context == observed) { "OCR must use the currently observed context" }
        confirmed = false
        return Ticket(context).also { pending = it }
    }

    /** Only the current request may replace cached lines, even after an A-to-B-to-A context change. */
    fun freshOcrSucceeded(ticket: Ticket, commit: () -> Unit = {}): Boolean {
        if (pending !== ticket || ticket.context != observed) return false
        pending = null
        commit()
        confirmed = true
        return true
    }

    fun invalidate() { observed = null; confirmed = false; pending = null }
}

/** Existing fingerprint threshold policy; excluded cells in either frame are deliberately ignored. */
fun areOcrFingerprintsSimilar(a: IntArray, b: IntArray): Boolean {
    if (a.size != b.size) return false
    var changed = 0
    for (i in a.indices) {
        if (a[i] < 0 || b[i] < 0) continue
        if (abs(a[i] - b[i]) > 20 && ++changed > 6) return false
    }
    return true
}
