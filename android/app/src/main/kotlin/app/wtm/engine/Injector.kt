package app.wtm.engine

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import app.wtm.link.KeyboardHid
import app.wtm.link.PenHid
import app.wtm.link.Wire
import app.wtm.link.u16
import app.wtm.link.u8
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Dispositivo HID virtual: el telefono lo ve como algo enchufado de verdad. */
internal class Uhid(name: String, product: Int, port: String, descriptor: ByteArray) {
    private val fd: FileDescriptor = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)

    init {
        val b = ByteBuffer.allocate(280 + descriptor.size).order(ByteOrder.nativeOrder())
        b.putInt(11).put(name.toByteArray())
        b.position(4 + 128); b.put(port.toByteArray())
        b.position(4 + 256)
        b.putShort(descriptor.size.toShort()).putShort(6).putInt(PenHid.VENDOR).putInt(product).putInt(0).putInt(0).put(descriptor)
        Os.write(fd, b.array(), 0, b.capacity())
    }

    fun write(report: ByteArray) {
        val b = ByteBuffer.allocate(6 + report.size).order(ByteOrder.nativeOrder())
        b.putInt(12).putShort(report.size.toShort()).put(report)
        Os.write(fd, b.array(), 0, b.capacity())
    }

    fun close() { runCatching { Os.close(fd) } }
}

/** Toques, lapiz, mouse y teclado de la tablet, convertidos en entradas reales del telefono. */
internal class Injector(private val display: Int, uniqueId: String?, private val size: () -> Pair<Int, Int>) {
    private val port = "wtm:${android.os.Process.myPid()}"
    private val pen: Uhid?
    private var keyboard: Uhid? = null
    private val keys = KeyboardHid()
    private val down = LongArray(3)
    private var penNear = false
    private val last = FloatArray(2)

    init {
        uniqueId?.let { Hidden.bindPort(port, it) }
        pen = runCatching { Uhid(PenHid.NAME, PenHid.PRODUCT, port, PenHid.DESCRIPTOR) }.getOrNull()
        uniqueId?.let { u ->      // el mouse Bluetooth del telefono pasa a mover el cursor de la tablet
            InputDevice.getDeviceIds().map(InputDevice::getDevice).filter { it != null && it.isExternal && it.supportsSource(InputDevice.SOURCE_MOUSE) }
                .forEach { Hidden.bindDevice(it!!.descriptor, u) }
        }
    }

    fun handle(b: ByteBuffer) {
        when (b.u8()) {
            Wire.TOUCH -> touch(b)
            Wire.PEN -> while (b.hasRemaining()) pen(b)
            Wire.MOUSE -> mouse(b)
            Wire.SCROLL -> scroll(b)
            Wire.KEY -> key(b.u8() != 0, b.u8())
            Wire.COMMAND -> androidKey(b.u16())
        }
    }

    private fun x(v: Int) = v / 65536f * size().first
    private fun y(v: Int) = v / 65536f * size().second

    private fun touch(b: ByteBuffer) {
        val action = b.u8(); val index = b.u8(); val n = b.u8()
        val props = Array(n) { MotionEvent.PointerProperties() }
        val at = Array(n) { MotionEvent.PointerCoords() }
        for (i in 0 until n) {
            props[i].id = b.u8(); props[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            at[i].x = x(b.u16()); at[i].y = y(b.u16()); at[i].pressure = b.u16() / 65535f; at[i].size = 0.1f
        }
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) down[0] = now
        send(MotionEvent.obtain(down[0], now, action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), n, props, at, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0))
    }

    private fun pen(b: ByteBuffer) {
        val action = b.u8(); val flags = b.u8()
        val px = b.u16() shr 1; val py = b.u16() shr 1; val pressure = b.u16()
        val tx = b.get().toInt(); val ty = b.get().toInt()
        val tip = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
        penNear = action != MotionEvent.ACTION_HOVER_EXIT && action != MotionEvent.ACTION_CANCEL
        pen?.write(PenHid.report(px, py, if (tip) pressure else 0, tx, ty, tip, penNear, flags and 1 != 0, flags and 2 != 0))
    }

    private fun mouse(b: ByteBuffer) {
        val action = b.u8(); last[0] = x(b.u16()); last[1] = y(b.u16())
        val button = b.u8(); val buttons = b.u8()
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN && button == buttons) { down[1] = now; send(mouseEvent(MotionEvent.ACTION_DOWN, now, buttons)) }
        when (action) {
            MotionEvent.ACTION_DOWN -> send(mouseEvent(MotionEvent.ACTION_BUTTON_PRESS, now, buttons).also { Hidden.setActionButton(it, button) })
            MotionEvent.ACTION_UP -> {
                send(mouseEvent(MotionEvent.ACTION_BUTTON_RELEASE, now, buttons).also { Hidden.setActionButton(it, button) })
                if (buttons == 0) send(mouseEvent(MotionEvent.ACTION_UP, now, 0))
            }
            else -> send(mouseEvent(action, now, buttons))
        }
    }

    private fun mouseEvent(action: Int, now: Long, buttons: Int, h: Float = 0f, v: Float = 0f): MotionEvent {
        val p = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val c = MotionEvent.PointerCoords().apply {
            x = last[0]; y = last[1]; pressure = if (buttons != 0) 1f else 0f
            setAxisValue(MotionEvent.AXIS_HSCROLL, h); setAxisValue(MotionEvent.AXIS_VSCROLL, v)
        }
        return MotionEvent.obtain(down[1], now, action, 1, arrayOf(p), arrayOf(c), 0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
    }

    private fun scroll(b: ByteBuffer) {
        last[0] = x(b.u16()); last[1] = y(b.u16())
        send(mouseEvent(MotionEvent.ACTION_SCROLL, SystemClock.uptimeMillis(), 0, b.short / 256f, b.short / 256f))
    }

    private fun key(pressed: Boolean, usage: Int) {
        val r = keys.apply(usage, pressed) ?: return
        val k = keyboard ?: runCatching { Uhid(KeyboardHid.NAME, 2, port, KeyboardHid.DESCRIPTOR) }.getOrNull()?.also { keyboard = it; Thread.sleep(120) } ?: return
        k.write(r)
    }

    private fun androidKey(code: Int) {
        val now = SystemClock.uptimeMillis()
        for (a in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) Hidden.inject(KeyEvent(now, now, a, code, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD), display)
    }

    private fun send(e: MotionEvent) { runCatching { Hidden.inject(e, display) }; e.recycle() }

    /** Si la tablet desaparece, nada puede quedar presionado. */
    fun releaseAll() { keys.releaseAll()?.let { keyboard?.write(it) }; if (penNear) { penNear = false; pen?.write(PenHid.report(0, 0, 0, 0, 0, false, false, false, false)) } }
    fun close() { releaseAll(); pen?.close(); keyboard?.close() }
}
