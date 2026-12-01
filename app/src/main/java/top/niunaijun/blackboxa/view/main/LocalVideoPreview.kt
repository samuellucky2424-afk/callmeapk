package top.niunaijun.blackboxa.view.main

import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import kotlin.math.roundToInt

internal class LocalVideoPreview(
    private val frame: FrameLayout,
    private val texture: TextureView,
    private val onError: () -> Unit
) : TextureView.SurfaceTextureListener {
    private var uri: Uri? = null
    private var rotation = 0
    private var muted = true
    private var videoWidth = 0
    private var videoHeight = 0
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false

    init {
        texture.surfaceTextureListener = this
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
    }

    fun show(uri: Uri?, rotation: Int = 0, muted: Boolean = true) {
        this.rotation = rotation
        this.muted = muted
        if (this.uri != uri) {
            releasePlayer()
            this.uri = uri
            if (texture.isAvailable) texture.surfaceTexture?.let(::startPlayer)
        } else {
            updateVolume()
        }
        fitVideo()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = startPlayer(texture)
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        releasePlayer()
        return true
    }

    private fun startPlayer(texture: SurfaceTexture) {
        val current = uri ?: return
        if (player != null) return
        try {
            val media = MediaPlayer()
            player = media
            val previewSurface = Surface(texture)
            surface = previewSurface
            media.setSurface(previewSurface)
            media.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            media.setDataSource(frame.context, current)
            media.setOnVideoSizeChangedListener { source, width, height ->
                if (player === source) resize(width, height)
            }
            media.setOnPreparedListener { source ->
                if (player === source) {
                    prepared = true
                    resize(source.videoWidth, source.videoHeight)
                    updateVolume()
                    source.isLooping = true
                    source.start()
                }
            }
            media.setOnErrorListener { source, _, _ ->
                if (player === source) reportError()
                true
            }
            media.prepareAsync()
        } catch (_: Exception) {
            reportError()
        }
    }

    private fun resize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        fitVideo()
    }

    private fun fitVideo() {
        if (frame.width <= 0 || frame.height <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val quarterTurn = rotation == 90 || rotation == 270
        val availableWidth = if (quarterTurn) frame.height else frame.width
        val availableHeight = if (quarterTurn) frame.width else frame.height
        val scale = minOf(availableWidth.toFloat() / videoWidth, availableHeight.toFloat() / videoHeight)
        val width = (videoWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (videoHeight * scale).roundToInt().coerceAtLeast(1)
        if (texture.layoutParams.width != width || texture.layoutParams.height != height) {
            texture.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        }
        texture.rotation = rotation.toFloat()
    }

    private fun updateVolume() {
        if (prepared) {
            val volume = if (muted) 0f else 1f
            player?.setVolume(volume, volume)
        }
    }

    private fun reportError() {
        releasePlayer()
        onError()
    }

    private fun releasePlayer() {
        val previous = player
        player = null
        prepared = false
        videoWidth = 0
        videoHeight = 0
        previous?.release()
        surface?.release()
        surface = null
    }
}
