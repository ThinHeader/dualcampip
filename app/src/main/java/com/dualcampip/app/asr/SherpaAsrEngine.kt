package com.dualcampip.app.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Streaming Chinese speech recognition, entirely on device.
 *
 * The model is a streaming zipformer trained on multi-dialect Mandarin (Apache-2.0),
 * bundled under assets. Recognition runs on its own thread so the microphone callback
 * never blocks: the callback only enqueues 16 kHz samples, and this class turns them
 * into partial text.
 */
class SherpaAsrEngine(
    context: Context,
    private val onText: (String) -> Unit,
) {
    private val assets = context.applicationContext.assets
    private val queue = LinkedBlockingQueue<FloatArray>(64)

    @Volatile private var running = false
    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var worker: Thread? = null
    private var lastText = ""

    /** Loads the model. Blocking; call from a background dispatcher. */
    fun start() {
        check(!running) { "recognizer already started" }
        val created = OnlineRecognizer(
            assetManager = assets,
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$MODEL_DIR/encoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx",
                        decoder = "$MODEL_DIR/decoder-epoch-20-avg-1-chunk-16-left-128.onnx",
                        joiner = "$MODEL_DIR/joiner-epoch-20-avg-1-chunk-16-left-128.int8.onnx",
                    ),
                    tokens = "$MODEL_DIR/tokens.txt",
                    // This checkpoint is exported from the zipformer2 recipe; the older
                    // "zipformer" value makes the native decoder abort on load.
                    modelType = "zipformer2",
                    numThreads = 2,
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search",
            ),
        )
        recognizer = created
        val createdStream = try {
            created.createStream()
        } catch (thrown: Throwable) {
            created.release()
            recognizer = null
            throw thrown
        }
        stream = createdStream
        running = true
        worker = Thread({ decodeLoop(created, createdStream) }, "DualCamAsr").also { it.start() }
    }

    /** Called from the microphone capture thread. Only queues work. */
    fun submit(samples: FloatArray) {
        if (running && samples.isNotEmpty()) {
            if (!queue.offer(samples)) {
                // The decoder fell behind; dropping the oldest chunk keeps latency bounded.
                queue.poll()
                queue.offer(samples)
            }
        }
    }

    fun stop() {
        running = false
        queue.clear()
        val thread = worker
        worker = null
        thread?.interrupt()
        runCatching { thread?.join(2_000) }
        if (thread != null && thread.isAlive) {
            // Never release a recognizer that a live thread may still be inside.
            Log.w(TAG, "decoder thread did not stop in time")
        }
        stream = null
        recognizer = null
        lastText = ""
    }

    private fun decodeLoop(recognizer: OnlineRecognizer, stream: OnlineStream) {
        try {
            while (running) {
                val samples = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (running && recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                }
                val text = recognizer.getResult(stream).text.trim()
                if (text.isNotEmpty() && text != lastText) {
                    lastText = text
                    onText(text)
                }
                if (recognizer.isEndpoint(stream)) {
                    recognizer.reset(stream)
                    lastText = ""
                }
            }
        } catch (thrown: Throwable) {
            if (running) Log.e(TAG, "speech recognition stopped", thrown)
        } finally {
            runCatching { stream.release() }
            runCatching { recognizer.release() }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val MODEL_DIR = "sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13"

        private const val TAG = "DualCamPiP"
    }
}
