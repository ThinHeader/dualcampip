package com.dualcampip.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One microphone capture shared by the video recorder and speech recognition.
 *
 * Android gives no guarantee that a second AudioRecord gets useful audio while the first
 * one is running: on many phones the second client receives silence, and on Android 12+
 * the user sees two microphone indicators. Capturing once and fanning the PCM out avoids
 * both problems. Sinks run on the capture thread, so they must only enqueue work.
 */
class MicrophoneSource(
    private val sampleRate: Int = SAMPLE_RATE,
) {
    fun interface Sink {
        fun onPcm(samples: ShortArray, count: Int)
    }

    private val sinks = CopyOnWriteArrayList<Sink>()
    private val lock = Any()
    private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile private var running = false

    @Volatile private var failure: String? = null

    val lastFailure: String?
        get() = failure

    fun addSink(sink: Sink) {
        synchronized(lock) {
            if (sinks.contains(sink)) return
            sinks += sink
            if (!running) startLocked()
        }
    }

    fun removeSink(sink: Sink) {
        synchronized(lock) {
            sinks -= sink
            if (sinks.isEmpty()) stopLocked()
        }
    }

    fun release() {
        synchronized(lock) {
            sinks.clear()
            stopLocked()
            failure = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocked() {
        failure = null
        running = true
        thread = Thread(::captureLoop, "DualCamMic").also { it.start() }
    }

    private fun stopLocked() {
        running = false
        runCatching { record?.stop() }
        record = null
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            failure = "microphone buffer unavailable"
            running = false
            return
        }

        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, CHUNK_SAMPLES * 2 * 4),
            )
        } catch (thrown: Throwable) {
            Log.e(TAG, "microphone creation failed", thrown)
            failure = thrown.message ?: "microphone unavailable"
            running = false
            return
        }

        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            failure = "microphone failed to initialize"
            running = false
            return
        }

        record = audioRecord
        try {
            audioRecord.startRecording()
            val buffer = ShortArray(CHUNK_SAMPLES)
            while (running) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val chunk = buffer.copyOf(read)
                    for (sink in sinks) {
                        runCatching { sink.onPcm(chunk, read) }
                            .onFailure { Log.e(TAG, "microphone sink failed", it) }
                    }
                } else if (read < 0) {
                    failure = "microphone read failed"
                    break
                }
            }
        } catch (thrown: Throwable) {
            Log.e(TAG, "microphone capture stopped", thrown)
            failure = thrown.message ?: "microphone capture stopped"
        } finally {
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            if (record === audioRecord) record = null
            running = false
        }
    }

    companion object {
        const val SAMPLE_RATE = 44_100

        /** 100 ms of mono PCM at 44.1 kHz. */
        private const val CHUNK_SAMPLES = 4_410

        private const val TAG = "DualCamPiP"
    }
}
