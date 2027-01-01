package app.wtm.link

import java.nio.ByteBuffer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Canal en vivo entre el telefono y la tablet, sobre UDP.
 *
 * TCP frena todo cuando se pierde un paquete y baja la velocidad tras cada pausa. Aqui cada cuadro
 * viaja en pedazos numerados: si falta uno, la tablet pide solo ese y el resto sigue su camino.
 *
 * Un cuadro se cifra una vez entero (AES-GCM) y despues se parte, asi nadie en la red puede verlo
 * ni alterarlo y el costo de cifrar no depende del numero de paquetes.
 */
object Stream {
    const val DATAGRAM = 1400
    const val HEAD = 16
    const val CHUNK = DATAGRAM - HEAD
    const val TAG = 16

    // telefono -> tablet
    const val VIDEO = 1
    const val AUDIO = 2
    const val CONTROL = 3
    // tablet -> telefono
    const val CLIENT = 0x10

    const val F_KEY = 1
    const val F_RESENT = 2

    /** Antes del video cifrado van: momento de captura y momento en que salio del codificador. */
    const val TIMES = 16

    const val KEY_BYTES = 16

    fun chunks(total: Int) = (total + CHUNK - 1) / CHUNK
    fun chunkSize(total: Int, index: Int) = minOf(CHUNK, total - index * CHUNK)

    /** Distancia entre numeros de 32 bits que dan la vuelta. */
    fun after(a: Int, b: Int) = a - b > 0
}

/** AES-GCM con un contador como nonce. Cada direccion y cada tipo de dato usa su propia etiqueta. */
class Seal(key: ByteArray, private val label: Byte) {
    private val secret = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val nonce = ByteArray(12)

    private fun prepare(mode: Int, n: Long, aad: ByteArray) {
        nonce[0] = label
        for (i in 0 until 8) nonce[4 + i] = (n ushr (56 - 8 * i)).toByte()
        cipher.init(mode, secret, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
    }

    fun seal(n: Long, aad: ByteArray, head: ByteBuffer?, plain: ByteBuffer, out: ByteBuffer): Int {
        prepare(Cipher.ENCRYPT_MODE, n, aad)
        val a = if (head != null && head.hasRemaining()) cipher.update(head, out) else 0
        return a + cipher.doFinal(plain, out)
    }

    /** @return bytes escritos en [out], o -1 si alguien toco el mensaje. */
    fun open(n: Long, aad: ByteArray, sealed: ByteBuffer, out: ByteBuffer): Int = try {
        prepare(Cipher.DECRYPT_MODE, n, aad)
        cipher.doFinal(sealed, out)
    } catch (e: AEADBadTagException) { -1 }
}

private fun frameAad(kind: Int, key: Boolean, number: Int, total: Int) = byteArrayOf(
    kind.toByte(), if (key) 1 else 0,
    (number ushr 24).toByte(), (number ushr 16).toByte(), (number ushr 8).toByte(), number.toByte(),
    (total ushr 24).toByte(), (total ushr 16).toByte(), (total ushr 8).toByte(), total.toByte(),
)

// --- telefono: partir, enviar y reenviar -------------------------------------------------------

class FrameSender(key: ByteArray, private val kind: Int, private val session: Int, private val send: (ByteBuffer) -> Unit) {
    private class Sent { var number = -1; var flags = 0; var total = 0; var bytes: ByteBuffer = ByteBuffer.allocateDirect(0) }

    private val seal = Seal(key, kind.toByte())
    private val ring = Array(RING) { Sent() }
    private val times = ByteBuffer.allocateDirect(Stream.TIMES)
    private val packet = ByteBuffer.allocateDirect(Stream.DATAGRAM)
    var lastNumber = -1; private set
    var lastTotal = 0; private set

