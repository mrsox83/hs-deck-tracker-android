package com.stroexd.hsdecktracker.core.fusion

/** Bounded plain text; source strings are streamed as data, never executed or interpreted. */
object DecisionWindowRenderer {
    internal data class Rendered(val text: String, val truncated: Boolean)

    internal fun render(report: DecisionWindowReport, maxBytes: Int, check: () -> Unit): Rendered {
        val output = StringBuilder()
        var bytes = 0
        var truncated = false
        val marker = "\nINCOMPLETE: text limit; omitted total UNKNOWN\n"
        val reserve = marker.toByteArray(Charsets.UTF_8).size
        fun piece(text: String) {
            var index = 0
            while (index < text.length && !truncated) {
                check()
                val cp = text.codePointAt(index)
                val safe = if (Character.isISOControl(cp) || cp in intArrayOf(60, 62, 91, 93, 96, 92, 47) ||
                    Character.getType(cp) == Character.FORMAT.toInt() || cp in 0xD800..0xDFFF)
                    "\\u%04x".format(cp) else String(Character.toChars(cp))
                val size = safe.toByteArray(Charsets.UTF_8).size
                if (bytes + size + reserve + 1 > maxBytes) truncated = true
                else { output.append(safe); bytes += size }
                index += Character.charCount(cp)
            }
        }
        fun endLine() { if (!truncated) { output.append('\n'); bytes++ } }
        fun line(text: String) { piece(text); endLine() }
        line("${DecisionWindowProjector.CONTRACT}; source-derived export observations; raw ${report.rawVerification}")
        line("Window ${if (report.incomplete) "INCOMPLETE" else "COMPLETE_WITH_LIMITATIONS"}; chronology ${report.chronologyState}")
        line("Report ${report.key}; match ${report.matchId}; revision ${report.revision}; producer ${report.producer}")
        line("Input SHA256 ${report.artifactSha256}; epoch ${report.selection.epoch}; selected ${report.selection.actionId}")
        var section = ""
        for (row in report.rows) {
            check(); if (truncated) break
            if (row.section != section) { section = row.section; line(section) }
            piece(row.label); piece(": "); piece(row.value ?: "UNKNOWN")
            piece(" [${row.status}; confidence=${row.confidence}] @"); piece(row.eventOrCheckpoint ?: "UNKNOWN")
            piece("; reason="); piece(row.reason)
            for (value in row.alternatives) { check(); if (truncated) break; piece("; conflicting value="); piece(value) }
            for (ref in row.evidence) {
                check(); if (truncated) break
                piece("; "); piece(ref.sourceId); piece(":line${ref.sourceLine ?: "UNKNOWN"}")
                ref.rule?.let { piece(";rule="); piece(it) }
                for (witness in ref.supportingEvidence) {
                    check(); if (truncated) break
                    piece("; supporting "); piece(witness.sourceId); piece(":line${witness.sourceLine};role="); piece(witness.role)
                }
            }
            endLine()
        }
        line("Unknowns and conflicts")
        for (warning in report.limitations) { check(); if (truncated) break; line(warning) }
        line("Source references (declared hashes; not independently raw-verified)")
        for (source in report.sources) {
            check(); if (truncated) break
            piece(source.id); piece(" SHA256 "); piece(source.artifactSha256); piece("; incorporated parents ")
            for (id in source.parentSourceIds) { check(); if (truncated) break; piece(id); piece(" ") }
            endLine()
        }
        if (truncated && reserve <= maxBytes) output.append(marker)
        return Rendered(output.toString(), truncated)
    }

}
