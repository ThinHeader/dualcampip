package com.dualcampip.app.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.dualcampip.app.R
import com.dualcampip.app.asr.SherpaAsrEngine
import com.dualcampip.app.audio.LinearResampler
import com.dualcampip.app.audio.MicrophoneSource
import com.dualcampip.app.camera.DualCameraSession
import com.dualcampip.app.encode.CompositeRecorder
import com.dualcampip.app.model.CameraSlot
import com.dualcampip.app.model.PipConfig
import com.dualcampip.app.model.StreamGeometry
import com.dualcampip.app.render.GlCompositor
import com.dualcampip.app.render.uprightAspect
import com.dualcampip.app.settings.PipSettingsStore
import com.dualcampip.app.teleprompter.PromptTracker
import com.dualcampip.app.teleprompter.ScriptStore
import com.dualcampip.app.teleprompter.ScriptTokenizer
import com.dualcampip.app.ui.DualCamUiState
import com.dualcampip.app.ui.PermissionState
import com.dualcampip.app.ui.Phase
import com.dualcampip.app.ui.RecordingUi
import com.dualcampip.app.ui.TeleprompterPhase
import com.dualcampip.app.ui.TeleprompterUi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Wires the preview surface, camera session, GL compositor, and gallery recorder.
 * Camera binding stays on the main thread. Encoding work runs off the main thread.
 */
