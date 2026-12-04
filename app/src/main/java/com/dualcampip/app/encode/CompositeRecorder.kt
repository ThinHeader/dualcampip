package com.dualcampip.app.encode

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import com.dualcampip.app.audio.MicrophoneSource
import com.dualcampip.app.gallery.GallerySaver
import com.dualcampip.app.gallery.recordingDisplayName
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Encodes the compositor's surface as H.264 and the shared microphone as AAC, then muxes
 * them into one MP4 that [GallerySaver] publishes to the local gallery.
 *
 * The microphone is not owned here: [MicrophoneSource] feeds the same PCM to the
 * teleprompter's recognizer, so opening a second AudioRecord (and getting silence) is
 * avoided.
 */
class CompositeRecorder(
    context: Context,
    private val microphone: MicrophoneSource,
) {
    private val gallery = GallerySaver(context.applicationContext.contentResolver)
    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: SampleMuxer? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    private val audioQueue = LinkedBlockingQueue<ShortArray>()
    private var displayName: String = ""
    @Volatile private var failure: String? = null
    private var released = false

    private val micSink = MicrophoneSource.Sink { samples, count ->
        if (audioRunning.get()) {
            audioQueue.offer(if (count == samples.size) samples else samples.copyOf(count))
        }
    }

    fun start(): Surface {
        check(!released)
        displayName = recordingDisplayName()
        val pending = gallery.createPending(displayName)
        uri = pending
        val descriptor = gallery.open(pending)
        pfd = descriptor
        val sampleMuxer = SampleMuxer(descriptor.fileDescriptor)
        muxer = sampleMuxer

        val video = createVideoEncoder()
        videoCodec = video.codec
        encoderSurface = video.surface
        val audio = createAudioEncoder()
        audioCodec = audio

        video.codec.start()
        audio.start()
        microphone.addSink(micSink)
        audioRunning.set(true)
        videoThread = Thread({ drainVideo(video.codec, sampleMuxer) }, "DualCamVideoDrain").also { it.start() }
        audioThread = Thread({ pumpAudio(audio, sampleMuxer) }, "DualCamAudio").also {
            it.start()
        }
        return video.surface
    }

    fun signalVideoEnd() {
        runCatching { videoCodec?.signalEndOfInputStream() }
            .onFailure { Log.e(TAG, "signalEndOfInputStream failed", it) }
    }

    fun finish(): String {
        audioRunning.set(false)
        microphone.removeSink(micSink)
        audioThread?.join(2_500)
        videoThread?.join(4_000)
        val sampleMuxer = muxer
        val wroteVideo = sampleMuxer != null && sampleMuxer.isStarted && sampleMuxer.videoSamplesWritten > 0
        runCatching { sampleMuxer?.finish() }
        releaseCodecs()
        val target = uri
        uri = null
        if (wroteVideo && target != null && failure == null) {
            gallery.publish(target)
            return displayName
        }
        if (target != null) gallery.abandon(target)
        throw IllegalStateException(failure ?: "no video samples")
    }

    fun abort() {
        audioRunning.set(false)
        microphone.removeSink(micSink)
        runCatching { audioThread?.join(400) }
        runCatching { videoThread?.join(400) }
        runCatching { muxer?.finish() }
        releaseCodecs()
        uri?.let { gallery.abandon(it) }
        uri = null
    }

    private fun drainVideo(codec: MediaCodec, sampleMuxer: SampleMuxer) {
        val info = MediaCodec.BufferInfo()
        var eos = false
        while (!eos) {
            try {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        sampleMuxer.onFormat(TrackKind.VIDEO, codec.outputFormat)
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) sampleMuxer.write(TrackKind.VIDEO, buffer, info)
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos = true
                    }
                }
            } catch (thrown: IllegalStateException) {
                Log.e(TAG, "video drain stopped", thrown)
                failure = failure ?: "video encoder stopped"
                break
            }
        }
    }

    private fun pumpAudio(codec: MediaCodec, sampleMuxer: SampleMuxer) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        var samplesQueued = 0L
        while (audioRunning.get() && failure == null) {
            val chunk = audioQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
            val bytes = toBytes(chunk)
            val queued = queuePcm(codec, sampleMuxer, bytes, bytes.size, samplesQueued)
            if (queued < 0) break
            samplesQueued += queued
        }
        // Keep whatever the capture thread delivered before it was unsubscribed.
        while (failure == null) {
            val chunk = audioQueue.poll() ?: break
            val bytes = toBytes(chunk)
            val queued = queuePcm(codec, sampleMuxer, bytes, bytes.size, samplesQueued)
            if (queued < 0) break
            samplesQueued += queued
        }
        val endPtsUs = samplesQueued * 1_000_000L / EncodeConfig.AUDIO_SAMPLE_RATE
        queueAudioEos(codec, sampleMuxer, endPtsUs)
        drainAudio(codec, sampleMuxer, waitEos = true)
    }

    private fun toBytes(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * EncodeConfig.AUDIO_BYTES_PER_SAMPLE)
        for (index in samples.indices) {
            val value = samples[index].toInt()
            bytes[index * 2] = (value and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    /**
     * Queues every captured sample. A failed [MediaCodec.dequeueInputBuffer] used to
     * discard the mic read, which cut words out of the file.
     * Returns the number of samples queued, or -1 if the encoder stalls.
     */
    private fun queuePcm(
        codec: MediaCodec,
        sampleMuxer: SampleMuxer,
        data: ByteArray,
        size: Int,
        samplesAlreadyQueued: Long,
    ): Long {
        var offset = 0
        var queuedSamples = 0L
        var stalled = 0
        while (offset < size) {
            drainAudio(codec, sampleMuxer, waitEos = false)
            val index = codec.dequeueInputBuffer(50_000)
            if (index < 0) {
                stalled += 1
                if (stalled >= 40) {
                    failure = failure ?: "audio encoder stalled"
                    return -1
                }
                continue
            }
            stalled = 0
            val input = codec.getInputBuffer(index)
            if (input == null) {
                codec.queueInputBuffer(index, 0, 0, 0, 0)
                continue
            }
            input.clear()
            var chunk = minOf(size - offset, input.remaining())
            chunk -= chunk % EncodeConfig.AUDIO_BYTES_PER_SAMPLE
            if (chunk <= 0) {
                codec.queueInputBuffer(index, 0, 0, 0, 0)
                continue
            }
            input.put(data, offset, chunk)
            val sampleCount = chunk / EncodeConfig.AUDIO_BYTES_PER_SAMPLE
            val ptsUs = (samplesAlreadyQueued + queuedSamples) * 1_000_000L / EncodeConfig.AUDIO_SAMPLE_RATE
            codec.queueInputBuffer(index, 0, chunk, ptsUs, 0)
            queuedSamples += sampleCount
            offset += chunk
        }
        return queuedSamples
    }

    private fun queueAudioEos(codec: MediaCodec, sampleMuxer: SampleMuxer, ptsUs: Long) {
        repeat(40) {
            drainAudio(codec, sampleMuxer, waitEos = false)
            val index = codec.dequeueInputBuffer(50_000)
            if (index >= 0) {
                codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
        }
        Log.w(TAG, "audio EOS was not queued")
    }

    private fun drainAudio(codec: MediaCodec, sampleMuxer: SampleMuxer, waitEos: Boolean) {
        val info = MediaCodec.BufferInfo()
        val deadline = System.nanoTime() + if (waitEos) 2_000_000_000L else 0L
        while (true) {
            val timeout = if (waitEos) 10_000L else 0L
            val index = try {
                codec.dequeueOutputBuffer(info, timeout)
            } catch (thrown: IllegalStateException) {
                Log.e(TAG, "audio drain stopped", thrown)
                failure = failure ?: "audio encoder stopped"
                return
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitEos || System.nanoTime() > deadline) return
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    sampleMuxer.onFormat(TrackKind.AUDIO, codec.outputFormat)
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) sampleMuxer.write(TrackKind.AUDIO, buffer, info)
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                    if (eos) return
                }
                else -> if (!waitEos) return
            }
        }
    }

    private fun createVideoEncoder(): VideoEncoder {
        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            EncodeConfig.WIDTH,
            EncodeConfig.HEIGHT,
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, EncodeConfig.VIDEO_BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, EncodeConfig.FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, EncodeConfig.I_FRAME_INTERVAL_SEC)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        return VideoEncoder(codec, surface)
    }

    private fun createAudioEncoder(): MediaCodec {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            EncodeConfig.AUDIO_SAMPLE_RATE,
            EncodeConfig.AUDIO_CHANNEL_COUNT,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, EncodeConfig.AUDIO_BIT_RATE)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return codec
    }

    private fun releaseCodecs() {
        if (released) return
        released = true
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        runCatching { encoderSurface?.release() }
        runCatching { pfd?.close() }
        audioCodec = null
        videoCodec = null
        encoderSurface = null
        pfd = null
        muxer = null
    }

    private data class VideoEncoder(val codec: MediaCodec, val surface: Surface)

    private companion object {
        const val TAG = "DualCamPiP"
    }
}
