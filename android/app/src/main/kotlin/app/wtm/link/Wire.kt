package app.wtm.link

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Protocolo entre la tablet (pantalla) y el telefono (fuente).
 *
 * Cada mensaje viaja dentro de TLS como: u8 tipo, u24 largo, contenido.
 * Las coordenadas van normalizadas a 0..65535 para no depender de la resolucion.
 */
object Wire {
    const val VERSION = 1
    const val PORT = 47820
    const val SERVICE = "_wtm._tcp"
    const val MAX_BODY = 8 * 1024 * 1024

    // tablet -> telefono
    const val HELLO = 0x01
    const val PAIR_NONCE = 0x02
    const val START = 0x03
    const val PAUSE = 0x04
    const val TOUCH = 0x05
    const val PEN = 0x06
    const val KEY = 0x07
    const val TEXT = 0x08
    const val MOUSE = 0x09
    const val SCROLL = 0x0A
    const val TRACKPAD = 0x0B
    const val COMMAND = 0x0C
    const val PROBE_DONE = 0x0D

    // telefono -> tablet
    const val WELCOME = 0x41
    const val PAIR_COMMIT = 0x42
    const val PAIR_REVEAL = 0x43
    const val PAIR_RESULT = 0x44
    const val PHASE = 0x45
    const val VIDEO_CONFIG = 0x46
    const val VIDEO_FRAME = 0x47
    const val STATUS = 0x48
    const val AUDIO_CONFIG = 0x4A
    const val AUDIO_FRAME = 0x4B
    const val PROBE = 0x4C
    const val REFUSED = 0x4F

    // en los dos sentidos
    const val CLIPBOARD = 0x60
    const val PING = 0x70
    const val PONG = 0x71
    const val BYE = 0x7F

    // COMMAND: u8 codigo + argumentos
    const val CMD_KEYFRAME = 1
    const val CMD_RESIZE = 2          // u16 ancho, u16 alto
    const val CMD_PHONE_SCREEN = 3    // u8 encendida
    const val CMD_AUDIO = 4           // u8 encendido
    const val CMD_ANDROID_KEY = 5     // u16 keycode
    const val CMD_END_SESSION = 6

    const val FLAG_KEY = 1

    const val CODEC_HEVC = 1
    const val CODEC_AVC = 2
}

/** Un mensaje recibido. [data] puede ser mas grande que [size]: el lector reutiliza memoria. */
class Frame(val type: Int, val data: ByteArray, val size: Int) {
    fun buffer(): ByteBuffer = ByteBuffer.wrap(data, 0, size)
    fun bytes(): ByteArray = data.copyOf(size)
    fun text(): String = String(data, 0, size, Charsets.UTF_8)
}

class FrameReader(input: InputStream) : Closeable {
    private val input = DataInputStream(input.buffered(64 * 1024))
    private var scratch = ByteArray(256 * 1024)

    /**
     * Lee el siguiente mensaje. El contenido vive en una memoria reutilizada:
     * quien lo necesite despues de la siguiente lectura debe copiarlo.
     */
    @Throws(IOException::class)
    fun next(limit: Int = Wire.MAX_BODY): Frame {
        val head = input.readInt()
        val type = head ushr 24
        val size = head and 0xFFFFFF
        if (size > limit) throw IOException("mensaje de $size bytes, limite $limit")
        if (size > scratch.size) scratch = ByteArray(maxOf(size, scratch.size * 2).coerceAtMost(limit))
        input.readFully(scratch, 0, size)
        return Frame(type, scratch, size)
    }

    override fun close() = input.close()
}

/** Escritor con candado: video, estado e input comparten el mismo canal sin mezclarse. */
class FrameWriter(private val out: OutputStream) : Closeable {
    private val lock = Any()
    private var scratch = ByteArray(64 * 1024)

    @Throws(IOException::class)
    fun write(type: Int, body: ByteArray, size: Int = body.size) = write(type, EMPTY, 0, body, 0, size)

    fun write(type: Int, text: String) = write(type, text.toByteArray(Charsets.UTF_8))

    /** Cabecera propia + cuerpo, en una sola escritura para que TLS no parta el mensaje en registros chicos. */
    @Throws(IOException::class)
    fun write(type: Int, head: ByteArray, headSize: Int, body: ByteArray, offset: Int, size: Int) {
        val total = headSize + size
        require(total <= Wire.MAX_BODY) { "mensaje de $total bytes" }
        synchronized(lock) {
            val need = total + 4
            if (need > scratch.size) scratch = ByteArray(need + need / 2)
            scratch[0] = type.toByte()
            scratch[1] = (total ushr 16).toByte()
            scratch[2] = (total ushr 8).toByte()
            scratch[3] = total.toByte()
            System.arraycopy(head, 0, scratch, 4, headSize)
            System.arraycopy(body, offset, scratch, 4 + headSize, size)
            out.write(scratch, 0, need)
            out.flush()
        }
    }

    override fun close() = out.close()

    private companion object { val EMPTY = ByteArray(0) }
}

/** Cliente demasiado viejo, red cortada o fin normal: lo que quedo a medias no se interpreta. */
fun Throwable.isDisconnect(): Boolean =
    this is EOFException || this is java.net.SocketException || this is java.net.SocketTimeoutException ||
        this is javax.net.ssl.SSLException

// --- lectura y escritura compacta ------------------------------------------------------------

fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
fun ByteBuffer.putU8(v: Int): ByteBuffer = put(v.toByte())
fun ByteBuffer.putU16(v: Int): ByteBuffer = putShort(v.coerceIn(0, 0xFFFF).toShort())

inline fun body(capacity: Int, fill: ByteBuffer.() -> Unit): ByteArray {
    val b = ByteBuffer.allocate(capacity)
    b.fill()
    return if (b.position() == capacity) b.array() else b.array().copyOf(b.position())
}

/** 0..1 -> 0..65535 */
fun unit16(v: Float): Int = (v.coerceIn(0f, 1f) * 65535f + 0.5f).toInt()
