package com.mobilerun.portal.skydive

import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.EncodedImage
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** STIME v3 user_data_unregistered SEI before the first coded slice. The peer echoes it to name the picture it acted on. */
internal object SkydiveFrames {
    private val header = "0528768bb58b6d65473fa68d5354494d4503".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // Start code, NAL header, escaped 42-byte payload and trailing bits.
    const val HEADROOM = 72

    fun timedSample(
        input: ByteBuffer, ms: Long, elapsedUs: Long,
        out: ByteBuffer = ByteBuffer.allocateDirect(input.remaining() + HEADROOM),
    ): ByteBuffer {
        val sample = input.slice()
        val cut = (0 until sample.limit() - 3).firstOrNull { i ->
            sample.get(i).toInt() == 0 && sample.get(i + 1).toInt() == 0 && sample.get(i + 2).toInt() == 1 &&
                (sample.get(i + 3).toInt() and 31) in 1..5
        } ?: error("Missing H.264 slice")
        val at = if (cut > 0 && sample.get(cut - 1).toInt() == 0) cut - 1 else cut
        val fraction = (((ms % 1000) shl 32) + 999) / 1000
        val payload = ByteBuffer.allocate(42).put(header).putInt((ms / 1000).toInt())
            .putInt(fraction.toInt()).putLong(elapsedUs).putLong(Long.MIN_VALUE).array()
        out.clear()
        out.put(sample.duplicate().apply { limit(at) }).putInt(1).put(6)
        var zeros = 0
        for (b in payload) {
            if (zeros == 2 && (b.toInt() and 255) <= 3) { out.put(3); zeros = 0 }
            out.put(b)
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        out.put(0x80.toByte()).put(sample.apply { position(at) })
        // JNI sees the whole buffer capacity, so never expose a larger frame's tail.
        out.flip()
        return out.slice()
    }
}

/** H.264 only (hardware first, software fallback), with a capture timestamp in every picture. */
internal class SkydiveVideo(
    context: EglBase.Context,
    val generation: () -> Long,
    val frame: (epoch: Long, stamp: Long, width: Int, height: Int) -> Unit,
    val failed: () -> Unit,
) : VideoEncoderFactory {
    companion object {
        const val MAX_FPS = 30

        // Same pixel budget in both orientations, even dimensions.
        fun captureSize(width: Int, height: Int): Pair<Int, Int> {
            val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
            return if (width > height) longEdge to 540 else 540 to longEdge
        }

        // Commands use picture coordinates: shed frames before changing the geometry.
        fun configure(sender: RtpSender) {
            val params = sender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            params.encodings.forEach { it.maxBitrateBps = 1_500_000 }
            if (!sender.setParameters(params)) android.util.Log.w("Skydive", "Using WebRTC default rate control")
        }
    }

    private val factory = DefaultVideoEncoderFactory(context, false, false)
    private val start = System.nanoTime()
    private val ntp = System.currentTimeMillis() + 2_208_988_800_000L
    // Frame ids are millisecond stamps. Two pictures encoded in the same millisecond must still differ.
    private val lastStamp = AtomicLong()

    override fun getSupportedCodecs(): Array<VideoCodecInfo> =
        factory.supportedCodecs.filter { it.name == "H264" }.toTypedArray()

    override fun createEncoder(codec: VideoCodecInfo): VideoEncoder? {
        if (codec.name != "H264") return null
        val encoder = factory.createEncoder(codec) ?: return null
        return object : VideoEncoder by encoder {
            // Reuse one allocation only after WebRTC releases its last reference.
            private val spare = AtomicReference<ByteBuffer>()
            private val inputs = ConcurrentHashMap<Long, Long>()

            override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus {
                if (inputs.size > 64) inputs.clear()
                inputs[frame.timestampNs / 1_000_000] = generation()
                return encoder.encode(frame, info)
            }

            override fun initEncode(settings: VideoEncoder.Settings, callback: VideoEncoder.Callback): VideoCodecStatus =
                encoder.initEncode(settings) { image, info ->
                    try {
                        val elapsed = (System.nanoTime() - start) / 1000
                        val stamp = lastStamp.updateAndGet { maxOf(it + 1, ntp + elapsed / 1000) }
                        val needed = image.buffer.remaining() + SkydiveFrames.HEADROOM
                        val storage = spare.getAndSet(null)?.takeIf { it.capacity() >= needed }
                            ?: ByteBuffer.allocateDirect(needed)
                        val data = SkydiveFrames.timedSample(image.buffer, stamp, elapsed, storage)
                        val timed = EncodedImage.builder().setBuffer(data) { spare.compareAndSet(null, storage) }
                            .setEncodedWidth(image.encodedWidth).setEncodedHeight(image.encodedHeight)
                            .setCaptureTimeNs(image.captureTimeNs).setRotation(image.rotation)
                            .setFrameType(image.frameType).setQp(image.qp).createEncodedImage()
                        try {
                            val epoch = inputs.remove(image.captureTimeNs / 1_000_000)
                            if (epoch != null && epoch >= 0) frame(epoch, stamp, image.encodedWidth, image.encodedHeight)
                            callback.onEncodedFrame(timed, info)
                        } finally {
                            timed.release()
                        }
                    } catch (_: Exception) {
                        failed()
                    }
                }
        }
    }
}
