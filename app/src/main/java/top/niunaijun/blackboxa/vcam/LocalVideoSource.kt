package top.niunaijun.blackboxa.vcam

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import com.example.vcam.VirtualCameraBridge
import com.example.vcam.VirtualCameraPreset

/** Decodes only the video track and publishes frames at their presentation times. */
internal object LocalVideoSource {
    private val lock = Any()
    private var worker: Thread? = null

    fun play(context: Context, uri: Uri, onPlayback: (Boolean) -> Unit) {
        synchronized(lock) {
            worker?.interrupt()
            worker = Thread({ decode(context, uri, onPlayback) }, "CallMeLocalVideo").apply { start() }
        }
    }

    fun stop() {
        synchronized(lock) {
            worker?.interrupt()
            worker = null
        }
    }

    private fun decode(context: Context, uri: Uri, onPlayback: (Boolean) -> Unit) {
        val slot = VirtualCameraBridge.DEFAULT_SLOT
        val token = java.util.UUID.randomUUID().toString()
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var published = false
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var loopStartNs = 0L
            var firstPtsUs = 0L
            var lastFrameNs = 0L
            var frameIntervalNs = 33_333_333L

            while (!Thread.currentThread().isInterrupted) {
                if (!inputEnded) {
                    val index = codec.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val buffer = requireNotNull(codec.getInputBuffer(index))
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        inputEnded = size < 0
                        codec.queueInputBuffer(
                            index, 0, size.coerceAtLeast(0),
                            if (inputEnded) 0 else extractor.sampleTime,
                            if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        )
                        if (!inputEnded) extractor.advance()
                    }
                }

                val index = codec.dequeueOutputBuffer(info, 5_000)
                if (index < 0) continue
                try {
                    if (info.size > 0) {
                        requireNotNull(codec.getOutputImage(index)).use { image ->
                            if (loopStartNs == 0L) {
                                loopStartNs = SystemClock.elapsedRealtimeNanos()
                                firstPtsUs = info.presentationTimeUs
                            }
                            val dueNs = loopStartNs + (info.presentationTimeUs - firstPtsUs) * 1000L
                            waitUntil(dueNs)
                            val (data, width, height) = toNv21(image)
                            synchronized(lock) {
                                if (worker !== Thread.currentThread()) return
                                if (!published) {
                                    VirtualCameraBridge.startSession(slot, token, width, height, VirtualCameraPreset.DEFAULT)
                                    VirtualCameraBridge.setActiveSource(context, VirtualCameraBridge.SOURCE_LOCAL_VIDEO)
                                }
                                check(VirtualCameraBridge.publishNv21(slot, token, data, width, height, System.nanoTime()))
                            }
                            if (!published) {
                                published = true
                                onPlayback(true)
                            }
                            if (lastFrameNs != 0L && dueNs > lastFrameNs) {
                                frameIntervalNs = (dueNs - lastFrameNs).coerceAtMost(1_000_000_000L)
                            }
                            lastFrameNs = dueNs
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(loopStartNs != 0L)
                    waitUntil(lastFrameNs + frameIntervalNs)
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    inputEnded = false
                    loopStartNs = 0L
                    lastFrameNs = 0L
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            android.util.Log.w("CallMeLocalVideo", "Local video playback failed", error)
            synchronized(lock) {
                if (worker === Thread.currentThread()) onPlayback(false)
            }
        } finally {
            runCatching { decoder?.release() }
            extractor.release()
            synchronized(lock) {
                if (published) VirtualCameraBridge.stopSession(slot, token)
                if (worker === Thread.currentThread()) worker = null
            }
        }
    }

    private fun waitUntil(timestampNs: Long) {
        val remainingNs = timestampNs - SystemClock.elapsedRealtimeNanos()
        if (remainingNs > 0) Thread.sleep(remainingNs / 1_000_000, (remainingNs % 1_000_000).toInt())
    }

    private data class Frame(val data: ByteArray, val width: Int, val height: Int)

    private fun toNv21(image: Image): Frame {
        val crop = image.cropRect
        val scale = minOf(1.0, 1280.0 / maxOf(crop.width(), crop.height()))
        val width = ((crop.width() * scale).toInt() and -2).coerceAtLeast(2)
        val height = ((crop.height() * scale).toInt() and -2).coerceAtLeast(2)
        val data = ByteArray(width * height * 3 / 2)
        copyPlane(image.planes[0], data, 0, 1, crop.left, crop.top, crop.width(), crop.height(), width, height)
        copyPlane(image.planes[2], data, width * height, 2, crop.left / 2, crop.top / 2, crop.width() / 2, crop.height() / 2, width / 2, height / 2)
        copyPlane(image.planes[1], data, width * height + 1, 2, crop.left / 2, crop.top / 2, crop.width() / 2, crop.height() / 2, width / 2, height / 2)
        return Frame(data, width, height)
    }

    private fun copyPlane(
        plane: Image.Plane, output: ByteArray, offset: Int, stride: Int,
        left: Int, top: Int, sourceWidth: Int, sourceHeight: Int, width: Int, height: Int
    ) {
        val buffer = plane.buffer
        val base = buffer.position()
        var target = offset
        for (y in 0 until height) {
            val row = base + (top + y * sourceHeight / height) * plane.rowStride
            for (x in 0 until width) {
                output[target] = buffer.get(row + (left + x * sourceWidth / width) * plane.pixelStride)
                target += stride
            }
        }
    }
}
