package com.stroexd.hsdecktracker.core.fusion

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Bounded provider-stream adapter. Does not close caller-owned streams or admit games. */
object FusionTransportIO {
    fun read(input: InputStream, maxBytes: Int, check: () -> Unit = {}): ByteArray {
        require(maxBytes in 1..FusionTransport.MAX_JSON_BYTES)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check()
            val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - output.size() + 1))
            if (count < 0) break
            require(count > 0) { "Input provider made no progress" }
            if (count > maxBytes - output.size()) throw FusionTransportException(FusionTransportFailure.LIMIT)
            output.write(buffer, 0, count)
        }
        check()
        return output.toByteArray()
    }

    fun packJson(input: InputStream, check: () -> Unit = {}): ByteArray =
        FusionTransport.pack(read(input, FusionTransport.MAX_JSON_BYTES, check), check)

    /** ZIP transport verification precedes existing gameplay/provenance consumer checks. */
    fun openZip(input: InputStream, check: () -> Unit = {}): VerifiedFusionTransport =
        FusionTransport.open(read(input, FusionTransport.MAX_ARCHIVE_BYTES, check), check).also {
            require(it.kind == FusionTransportKind.ZIP) { "Expected Fusion transport ZIP" }
        }
}