    /** Cifra y envia un cuadro. [data] puede ser la memoria del codificador: no se copia antes de cifrar. */
    @Synchronized
    fun frame(number: Int, key: Boolean, captureUs: Long, encodedUs: Long, data: ByteBuffer): Int {
        val total = Stream.TIMES + data.remaining() + Stream.TAG
        val s = ring[number and (RING - 1)]
        if (s.bytes.capacity() < total) s.bytes = ByteBuffer.allocateDirect(total + total / 2)
        s.bytes.clear()
        times.clear()
        times.putLong(captureUs).putLong(encodedUs).flip()
        seal.seal(number.toLong() and 0xFFFFFFFFL, frameAad(kind, key, number, total), times, data, s.bytes)
        s.number = number
        s.flags = if (key) Stream.F_KEY else 0
        s.total = total
        lastNumber = number
        lastTotal = total
        for (i in 0 until Stream.chunks(total)) emit(s, i, 0)
        return total
    }

    /** Reenvia pedazos. Sin indices: el cuadro completo, porque la tablet no vio ninguno. */
    @Synchronized
    fun resend(number: Int, indices: IntArray): Int {
        val s = ring[number and (RING - 1)]
        if (s.number != number) return 0
        val n = Stream.chunks(s.total)
        if (indices.isEmpty()) { for (i in 0 until n) emit(s, i, Stream.F_RESENT); return n }
        var sent = 0
        for (i in indices) if (i in 0 until n) { emit(s, i, Stream.F_RESENT); sent++ }
        return sent
    }

    private fun emit(s: Sent, index: Int, extra: Int) {
        val at = index * Stream.CHUNK
        val size = Stream.chunkSize(s.total, index)
        packet.clear()
        packet.putU8(kind).putU8(s.flags or extra).putU16(session).putInt(s.number).putInt(s.total).putU16(index).putU16(0)
        s.bytes.limit(at + size).position(at)
        packet.put(s.bytes)
        packet.flip()
        send(packet)
    }

