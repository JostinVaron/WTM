package app.wtm.link

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/**
 * Lapiz digitalizador (HID Usage Page 0x0D). Android lo trata como un S Pen de verdad:
 * presion, inclinacion, borrador y boton lateral.
 *
 * X e Y usan todo el rango 0..32767 en vez de pixeles enteros: el trazo conserva la
 * precision del digitalizador de la tablet, que es mas fina que un pixel.
 */
object PenHid {
    const val ID = 0x50
    const val VENDOR = 0x1209
    const val PRODUCT = 0x0001
    const val NAME = "WTM Pen"
    const val AXIS = 32767
    const val PRESSURE = 4095

    val DESCRIPTOR: ByteArray = bytes(
        0x05, 0x0D, 0x09, 0x02, 0xA1, 0x01,             // Digitizers, Pen, Collection(Application)
        0x09, 0x42, 0x09, 0x32, 0x09, 0x45, 0x09, 0x44, // Tip, In Range, Eraser, Barrel
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x04, 0x81, 0x02,
        0x75, 0x04, 0x95, 0x01, 0x81, 0x03,             // relleno
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31,             // X, Y
        0x15, 0x00, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x02, 0x81, 0x02,
        0x05, 0x0D, 0x09, 0x30,                         // presion de la punta
        0x15, 0x00, 0x26, 0xFF, 0x0F, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02,
        0x09, 0x3D, 0x09, 0x3E,                         // inclinacion X, Y en grados
        0x15, 0xA6, 0x25, 0x5A, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02,
        0xC0,
    )

    fun report(x: Int, y: Int, pressure: Int, tiltX: Int, tiltY: Int, tip: Boolean, inRange: Boolean, eraser: Boolean, barrel: Boolean): ByteArray {
        val flags = (if (tip) 1 else 0) or (if (inRange) 2 else 0) or (if (eraser) 4 else 0) or (if (barrel) 8 else 0)
        return ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .putU8(flags).putU16(x).putU16(y).putU16(pressure)
            .put(tiltX.coerceIn(-90, 90).toByte()).put(tiltY.coerceIn(-90, 90).toByte()).array()
    }

    /**
     * (inclinacion, orientacion) de Android -> inclinacion X/Y del HID, en grados.
     * Es la inversa exacta de lo que hace Android al leerlo (TouchInputMapper.cpp):
     *   orientacion = atan2(-sin tx, sin ty);  inclinacion = acos(cos tx * cos ty)
     */
    fun tilt(tilt: Float, orientation: Float): Pair<Int, Int> {
        val t = if (tilt.isFinite()) tilt.toDouble().coerceIn(0.0, PI / 2) else 0.0
        val o = if (orientation.isFinite()) orientation.toDouble() else 0.0
        val st = sin(t)
        if (st < 1e-9) return 0 to 0
        val s = sin(o)
        val c = cos(o)
        val d = (s * c) * (s * c)
        val r2 = if (d < 1e-12) st * st else (1 - sqrt(maxOf(0.0, 1 - 4 * d * st * st))) / (2 * d)
        val r = sqrt(r2.coerceIn(0.0, 1.0))
        val x = Math.toDegrees(asin((-r * s).coerceIn(-1.0, 1.0))).roundToInt()
        val y = Math.toDegrees(asin((r * c).coerceIn(-1.0, 1.0))).roundToInt()
        return x to y
    }
}

/** Teclado fisico (boot keyboard): el telefono respeta el idioma y los atajos que tenga configurados. */
class KeyboardHid {
    private var modifiers = 0
    private val pressed = LinkedHashSet<Int>()

    /** Devuelve el reporte de 8 bytes tras aplicar la tecla, o null si no cambia nada. */
    fun apply(usage: Int, down: Boolean): ByteArray? {
        if (usage in 0xE0..0xE7) {
            val bit = 1 shl (usage - 0xE0)
            val next = if (down) modifiers or bit else modifiers and bit.inv()
            if (next == modifiers) return null
            modifiers = next
        } else if (usage in 0x04..0xDD) {
            val changed = if (down) pressed.add(usage) else pressed.remove(usage)
            if (!changed) return null
        } else return null
        return report()
    }

    fun releaseAll(): ByteArray? {
        if (modifiers == 0 && pressed.isEmpty()) return null
        modifiers = 0
        pressed.clear()
        return report()
    }

    fun report(): ByteArray {
        val r = ByteArray(8)
        r[0] = modifiers.toByte()
        if (pressed.size > 6) for (i in 2..7) r[i] = 1               // mas de 6 teclas: ErrorRollOver
        else pressed.forEachIndexed { i, k -> r[2 + i] = k.toByte() }
        return r
    }

    companion object {
        const val ID = 0x51
        const val NAME = "WTM Keyboard"
        val DESCRIPTOR: ByteArray = bytes(
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
            0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91, 0x02, 0x95, 0x01, 0x75, 0x03, 0x91, 0x01,
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x05, 0x07, 0x19, 0x00, 0x2A, 0xFF, 0x00, 0x81, 0x00,
            0xC0,
        )
    }
}

/** Mouse relativo para el modo trackpad: el cursor lo dibuja el propio telefono. */
object MouseHid {
    const val ID = 0x52
    const val NAME = "WTM Trackpad"
    val DESCRIPTOR: ByteArray = bytes(
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x05, 0x81, 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
        0x05, 0x0C, 0x0A, 0x38, 0x02, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
        0xC0, 0xC0,
    )

    fun report(buttons: Int, dx: Int, dy: Int, wheel: Int = 0, pan: Int = 0) = byteArrayOf(
        buttons.toByte(), dx.coerceIn(-127, 127).toByte(), dy.coerceIn(-127, 127).toByte(),
        wheel.coerceIn(-127, 127).toByte(), pan.coerceIn(-127, 127).toByte(),
    )
}
