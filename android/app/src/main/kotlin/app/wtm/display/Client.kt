package app.wtm.display

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import app.wtm.core.Device
import app.wtm.core.KnownHost
import app.wtm.core.Log
import app.wtm.core.Store
import app.wtm.link.Downlink
import app.wtm.link.FrameReader
import app.wtm.link.FrameReceiver
import app.wtm.link.FrameWriter
import app.wtm.link.Pairing
import app.wtm.link.Picture
import app.wtm.link.Stream
import app.wtm.link.Uplink
import app.wtm.link.Wire
import app.wtm.link.body
import app.wtm.link.hex
import app.wtm.link.putU16
import app.wtm.link.putU8
import app.wtm.link.sha256
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

enum class Phase { SEARCHING, FOUND, CONNECTING, CODE, PREPARING, LIVE, RECONNECTING }
enum class Trouble { DENIED, BUSY, VERSION, PHONE_SETUP, SCREEN, LOST, CHANGED }

data class Found(val id: String, val name: String, val address: String, val port: Int)

data class ClientState(
    val phase: Phase = Phase.SEARCHING, val hosts: List<Found> = emptyList(), val code: String? = null, val name: String? = null,
    val trouble: Trouble? = null, val fps: Int = 0, val latency: Int = 0, val rtt: Float = 0f, val mbps: Float = 0f, val battery: Int = -1,
)

/** El lado de la tablet: encuentra el telefono, mantiene la sesion y muestra la imagen. */
class Client(private val context: Context, private val store: Store) {
    private val _state = MutableStateFlow(ClientState())
    val state: StateFlow<ClientState> = _state
    @Volatile private var surface: Surface? = null
    @Volatile private var run: Run? = null
    private var size = Triple(2000, 1200, 240)
    private var listener: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var autoDone = false
    private companion object { const val GATEWAY = "puerta:"; const val NONE = Long.MAX_VALUE }

