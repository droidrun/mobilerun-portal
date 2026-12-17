package com.mobilerun.portal.skydive

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.EncodedImage
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The WebRTC side of a session: screen video (H.264, every picture stamped), the microphone in voice
 * sessions, and the data channel. Blocking setup calls run on a worker thread.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class SkydivePeer(
    private val context: Context,
    private val voice: Boolean,
    private val projection: Intent,
    private val pictures: Pictures,
    private val events: Events,
) {
    interface Events {
        fun onMessage(text: String)
        fun onLinkLost(reason: String)
        fun onLinkWobble(down: Boolean)
        fun onCaptureStopped()
    }

    class SetupError(message: String) : Exception(message)

    private val egl = EglBase.create()
    private val adm: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var video: VideoSource? = null
    private var videoSender: RtpSender? = null
    private var audioSource: AudioSource? = null
    private var mic: AudioTrack? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private val stamps = CaptureStamp(System.currentTimeMillis(), System.nanoTime())
    private val gathered = CountDownLatch(1)
    @Volatile private var closed = false

    /** Capture time of the newest screen frame, on the monotonic clock. */
    @Volatile var lastFrameNs = 0L
        private set

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(true)
                .createInitializationOptions(),
        )
        adm = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(StampingFactory(HardwareVideoEncoderFactory(egl.eglBaseContext, false, true)))
            .createPeerConnectionFactory()
    }

    /** Builds the connection and returns the complete offer, ICE candidates included. */
    fun offer(): String {
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val connection = factory.createPeerConnection(config, observer) ?: throw SetupError("Couldn't create the connection")
        pc = connection
        if (voice) {
            val source = factory.createAudioSource(MediaConstraints())
            audioSource = source
            mic = factory.createAudioTrack("mic", source).apply { setEnabled(false) }
            connection.addTransceiver(mic, RtpTransceiverInit(RtpTransceiverDirection.SEND_RECV, listOf("skydive")))
        } else {
            connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiverInit(RtpTransceiverDirection.SEND_ONLY))
        }
        val source = factory.createVideoSource(true)
        video = source
        val track = factory.createVideoTrack("screen", source)
        videoSender = connection.addTransceiver(track, RtpTransceiverInit(RtpTransceiverDirection.SEND_ONLY, listOf("skydive"))).sender
        tuneVideoSender()
        channel = connection.createDataChannel("", DataChannel.Init().apply {
            negotiated = true
            id = 0
            ordered = true
        }).apply { registerObserver(channelObserver) }

        val offer = await<SessionDescription>("create offer") { done -> connection.createOffer(sdp(done), MediaConstraints()) }
        if (!offer.description.contains("H264/")) throw SetupError("This phone can't encode H.264 video")
        await<Unit>("set offer") { done -> connection.setLocalDescription(sdp(done), offer) }
        if (!gathered.await(5, TimeUnit.SECONDS)) Log.w(TAG, "ICE gathering still running; sending what we have")
        return connection.localDescription?.description ?: throw SetupError("No local description")
    }

    fun answer(sdp: String) {
        val connection = pc ?: throw SetupError("Closed")
        await<Unit>("set answer") { done -> connection.setRemoteDescription(sdp(done), SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
        tuneVideoSender()
    }

    private fun tuneVideoSender() {
        val sender = videoSender ?: return
        val params = sender.parameters
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        params.encodings.forEach { it.maxBitrateBps = 1_500_000 }
        sender.setParameters(params)
    }

    fun send(text: String): Boolean {
        val c = channel ?: return false
        if (closed || c.state() != DataChannel.State.OPEN) return false
        return c.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }

    val channelOpen get() = channel?.state() == DataChannel.State.OPEN

    fun startCapture(width: Int, height: Int) {
        if (capturer != null || closed) return
        val source = video ?: return
        val cap = ScreenCapturerAndroid(projection, object : MediaProjection.Callback() {
            override fun onStop() {
                if (!closed) events.onCaptureStopped()
            }
        })
        val h = SurfaceTextureHelper.create("SkydiveCapture", egl.eglBaseContext)
        helper = h
        cap.initialize(h, context, object : CapturerObserver {
            override fun onCapturerStarted(success: Boolean) = source.capturerObserver.onCapturerStarted(success)
            override fun onCapturerStopped() = source.capturerObserver.onCapturerStopped()
            override fun onFrameCaptured(frame: VideoFrame) {
                lastFrameNs = frame.timestampNs
                source.capturerObserver.onFrameCaptured(frame)
            }
        })
        cap.startCapture(width, height, 30)
        capturer = cap
    }

    fun resize(width: Int, height: Int) {
        capturer?.changeCaptureFormat(width, height, 30)
    }

    fun setMicOn(on: Boolean) {
        mic?.setEnabled(on)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { capturer?.stopCapture() }
        runCatching { capturer?.dispose() }
        channel?.unregisterObserver()
        runCatching { channel?.close() }
        runCatching { pc?.close() }
        runCatching { channel?.dispose() }
        runCatching { pc?.dispose() }
        runCatching { video?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching { helper?.dispose() }
        runCatching { factory.dispose() }
        runCatching { adm.release() }
        runCatching { egl.release() }
    }

    private fun sdp(done: (Result<Any?>) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) = done(Result.success(d))
        override fun onSetSuccess() = done(Result.success(Unit))
        override fun onCreateFailure(error: String?) = done(Result.failure(SetupError(error ?: "failed")))
        override fun onSetFailure(error: String?) = done(Result.failure(SetupError(error ?: "failed")))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> await(what: String, start: ((Result<Any?>) -> Unit) -> Unit): T {
        val latch = CountDownLatch(1)
        var outcome: Result<Any?>? = null
        start { r ->
            outcome = r
            latch.countDown()
        }
        if (!latch.await(10, TimeUnit.SECONDS)) throw SetupError("Timed out: $what")
        val r = outcome!!
        r.exceptionOrNull()?.let { throw SetupError("Couldn't $what") }
        return r.getOrNull() as T
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
        }
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            Log.d(TAG, "Remote ${receiver.track()?.kind()} track")
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (closed) return
            Log.d(TAG, "Connection $state")
            when (state) {
                PeerConnection.PeerConnectionState.FAILED -> events.onLinkLost("Connection failed")
                PeerConnection.PeerConnectionState.CLOSED -> events.onLinkLost("Connection closed")
                PeerConnection.PeerConnectionState.DISCONNECTED -> events.onLinkWobble(true)
                PeerConnection.PeerConnectionState.CONNECTED -> events.onLinkWobble(false)
                else -> Unit
            }
        }
        override fun onTrack(transceiver: RtpTransceiver) = Unit
    }

    private val channelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) = Unit
        override fun onStateChange() {
            val c = channel ?: return
            if (!closed && c.state() == DataChannel.State.CLOSED) events.onLinkLost("Data channel closed")
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            val data = buffer.data
            if (data.remaining() > 65_536) return events.onLinkLost("Oversized message")
            val bytes = ByteArray(data.remaining()).also(data::get)
            events.onMessage(String(bytes, Charsets.UTF_8))
        }
    }

    /** Offers only H.264, and stamps every encoded picture on its way out. */
    private inner class StampingFactory(private val inner: VideoEncoderFactory) : VideoEncoderFactory {
        override fun getSupportedCodecs(): Array<VideoCodecInfo> =
            inner.supportedCodecs.filter { it.name.equals("H264", ignoreCase = true) }.toTypedArray()

        override fun createEncoder(info: VideoCodecInfo): VideoEncoder? = inner.createEncoder(info)?.let { Stamping(it) }
    }

    private inner class Stamping(private val inner: VideoEncoder) : VideoEncoder {
        override fun createNative(webrtcEnvRef: Long) = inner.createNative(webrtcEnvRef)
        override fun isHardwareEncoder() = inner.isHardwareEncoder
        override fun initEncode(settings: VideoEncoder.Settings, callback: VideoEncoder.Callback): VideoCodecStatus =
            inner.initEncode(settings) { image, info -> callback.onEncodedFrame(stamp(image), info) }
        override fun release(): VideoCodecStatus = inner.release()
        override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus = inner.encode(frame, info)
        override fun setRateAllocation(allocation: VideoEncoder.BitrateAllocation, framerate: Int): VideoCodecStatus =
            inner.setRateAllocation(allocation, framerate)
        override fun setRates(parameters: VideoEncoder.RateControlParameters): VideoCodecStatus = inner.setRates(parameters)
        override fun getScalingSettings(): VideoEncoder.ScalingSettings = inner.scalingSettings
        override fun getResolutionBitrateLimits(): Array<VideoEncoder.ResolutionBitrateLimits> = inner.resolutionBitrateLimits
        override fun getImplementationName(): String = inner.implementationName
        override fun getEncoderInfo(): VideoEncoder.EncoderInfo = inner.encoderInfo
    }

    private fun stamp(image: EncodedImage): EncodedImage {
        val data = ByteArray(image.buffer.remaining())
        image.buffer.duplicate().get(data)
        val stamp = stamps.next(image.captureTimeNs)
        pictures.add(stamp, image.encodedWidth, image.encodedHeight, image.captureTimeNs)
        val out = CaptureStamp.insert(data, CaptureStamp.sei(stamp, stamps.elapsedUs(image.captureTimeNs)))
        val buffer = ByteBuffer.allocateDirect(out.size)
        buffer.put(out)
        buffer.rewind()
        return EncodedImage.builder()
            .setBuffer(buffer, null)
            .setEncodedWidth(image.encodedWidth)
            .setEncodedHeight(image.encodedHeight)
            .setCaptureTimeNs(image.captureTimeNs)
            .setFrameType(image.frameType)
            .setRotation(image.rotation)
            .setQp(image.qp)
            .createEncodedImage()
    }

    companion object {
        private const val TAG = "SkydivePeer"

        /** Picture size: 540 on the short edge, long edge even and close to the screen's aspect. */
        fun pictureSize(screenW: Int, screenH: Int): Pair<Int, Int> {
            val short = minOf(screenW, screenH).coerceAtLeast(1)
            val long = 2 * (270L * maxOf(screenW, screenH) / short).toInt()
            return if (screenW <= screenH) 540 to long else long to 540
        }
    }
}
