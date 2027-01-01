package app.wtm.host

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import app.wtm.core.Device
import app.wtm.core.KnownClient
import app.wtm.core.Log
import app.wtm.core.Store
import app.wtm.link.Frame
import app.wtm.link.FrameReader
import app.wtm.link.FrameWriter
import app.wtm.engine.Main
import app.wtm.link.Pairing
import app.wtm.link.Stream
import app.wtm.link.hex
import app.wtm.link.u16
import app.wtm.link.Wire
import app.wtm.link.body
import app.wtm.link.isDisconnect
import app.wtm.link.u8
import com.flyfishxu.kadb.Kadb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

enum class Power { OFF, STARTING, READY, LIVE }

data class PairRequest(val clientId: String, val name: String, val model: String, val code: String)

data class LiveInfo(val name: String, val since: Long, val fps: Int = 0, val mbps: Float = 0f, val audio: Boolean = false)

data class HostState(
    val power: Power = Power.OFF,
    val need: Need? = null,
    val pairing: PairRequest? = null,
    val live: LiveInfo? = null,
    val problem: String? = null,
)

/**
 * El lado del telefono: atiende a las tablets, crea la pantalla con DeX y reparte video y toques.
 *
 * La pantalla pertenece al telefono, no a la conexion: si la red parpadea, las ventanas siguen
 * abiertas y la tablet vuelve a engancharse a la misma sesion.
 */