    // --- busqueda ---
    fun search() {
        if (listener != null) return
        val w = context.getSystemService(WifiManager::class.java)
        multicast = w.createMulticastLock("wtm").apply { setReferenceCounted(false); acquire() }
        val nsd = context.getSystemService(NsdManager::class.java)
        listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, c: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, c: Int) = Unit
            override fun onServiceLost(s: NsdServiceInfo) { _state.update { st -> val h = st.hosts.filter { it.name != s.serviceName }; st.copy(hosts = h, phase = if (h.isEmpty() && st.phase == Phase.FOUND) Phase.SEARCHING else st.phase) } }
            override fun onServiceFound(s: NsdServiceInfo) {
                @Suppress("DEPRECATION") nsd.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, c: Int) = Log.w("buscar", "resolver $c")
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        @Suppress("DEPRECATION") val a = i.host?.hostAddress ?: return
                        found(Found(i.attributes["id"]?.toString(Charsets.UTF_8) ?: return, i.serviceName, a, i.port))
                    }
                })
            }
        }.also { nsd.discoverServices(Wire.SERVICE, NsdManager.PROTOCOL_DNS_SD, it) }
        // Con hotspot, la puerta de enlace ES el telefono; y los conocidos suelen seguir en su direccion.
        thread(name = "wtm-buscar") {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val gateway = cm.getLinkProperties(cm.activeNetwork)?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress
            for (h in store.hosts.value) for (a in listOfNotNull(h.address, gateway)) if (reachable(a)) { found(Found(h.id, h.name, a, Wire.PORT)); break }
            // Primera vez con hotspot: el anuncio en la red puede no llegar, asi que se toca la puerta del telefono.
            if (gateway != null && _state.value.hosts.none { it.address == gateway } && reachable(gateway)) found(Found(GATEWAY + gateway, "Android", gateway, Wire.PORT))
        }
    }

    private fun reachable(a: String) = runCatching { java.net.Socket().use { it.connect(InetSocketAddress(a, Wire.PORT), 600) }; true }.getOrDefault(false)

    private fun found(f: Found) {
        if (f.id == store.deviceId) return
        // El mismo telefono visto dos veces: gana el que trae su identidad.
        if (f.id.startsWith(GATEWAY) && _state.value.hosts.any { it.address == f.address }) return
        _state.update { st -> st.copy(hosts = st.hosts.filter { it.id != f.id && !(it.id.startsWith(GATEWAY) && it.address == f.address) } + f, phase = if (st.phase == Phase.SEARCHING) Phase.FOUND else st.phase) }
        if (!autoDone && run == null && store.settings.value.autoConnect && store.hosts.value.any { it.id == f.id }) connect(f)
    }

    fun stopSearch() {
        listener?.let { l -> runCatching { context.getSystemService(NsdManager::class.java).stopServiceDiscovery(l) } }
        listener = null
        runCatching { multicast?.release() }
    }

    // --- sesion ---
    fun screen(w: Int, h: Int, dpi: Int) { if (size == Triple(w, h, dpi)) return; size = Triple(w, h, dpi); run?.resize(w, h) }
    fun surface(s: Surface?) { surface = s; run?.surfaceChanged(s) }
    fun send(message: ByteArray) { run?.send(message) }

    @Synchronized fun connect(f: Found) {
        if (run != null) return
        autoDone = true
        _state.update { it.copy(phase = Phase.CONNECTING, name = f.name, trouble = null, code = null) }
        run = Run(f).also { it.start() }
    }

    @Synchronized fun disconnect(end: Boolean = true) {
        autoDone = true
        run?.stop(end)
        run = null
        _state.update { it.copy(phase = if (it.hosts.isEmpty()) Phase.SEARCHING else Phase.FOUND, code = null) }
    }

    private fun fail(r: Run, t: Trouble) { synchronized(this) { if (run !== r) return; r.stop(false); run = null }
        _state.update { it.copy(phase = if (it.hosts.isEmpty()) Phase.SEARCHING else Phase.FOUND, trouble = t, code = null) } }

    private class Stop(val why: Trouble) : Exception()

    private inner class Run(private var at: Found) : Thread("wtm-enlace") {
        @Volatile private var over = false
        @Volatile private var socket: SSLSocket? = null
        @Volatile private var out: FrameWriter? = null
        @Volatile private var live: LiveVideo? = null
        private var everLive = false

        override fun run() {
            var since = System.nanoTime()
            while (!over) {
                try { session(); if (over) return } catch (e: Stop) { return fail(this, e.why) } catch (e: Exception) { if (over) return; Log.w("enlace", "corte", e) }
                live?.close(); live = null
                if (everLive) { everLive = false; since = System.nanoTime(); _state.update { it.copy(phase = Phase.RECONNECTING) } }
                if (System.nanoTime() - since > 30_000_000_000L) return fail(this, Trouble.LOST)
                _state.value.hosts.firstOrNull { it.id == at.id }?.let { at = it }
                sleep(250)
            }
        }

        private fun session() {
            val known = store.hosts.value.firstOrNull { it.id == at.id }
            var seen = ""
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(null, arrayOf(object : X509TrustManager {
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = throw CertificateException()
                override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
                /** El telefono conocido debe presentar el mismo certificado. Uno nuevo se valida con el codigo de 6 digitos. */
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {
                    seen = sha256(c[0].encoded).hex()
                    if (known != null && !Pairing.same(known.fingerprint, seen)) throw CertificateException("otro certificado")
                }
            }), null)
            val s = ssl.socketFactory.createSocket() as SSLSocket
            socket = s
            s.connect(InetSocketAddress(at.address, at.port), 1500)
            s.tcpNoDelay = true
            s.soTimeout = 4_000
            try { s.startHandshake() } catch (e: javax.net.ssl.SSLHandshakeException) { if (known != null && seen != known.fingerprint) throw Stop(Trouble.CHANGED); throw e }
            val w = FrameWriter(s.outputStream); out = w
            val r = FrameReader(s.inputStream)
            w.write(Wire.HELLO, JSONObject().put("v", Wire.VERSION).put("id", store.deviceId).put("name", Device.name(context)).put("model", Device.model).put("token", known?.token ?: "").toString())
            thread(name = "wtm-latido", isDaemon = true) { runCatching { while (!over && socket === s) { w.write(Wire.PING, body(8) { putLong(System.nanoTime()) }); sleep(700) } } }
            val mine = Pairing.nonce(); var commit = ByteArray(0)
            while (!over) {
                val f = r.next()
                when (f.type) {
                    Wire.PAIR_COMMIT -> { commit = f.bytes(); w.write(Wire.PAIR_NONCE, mine) }
                    Wire.PAIR_REVEAL -> { val n = f.bytes(); if (!Pairing.commit(n).contentEquals(commit)) throw Stop(Trouble.CHANGED)
                        _state.update { it.copy(phase = Phase.CODE, code = Pairing.code(seen, store.deviceId, mine, n)) } }
                    Wire.PAIR_RESULT -> { val j = JSONObject(f.text()); if (!j.getBoolean("ok")) throw Stop(Trouble.DENIED)
                        store.saveHost(KnownHost(at.id, at.name, "", seen, j.getString("token"), at.address, System.currentTimeMillis())) }
                    Wire.WELCOME -> { val j = JSONObject(f.text()); val id = j.getString("id")
                        store.hosts.value.firstOrNull { it.id == at.id }?.let { h ->
                            if (h.id != id) store.forgetHost(h.id)
                            store.saveHost(h.copy(id = id, name = j.optString("name", h.name), address = at.address, lastSeen = System.currentTimeMillis()))
                            at = at.copy(id = id, name = j.optString("name", h.name))
                        }
                        _state.update { it.copy(phase = if (it.phase == Phase.RECONNECTING) it.phase else Phase.PREPARING, code = null) }; begin() }
                    Wire.VIDEO_CONFIG -> { val j = JSONObject(f.text()); live?.close()
                        live = LiveVideo(at.address, j.getInt("port"), j.getInt("session"), j.getString("key").chunked(2).map { it.toInt(16).toByte() }.toByteArray(), j.getInt("w"), j.getInt("h")) }
                    Wire.PHASE -> if (f.text() == "lost") begin()
                    Wire.STATUS -> { val j = JSONObject(f.text()); _state.update { it.copy(battery = j.optInt("battery", -1)) } }
                    Wire.REFUSED -> throw Stop(when (JSONObject(f.text()).optString("code")) { "busy" -> Trouble.BUSY; "version" -> Trouble.VERSION; "adb" -> Trouble.PHONE_SETUP; else -> Trouble.SCREEN })
                    Wire.BYE -> throw Stop(Trouble.LOST)
                }
            }
        }

        private fun begin() { val (w, h, d) = size; out?.write(Wire.START, JSONObject().put("w", w).put("h", h).put("dpi", d).put("kbps", 45_000).put("max", 80_000).toString()) }
        fun resize(w: Int, h: Int) { thread { runCatching { begin() } } }
        fun send(m: ByteArray) { live?.send(m) }
        fun surfaceChanged(s: Surface?) { live?.surface(s) }
        fun stop(end: Boolean) { over = true; live?.close(); live = null
            thread { runCatching { if (end) out?.write(Wire.COMMAND, byteArrayOf(Wire.CMD_END_SESSION.toByte())); out?.write(Wire.BYE, "") }; runCatching { socket?.close() } } }

        /** Recibe, decodifica y mide. Un hilo lee la red; otro vigila huecos y reloj. */
        private inner class LiveVideo(address: String, port: Int, session: Int, key: ByteArray, private val w: Int, private val h: Int) {
            private val udp = DatagramChannel.open().apply { setOption(StandardSocketOptions.SO_RCVBUF, 4 * 1024 * 1024); connect(InetSocketAddress(address, port)) }
            private val lock = Any()
            private val rx = FrameReceiver(key, Stream.VIDEO, true, ::picture)
            private val notes = Downlink(key, session)
            private val out = java.util.concurrent.Executors.newSingleThreadExecutor()
            private val up = Uplink(key, session) { runCatching { udp.write(it) } }
            @Volatile private var closed = false
            private var rtt = 5_000_000L; private var offsetUs = 0L; private var bestRtt = Long.MAX_VALUE; private var bestAt = 0L
            private var frames = 0; private var bytes = 0L; private var lagSum = 0L; private var lagN = 0; private var floor = NONE; private val fed = LongArray(64); private val fedFor = LongArray(64); private var decSum = 0L
            private val looper = HandlerThread("wtm-decodificador", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
            private var codec: MediaCodec? = null
            private var fresh = true
            private val free = ArrayDeque<Int>(); private val waiting = ArrayDeque<Pair<ByteArray, Long>>()
            private val decode = Any()

            init {
                @Suppress("DEPRECATION")
                wifi = context.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wtm").apply { acquire() }
                surface(surface)
                thread(name = "wtm-red") { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); read() }
                thread(name = "wtm-vigia") { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY); watch() }
            }

            private fun read() {
                val b = ByteBuffer.allocateDirect(2048)
                while (!closed) {
                    b.clear()
                    try { udp.read(b) } catch (e: java.net.PortUnreachableException) { sleep(5); continue } catch (e: Exception) { return }
                    b.flip()
                    if (!b.hasRemaining()) continue
                    val now = System.nanoTime()
                    bytes += b.remaining()
                    synchronized(lock) {
                        if (b.get(0).toInt() == Stream.CONTROL) notes.read(b)?.let { n -> note(n, now) } else rx.packet(b, now)
                        rx.missing(now, rtt) { f, i -> up.ask(f, i); }
                    }
                }
            }

            private fun note(n: Downlink.Note, now: Long) {
                up.acked(n.acked)
                if (n.lastFrame >= 0) rx.tail(n.lastFrame, now)
                val r = now / 1000 - n.echoUs - (n.sentUs - n.receivedUs)
                if (r < 0) return
                rtt = (rtt * 7 + r * 1000) / 8
                if (r <= bestRtt || now - bestAt > 10_000_000_000L) { bestRtt = r; bestAt = now; floor = NONE; offsetUs = (n.receivedUs + n.sentUs) / 2 - (n.echoUs + now / 1000) / 2 }
            }

            private fun watch() {
                var last = System.nanoTime(); var lossMark = 0L; var heard = last; var seen = 0L
                while (!closed) {
                    sleep(2)
                    val now = System.nanoTime()
                    synchronized(lock) { rx.missing(now, rtt) { f, i -> up.ask(f, i) }; up.needKey = rx.needKey; up.delivered = rx.delivered }
                    up.tick(now)
                    if (bytes != seen) { seen = bytes; heard = now }
                    // Sin una sola senal en 1,2 s la red se corto: reenganchar es mas rapido que esperar.
                    if (now - heard > 1_200_000_000L && everLive) { Log.i("video", "silencio"); runCatching { socket?.close() }; return }
                    if (now - last > 500_000_000L) {
                        val dt = (now - last) / 1e9f; last = now
                        up.loss = ((rx.recovered - lossMark) * 100 / maxOf(1L, bytes / Stream.DATAGRAM)).toInt().coerceIn(0, 255); lossMark = rx.recovered
                        val lag = if (lagN > 0) (lagSum / lagN / 1000).toInt() else 0
                        val f = frames; val b = bytes
                        if (f > 0) Log.i("medida", "fps=${(f / dt).toInt()} total=${lag}ms decod=${decSum / maxOf(1, lagN) / 1_000_000}ms red=${rtt / 100_000 / 10f}ms cola=${up.queueDelay / 10f}ms mbps=${(b * 8 / dt / 1e6f).toInt()} recup=${rx.recovered} perd=${rx.lost}")
                        decSum = 0
                        frames = 0; bytes = 0; seen = 0; lagSum = 0; lagN = 0
                        _state.update { it.copy(fps = (f / dt).toInt(), mbps = b * 8 / dt / 1e6f, rtt = rtt / 1e6f, latency = if (lag > 0) lag else it.latency) }
                    }
                }
            }

            private fun picture(p: Picture) {
                val way = System.nanoTime() / 1000 + offsetUs - p.encodedUs
                floor = if (floor == NONE) way else minOf(floor + 20, way)
                up.queueDelay = ((up.queueDelay * 3L + (way - floor) / 100) / 4).toInt().coerceIn(0, 60_000)
                if (!everLive) { everLive = true; _state.update { it.copy(phase = Phase.LIVE, trouble = null) } }
                synchronized(decode) {
                    val c = codec ?: return
                    if (fresh && !p.key) return
                    fresh = false
                    val i = free.removeFirstOrNull()
                    if (i != null && waiting.isEmpty()) feed(c, i, p.data, p.captureUs)
                    else { i?.let(free::addFirst); waiting.addLast(ByteArray(p.data.remaining()).also(p.data::get) to p.captureUs); drain(c) }
                }
            }

            private fun drain(c: MediaCodec) { while (free.isNotEmpty() && waiting.isNotEmpty()) { val (d, t) = waiting.removeFirst(); feed(c, free.removeFirst(), ByteBuffer.wrap(d), t) } }
            private fun feed(c: MediaCodec, i: Int, d: ByteBuffer, t: Long) { try { val b = c.getInputBuffer(i)!!; b.clear(); val n = d.remaining(); b.put(d); val k = ((t / 1000) and 63).toInt(); fedFor[k] = t; fed[k] = System.nanoTime(); c.queueInputBuffer(i, 0, n, t, 0) } catch (e: Exception) { Log.w("video", "entrada", e) } }

            /** Pantalla nueva = decodificador nuevo: solo puede empezar en un cuadro completo. */
            fun surface(s: Surface?) { open(s); synchronized(lock) { rx.restart() } }

            private fun open(s: Surface?): Unit = synchronized(decode) {
                runCatching { codec?.stop() }; runCatching { codec?.release() }
                codec = null; free.clear(); waiting.clear()
                if (s == null || closed || !s.isValid) return@synchronized
                fun build(fast: Boolean): MediaCodec {
                val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                try {
                c.setCallback(object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(m: MediaCodec, i: Int) = synchronized(decode) { if (m === codec) { free.addLast(i); drain(m) } }
                    override fun onOutputBufferAvailable(m: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
                        // Hora "ahora": si llegan dos cuadros en el mismo refresco, Android muestra solo el mas nuevo.
                        try { m.releaseOutputBuffer(i, System.nanoTime()); frames++ } catch (e: IllegalStateException) { return }
                        lagSum += System.nanoTime() / 1000 + offsetUs - info.presentationTimeUs; lagN++
                        val k = ((info.presentationTimeUs / 1000) and 63).toInt(); if (fedFor[k] == info.presentationTimeUs) decSum += System.nanoTime() - fed[k]
                    }
                    override fun onOutputFormatChanged(m: MediaCodec, f: MediaFormat) = Unit
                    override fun onError(m: MediaCodec, e: MediaCodec.CodecException) { Log.w("video", "decodificador", e) }
                }, Handler(looper.looper))
                fun format(fast: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, w, h).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024); setInteger(MediaFormat.KEY_PRIORITY, 0)
                    val v = runCatching { Runtime.getRuntime().exec(arrayOf("getprop", "debug.wtm.dec")).inputStream.bufferedReader().readText().trim().split(",").map { it.toInt() } }.getOrNull()?.takeIf { it.size == 4 } ?: listOf(32767, 0, 1, 1)
                    if (fast) { Log.i("medida", "PRUEBA $v"); if (v[0] > 0) setInteger(MediaFormat.KEY_OPERATING_RATE, v[0]); if (v[1] > 0) setInteger(MediaFormat.KEY_FRAME_RATE, v[1])
                        if (v[2] > 0) { setInteger(MediaFormat.KEY_LOW_LATENCY, 1); setInteger("vendor.qti-ext-dec-low-latency.enable", 1) }
                        if (v[3] > 0) setInteger("vendor.qti-ext-dec-picture-order.enable", 1) }
                }
                c.configure(format(fast), s, null, 0)
                return c
                } catch (e: Exception) { runCatching { c.release() }; throw e }
                }
                // Si el decodificador rechaza el modo rapido queda inservible: se crea otro.
                val c = try { build(true) } catch (e: Exception) { Log.w("video", "modo rapido", e); build(false) }
                codec = c
                c.start()
                fresh = true
            }

            fun send(m: ByteArray) { runCatching { out.execute { up.message(m, System.nanoTime()) } } }
            fun close() { closed = true; runCatching { udp.close() }; out.shutdown(); surface(null); looper.quitSafely(); runCatching { wifi?.release() }; wifi = null }
        }
    }
}