class DualCamEngine(
    private val app: Context,
    private val scope: CoroutineScope,
) {
    private val compositor = GlCompositor()
    private val settings = PipSettingsStore(app)
    private val scripts = ScriptStore(app)
    private val microphone = MicrophoneSource()
    private val main = Handler(Looper.getMainLooper())
    private val session = DualCameraSession(app, SessionListener())
    private val opMutex = Mutex()
    private val sessionGen = AtomicInteger(0)
    private val released = AtomicBoolean(false)

    private val initialScript = scripts.load()
    private var promptTracker = PromptTracker(initialScript)

    private val _state = MutableStateFlow(
        DualCamUiState(
            pip = settings.load(),
            pipSlot = settings.loadPipSlot(),
            pipVisible = settings.loadPipVisible(),
            teleprompter = TeleprompterUi(
                script = initialScript,
                tokenCount = promptTracker.tokenCount,
            ),
        ),
    )
    val state: StateFlow<DualCamUiState> = _state.asStateFlow()

    private var lifecycleOwner: LifecycleOwner? = null
    private var previewSurface: Surface? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private var displayRotation = Surface.ROTATION_0
    private var cameraGranted = false
    private var audioGranted = false
    private var recorder: CompositeRecorder? = null
    private var recordingActive = false
    private var provider: ProcessCameraProvider? = null
    private var asrEngine: SherpaAsrEngine? = null
    private var asrSink: MicrophoneSource.Sink? = null
    private var asrStarting = false
    private var asrRestartPending = false
    private var hostActive = false

    init {
        val initial = _state.value
        compositor.updatePipLayout(initial.pip)
        compositor.updatePipSlot(initial.pipSlot)
        compositor.updatePipVisible(initial.pipVisible)
        compositor.onBothFrames = {
            scope.launch(Dispatchers.Main) { onBothFrames() }
        }
    }

    fun attachLifecycle(owner: LifecycleOwner) {
        lifecycleOwner = owner
    }

    fun onPermissions(camera: Boolean, audio: Boolean) {
        cameraGranted = camera
        audioGranted = audio
        if (!audio) {
            stopAsrOnly()
            _state.update {
                it.copy(
                    teleprompter = if (it.teleprompter.enabled) {
                        it.teleprompter.copy(
                            phase = TeleprompterPhase.Error,
                            message = app.getString(R.string.audio_failed),
                        )
                    } else {
                        it.teleprompter
                    },
                )
            }
        }
        if (!camera) {
            _state.update {
                it.copy(
                    permission = PermissionState.Denied,
                    phase = Phase.Idle,
                    canRecord = false,
                    unsupportedMessage = null,
                )
            }
            return
        }
        _state.update { it.copy(permission = PermissionState.Granted) }
        val surface = previewSurface ?: return
        onSurfaceAvailable(surface, previewWidth, previewHeight, displayRotation)
        startAsrIfReady()
    }

    fun onSurfaceAvailable(surface: Surface, width: Int, height: Int, rotation: Int) {
        previewSurface = surface
        previewWidth = width
        previewHeight = height
        displayRotation = rotation
        if (!cameraGranted || width <= 0 || height <= 0) return
        val gen = sessionGen.incrementAndGet()
        scope.launch {
            opMutex.withLock {
                if (!stillCurrent(gen)) return@withLock
                openPipeline(gen)
            }
        }
    }

    fun onSurfaceDestroyed() {
        previewSurface = null
        sessionGen.incrementAndGet()
        runCatching { compositor.detachPreview() }
    }

    fun onHostStart() {
        hostActive = true
        val prompt = _state.value.teleprompter
        if (prompt.enabled && prompt.tokenCount > 0 && asrEngine == null) {
            // 回到前台要重建识别引擎（模型加载 4 秒左右）。这期间先显示「加载中」，
            // 别停在「已暂停」——那四秒会让人以为提词器坏了。
            _state.update {
                it.copy(
                    teleprompter = it.teleprompter.copy(
                        phase = TeleprompterPhase.Loading,
                        message = null,
                    ),
                )
            }
        }
        val surface = previewSurface ?: return
        if (!cameraGranted) return
        onSurfaceAvailable(surface, previewWidth, previewHeight, displayRotation)
        startAsrIfReady()
    }

    fun onHostStop() {
        hostActive = false
        sessionGen.incrementAndGet()
        scope.launch {
            opMutex.withLock {
                finishRecordingIfNeeded()
                shutdownAsr()
                _state.update {
                    it.copy(
                        teleprompter = it.teleprompter.copy(
                            phase = TeleprompterPhase.Off,
                            heard = "",
                            score = 0f,
                            // 说清楚这是「进后台了，回来就继续」，不是功能坏了。
                            message = if (it.teleprompter.enabled) {
                                app.getString(R.string.teleprompter_paused)
                            } else {
                                it.teleprompter.message
                            },
                        ),
                    )
                }
                withContext(Dispatchers.Main) { session.stop() }
                compositor.detachPreview()
            }
        }
    }

    fun startRecording() {
        val snapshot = _state.value
        if (!snapshot.canRecord || recordingActive || snapshot.unsupportedMessage != null) return
        if (!audioGranted) {
            _state.update { it.copy(statusMessage = app.getString(R.string.audio_failed)) }
            return
        }
        scope.launch {
            opMutex.withLock {
                if (released.get() || recordingActive || _state.value.unsupportedMessage != null) return@withLock
                val rec = CompositeRecorder(app, microphone)
                try {
                    val encoderSurface = withContext(Dispatchers.IO) { rec.start() }
                    compositor.beginRecording(encoderSurface)
                    recorder = rec
                    recordingActive = true
                    withContext(Dispatchers.Main) {
                        _state.update {
                            it.copy(
                                recording = RecordingUi.Active(SystemClock.elapsedRealtime()),
                                statusMessage = null,
                            )
                        }
                    }
                } catch (thrown: Throwable) {
                    Log.e(TAG, "record start failed", thrown)
                    recorder = null
                    recordingActive = false
                    rec.abort()
                    withContext(Dispatchers.Main) {
                        _state.update {
                            it.copy(recording = RecordingUi.Failed(app.getString(R.string.record_failed)))
                        }
                    }
                }
            }
        }
    }

    fun stopRecording() {
        if (!recordingActive && recorder == null) return
        scope.launch {
            opMutex.withLock { finishRecordingIfNeeded() }
        }
    }

    fun updatePip(config: PipConfig) {
        if (recordingActive) return
        val safe = config.sanitized()
        settings.save(safe)
        compositor.updatePipLayout(safe)
        _state.update { it.copy(pip = safe) }
    }

    /**
     * Moves the other camera into the small window. Only the compositing changes; both
     * camera streams stay bound, so no camera is reopened or re-paired. Allowed while
     * recording: the encoder timeline is re-anchored on the new camera's clock, so the
     * file just has a cut where the swap happened.
     */
    fun swapPipCamera() {
        val snapshot = _state.value
        if (!snapshot.dualActive) return
        setPipSlot(
            when (snapshot.pipSlot) {
                CameraSlot.FRONT -> CameraSlot.REAR
                CameraSlot.REAR -> CameraSlot.FRONT
            },
        )
    }

    fun setPipSlot(slot: CameraSlot) {
        if (_state.value.pipSlot == slot) return
        settings.savePipSlot(slot)
        compositor.updatePipSlot(slot)
        _state.update { it.copy(pipSlot = slot) }
    }

    /**
     * Turns the teleprompter on or off. Enabling it also puts the front camera full
     * screen when both cameras are live, because that is the selfie framing this is for.
     * The overlay is preview-only; nothing is burned into the recording.
     */
    fun setTeleprompterEnabled(enabled: Boolean) {
        val snapshot = _state.value
        if (enabled == snapshot.teleprompter.enabled) return
        if (!enabled) {
            stopAsrOnly()
            _state.update {
                it.copy(
                    teleprompter = it.teleprompter.copy(
                        enabled = false,
                        phase = TeleprompterPhase.Off,
                        heard = "",
                        score = 0f,
                        message = null,
                    ),
                )
            }
            return
        }

        promptTracker.reset()
        _state.update {
            it.copy(
                teleprompter = it.teleprompter.copy(
                    enabled = true,
                    heard = "",
                    cursor = 0,
                    score = 0f,
                    message = null,
                    // 立刻进入加载态。否则在引擎建好之前，状态栏一直显示「已暂停」，
                    // 看起来像功能没开起来——其实只是模型还在加载。
                    phase = TeleprompterPhase.Loading,
                ),
            )
        }
        if (snapshot.dualActive && snapshot.pipSlot == CameraSlot.FRONT) {
            setPipSlot(CameraSlot.REAR)
        }
        startAsrIfReady()
    }

    /** Saves a new script and restarts tracking from its first token. */
    fun updateScript(script: String) {
        scripts.save(script)
        promptTracker = PromptTracker(script)
        _state.update {
            it.copy(
                teleprompter = it.teleprompter.copy(
                    script = script,
                    tokenCount = promptTracker.tokenCount,
                    cursor = 0,
                    heard = "",
                    score = 0f,
                    message = null,
                ),
            )
        }
        if (promptTracker.tokenCount == 0) {
            stopAsrOnly()
        } else {
            startAsrIfReady()
        }
    }

    /**
     * Jumps straight to a token. The overlay computes which line the user means, so the
     * buttons move by whole lines instead of a few characters.
     */
    fun seekPrompt(tokenIndex: Int) {
        promptTracker.seekTo(tokenIndex)
        _state.update {
            it.copy(teleprompter = it.teleprompter.copy(cursor = promptTracker.cursor))
        }
    }

    fun resetPrompt() {
        promptTracker.reset()
        _state.update {
            it.copy(teleprompter = it.teleprompter.copy(cursor = 0, heard = "", score = 0f))
        }
    }

    /**
     * Hides or shows the small window in the preview and in the recording. Hiding only
     * drops one quad from the composition, so the encoder timeline is untouched.
     */
    fun setPipVisible(visible: Boolean) {
        if (_state.value.pipVisible == visible) return
        settings.savePipVisible(visible)
        compositor.updatePipVisible(visible)
        _state.update { it.copy(pipVisible = visible) }
    }

    fun togglePipVisibility() = setPipVisible(!_state.value.pipVisible)

    private fun startAsrIfReady() {
        val prompt = _state.value.teleprompter
        if (!prompt.enabled || !hostActive || asrStarting) return
        if (asrEngine != null) {
            // 上一次 ON_STOP 的清理还挂在协程里没跑完。这里不能直接放弃：
            // 放弃之后再没有别的地方会来启动，提词器就永远停在「已暂停」——
            // 这正是快速切后台再回来时「经常显示已暂停」的成因。
            // 记一笔，等清理结束时补一次启动。
            asrRestartPending = true
            return
        }
        if (prompt.tokenCount == 0) {
            _state.update {
                it.copy(
                    teleprompter = it.teleprompter.copy(
                        phase = TeleprompterPhase.Off,
                        message = app.getString(R.string.teleprompter_empty),
                    ),
                )
            }
            return
        }
        if (!audioGranted) {
            _state.update {
                it.copy(
                    teleprompter = it.teleprompter.copy(
                        phase = TeleprompterPhase.Error,
                        message = app.getString(R.string.audio_failed),
                    ),
                )
            }
            return
        }

        asrStarting = true
        _state.update {
            it.copy(
                teleprompter = it.teleprompter.copy(
                    phase = TeleprompterPhase.Loading,
                    message = null,
                ),
            )
        }
        scope.launch {
            try {
                val engine = withContext(Dispatchers.IO) {
                    SherpaAsrEngine(app) { text ->
                        scope.launch(Dispatchers.Main) { onHeard(text) }
                    }.also { it.start() }
                }
                if (!_state.value.teleprompter.enabled || !hostActive || released.get()) {
                    withContext(Dispatchers.IO) { engine.stop() }
                    return@launch
                }

                val resampler = LinearResampler(
                    inputRate = MicrophoneSource.SAMPLE_RATE,
                    outputRate = SherpaAsrEngine.SAMPLE_RATE,
                )
                val sink = MicrophoneSource.Sink { samples, count ->
                    engine.submit(resampler.process(samples, count))
                }
                asrEngine = engine
                asrSink = sink
                microphone.addSink(sink)
                _state.update {
                    it.copy(
                        teleprompter = it.teleprompter.copy(
                            phase = TeleprompterPhase.Running,
                            message = null,
                        ),
                    )
                }

                // AudioRecord reports most permission/route failures on the capture thread.
                delay(500)
                if (microphone.lastFailure != null && _state.value.teleprompter.enabled) {
                    _state.update {
                        it.copy(
                            teleprompter = it.teleprompter.copy(
                                phase = TeleprompterPhase.Error,
                                message = app.getString(R.string.teleprompter_mic_failed),
                            ),
                        )
                    }
                    stopAsrOnly()
                }
            } catch (thrown: Throwable) {
                Log.e(TAG, "teleprompter recognizer failed", thrown)
                _state.update {
                    it.copy(
                        teleprompter = it.teleprompter.copy(
                            phase = TeleprompterPhase.Error,
                            message = app.getString(R.string.teleprompter_model_failed),
                        ),
                    )
                }
            } finally {
                asrStarting = false
            }
        }
    }

    private fun onHeard(text: String) {
        if (!_state.value.teleprompter.enabled) return
        val match = promptTracker.update(text)
        _state.update {
            it.copy(
                teleprompter = it.teleprompter.copy(
                    heard = text,
                    cursor = match.cursor,
                    score = match.score,
                ),
            )
        }
    }

    private fun stopAsrOnly() {
        asrSink?.let { microphone.removeSink(it) }
        asrSink = null
        val engine = asrEngine ?: return
        asrEngine = null
        scope.launch(Dispatchers.IO) { engine.stop() }
    }

    private suspend fun shutdownAsr() {
        asrSink?.let { microphone.removeSink(it) }
        asrSink = null
        val engine = asrEngine
        if (engine != null) {
            asrEngine = null
            withContext(Dispatchers.IO) { engine.stop() }
        }
        // 清理完如果人已经回到前台（快速切走又切回），把被挡掉的那次启动补上。
        if (asrRestartPending) {
            asrRestartPending = false
            if (hostActive && _state.value.teleprompter.enabled) startAsrIfReady()
        }
    }

    fun releaseAsync() {
        if (!released.compareAndSet(false, true)) return
        sessionGen.incrementAndGet()
        thread(name = "DualCamRelease", start = true) {
            runBlocking {
                opMutex.withLock {
                    val rec = recorder
                    recorder = null
                    recordingActive = false
                    if (rec != null) {
                        runCatching { compositor.endRecordingInput { rec.signalVideoEnd() } }
                        runCatching { rec.finish() }.onFailure { runCatching { rec.abort() } }
                        runCatching { compositor.detachEncoder() }
                    }
                    val latch = CountDownLatch(1)
                    main.post {
                        runCatching { session.release() }
                        latch.countDown()
                    }
                    latch.await(2, TimeUnit.SECONDS)
                    shutdownAsr()
                    microphone.release()
                }
            }
            compositor.release()
        }
    }

    private suspend fun openPipeline(gen: Int) {
        val surface = previewSurface ?: return
        val owner = lifecycleOwner ?: return
        withContext(Dispatchers.Main) {
            if (!stillCurrent(gen)) return@withContext
            _state.update {
                it.copy(
                    phase = Phase.Probing,
                    canRecord = false,
                    unsupportedMessage = null,
                    backendLabel = null,
                    statusMessage = app.getString(R.string.probing),
                    recording = if (it.recording is RecordingUi.Active) it.recording else RecordingUi.Idle,
                )
            }
        }
        if (!stillCurrent(gen)) return
        try {
            compositor.attachPreview(surface, previewWidth, previewHeight)
            compositor.resetFrameGate()
            val cameraProvider = provider ?: ProcessCameraProvider.getInstance(app).await().also { provider = it }
            if (!stillCurrent(gen)) return
            withContext(Dispatchers.Main) {
                if (!stillCurrent(gen)) return@withContext
                session.stop()
                session.start(
                    owner = owner,
                    provider = cameraProvider,
                    rearTexture = compositor.rearTexture(),
                    frontTexture = compositor.frontTexture(),
                    displayRotation = displayRotation,
                    unsupportedMessage = app.getString(R.string.unsupported_body),
                    openFailedMessage = app.getString(R.string.open_failed),
                    sameFacingMessage = app.getString(R.string.same_facing_failed),
                )
            }
        } catch (thrown: Throwable) {
            Log.e(TAG, "pipeline open failed", thrown)
            withContext(Dispatchers.Main) {
                _state.update {
                    it.copy(
                        phase = Phase.Failed,
                        canRecord = false,
                        statusMessage = null,
                        unsupportedMessage = app.getString(R.string.open_failed),
                    )
                }
            }
        }
    }

    private suspend fun finishRecordingIfNeeded() {
        val rec = recorder ?: return
        recorder = null
        recordingActive = false
        withContext(Dispatchers.Main) {
            _state.update { it.copy(recording = RecordingUi.Saving, canRecord = false) }
        }
        try {
            compositor.endRecordingInput { rec.signalVideoEnd() }
            val name = withContext(Dispatchers.IO) { rec.finish() }
            compositor.detachEncoder()
            withContext(Dispatchers.Main) {
                _state.update {
                    it.copy(
                        recording = RecordingUi.Saved(name),
                        canRecord = it.unsupportedMessage == null && audioGranted,
                    )
                }
            }
        } catch (thrown: Throwable) {
            Log.e(TAG, "save failed", thrown)
            runCatching { compositor.detachEncoder() }
            runCatching { rec.abort() }
            withContext(Dispatchers.Main) {
                _state.update {
                    it.copy(
                        recording = RecordingUi.Failed(app.getString(R.string.save_failed)),
                        canRecord = it.unsupportedMessage == null && audioGranted,
                    )
                }
            }
        }
    }

    private fun onBothFrames() {
        if (released.get() || recordingActive) return
        _state.update { current ->
            if (current.unsupportedMessage != null || current.phase != Phase.Preview) current
            else current.copy(
                canRecord = audioGranted,
                statusMessage = app.getString(
                    if (audioGranted) R.string.preview_ready else R.string.audio_failed,
                ),
            )
        }
    }

    private fun stillCurrent(gen: Int): Boolean = !released.get() && gen == sessionGen.get()

    private inner class SessionListener : DualCameraSession.Listener {
        override fun onDualReady(backendLabel: String) {
            compositor.resetFrameGate()
            _state.update {
                it.copy(
                    phase = Phase.Preview,
                    backendLabel = app.getString(R.string.backend_label, backendLabel),
                    unsupportedMessage = null,
                    canRecord = false,
                    statusMessage = app.getString(R.string.waiting_frames),
                )
            }
        }

        override fun onUnsupported(message: String) {
            compositor.resetFrameGate()
            _state.update {
                it.copy(
                    phase = Phase.Preview,
                    backendLabel = app.getString(R.string.backend_rear_only),
                    unsupportedMessage = message,
                    canRecord = false,
                    statusMessage = app.getString(R.string.single_preview_hint),
                )
            }
        }

        override fun onStream(slot: CameraSlot, geometry: StreamGeometry) {
            compositor.updateGeometry(slot, geometry)
            val aspect = uprightAspect(geometry)
            _state.update { current ->
                val next = when (slot) {
                    CameraSlot.FRONT -> current.copy(frontAspect = aspect)
                    CameraSlot.REAR -> current.copy(rearAspect = aspect)
                }
                if (next == current) current else next
            }
        }

        override fun onFatal(message: String) {
            _state.update {
                it.copy(
                    phase = Phase.Failed,
                    unsupportedMessage = message,
                    canRecord = false,
                    statusMessage = null,
                )
            }
        }
    }

    private companion object {
        const val TAG = "DualCamPiP"
    }
}
