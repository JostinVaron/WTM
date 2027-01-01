package app.wtm.engine

import android.os.Process
import app.wtm.link.Downlink
import app.wtm.link.FrameReader
import app.wtm.link.FrameSender
import app.wtm.link.FrameWriter
import app.wtm.link.Stream
import app.wtm.link.UplinkReader
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.concurrent.thread

/**
 * El motor. Lo arranca la app por ADB como proceso aparte y manda el video del codificador directo a
 * la red, sin pasar por ADB ni por la app. Se cierra solo si la app desaparece.
 */
object Main {
    const val OPEN = 1; const val RESIZE = 2; const val CLOSE = 3; const val SCREEN = 4; const val PAUSE = 5
    const val READY = 20; const val OPENED = 21; const val CLOSED = 22; const val STATS = 23

    @JvmStatic fun main(args: Array<String>) {
        try {
            Hidden.prepare()
            val s = Socket("127.0.0.1", args[0].toInt()).apply { tcpNoDelay = true }
            val out = FrameWriter(s.getOutputStream())
            out.write(0, System.getenv("WTM_SECRET").orEmpty())
            val live = Live(out)
            thread(name = "wtm-ordenes") {
                try {
                    val r = FrameReader(s.getInputStream())
                    while (true) live.order(r.next())
                } catch (e: Exception) { println("fin: $e") }
                live.close()
                Hidden.phoneScreen(true)
                System.exit(0)
            }
            android.os.Looper.loop()
        } catch (e: Throwable) { e.printStackTrace(); System.exit(1) }
    }
}

private class Live(private val app: FrameWriter) {
    private val udp: DatagramChannel = DatagramChannel.open().apply {
        setOption(StandardSocketOptions.SO_SNDBUF, 2 * 1024 * 1024)
        runCatching { bind(InetSocketAddress(47821)) }.onFailure { bind(InetSocketAddress(0)) }
    }

    private class Session(val id: Int, key: ByteArray, send: (ByteBuffer) -> Unit) {
        val video = FrameSender(key, Stream.VIDEO, id, send)
        val reader = UplinkReader(key, id)
        val notes = Downlink(key, id)
    }

    @Volatile private var session: Session? = null
    @Volatile private var peer: SocketAddress? = null
    @Volatile private var screen: Screen? = null
    @Volatile private var input: Injector? = null
    @Volatile private var paused = false
    private var number = 0
    private var lastKey = 0L
    private var kbps = 20_000
    private var ceiling = 50_000
    private var calm = 0
    private var bad = 0
    private var lastRate = 0L
    @Volatile private var heard = 0L
    private var frames = 0; private var bytes = 0L; private var encodeUs = 0L

    init {
        app.write(Main.READY, JSONObject().put("port", (udp.localAddress as InetSocketAddress).port).toString())
        thread(name = "wtm-entrada") { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); receive() }
        thread(name = "wtm-pulso", isDaemon = true) {
            var t = 0
            while (true) {
                Thread.sleep(1000)
                screen?.let { s ->
                    if (t++ % 4 == 0) Hidden.stayAwake(s.id)
                    val f = frames; val b = bytes; val e = encodeUs
                    frames = 0; bytes = 0; encodeUs = 0
                    if (heard != 0L && System.nanoTime() - heard > 2_000_000_000L) { heard = 0; input?.releaseAll() }
                    runCatching { app.write(Main.STATS, JSONObject().put("fps", f).put("kbps", b * 8 / 1000).put("target", kbps).put("enc", if (f > 0) e / f / 1000.0 else 0.0).toString()) }
                }
            }
        }
    }

    private fun send(b: ByteBuffer) { val p = peer ?: return; try { udp.send(b, p) } catch (e: java.io.IOException) { /* la radio cambia de red: el siguiente paquete ya sale bien */ } }

    fun order(f: app.wtm.link.Frame) {
        when (f.type) {
            Main.OPEN -> open(JSONObject(f.text()))
            Main.RESIZE -> f.buffer().let { screen?.resize(it.int, it.int) }
            Main.SCREEN -> Hidden.phoneScreen(f.data[0].toInt() != 0)
            Main.PAUSE -> { paused = true; input?.releaseAll() }
            Main.CLOSE -> closeScreen()
        }
    }

    private fun open(j: JSONObject) {
        val key = j.getString("key").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        peer = null
        session = Session(j.getInt("session"), key, ::send)
        number = 0; lastKey = 0; paused = false; calm = 0
        kbps = j.getInt("kbps"); ceiling = j.getInt("max")
        val w = j.getInt("w"); val h = j.getInt("h")
        val s = screen
        if (s != null) { s.bitrate(kbps); s.resize(w, h) } else {
            val n = Screen(w, h, j.getInt("dpi"), j.getInt("fps"), kbps, ::frame) { e -> screen = null; runCatching { app.write(Main.CLOSED, e?.toString() ?: "") } }
            n.start()
            screen = n
            Hidden.localKeyboard(n.id)
            input = Injector(n.id, n.uniqueId) { n.size }
        }
        app.write(Main.OPENED, screen!!.id.toString())
    }

    private fun frame(data: ByteBuffer, key: Boolean, captureUs: Long) {
        val s = session ?: return
        val now = System.nanoTime() / 1000
        frames++; bytes += data.remaining(); encodeUs += now - captureUs
        if (peer == null || paused) return
        if (key) lastKey = System.nanoTime()
        s.video.frame(number++, key, captureUs, now, data)
    }

    private fun receive() {
        val b = ByteBuffer.allocateDirect(2048)
        while (true) {
            b.clear()
            val from = try { udp.receive(b) } catch (e: Exception) { return } ?: continue
            b.flip()
            val at = System.nanoTime() / 1000
            val s = session ?: continue
            var echo = 0L
            val ok = s.reader.read(b, object : UplinkReader.Sink {
                override fun report(clientUs: Long, delivered: Int, queueDelay: Int, loss: Int, needKey: Boolean) {
                    echo = clientUs
                    rate(queueDelay, loss)
                    if (needKey && System.nanoTime() - lastKey > 150_000_000L) { lastKey = System.nanoTime(); peer = from; screen?.keyFrame() }
                }
                override fun ask(number: Int, indices: IntArray) { s.video.resend(number, indices) }
                override fun message(body: ByteBuffer) { input?.handle(body) }
            })
            if (!ok) continue
            // Solo un paquete autentico puede cambiar el destino: la tablet puede saltar de red sin cortar la sesion.
            peer = from
            heard = System.nanoTime()
            s.notes.write(Downlink.Note(echo, at, System.nanoTime() / 1000, s.reader.acked, s.video.lastNumber, kbps, 0), ::send)
        }
    }

    /** Baja rapido si la red se atrasa y sube despacio cuando aguanta. */
    private fun rate(delay: Int, loss: Int) {
        val now = System.nanoTime()
        if (now - lastRate < 250_000_000L) return
        lastRate = now
        if (delay < 250 && loss <= 20) bad = 0
        val next = when {
            delay > 250 || loss > 20 -> { calm = 0; if (++bad < 2) kbps else (kbps * 0.8).toInt().coerceAtLeast(12_000) }
            delay < 80 && loss < 3 -> if (++calm > 3) (kbps * 1.12).toInt().coerceAtMost(ceiling) else kbps
            else -> { calm = 0; kbps }
        }
        if (next != kbps) { kbps = next; screen?.bitrate(next) }
    }

    private fun closeScreen() { session = null; peer = null; input?.close(); input = null; screen?.close(); screen = null }
    fun close() { closeScreen(); runCatching { udp.close() } }
}
