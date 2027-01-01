package app.wtm.engine

import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.Display
import android.view.Surface
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/** Pantalla virtual con DeX + codificador por hardware. La imagen pasa de uno a otro sin copias. */
internal class Screen(
    private var width: Int, private var height: Int, private val dpi: Int, private val fps: Int, private var kbps: Int,
    private val onFrame: (data: ByteBuffer, key: Boolean, captureUs: Long) -> Unit,
    private val onEnd: (Exception?) -> Unit,
) {
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var closed = false
    @Volatile private var nextSize: Pair<Int, Int>? = null
    private var header = ByteArray(0)
    private var joined = ByteBuffer.allocateDirect(1 shl 20)

    val id get() = display?.display?.displayId ?: -1
    val uniqueId: String? get() = display?.display?.let { d -> runCatching { Display::class.java.getMethod("getUniqueId").invoke(d) as String }.getOrNull() }
    val size get() = width to height

    fun start() {
        configure()
        thread(name = "wtm-codificador") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            var error: Exception? = null
            try { while (!closed) { encode(); if (!closed) restart() } } catch (e: Exception) { if (!closed) error = e }
            release()
            onEnd(error)
        }
    }

    private fun format(tuned: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000)
        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, -1)          // cuadros completos solo cuando la tablet los pide
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 40_000) // al quedarse quieta, la imagen se afina sola
        setFloat("max-fps-to-encoder", fps.toFloat())
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        setInteger(MediaFormat.KEY_LATENCY, 1)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        if (tuned) {
            setInteger(MediaFormat.KEY_OPERATING_RATE, 240)
            if (Build.VERSION.SDK_INT >= 31) {   // piso de calidad: el texto nunca se emborrona al moverse
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 30); setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 32)
            }
            setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
        }
    }

    private fun configure() {
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        try { c.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) } catch (e: Exception) {
            c.reset(); c.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val s = c.createInputSurface()
        val old = surface
        val d = display
        if (d == null) display = create(s) else { d.resize(width, height, dpi); d.surface = s }
        c.start()
        surface = s
        codec = c
        old?.release()
    }

    private fun create(s: Surface): VirtualDisplay {
        // PUBLIC, PRESENTATION, OWN_CONTENT, TOUCH, DESTROY_ON_REMOVAL, DECORATIONS (DeX), TRUSTED, OWN_GROUP,
        // ALWAYS_UNLOCKED, NO_TOUCH_FEEDBACK, OWN_FOCUS, DEVICE_GROUP
        val flags = 1 or 2 or 8 or (1 shl 6) or (1 shl 8) or (1 shl 9) or (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13) or (1 shl 14) or (1 shl 15)
        val dm = Hidden.displayManager()
        // Nombre "scrcpy": Samsung y los scripts de Ubuntu reconocen la pantalla por el.
        val v = if (Build.VERSION.SDK_INT >= 34) dm.createVirtualDisplay(
            VirtualDisplayConfig.Builder("scrcpy", width, height, dpi).setFlags(flags).setSurface(s).setRequestedRefreshRate(120f).build()
        ) else dm.createVirtualDisplay("scrcpy", width, height, dpi, s, flags)
        return checkNotNull(v) { "Android no creo la pantalla" }
    }

    private fun encode() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (!closed) {
            val i = c.dequeueOutputBuffer(info, 500_000)
            if (i < 0) { if (nextSize != null) return; continue }
            try {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                val b = c.getOutputBuffer(i) ?: continue
                b.position(info.offset).limit(info.offset + info.size)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { header = ByteArray(b.remaining()).also(b::get); continue }
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (key) {      // cada cuadro completo lleva lo necesario para empezar a decodificar desde cero
                    val need = header.size + b.remaining()
                    if (joined.capacity() < need) joined = ByteBuffer.allocateDirect(need * 2)
                    joined.clear(); joined.put(header).put(b).flip()
                    onFrame(joined, true, info.presentationTimeUs)
                } else onFrame(b, false, info.presentationTimeUs)
            } finally { c.releaseOutputBuffer(i, false) }
        }
    }

    private fun restart() {
        nextSize?.let { (w, h) -> width = w; height = h }
        nextSize = null
        val old = codec
        codec = null
        runCatching { old?.stop() }
        configure()
        runCatching { old?.release() }
    }

    fun resize(w: Int, h: Int) { if (w != width || h != height) { nextSize = w to h; runCatching { codec?.signalEndOfInputStream() } } }

    fun bitrate(k: Int) { kbps = k; set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, k * 1000) }

    fun keyFrame() {
        set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        // Con la pantalla quieta no sale ningun cuadro: se vuelve a conectar la superficie para forzar uno.
        runCatching { display?.let { it.surface = null; it.surface = surface } }
    }

    private fun set(key: String, v: Int) { runCatching { codec?.setParameters(Bundle().apply { putInt(key, v) }) } }

    fun close() { closed = true; runCatching { codec?.signalEndOfInputStream() } }

    private fun release() {
        runCatching { display?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { surface?.release() }
    }
}
