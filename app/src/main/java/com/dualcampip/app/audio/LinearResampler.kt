package com.dualcampip.app.audio

import kotlin.math.floor

/**
 * Streaming linear resampler for mono 16-bit PCM. Speech recognition wants 16 kHz while
 * the recorder keeps 44.1 kHz, and resampling each chunk independently would introduce a
 * click at every chunk boundary, so the phase and the last sample carry over.
 */
class LinearResampler(
    private val inputRate: Int,
    private val outputRate: Int,
) {
    init {
        require(inputRate > 0 && outputRate > 0)
    }

    private val ratio = inputRate.toDouble() / outputRate.toDouble()
    private var phase = 0.0
    private var previous = 0f

    fun process(input: ShortArray, count: Int): FloatArray {
        if (count <= 0) return FloatArray(0)
        val limit = count.coerceAtMost(input.size)
        val estimate = (limit / ratio).toInt() + 2
        val output = FloatArray(estimate)
        var size = 0
        var position = phase

        while (position < limit - 1) {
            val index = floor(position).toInt()
            val fraction = (position - index).toFloat()
            val first = sampleAt(input, limit, index)
            val second = sampleAt(input, limit, index + 1)
            if (size == output.size) break
            output[size++] = (first + (second - first) * fraction) / 32_768f
            position += ratio
        }

        previous = input[limit - 1].toFloat()
        phase = position - limit
        return if (size == output.size) output else output.copyOf(size)
    }

    private fun sampleAt(input: ShortArray, count: Int, index: Int): Float = when {
        index < 0 -> previous
        index >= count -> input[count - 1].toFloat()
        else -> input[index].toFloat()
    }
}
