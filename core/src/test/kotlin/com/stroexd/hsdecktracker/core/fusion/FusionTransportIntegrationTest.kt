package com.stroexd.hsdecktracker.core.fusion

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import kotlin.test.*

class FusionTransportIntegrationTest {
    private fun original() = FusionArtifactCodec.encode(FusedMatch(FUSION_SCHEMA, "synthetic-match", 1,
        "android-r3/9", listOf(FusionSource("power:synthetic", "a".repeat(64), SourceType.ANDROID_POWER_EVIDENCE,
            captureMethod = "synthetic")), PairingDecision(PairingStatus.PENDING, candidates = emptyList(), reason = "Synthetic"),
        emptyList(), emptyMap(), emptyList(), emptyList())).toByteArray()

    @Test fun providerZipAndJsonProduceSamePinnedConsumerArtifact() {
        val original = original()
        val zip = FusionTransportIO.packJson(original.inputStream())
        val plainReport = PlayerHandExport.load(original.inputStream())
        val zippedReport = PlayerHandExport.load(zip.inputStream())
        assertEquals(plainReport, zippedReport)
        val opened = FusionTransportIO.openZip(zip.inputStream())
        assertContentEquals(original, opened.copyOriginalJson())
        assertEquals(plainReport.sha256, opened.originalSha256)
        assertEquals(FusionTransportComparison.EXACT_ORIGINAL_NO_NEW_GAME, opened.compare(FusionTransport.open(original)))
    }

    @Test fun legacyPlainJsonDoesNotRequireTransportManifest() {
        val bytes = original()
        assertEquals(FusionArtifactCodec.decode(bytes.toString(Charsets.UTF_8)), PlayerHandExport.load(bytes.inputStream()).match)
        assertFailsWith<IllegalArgumentException> { FusionTransportIO.openZip(bytes.inputStream()) }
    }

    @Test fun providerReadBoundAndConsumerInnerBoundAreEnforced() {
        assertContentEquals(byteArrayOf(1, 2), FusionTransportIO.read(byteArrayOf(1, 2).inputStream(), 2))
        assertFailsWith<FusionTransportException> { FusionTransportIO.read(byteArrayOf(1, 2, 3).inputStream(), 2) }
        val bytes = original()
        assertFailsWith<IllegalArgumentException> {
            PlayerHandExport.load(FusionTransportIO.packJson(bytes.inputStream()).inputStream(), bytes.size.toLong() - 1)
        }
        assertFailsWith<FusionTransportException> { PlayerHandExport.load(byteArrayOf(0x50, 0x4b, 0, 0).inputStream()) }
    }

    @Test fun cancellationAndProviderFailureNeverFallBackToUnverifiedInput() {
        assertFailsWith<CancellationException> { FusionTransportIO.packJson(original().inputStream()) { throw CancellationException("Synthetic") } }
        assertFailsWith<CancellationException> { PlayerHandExport.load(FusionTransportIO.packJson(original().inputStream()).inputStream()) { throw CancellationException("Synthetic") } }
        val stalled = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertFailsWith<IllegalArgumentException> { FusionTransportIO.read(stalled, 10) }
        val failure = object : InputStream() { override fun read(): Int = throw java.io.IOException("Synthetic") }
        assertFailsWith<java.io.IOException> { FusionTransportIO.read(failure, 10) }
    }

    @Test fun adapterDoesNotCloseCallerStreamOrChangeOriginalBytes() {
        val original = original()
        var closed = false
        val input = object : ByteArrayInputStream(original) { override fun close() { closed = true; super.close() } }
        FusionTransportIO.packJson(input)
        assertFalse(closed)
        assertContentEquals(original, original())
    }

    @Test fun cancelledConsumerDoesNotReadProviderDuringSniff() {
        var reads = 0
        val input = object : InputStream() { override fun read(): Int { reads++; return 0 } }
        assertFailsWith<CancellationException> { PlayerHandExport.load(input) { throw CancellationException("Synthetic") } }
        assertEquals(0, reads)
    }

    @Test fun tinyConsumerBudgetDoesNotReadAheadDuringSniff() {
        var reads = 0
        val input = object : ByteArrayInputStream(original()) {
            override fun read(): Int { val value = super.read(); if (value >= 0) reads++; return value }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(bytes, offset, length)
                if (count > 0) reads += count
                return count
            }
        }
        assertFailsWith<Exception> { PlayerHandExport.load(input, 1) }
        assertTrue(reads <= 2, "Must read at most budget + one sentinel byte")
    }
}
