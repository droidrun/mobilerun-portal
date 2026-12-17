package com.mobilerun.portal.skydive

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One WebRTC call to the Skydive service: screen video (+ microphone in voice mode) out, commands back. */
internal class SkydivePeer(
    private val owner: SkydiveService,
    private val task: String,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
    private val options: SkydiveSignaling.Options,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "Skydive-WebRTC") }
    private val io: ExecutorService = Executors.newCachedThreadPool { Thread(it, "Skydive-signaling") }
    val voice = task.isEmpty()
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    @Volatile private var channel: DataChannel? = null
    @Volatile private var exchange: SkydiveSignaling? = null
    @Volatile private var closed = false
    @Volatile private var live = false
    @Volatile var muted = false
        private set

    private val protocol = SkydiveProtocol(owner, ::send, ::activate, { outcome, reason ->
        when (outcome) {
            SkydiveProtocol.Outcome.FINISHED -> finish(null)
            SkydiveProtocol.Outcome.FAILED -> finish(SkydiveState.End.Failed(reason))
            SkydiveProtocol.Outcome.ACCESS_DENIED -> finish(SkydiveState.End.AccessDenied)
        }
    }, owner::dispatch, owner::steered)

    private fun finish(reason: SkydiveState.End?) {
        main.post { if (!closed) owner.end(reason ?: SkydiveState.End.Finished) }
    }

    private fun onWorker(block: () -> Unit) {
        try {
            worker.execute(block)
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    private fun send(text: String) = onWorker {
        val sent = channel?.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false)) == true
        if (!sent && !closed) finish(SkydiveState.End.ConnectionLost)
    }

    fun interrupt() = protocol.post("interrupt")

    fun steer(text: String) = protocol.post("steer", text)

    fun setMuted(value: Boolean) {
        muted = value
        onWorker { if (!closed && live) mic?.setEnabled(!value) }
    }

    private class Description : SdpObserver {
        private val done = CountDownLatch(1)
        @Volatile private var value: SessionDescription? = null
        @Volatile private var failed = false
        override fun onCreateSuccess(description: SessionDescription) { value = description; done.countDown() }
        override fun onSetSuccess() = done.countDown()
        override fun onCreateFailure(message: String?) { failed = true; done.countDown() }
        override fun onSetFailure(message: String?) = onCreateFailure(message)
        fun await(): SessionDescription? {
            check(done.await(10, TimeUnit.SECONDS) && !failed) { "SDP failed" }
            return value
        }
    }

    private val gathered = CountDownLatch(1)
    private val events = object : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                state == PeerConnection.PeerConnectionState.CLOSED) finish(SkydiveState.End.ConnectionLost)
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: IceCandidate) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {}
    }

    private val listener = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            onWorker { if (!closed && channel?.state() == DataChannel.State.CLOSED) finish(SkydiveState.End.ConnectionLost) }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 65536) return finish(SkydiveState.End.Failed("Invalid message"))
            val data = Charsets.UTF_8.decode(buffer.data).toString()
            owner.observeEvent(data)
            protocol.post("event", data)
        }
    }

    fun start() {
        worker.execute {
            var stage = "WebRTC"
            try {
                initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                val encoder = SkydiveVideo(context, { owner.generation }, { epoch, stamp, w, h ->
                    if (live && !closed) main.post {
                        if (!closed && owner.frame(epoch, stamp, w, h)) protocol.post("frame", JSONObject()
                            .put("input_window", epoch).put("frame_id", stamp).put("input_video_capture_ntp_ms", stamp)
                            .put("width", w).put("height", h))
                    }
                }, { finish(SkydiveState.End.Failed("Video encoding failed")) })
                check(encoder.supportedCodecs.isNotEmpty()) { "No H.264 encoder" }
                val builder = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
                val device = if (voice) JavaAudioDeviceModule.builder(owner.applicationContext).createAudioDeviceModule() else null
                val f = try {
                    if (device != null) builder.setAudioDeviceModule(device)
                    builder.createPeerConnectionFactory()
                } finally {
                    device?.release()
                }
                factory = f
                val peer = checkNotNull(f.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                }, events))
                pc = peer
                peer.setAudioPlayout(false)
                peer.setAudioRecording(false)
                if (voice) {
                    val source = f.createAudioSource(MediaConstraints()).also { audio = it }
                    mic = f.createAudioTrack("mic", source).apply { setEnabled(false) }
                    peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
                } else {
                    peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
                }
                val source = f.createVideoSource(true).also { video = it }
                source.adaptOutputFormat(size.first, size.second, SkydiveVideo.MAX_FPS)
                track = f.createVideoTrack("screen", source)
                val sender = peer.addTransceiver(track,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)).sender
                SkydiveVideo.configure(sender)
                channel = peer.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0 })
                channel!!.registerObserver(listener)
                stage = "Offer"
                val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { peer.setLocalDescription(it, offer) }.await()
                gathered.await(5, TimeUnit.SECONDS)
                val sdp = peer.localDescription.description
                check(sdp.contains("H264/")) { "Offer has no H.264" }
                if (closed) return@execute
                stage = "Signaling"
                val signal = SkydiveSignaling({ SkydiveAccount.accessToken(it) }, SystemClock::elapsedRealtime,
                    owner.handshakeMs, io, owner.userAgent).also { exchange = it }
                val answer = io.submit<SkydiveSignaling.Answer> { signal.answer(sdp, options) }
                    .get(owner.handshakeMs.toLong() + 1000, TimeUnit.MILLISECONDS)
                if (closed) return@execute
                stage = "Answer"
                protocol.post("start", JSONObject().put("id", answer.id).put("task", task).put("ink", options.ink))
                Description().also {
                    peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
                }.await()
            } catch (e: Exception) {
                val cause = (e as? java.util.concurrent.ExecutionException)?.cause ?: e
                when {
                    cause is SkydiveSignaling.Status && cause.accessDenied -> finish(SkydiveState.End.AccessDenied)
                    cause is SkydiveSignaling.Status -> finish(SkydiveState.End.Failed("HTTP ${cause.code} ${cause.category}".trim()))
                    cause is SkydiveAccount.ExchangeFailed -> finish(SkydiveState.End.SignInRequired)
                    else -> {
                        Log.w(TAG, "$stage failed: ${cause.javaClass.simpleName} ${cause.message}")
                        finish(SkydiveState.End.Failed("$stage failed"))
                    }
                }
            }
        }
    }

    // Resize the existing projection rather than consuming the single-use grant again.
    fun resize(next: Pair<Int, Int>) {
        onWorker {
            if (closed || next == size) return@onWorker
            size = next
            try {
                video?.adaptOutputFormat(next.first, next.second, SkydiveVideo.MAX_FPS)
                capture?.changeCaptureFormat(next.first, next.second, SkydiveVideo.MAX_FPS)
            } catch (_: Exception) {
                finish(SkydiveState.End.Failed("Screen resize failed"))
            }
        }
    }

    private fun activate() {
        if (closed) return
        onWorker {
            try {
                if (closed) return@onWorker
                val capturer = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
                    override fun onStop() = finish(SkydiveState.End.SharingStopped)
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (!closed) owner.observe() }
                    }
                })
                val helper = SurfaceTextureHelper.create("Skydive-screen", egl!!.eglBaseContext)
                texture = helper
                val sink = video!!.capturerObserver
                capturer.initialize(helper, owner, object : CapturerObserver by sink {
                    override fun onFrameCaptured(frame: VideoFrame) {
                        if (live && !closed && owner.generation >= 0) sink.onFrameCaptured(frame)
                    }
                })
                capture = capturer
                live = true
                capturer.startCapture(size.first, size.second, SkydiveVideo.MAX_FPS)
                if (voice && !closed) {
                    pc!!.setAudioRecording(true)
                    mic!!.setEnabled(!muted)
                }
                main.post { if (!closed) owner.connected() }
            } catch (e: Exception) {
                Log.w(TAG, "Screen capture failed", e)
                finish(SkydiveState.End.Failed("Screen capture failed"))
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        live = false
        exchange?.close()
        onWorker {
            mic?.setEnabled(false)
            pc?.setAudioRecording(false)
            runCatching { capture?.stopCapture() }
        }
        // A live session sends session.close first. Release media once it has left.
        val released = AtomicBoolean()
        val release = {
            if (released.compareAndSet(false, true)) {
                onWorker(::releaseMedia)
                worker.shutdown()
                io.shutdown()
            }
        }
        protocol.close(release)
        main.postDelayed(release, 2000)
    }

    private fun releaseMedia() {
        val deadline = SystemClock.elapsedRealtime() + 500
        while ((channel?.bufferedAmount() ?: 0L) > 0 && SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
        if (channel != null) Thread.sleep(150)
        capture?.dispose()
        channel?.unregisterObserver()
        channel?.dispose()
        channel = null
        pc?.dispose()
        track?.dispose()
        mic?.dispose()
        audio?.dispose()
        video?.dispose()
        texture?.dispose()
        factory?.dispose()
        egl?.release()
    }

    companion object {
        private const val TAG = "SkydivePeer"
        @Volatile private var initialized = false

        @Synchronized
        private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false).createInitializationOptions(),
            )
            initialized = true
        }
    }
}