    private companion object { const val RING = 64 }
}

// --- tablet: juntar, pedir lo que falta y entregar en orden ------------------------------------

/** Un cuadro completo y descifrado. [data] solo es valido durante la entrega. */
class Picture(val number: Int, val key: Boolean, val captureUs: Long, val encodedUs: Long, val data: ByteBuffer)

class FrameReceiver(
    key: ByteArray,
    private val kind: Int,
    /** Los cuadros dependen del anterior (video). Si no (audio), un hueco se salta sin pedir un cuadro clave. */
    private val chained: Boolean = true,
    private val deliver: (Picture) -> Unit,
) {
    private class Slot {
        var number = -1; var live = false; var key = false; var total = 0; var got = 0; var high = -1
        var seen = 0L; var last = 0L; var asked = 0L; var tries = 0; var whole = false
        var bytes = ByteArray(0); var have = LongArray(0)
        fun has(i: Int) = have[i ushr 6] ushr (i and 63) and 1L != 0L
        val done get() = live && total > 0 && got == Stream.chunks(total)
    }

    private val seal = Seal(key, kind.toByte())
    private val slots = Array(WINDOW) { Slot() }
    private var plain = ByteBuffer.allocateDirect(512 * 1024)
    private var next = 0
    private var newest = -1
    private var started = false

    /** Falta un cuadro clave para volver a empezar: al inicio o tras perder algo irrecuperable. */
    var needKey = true; private set

    var packets = 0L; private set
    var recovered = 0L; private set
    var lost = 0L; private set
    /** Ultimo cuadro entregado. */
    val delivered get() = next - 1
    /** Cuando termino de llegar el cuadro que se esta entregando (reloj local, ns). */
    var completedAt = 0L; private set

    fun packet(p: ByteBuffer, now: Long) {
        if (p.remaining() <= Stream.HEAD) return
        val k = p.u8(); val flags = p.u8(); p.short
        val number = p.int; val total = p.int; val index = p.u16(); p.short
        if (k != kind || total <= Stream.TIMES + Stream.TAG || total > MAX_FRAME) return
        val n = Stream.chunks(total)
        if (index >= n || p.remaining() != Stream.chunkSize(total, index)) return
        packets++
        val isKey = flags and Stream.F_KEY != 0
        if (!started) { started = true; next = number; newest = number - 1 }
        if (Stream.after(next, number)) return                            // ya se entrego o se dio por perdido
        if (number - next >= WINDOW) { giveUp(number); if (number - next >= WINDOW) return }
        val s = slots[number and (WINDOW - 1)]
        if (!s.live || s.number != number || s.total == 0) open(s, number, total, isKey, if (s.live && s.number == number) s.seen else now)
        if (s.total != total) return
        if (!s.has(index)) {
            p.get(s.bytes, index * Stream.CHUNK, p.remaining())
            s.have[index ushr 6] = s.have[index ushr 6] or (1L shl (index and 63))
            s.got++
            if (flags and Stream.F_RESENT != 0) recovered++
        }
        s.last = now
        if (index > s.high) s.high = index
        if (Stream.after(number, newest)) { for (m in newest + 1 until number) placeholder(m, now); newest = number }
        drain(now)
    }

    /** El telefono avisa cual fue el ultimo cuadro que envio: asi se nota si se perdio la cola. */
    fun tail(number: Int, now: Long) {
        if (!started || Stream.after(next, number)) return
        if (number - next >= WINDOW) return giveUp(number)
        if (Stream.after(number, newest)) { for (m in newest + 1..number) placeholder(m, now); newest = number }
        slots[number and (WINDOW - 1)].let { if (it.live && it.number == number) it.whole = true }
    }

    /**
     * Que pedir ahora. Se pide apenas se nota el hueco y se insiste segun lo que tarda la red;
     * si no llega a tiempo, es mas rapido recomenzar con un cuadro clave que seguir esperando.
     */
    fun missing(now: Long, rttNs: Long, ask: (number: Int, indices: IntArray) -> Unit) {
        if (!started) return
        val again = maxOf(rttNs * 3 / 2, 4_000_000L)
        val limit = maxOf(rttNs * 6, 70_000_000L)
        var n = next
        while (!Stream.after(n, newest)) {
            val s = slots[n and (WINDOW - 1)]
            if (s.live && s.number == n && !s.done) {
                if (now - s.seen > limit) { lost++; giveUp(n + 1); n = next; continue }
                // Los pedazos de un cuadro llegan pegados: si dejo de llegar a la mitad, se perdio la cola.
                if (s.total > 0 && now - s.last > 2_500_000L) s.whole = true
                if (!(needKey && !s.key && s.total > 0) && (s.tries == 0 || now - s.asked > again)) {
                    if (s.total == 0) {
                        if (now - s.seen > 1_500_000L) { s.asked = now; s.tries++; ask(n, NONE) }
                    } else {
                        val end = if (s.whole || Stream.after(newest, n)) Stream.chunks(s.total) else s.high
                        val list = IntArray(minOf(Stream.chunks(s.total) - s.got, MAX_ASK))
                        var c = 0
                        var i = 0
                        while (i < end && c < list.size) { if (!s.has(i)) list[c++] = i; i++ }
                        if (c > 0) { s.asked = now; s.tries++; ask(n, if (c == list.size) list else list.copyOf(c)) }
                    }
                }
            }
            n++
        }
    }

    /** El decodificador es nuevo: hace falta un cuadro clave. */
    fun restart() { needKey = true }

    /** Hay algo a medias: conviene revisar pronto. */
    val pending: Boolean get() = started && !Stream.after(next, newest)

    private fun open(s: Slot, number: Int, total: Int, key: Boolean, seen: Long) {
        s.number = number; s.live = true; s.key = key; s.total = total; s.got = 0; s.high = -1
        s.seen = seen; s.last = seen; s.asked = 0; s.tries = 0; s.whole = false
        if (s.bytes.size < total) s.bytes = ByteArray(total + total / 4)
        val words = (Stream.chunks(total) + 63) / 64
        if (s.have.size < words) s.have = LongArray(words) else s.have.fill(0)
    }

    private fun placeholder(number: Int, now: Long) {
        val s = slots[number and (WINDOW - 1)]
        if (s.live && s.number == number) return
        s.number = number; s.live = true; s.key = false; s.total = 0; s.got = 0; s.high = -1
        s.seen = now; s.asked = 0; s.tries = 0; s.whole = false
    }

    private fun giveUp(from: Int) {
        if (chained) needKey = true
        while (Stream.after(from, next)) { slots[next and (WINDOW - 1)].live = false; next++ }
        drain(0)
    }

    private fun drain(now: Long) {
        if (needKey && chained) {
            // Un cuadro clave completo permite saltar todo lo anterior.
            var n = next
            while (!Stream.after(n, newest)) {
                val s = slots[n and (WINDOW - 1)]
                if (s.number == n && s.done && s.key) {
                    while (next != n) { slots[next and (WINDOW - 1)].live = false; next++ }
                    needKey = false
                    break
                }
                n++
            }
            if (needKey) return
        }
        while (!Stream.after(next, newest)) {
            val s = slots[next and (WINDOW - 1)]
            if (s.number != next || !s.done) return
            s.live = false
            val ok = emit(s, now)
            next++
            if (!ok && chained) { needKey = true; return }
        }
    }

    private fun emit(s: Slot, now: Long): Boolean {
        if (plain.capacity() < s.total) plain = ByteBuffer.allocateDirect(s.total + s.total / 2)
        plain.clear()
        val size = seal.open(s.number.toLong() and 0xFFFFFFFFL, frameAad(kind, s.key, s.number, s.total), ByteBuffer.wrap(s.bytes, 0, s.total), plain)
        if (size < Stream.TIMES) { lost++; return false }
        plain.flip()
        val captured = plain.long
        val encoded = plain.long
        if (now != 0L) completedAt = now
        deliver(Picture(s.number, s.key, captured, encoded, plain.slice()))
        return true
    }

    companion object {
        const val WINDOW = 32
        const val MAX_FRAME = 6 * 1024 * 1024
        private const val MAX_ASK = 200
        private val NONE = IntArray(0)
    }
}

// --- avisos pequenos en los dos sentidos ---------------------------------------------------------

/**
 * Lo que la tablet manda: toques, pedidos y reloj. Los toques van en todos los paquetes hasta que el
 * telefono confirma que llegaron, asi una perdida se corrige en milisegundos y nunca se pierde un clic.
 */
class Uplink(key: ByteArray, private val session: Int, private val send: (ByteBuffer) -> Unit) {
    private class Msg(val seq: Int, val body: ByteArray)

