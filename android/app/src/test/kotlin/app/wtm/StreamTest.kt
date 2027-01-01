package app.wtm

import app.wtm.link.Downlink
import app.wtm.link.FrameReceiver
import app.wtm.link.FrameSender
import app.wtm.link.Stream
import app.wtm.link.Uplink
import app.wtm.link.UplinkReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.PriorityQueue
import java.util.Random

/** Red simulada con perdida, rafagas y latencia: el canal en vivo tiene que aguantar todo eso. */
class StreamTest {
    private val key = ByteArray(16) { it.toByte() }

    private class Net(private val seed: Long, private val lossUp: Double, private val lossDown: Double, private val delayNs: Long, private val burst: Int = 1) {
        private class Item(val at: Long, val order: Long, val bytes: ByteArray, val to: (ByteBuffer) -> Unit)
        private val q = PriorityQueue<Item>(compareBy<Item> { it.at }.thenBy { it.order })
        private val r = Random(seed)
        private var order = 0L
        private var bad = 0
        var now = 1_000_000_000L
        fun send(b: ByteBuffer, down: Boolean, to: (ByteBuffer) -> Unit) {
            if (bad > 0) { bad--; return }
            if (r.nextDouble() < (if (down) lossDown else lossUp) / burst) { bad = burst - 1; return }
            val a = ByteArray(b.remaining()); b.duplicate().get(a)
            q += Item(now + delayNs, order++, a, to)
        }
        fun until(t: Long) { while (q.isNotEmpty() && q.peek().at <= t) { val i = q.poll()!!; now = i.at; i.to(ByteBuffer.wrap(i.bytes)) }; now = t }
    }

    private class Result(val got: List<Int>, val lag: List<Long>, val keys: Int, val clicks: List<Int>, val resent: Int, val packets: Long)

    private fun run(frames: Int, lossUp: Double, lossDown: Double, rttMs: Double = 3.0, burst: Int = 1): Result {
        val net = Net(7, lossUp, lossDown, (rttMs * 500_000).toLong(), burst)
        val got = ArrayList<Int>(); val lag = ArrayList<Long>(); val clicks = ArrayList<Int>()
        val sentAt = HashMap<Int, Long>(); val payload = HashMap<Int, ByteArray>()
        var keys = 0; var resent = 0; var wantKey = true; var lastKey = -100
        lateinit var up: Uplink
        val rx = FrameReceiver(key, Stream.VIDEO) { f ->
            val b = ByteArray(f.data.remaining()); f.data.get(b)
            assertArrayEquals("cuadro ${f.number} alterado", payload[f.number], b)
            got += f.number; lag += net.now - sentAt[f.number]!!
        }
        val note = Downlink(key, 9); val noteRx = Downlink(key, 9)
        val toTablet: (ByteBuffer) -> Unit = { b ->
            if (b.get(b.position()).toInt() == Stream.CONTROL) noteRx.read(b)?.let { n -> up.acked(n.acked); if (n.lastFrame >= 0) rx.tail(n.lastFrame, net.now) }
            else rx.packet(b, net.now)
        }
        val tx = FrameSender(key, Stream.VIDEO, 9) { net.send(it, true, toTablet) }
        val upRx = UplinkReader(key, 9)
        val toPhone: (ByteBuffer) -> Unit = { b ->
            upRx.read(b, object : UplinkReader.Sink {
                override fun report(clientUs: Long, delivered: Int, queueDelay: Int, loss: Int, needKey: Boolean) { if (needKey && tx.lastNumber - lastKey > 6) wantKey = true }
                override fun ask(number: Int, indices: IntArray) { resent += tx.resend(number, indices) }
                override fun message(body: ByteBuffer) { clicks += body.int }
            })
            note.write(Downlink.Note(0, 0, 0, upRx.acked, tx.lastNumber, 0, 0)) { net.send(it, true, toTablet) }
        }
        up = Uplink(key, 9) { net.send(it, false, toPhone) }
        val r = Random(3)
        var click = 0
        val t0 = net.now
        for (n in 0 until frames) {
            val at = t0 + n * 16_666_667L
            var t = net.now
            while (t < at) {
                t = minOf(t + 2_000_000, at); net.until(t)
                rx.missing(t, (rttMs * 1e6).toLong()) { a, b -> up.ask(a, b) }
                up.needKey = rx.needKey; up.tick(t)
            }
            val k = wantKey && n - lastKey > 2
            if (k) { wantKey = false; keys++; lastKey = n }
            val data = ByteArray(if (k) 300_000 else 20_000 + r.nextInt(60_000)).also(r::nextBytes)
            payload[n] = data; sentAt[n] = net.now
            tx.frame(n, k, 1, 2, ByteBuffer.wrap(data))
            if (n % 3 == 0) up.message(ByteBuffer.allocate(4).putInt(click++).array(), net.now)
        }
        for (i in 1..200) { val t = net.now + 2_000_000; net.until(t); rx.missing(t, (rttMs * 1e6).toLong()) { a, b -> up.ask(a, b) }; up.needKey = rx.needKey; up.tick(t) }
        assertEquals("toques perdidos o repetidos", (0 until click).toList(), clicks)
        assertEquals("orden de cuadros", got.sorted(), got)
        return Result(got, lag.drop(5).sorted(), keys, clicks, resent, rx.packets)
    }

