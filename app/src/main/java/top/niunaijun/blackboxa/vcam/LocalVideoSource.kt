package top.niunaijun.blackboxa.vcam

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import com.example.vcam.Nv21Converter
import com.example.vcam.SharedFrameMemory
import com.example.vcam.VirtualCameraBridge
import com.example.vcam.VirtualCameraPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Decodes only the video track and publishes frames at their presentation times. */
internal object LocalVideoSource {
    data class Playback(val uri: Uri? = null, val rotation: Int = 0, val muted: Boolean = true,
                        val playing: Boolean = false, val failed: Boolean = false)

    private val lock = Any()
    private var worker: Thread? = null
    private val state = MutableStateFlow(Playback())
    val playback = state.asStateFlow()

    fun play(context: Context, uri: Uri) {
        synchronized(lock) {
            worker?.interrupt()
            state.value = Playback(uri = uri)
            worker = Thread({ decode(context, uri) }, "CallMeLocalVideo").apply { start() }
        }
    }

    fun rotate() = synchronized(lock) {
        val current = state.value
        state.value = current.copy(rotation = (current.rotation + 90) % 360)
    }

    fun toggleMute() = synchronized(lock) {
        val current = state.value
        state.value = current.copy(muted = !current.muted)
    }

    fun stop() {
        synchronized(lock) {
            worker?.interrupt()
            worker = null
            state.value = Playback()
        }
    }

    private fun decode(context: Context, uri: Uri) {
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
            val recordedRotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                Math.floorMod(format.getInteger(MediaFormat.KEY_ROTATION), 360).takeIf { it % 90 == 0 } ?: 0
            } else 0
            // Image output exposes the encoded pixels. Apply the file's display rotation below.
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var loopStartNs = 0L
            var nextLoopStartNs = 0L
            var firstPtsUs = 0L
            var lastFrameNs = 0L
            val framesPerSecond = if (format.containsKey(MediaFormat.KEY_FRAME_RATE))
                format.getInteger(MediaFormat.KEY_FRAME_RATE).coerceAtLeast(1) else 30
            var frameIntervalNs = 1_000_000_000L / framesPerSecond
            var loopFrames = 0
            var converter: Nv21Planes? = null
            var rotated = ByteArray(0)

            while (!Thread.currentThread().isInterrupted) {
                if (!inputEnded) {
                    val index = codec.dequeueInputBuffer(0)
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
                        if (loopStartNs == 0L) {
                            loopStartNs = nextLoopStartNs.takeIf { it != 0L } ?: SystemClock.elapsedRealtimeNanos()
                            firstPtsUs = info.presentationTimeUs
                        }
                        val dueNs = loopStartNs + (info.presentationTimeUs - firstPtsUs) * 1000L
                        if (lastFrameNs != 0L && dueNs > lastFrameNs) {
                            frameIntervalNs = (dueNs - lastFrameNs).coerceAtMost(1_000_000_000L)
                        }
                        lastFrameNs = dueNs

                        val frame = requireNotNull(codec.getOutputImage(index)).use { image ->
                            val crop = image.cropRect
                            val current = converter?.takeIf { it.crop == crop } ?: Nv21Planes(crop).also {
                                converter = it
                            }
                            current.copy(image)
                            current
                        }
                        waitUntil(dueNs)
                        val rotation = (recordedRotation + state.value.rotation) % 360
                        val quarterTurn = rotation == 90 || rotation == 270
                        val outputWidth = if (quarterTurn) frame.height else frame.width
                        val outputHeight = if (quarterTurn) frame.width else frame.height
                        val output = if (rotation == 0) frame.data else {
                            if (rotated.size != frame.data.size) rotated = ByteArray(frame.data.size)
                            Nv21Converter.rotateNv21Into(frame.data, frame.width, frame.height, rotation, rotated)
                            rotated
                        }
                        synchronized(lock) {
                            if (worker !== Thread.currentThread()) return
                            if (!published) {
                                VirtualCameraBridge.startSession(slot, token, outputWidth, outputHeight, VirtualCameraPreset.DEFAULT)
                                VirtualCameraBridge.setActiveSource(context, VirtualCameraBridge.SOURCE_LOCAL_VIDEO)
                            }
                            check(VirtualCameraBridge.publishNv21(slot, token, output, outputWidth, outputHeight, System.nanoTime()))
                            VirtualCameraSurfaceService.queueLocalFrame(output, outputWidth, outputHeight)
                            if (!published) {
                                published = true
                                state.value = state.value.copy(playing = true)
                            }
                        }
                        loopFrames++
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(loopStartNs != 0L)
                    val loopEndNs = lastFrameNs + frameIntervalNs
                    // Seek immediately so the decoder can prepare the first frame
                    // while the last frame is still being shown.
                    nextLoopStartNs = loopEndNs
                    android.util.Log.d("CallMeLocalVideo", "loop sourceMs=${(loopEndNs - loopStartNs) / 1_000_000}" +
                        " elapsedMs=${(SystemClock.elapsedRealtimeNanos() - loopStartNs) / 1_000_000}" +
                        " frames=$loopFrames")
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    inputEnded = false
                    loopStartNs = 0L
                    lastFrameNs = 0L
                    loopFrames = 0
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            android.util.Log.w("CallMeLocalVideo", "Local video playback failed", error)
            synchronized(lock) {
                if (worker === Thread.currentThread()) state.value = Playback(failed = true)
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

    private class Nv21Planes(val crop: android.graphics.Rect) {
        val width = crop.width() and -2
        val height = crop.height() and -2
        val data = ByteArray(SharedFrameMemory.frameBytesFor(width, height))
        private val lumaColumns = IntArray(width) { it }
        private val chromaColumns = IntArray(width / 2) { it }
        private var row = ByteArray(0)

        fun copy(image: Image) {
            val planes = image.planes
            copyPlane(planes[0], 0, 1, crop.left, crop.top, crop.height(), height, lumaColumns)
            copyPlane(planes[2], width * height, 2, crop.left / 2, crop.top / 2, crop.height() / 2, height / 2, chromaColumns)
            copyPlane(planes[1], width * height + 1, 2, crop.left / 2, crop.top / 2, crop.height() / 2, height / 2, chromaColumns)
        }

        private fun copyPlane(
            plane: Image.Plane, offset: Int, stride: Int, left: Int, top: Int,
            sourceHeight: Int, targetHeight: Int, columns: IntArray
        ) {
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val base = buffer.position() + left * pixelStride
            val rowLength = columns.last() * pixelStride + 1
            val copyContiguous = stride == 1 && pixelStride == 1 && rowLength == columns.size
            if (!copyContiguous && row.size < rowLength) row = ByteArray(rowLength)
            var target = offset
            for (y in 0 until targetHeight) {
                buffer.position(base + (top + y * sourceHeight / targetHeight) * plane.rowStride)
                if (copyContiguous) {
                    buffer.get(data, target, rowLength)
                    target += rowLength
                } else {
                    buffer.get(row, 0, rowLength)
                    for (column in columns) {
                        data[target] = row[column * pixelStride]
                        target += stride
                    }
                }
            }
        }
    }
}
