package app.wtm.display

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import app.wtm.link.PenHid
import app.wtm.link.Wire
import app.wtm.link.body
import app.wtm.link.putU16
import app.wtm.link.putU8
import app.wtm.link.unit16

/** Codigos de tecla de Linux (los que entrega Android) a codigos HID. */
object Keys {
    private val map = IntArray(256).apply {
        "1:29 2:1e 3:1f 4:20 5:21 6:22 7:23 8:24 9:25 a:26 b:27 c:2d d:2e e:2a f:2b 10:14 11:1a 12:08 13:15 14:17 15:1c 16:18 17:0c 18:12 19:13 1a:2f 1b:30 1c:28 1d:e0 1e:04 1f:16 20:07 21:09 22:0a 23:0b 24:0d 25:0e 26:0f 27:33 28:34 29:35 2a:e1 2b:31 2c:1d 2d:1b 2e:06 2f:19 30:05 31:11 32:10 33:36 34:37 35:38 36:e5 37:55 38:e2 39:2c 3a:39 3b:3a 3c:3b 3d:3c 3e:3d 3f:3e 40:3f 41:40 42:41 43:42 44:43 47:5f 48:60 49:61 4a:56 4b:5c 4c:5d 4d:5e 4e:57 4f:59 50:5a 51:5b 52:62 53:63 56:64 57:44 58:45 60:58 61:e4 62:54 64:e6 66:4a 67:52 68:4b 69:50 6a:4f 6b:4d 6c:51 6d:4e 6e:49 6f:4c 7d:e3 7e:e7"
            .split(" ").forEach { val (a, b) = it.split(":"); this[a.toInt(16)] = b.toInt(16) }
    }
    const val CTRL = 0xE0; const val SHIFT = 0xE1; const val ALT = 0xE2; const val Z = 0x1D

    fun usage(scan: Int) = map.getOrElse(scan) { 0 }
    fun message(usage: Int, down: Boolean) = byteArrayOf(Wire.KEY.toByte(), if (down) 1 else 0, usage.toByte())
}

/** La superficie del video. Cada toque sale hacia el telefono apenas ocurre, sin esperar al refresco. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class SessionView(context: Context, private val client: Client, private val factor: Float) : SurfaceView(context), SurfaceHolder.Callback {
    private var penNear = false
    private var fingers = false

    init {
        holder.addCallback(this)
        isFocusable = true
        if (Build.VERSION.SDK_INT >= 31) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
    }

    override fun surfaceCreated(h: SurfaceHolder) = Unit
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
        client.screen(w, ht, (resources.displayMetrics.densityDpi * factor).toInt())
        if (Build.VERSION.SDK_INT >= 30) h.surface.setFrameRate(60f, 0)
        client.surface(h.surface)
    }
    override fun surfaceDestroyed(h: SurfaceHolder) = client.surface(null)

    private fun x(v: Float) = unit16(v / width)
    private fun y(v: Float) = unit16(v / height)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.getToolType(0)) {
            MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> pen(e)
            MotionEvent.TOOL_TYPE_MOUSE -> mouse(e)
            else -> touch(e)
        }
        return true
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        when (e.getToolType(0)) {
            MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> pen(e)
            MotionEvent.TOOL_TYPE_MOUSE -> mouse(e)
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            client.send(body(9) {
                putU8(Wire.SCROLL); putU16(x(e.x)); putU16(y(e.y))
                putShort((e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 256).toInt().coerceIn(-32768, 32767).toShort())
                putShort((e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 256).toInt().coerceIn(-32768, 32767).toShort())
            })
            return true
        }
        if (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || e.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE) return true
        return super.onGenericMotionEvent(e)
    }

    private fun touch(e: MotionEvent) {
        // Con el lapiz cerca, la mano apoyada no cuenta.
        if (penNear) { if (fingers) { fingers = false; send(e, MotionEvent.ACTION_CANCEL) }; return }
        if (!fingers && e.actionMasked != MotionEvent.ACTION_DOWN) return
        fingers = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
        send(e, e.actionMasked)
    }

    private fun send(e: MotionEvent, action: Int) = client.send(body(4 + e.pointerCount * 7) {
        putU8(Wire.TOUCH); putU8(action); putU8(e.actionIndex); putU8(e.pointerCount)
        for (i in 0 until e.pointerCount) { putU8(e.getPointerId(i)); putU16(x(e.getX(i))); putU16(y(e.getY(i))); putU16(unit16(e.getPressure(i))) }
    })

    private fun pen(e: MotionEvent) {
        val a = e.actionMasked
        if (a == MotionEvent.ACTION_BUTTON_PRESS || a == MotionEvent.ACTION_BUTTON_RELEASE) return
        penNear = a != MotionEvent.ACTION_HOVER_EXIT && a != MotionEvent.ACTION_CANCEL
        val flags = (if (e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) 1 else 0) or (if (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0) 2 else 0)
        // La punta se muestrea mas rapido que la pantalla: se mandan todos los puntos intermedios.
        val from = maxOf(0, e.historySize - 60)
        client.send(body(1 + (e.historySize - from + 1) * 10) {
            putU8(Wire.PEN)
            fun point(px: Float, py: Float, pressure: Float, tilt: Float, turn: Float) {
                val (tx, ty) = PenHid.tilt(tilt, turn)
                putU8(a); putU8(flags); putU16(x(px)); putU16(y(py)); putU16((pressure.coerceIn(0f, 1f) * 4095).toInt()); put(tx.toByte()); put(ty.toByte())
            }
            for (h in from until e.historySize) point(e.getHistoricalX(h), e.getHistoricalY(h), e.getHistoricalPressure(h),
                e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, h), e.getHistoricalOrientation(h))
            point(e.x, e.y, e.pressure, e.getAxisValue(MotionEvent.AXIS_TILT), e.orientation)
        })
    }

    private var buttons = 0
    private fun mouse(e: MotionEvent) {
        fun say(action: Int, button: Int, state: Int) = client.send(body(8) { putU8(Wire.MOUSE); putU8(action); putU16(x(e.x)); putU16(y(e.y)); putU8(button); putU8(state) })
        val now = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) 0 else e.buttonState and 0x1F
        val changed = now xor buttons
        for (b in intArrayOf(1, 2, 4, 8, 16)) if (changed and b != 0) {
            buttons = buttons xor b
            say(if (now and b != 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP, b, buttons)
        }
        if (changed == 0) say(if (buttons != 0) MotionEvent.ACTION_MOVE else e.actionMasked, 0, buttons)
    }
}