    @Test fun `red limpia entrega todo en media ida y vuelta`() {
        val r = run(600, 0.0, 0.0)
        assertEquals(600, r.got.size)
        assertEquals(1, r.keys)
        assertEquals(0, r.resent)
        assertTrue("lag ${r.lag.last() / 1e6} ms", r.lag.last() <= 1_600_000)
    }

    @Test fun `dos por ciento de perdida se recupera sin cuadros clave ni cuadros perdidos`() {
        val r = run(1200, 0.02, 0.02)
        println("2%: entregados ${r.got.size}/1200, claves ${r.keys}, p50 ${r.lag[r.lag.size / 2] / 1e6} p99 ${r.lag[r.lag.size * 99 / 100] / 1e6} max ${r.lag.last() / 1e6} ms")
        assertEquals(1200, r.got.size)
        assertEquals(1, r.keys)
        assertTrue("p99 ${r.lag[r.lag.size * 99 / 100] / 1e6}", r.lag[r.lag.size * 99 / 100] < 16_000_000)
    }

    @Test fun `rafagas de perdida fuertes no congelan la imagen`() {
        val r = run(1200, 0.10, 0.10, rttMs = 5.0, burst = 12)
        println("10% en rafagas: entregados ${r.got.size}/1200, claves ${r.keys}, p50 ${r.lag[r.lag.size / 2] / 1e6} p99 ${r.lag[r.lag.size * 99 / 100] / 1e6} ms")
        assertTrue("entregados ${r.got.size}", r.got.size > 1150)
    }

    @Test fun `un paquete alterado se descarta y nunca llega al decodificador`() {
        val out = ArrayList<ByteArray>()
        val rx = FrameReceiver(key, Stream.VIDEO) { out += ByteArray(it.data.remaining()).also(it.data::get) }
        val tx = FrameSender(key, Stream.VIDEO, 1) { b -> val a = ByteArray(b.remaining()); b.duplicate().get(a); a[a.size - 1] = (a[a.size - 1] + 1).toByte(); rx.packet(ByteBuffer.wrap(a), 1) }
        tx.frame(0, true, 0, 0, ByteBuffer.wrap(ByteArray(5000)))
        assertTrue(out.isEmpty())
        assertTrue(rx.needKey)
    }

    @Test fun `otra clave no puede mandar toques`() {
        val other = ByteArray(16) { 9 }
        var seen = 0
        val sink = object : UplinkReader.Sink {
            override fun report(clientUs: Long, delivered: Int, queueDelay: Int, loss: Int, needKey: Boolean) { seen++ }
            override fun ask(number: Int, indices: IntArray) = Unit
            override fun message(body: ByteBuffer) { seen++ }
        }
        val rx = UplinkReader(key, 1)
        Uplink(other, 1) { assertFalse(rx.read(it.duplicate(), sink)) }.message(byteArrayOf(1), 1)
        assertEquals(0, seen)
        // Un paquete legitimo repetido por un atacante tampoco cuenta dos veces.
        Uplink(key, 1) { val copy = ByteArray(it.remaining()); it.duplicate().get(copy)
            assertTrue(rx.read(ByteBuffer.wrap(copy), sink)); assertFalse(rx.read(ByteBuffer.wrap(copy), sink)) }.message(byteArrayOf(1), 1)
        assertEquals(2, seen)
    }
}
