package com.dualcampip.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinearResamplerTest {
    @Test
    fun keepsAConstantSignalConstant() {
        val resampler = LinearResampler(44_100, 16_000)
        val input = ShortArray(441) { 1_000 }

        val output = resampler.process(input, input.size)

        assertTrue(output.isNotEmpty())
        output.forEach { assertEquals(1_000f / 32_768f, it, 0.001f) }
    }

    @Test
    fun outputRateIsCloseToRequestedRate() {
        val resampler = LinearResampler(44_100, 16_000)
        var produced = 0

        repeat(10) {
            val input = ShortArray(441) { 1_000 }
            produced += resampler.process(input, input.size).size
        }

        // 4410 input samples at 44.1 kHz should produce about 1600 samples at 16 kHz.
        assertTrue("produced=$produced", kotlin.math.abs(produced - 1_600) <= 4)
    }

    @Test
    fun chunkBoundariesDoNotResetTheSignal() {
        val resampler = LinearResampler(44_100, 16_000)
        val input = ShortArray(441) { index -> (index * 10).toShort() }

        val first = resampler.process(input, input.size)
        val second = resampler.process(input, input.size)

        assertTrue(first.isNotEmpty())
        assertTrue(second.isNotEmpty())
        assertTrue(second.last() > first.first())
    }

    @Test
    fun emptyInputProducesNothing() {
        val resampler = LinearResampler(44_100, 16_000)

        assertEquals(0, resampler.process(ShortArray(0), 0).size)
    }
}