    private val seal = Seal(key, 'U'.code.toByte())
    private val queue = ArrayDeque<Msg>()
    private val asks = ArrayList<Pair<Int, IntArray>>()
    private val plain = ByteBuffer.allocateDirect(Stream.DATAGRAM)
    private val packet = ByteBuffer.allocateDirect(Stream.DATAGRAM)
    private var nextMsg = 1
    private var counter = 0
    private var lastSend = 0L

    /** Retraso que la tablet nota en la red, en decimas de ms, y cuadros perdidos: alimentan la calidad automatica. */
    @Volatile var queueDelay = 0
    @Volatile var loss = 0
    @Volatile var needKey = true
    @Volatile var delivered = -1

    @Synchronized fun message(body: ByteArray, now: Long) { queue.addLast(Msg(nextMsg++, body)); flush(now) }
    @Synchronized fun ask(number: Int, indices: IntArray) { asks += number to indices }

    @Synchronized fun acked(upTo: Int) { while (queue.isNotEmpty() && !Stream.after(queue.first().seq, upTo)) queue.removeFirst() }

    /** Llamar seguido: reenvia lo pendiente y, si no hay nada, mantiene despierta la radio. */
    @Synchronized
    fun tick(now: Long) {
        val quiet = now - lastSend
        if (asks.isNotEmpty() || (queue.isNotEmpty() && quiet > 8_000_000) || quiet > 20_000_000) flush(now)
    }

    @Synchronized
    fun flush(now: Long) {
        lastSend = now
        plain.clear()
        plain.putLong(now / 1000).putInt(delivered).putU16(queueDelay).putU8(loss.coerceAtMost(255)).putU8(if (needKey) 1 else 0)
        val at = plain.position()
        plain.putU8(0)
        var n = 0
        while (asks.isNotEmpty() && plain.remaining() > 600) {
            val (number, idx) = asks.removeAt(0)
            val count = minOf(idx.size, (plain.remaining() - 560) / 2)
            plain.putInt(number).putU16(count)
            for (i in 0 until count) plain.putU16(idx[i])
            n++
        }
        asks.clear()
        plain.put(at, n.toByte())
        plain.putInt(queue.firstOrNull()?.seq ?: nextMsg)
        for (m in queue) {
            if (plain.remaining() < m.body.size + 2 + 40) break
            plain.putU8(m.body.size).put(m.body)
        }
        plain.flip()
        packet.clear()
        counter++
        val head = byteArrayOf(Stream.CLIENT.toByte(), 0, (session ushr 8).toByte(), session.toByte(),
            (counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte())
        packet.put(head)
        seal.seal(counter.toLong(), head, null, plain, packet)
        packet.flip()
        send(packet)
    }
}

/** El telefono lee los avisos de la tablet. Entrega cada toque una sola vez y en orden. */
class UplinkReader(key: ByteArray, private val session: Int) {
    interface Sink {
        fun report(clientUs: Long, delivered: Int, queueDelay: Int, loss: Int, needKey: Boolean)
        fun ask(number: Int, indices: IntArray)
        fun message(body: ByteBuffer)
    }