class HostEngine(private val context: Context, private val store: Store) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = _state.asStateFlow()

    private val adbLink by lazy { Adb(context) }
    private val identity by lazy { Identity.load() }
    private val gate = Mutex()
    private var adb: Kadb? = null
    private var server: SSLServerSocket? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var starting: Job? = null
    private var idle: Job? = null
    private var meter: Job? = null

    @Volatile private var active: ClientLink? = null
    private val strangers = AtomicInteger()
    private var deniedUntil = 0L

    // --- encendido ---------------------------------------------------------------------------

    fun start() {
        if (_state.value.power != Power.OFF || starting?.isActive == true) return
        _state.update { it.copy(power = Power.STARTING, need = null, problem = null) }
        starting = scope.launch {
            try {
                connectAdb()
                store.sourceReady = true
                listen()
                _state.update { it.copy(power = Power.READY, need = null) }
                Log.i("host", "listo en el puerto ${Wire.PORT}")
            } catch (e: NeedException) {
                _state.update { it.copy(power = Power.OFF, need = e.need) }
            } catch (e: Exception) {
                Log.w("host", "no arranco", e)
                _state.update { it.copy(power = Power.OFF, problem = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun stop() {
        starting?.cancel()
        idle?.cancel()
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        runCatching { server?.close() }
        server = null
        scope.launch {
            active?.end("apagado")
            motor?.quit()
            motor = null
            runCatching { adb?.close() }
            adb = null
            _state.value = HostState()
        }
    }

    suspend fun pair(code: String) {
        adbLink.pair(code)
        _state.update { it.copy(need = null) }
        start()
    }

    suspend fun awaitPairingWindow() = adbLink.awaitPairingWindow()

    private suspend fun connectAdb(): Kadb {
        adb?.takeIf { it.connectionCheck() }?.let { return it }
        runCatching { adb?.close() }
        return adbLink.connect { need -> _state.update { it.copy(need = need) } }.also { adb = it }
    }

    private val nsd get() = context.getSystemService(NsdManager::class.java)

    private fun listen() {
        val s = identity.serverContext().serverSocketFactory.createServerSocket() as SSLServerSocket
        s.reuseAddress = true
        s.bind(InetSocketAddress(Wire.PORT), 8)
        server = s
        thread(name = "wtm-puerta") {
            while (!s.isClosed) {
                val c = try { s.accept() as SSLSocket } catch (e: IOException) { break }
                // Una visita sin credencial ocupa un cupo; asi nadie en la red puede agotar el telefono.
                if (strangers.incrementAndGet() > 6) { strangers.decrementAndGet(); runCatching { c.close() }; continue }
                ClientLink(c).start()
            }
        }
        val info = NsdServiceInfo().apply {
            serviceName = Device.name(context).take(40)
            serviceType = Wire.SERVICE
            port = Wire.PORT
            setAttribute("id", store.deviceId)
            setAttribute("m", Device.model.take(40))
            setAttribute("v", Wire.VERSION.toString())
        }
        registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) = Log.w("host", "anuncio en la red: error $code")
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) = Unit
        }.also { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, it) }
    }

    // --- emparejamiento -----------------------------------------------------------------------

    fun answerPairing(accept: Boolean) {
        val link = pendingPair ?: return
        pendingPair = null
        val request = _state.value.pairing
        _state.update { it.copy(pairing = null) }
        if (request != null) scope.launch(Dispatchers.IO) { link.finishPairing(request, accept) }
        if (!accept) deniedUntil = System.currentTimeMillis() + 8_000
    }

    @Volatile private var pendingPair: ClientLink? = null

    fun disconnectClient() { scope.launch(Dispatchers.IO) { active?.end("desconectada"); closeScreen() } }

    fun forget(client: KnownClient) {
        store.forgetClient(client.id)
        scope.launch(Dispatchers.IO) { active?.takeIf { it.clientId == client.id }?.end("olvidada") }
    }

    // --- motor --------------------------------------------------------------------------------

    /** Arranca el motor como proceso de ADB y espera a que se presente con su clave. */
    private suspend fun engine(): Motor = gate.withLock {
        motor?.takeIf { it.alive }?.let { return@withLock it }
        val bridge = connectAdb()
        val door = ServerSocket(0, 1, InetAddress.getByName(Adb.LOCAL))
        val secret = Pairing.newToken()
        door.soTimeout = 8_000
        val apk = context.applicationInfo.sourceDir
        bridge.shell("WTM_SECRET=$secret CLASSPATH=$apk setsid app_process / --nice-name=wtm-motor app.wtm.engine.Main ${door.localPort} >/data/local/tmp/wtm-motor.log 2>&1 </dev/null &")
        val s = try { door.use { it.accept() } } catch (e: IOException) {
            Log.w("motor", "no arranco: " + runCatching { bridge.shell("tail -c 1500 /data/local/tmp/wtm-motor.log").output }.getOrNull())
            throw e
        }
        s.tcpNoDelay = true
        val reader = FrameReader(s.getInputStream())
        if (!Pairing.same(reader.next(256).text(), secret)) { s.close(); throw IOException("motor desconocido") }
        val port = JSONObject(reader.next().text()).getInt("port")
        Motor(s, FrameWriter(s.getOutputStream()), port).also { m -> motor = m; thread(name = "wtm-motor") { m.listen(reader) } }
    }

    @Volatile private var motor: Motor? = null

    private inner class Motor(private val socket: Socket, val out: FrameWriter, val port: Int) {
        val alive get() = !socket.isClosed
        fun listen(r: FrameReader) {
            try {
                while (true) { val f = r.next(); when (f.type) {
                    Main.STATS -> { val j = JSONObject(f.text()); if (j.getInt("fps") > 0) Log.i("medida", f.text()); _state.update { st -> st.copy(live = st.live?.copy(fps = j.getInt("fps"), mbps = j.getInt("kbps") / 1000f)) } }
                    Main.CLOSED -> { Log.i("motor", "pantalla cerrada ${f.text()}"); active?.phase("lost") }
                } }
            } catch (e: Exception) { Log.w("motor", "termino", e) }
            runCatching { socket.close() }
            if (motor === this) { motor = null; active?.phase("lost") }
        }
        fun order(type: Int, body: ByteArray = ByteArray(0)) { try { out.write(type, body) } catch (e: IOException) { runCatching { socket.close() } } }
        fun quit() { runCatching { socket.close() } }
    }

    private fun closeScreen() { motor?.order(Main.CLOSE) }

    /** La tablet se fue sin despedirse: se guarda la pantalla un rato por si vuelve. */
    private fun holdThenClose() {
        idle?.cancel()
        idle = scope.launch { delay(HOLD_MS); if (active == null) closeScreen() }
    }

    private fun startMeter() {
        meter?.cancel()
        meter = scope.launch { while (isActive) { active?.deliver { write(Wire.STATUS, battery()) }; delay(10_000) } }
    }

    private fun battery(): String {
        val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return JSONObject()
            .put("battery", b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1)
            .put("charging", (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
            .put("temp", (b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0).toString()
    }

    // --- una tablet conectada -----------------------------------------------------------------

    private inner class ClientLink(private val socket: SSLSocket) : Thread("wtm-tablet") {
        lateinit var out: FrameWriter
        var clientId = ""
        private var name = ""
        private var model = ""
        private var hostNonce: ByteArray? = null
        @Volatile private var trusted = false
        private var stranger = true
        @Volatile private var over = false

        override fun run() {
            try {
                socket.tcpNoDelay = true
                // Poco espacio en cola: si la red se frena, el telefono codifica menos en vez de acumular retraso.
                socket.sendBufferSize = 192 * 1024
                socket.soTimeout = 10_000
                socket.startHandshake()
                out = FrameWriter(socket.outputStream)
                FrameReader(socket.inputStream).use { reader ->
                    while (!over) handle(reader.next(if (trusted) Wire.MAX_BODY else 8 * 1024))
                }
            } catch (e: Exception) {
                if (!over && !e.isDisconnect()) Log.w("tablet", "enlace", e)
            } finally {
                leave()
            }
        }

        private fun handle(f: Frame) {
            when (f.type) {
                Wire.PING -> {
                    val t = f.buffer().long
                    out.write(Wire.PONG, body(16) { putLong(t); putLong(System.nanoTime()) })
                    return
                }
                Wire.BYE -> throw java.io.EOFException()
            }
            if (!trusted) return greet(f)
            when (f.type) {
                Wire.START -> start(JSONObject(f.text()))
                Wire.PAUSE -> motor?.order(Main.PAUSE)
                Wire.COMMAND -> { val b = f.buffer(); when (b.u8()) {
                    Wire.CMD_RESIZE -> motor?.order(Main.RESIZE, body(8) { putInt(b.u16() and -2); putInt(b.u16() and -2) })
                    Wire.CMD_PHONE_SCREEN -> motor?.order(Main.SCREEN, byteArrayOf(b.get()))
                    Wire.CMD_END_SESSION -> closeScreen()
                } }
            }
        }

        private fun greet(f: Frame) {
            when (f.type) {
                Wire.HELLO -> {
                    val j = JSONObject(f.text())
                    if (j.optInt("v") != Wire.VERSION) return refuse("version")
                    clientId = j.getString("id").take(64)
                    name = j.optString("name", "Tablet").take(40)
                    model = j.optString("model").take(40)
                    val known = store.clients.value.firstOrNull { it.id == clientId }
                    val token = j.optString("token")
                    if (known != null && token.isNotEmpty() && Pairing.same(Pairing.tokenHash(token), known.tokenHash)) {
                        store.saveClient(known.copy(name = name, lastSeen = System.currentTimeMillis()))
                        return welcome()
                    }
                    if (pendingPair != null || System.currentTimeMillis() < deniedUntil) return refuse("busy")
                    hostNonce = Pairing.nonce().also { out.write(Wire.PAIR_COMMIT, Pairing.commit(it)) }
                }
                Wire.PAIR_NONCE -> {
                    val mine = hostNonce ?: return refuse("order")
                    if (f.size != Pairing.NONCE) return refuse("order")
                    out.write(Wire.PAIR_REVEAL, mine)
                    hostNonce = null
                    val code = Pairing.code(identity.fingerprint, clientId, f.bytes(), mine)
                    pendingPair = this
                    _state.update { it.copy(pairing = PairRequest(clientId, name, model, code)) }
                }
                else -> refuse("order")
            }
        }

        fun finishPairing(r: PairRequest, accept: Boolean) {
            if (over) return
            try {
                if (!accept) {
                    out.write(Wire.PAIR_RESULT, JSONObject().put("ok", false).toString())
                    return close()
                }
                val token = Pairing.newToken()
                val now = System.currentTimeMillis()
                store.saveClient(KnownClient(r.clientId, r.name, r.model, Pairing.tokenHash(token), now, now))
                out.write(Wire.PAIR_RESULT, JSONObject().put("ok", true).put("token", token).toString())
                welcome()
            } catch (e: IOException) { Log.w("tablet", "emparejar", e) }
        }

        private fun welcome() {
            trusted = true
            if (stranger) { stranger = false; strangers.decrementAndGet() }
            socket.soTimeout = 5_000
            val previous = active
            active = this
            if (previous !== null && previous !== this) previous.end("reemplazada")
            _state.update { it.copy(power = Power.LIVE, live = LiveInfo(name, System.currentTimeMillis())) }
            out.write(Wire.WELCOME, JSONObject().put("v", Wire.VERSION).put("id", store.deviceId)
                .put("name", Device.name(context)).put("model", Device.model).toString())
            out.write(Wire.STATUS, battery())
            startMeter()
        }

        private fun start(j: JSONObject) {
            idle?.cancel()
            scope.launch(Dispatchers.IO) {
                try {
                    phase("screen")
                    val m = engine()
                    val key = ByteArray(Stream.KEY_BYTES).also(SecureRandom()::nextBytes).hex()
                    val session = SecureRandom().nextInt(0xFFFF)
                    val w = j.getInt("w").coerceIn(480, 4096) and -2; val h = j.getInt("h").coerceIn(480, 4096) and -2
                    m.order(Main.OPEN, JSONObject().put("session", session).put("key", key).put("w", w).put("h", h)
                        .put("dpi", j.getInt("dpi").coerceIn(100, 640)).put("fps", 60)
                        .put("kbps", j.optInt("kbps", 20_000).coerceIn(5_000, 60_000)).put("max", j.optInt("max", 50_000).coerceIn(5_000, 100_000)).toString().toByteArray())
                    deliver { write(Wire.VIDEO_CONFIG, JSONObject().put("port", m.port).put("session", session).put("key", key).put("w", w).put("h", h).toString()) }
                } catch (e: NeedException) {
                    _state.update { it.copy(need = e.need) }
                    deliver { write(Wire.REFUSED, JSONObject().put("code", "adb").toString()) }
                } catch (e: Exception) {
                    Log.w("host", "no se pudo crear la pantalla", e)
                    deliver { write(Wire.REFUSED, JSONObject().put("code", "screen").toString()) }
                }
            }
        }

        fun phase(p: String) = deliver { write(Wire.PHASE, p) }

        /** Escribir nunca debe tumbar a quien produce el video: si la tablet se fue, se suelta y ya. */
        fun deliver(block: FrameWriter.() -> Unit) {
            if (over) return
            try { out.block() } catch (e: IOException) { close() }
        }

        private fun refuse(code: String) {
            out.write(Wire.REFUSED, JSONObject().put("code", code).toString())
            close()
        }

        fun end(reason: String) {
            if (over) return
            runCatching { out.write(Wire.BYE, reason) }
            close()
        }

        private fun close() { over = true; runCatching { socket.close() } }

        private fun leave() {
            close()
            if (stranger) { stranger = false; strangers.decrementAndGet() }
            if (pendingPair === this) { pendingPair = null; _state.update { it.copy(pairing = null) } }
            if (active === this) {
                active = null
                meter?.cancel()
                _state.update { it.copy(power = if (server == null) Power.OFF else Power.READY, live = null) }
                motor?.order(Main.PAUSE); holdThenClose()
            }
        }
    }

    private companion object { const val HOLD_MS = 5 * 60_000L }
}
