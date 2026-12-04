package com.dualcampip.app.asr

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dualcampip.app.teleprompter.PromptTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Feeds a real Chinese WAV through the same engine the teleprompter uses. This checks the
 * bundled model, the JNI library and the decoding loop without depending on the
 * emulator's microphone routing.
 */
@RunWith(AndroidJUnit4::class)
class SherpaAsrInstrumentedTest {
    @Test
    fun bundledChineseWavIsRecognized() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        val wav = testAssets.open("zh_test_0.wav").use { readWav(it) }
        assertEquals(16_000, wav.sampleRate)

        val results = LinkedBlockingQueue<String>()
        val engine = SherpaAsrEngine(context) { results.offer(it) }
        val loadStarted = System.nanoTime()
        engine.start()
        Log.i(TAG, "modelLoadMs=${(System.nanoTime() - loadStarted) / 1_000_000}")
        try {
            var offset = 0
            val chunk = 1_600
            while (offset < wav.samples.size) {
                val end = min(offset + chunk, wav.samples.size)
                engine.submit(wav.samples.copyOfRange(offset, end))
                offset = end
                Thread.sleep(20)
            }

            val feedEnded = System.nanoTime()
            var best = ""
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (System.nanoTime() < deadline) {
                val text = results.poll(500, TimeUnit.MILLISECONDS) ?: break
                if (text.length > best.length) best = text
            }
            val audioSeconds = wav.samples.size / 16_000f
            Log.i(TAG, "audioSeconds=$audioSeconds decodeLagMs=${(System.nanoTime() - feedEnded) / 1_000_000}")
            Log.i(TAG, "recognized=$best")
            assertTrue("empty recognition", best.isNotEmpty())
            assertTrue("too short: $best", best.replace(" ", "").length >= 4)

            // The same text must move the teleprompter forward on a matching script.
            val tracker = PromptTracker("对我做了介绍，那么我想说的是，大家如果对我的研究感兴趣")
            val match = tracker.update(best)
            Log.i(TAG, "cursor=${match.cursor} score=${match.score}")
            assertTrue("tracker did not advance: $best", match.advanced)
            assertTrue("cursor too small: ${match.cursor}", match.cursor >= 10)
        } finally {
            engine.stop()
        }
    }

    private data class Wav(val sampleRate: Int, val samples: FloatArray)

    private fun readWav(input: InputStream): Wav {
        val bytes = input.readBytes()
        require(bytes.size > 44) { "wav too short" }
        require(String(bytes, 0, 4, StandardCharsets.US_ASCII) == "RIFF") { "not a RIFF file" }

        var position = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var dataOffset = -1
        var dataSize = 0
        while (position + 8 <= bytes.size) {
            val id = String(bytes, position, 4, StandardCharsets.US_ASCII)
            val size = leInt(bytes, position + 4)
            when (id) {
                "fmt " -> {
                    channels = leShort(bytes, position + 10)
                    sampleRate = leInt(bytes, position + 12)
                    bits = leShort(bytes, position + 22)
                }
                "data" -> {
                    dataOffset = position + 8
                    dataSize = min(size, bytes.size - dataOffset)
                }
            }
            position += 8 + size + (size and 1)
        }

        require(channels == 1) { "expected mono, got $channels" }
        require(bits == 16) { "expected 16-bit, got $bits" }
        require(dataOffset >= 0) { "no data chunk" }

        val count = dataSize / 2
        val samples = FloatArray(count) { index ->
            leShort(bytes, dataOffset + index * 2) / 32_768f
        }
        return Wav(sampleRate, samples)
    }

    private fun leShort(bytes: ByteArray, offset: Int): Int {
        val low = bytes[offset].toInt() and 0xFF
        val high = bytes[offset + 1].toInt() shl 8
        return (low or high).toShort().toInt()
    }

    private fun leInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private companion object {
        const val TAG = "SherpaAsrTest"
    }
}