    private val seal = Seal(key, 'U'.code.toByte())
    private val plain = ByteBuffer.allocateDirect(Stream.DATAGRAM)
    private val head = ByteArray(8)
    private var highest = 0
    /** Todos los mensajes hasta este ya llegaron. */
    var acked = 0; private set

    /** @return true si el paquete es legitimo: recien ahi se puede confiar en su direccion de origen. */
    fun read(p: ByteBuffer, sink: Sink): Boolean {
        if (p.remaining() < 8 + Stream.TAG) return false
        p.get(head)
        if (head[0].toInt() != Stream.CLIENT || ((head[2].toInt() and 0xFF) shl 8 or (head[3].toInt() and 0xFF)) != session) return false
        val counter = ByteBuffer.wrap(head, 4, 4).int
        if (!Stream.after(counter, highest)) return false                 // repetido o viejo: su contenido ya viene en otro
        plain.clear()
        if (seal.open(counter.toLong(), head, p, plain) < 0) return false
        highest = counter
        plain.flip()
        sink.report(plain.long, plain.int, plain.u16(), plain.u8(), plain.u8() and 1 != 0)
        repeat(plain.u8()) {
            val number = plain.int
            sink.ask(number, IntArray(plain.u16()) { plain.u16() })
        }
        var seq = plain.int
        while (plain.hasRemaining()) {
            val size = plain.u8()
            val end = plain.position() + size
            if (Stream.after(seq, acked)) {
                val limit = plain.limit()
                plain.limit(end)
                try { sink.message(plain.slice()) } finally { plain.limit(limit) }
                acked = seq
            }
            plain.position(end)
            seq++
        }
        return true
    }
}

/** Respuesta corta del telefono: confirma toques, sincroniza relojes y avisa el ultimo cuadro enviado. */
class Downlink(key: ByteArray, private val session: Int) {
    class Note(val echoUs: Long, val receivedUs: Long, val sentUs: Long, val acked: Int, val lastFrame: Int, val kbps: Int, val fps: Int)

    private val seal = Seal(key, 'D'.code.toByte())
    private var counter = 0
    private var highest = 0
    private val plain = ByteBuffer.allocateDirect(64)
    private val packet = ByteBuffer.allocateDirect(128)

    @Synchronized
    fun write(n: Note, send: (ByteBuffer) -> Unit) {
        counter++
        val head = head(counter)
        plain.clear()
        plain.putLong(n.echoUs).putLong(n.receivedUs).putLong(n.sentUs).putInt(n.acked).putInt(n.lastFrame).putInt(n.kbps).putU16(n.fps).flip()
        packet.clear()
        packet.put(head)
        seal.seal(counter.toLong(), head, null, plain, packet)
        packet.flip()
        send(packet)
    }

    fun read(p: ByteBuffer): Note? {
        if (p.remaining() < 8 + Stream.TAG) return null
        val head = ByteArray(8).also(p::get)
        val c = ByteBuffer.wrap(head, 4, 4).int
        if (!Stream.after(c, highest)) return null
        plain.clear()
        if (seal.open(c.toLong(), head, p, plain) < 0) return null
        highest = c
        plain.flip()
        return Note(plain.long, plain.long, plain.long, plain.int, plain.int, plain.int, plain.u16())
    }

    private fun head(c: Int) = byteArrayOf(Stream.CONTROL.toByte(), 0, (session ushr 8).toByte(), session.toByte(),
        (c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte())
}
