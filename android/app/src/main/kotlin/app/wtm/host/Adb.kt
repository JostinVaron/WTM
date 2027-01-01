package app.wtm.host

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import app.wtm.core.Log
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import com.flyfishxu.kadb.exception.AdbPairAuthException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path.Companion.toOkioPath
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** Lo que falta para que el telefono pueda crear una pantalla aparte. */
enum class Need { DEVELOPER_OPTIONS, WIRELESS_DEBUGGING, PAIRING, APPROVAL }

class NeedException(val need: Need) : IOException("falta $need")

/**
 * Conexion del telefono consigo mismo por ADB. Es el unico permiso de Android que deja crear una
 * pantalla virtual con DeX, y reemplaza a Termux: todo ocurre dentro de la app.
 */
class Adb(private val context: Context) {
    init {
        val dir = File(context.noBackupFilesDir, "adb").apply { mkdirs() }
        KadbCert.configure(OkioFilePrivateKeyStore(File(dir, "key.pem").toOkioPath()))
    }

    private val resolver get() = context.contentResolver
    private val developer get() = Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    private val wireless get() = Settings.Global.getInt(resolver, WIFI_KEY, 0) == 1
    private val canToggle
        get() = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** @throws NeedException cuando solo el usuario puede destrabarlo. */
    suspend fun connect(onNeed: (Need?) -> Unit): Kadb = withContext(Dispatchers.IO) {
        if (portOpen(FIXED_PORT)) return@withContext authorize(FIXED_PORT, onNeed).also(::settle)
        if (!wireless) {
            if (!canToggle) throw NeedException(if (developer) Need.WIRELESS_DEBUGGING else Need.DEVELOPER_OPTIONS)
            Log.i("adb", "se enciende la depuracion inalambrica")
            Settings.Global.putInt(resolver, WIFI_KEY, 1)
        }
        val port = findPort("_adb-tls-connect._tcp", 7_000) ?: throw NeedException(Need.WIRELESS_DEBUGGING)
        val tls = try {
            Kadb.create(LOCAL, port, connectTimeout = 2_000).also { it.shell("true") }
        } catch (e: AdbPairAuthException) {
            throw NeedException(Need.PAIRING)
        }
        settle(tls)
        pinPort(tls) ?: tls
    }

    /** Empareja con el codigo de 6 digitos que muestra Ajustes. El puerto se encuentra solo. */
    suspend fun pair(code: String) = withContext(Dispatchers.IO) {
        val port = findPort("_adb-tls-pairing._tcp", 6_000) ?: throw IOException("ventana de codigo cerrada")
        Kadb.pair(LOCAL, port, code, "WTM")
    }

    /** Avisa cuando Ajustes esta mostrando un codigo de emparejamiento. */
    suspend fun awaitPairingWindow(): Boolean = findPort("_adb-tls-pairing._tcp", 120_000) != null

    private suspend fun authorize(port: Int, onNeed: (Need?) -> Unit): Kadb = coroutineScope {
        val adb = Kadb.create(LOCAL, port, connectTimeout = 2_000)
        // Android muestra su aviso la primera vez y la conexion queda esperando la respuesta.
        val hint = launch { delay(900); onNeed(Need.APPROVAL) }
        val ok = async(Dispatchers.IO) { runCatching { adb.shell("true") } }
        val done = withTimeoutOrNull(90_000) { ok.await() }
        hint.cancel()
        onNeed(null)
        if (done == null || done.isFailure) {
            adb.close()
            Log.w("adb", "sin autorizacion", done?.exceptionOrNull())
            throw NeedException(Need.APPROVAL)
        }
        adb
    }

    /**
     * Deja el puerto fijo: la depuracion inalambrica se apaga si el telefono suelta el Wi-Fi, y con
     * el hotspot eso cortaria la sesion.
     */
    private suspend fun pinPort(tls: Kadb): Kadb? = runCatching {
        tls.open("tcpip:$FIXED_PORT").use { it.source.readUtf8() }
        tls.close()
        repeat(25) {
            delay(120)
            if (portOpen(FIXED_PORT)) return@runCatching authorize(FIXED_PORT) {}
        }
        null
    }.onFailure { Log.w("adb", "no se pudo fijar el puerto", it) }.getOrNull()

    /** Con la conexion abierta, la app se concede lo que necesita para no molestar con mas avisos. */
    private fun settle(adb: Kadb) {
        val p = context.packageName
        runCatching {
            adb.shell(
                "pm grant $p ${Manifest.permission.WRITE_SECURE_SETTINGS}; " +
                    "pm grant $p android.permission.POST_NOTIFICATIONS; cmd deviceidle whitelist +$p"
            )
        }.onFailure { Log.w("adb", "permisos propios", it) }
    }

    private fun portOpen(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(LOCAL, port), 250) }
        true
    }.getOrDefault(false)

    private suspend fun findPort(type: String, timeoutMs: Long): Int? {
        val nsd = context.getSystemService(NsdManager::class.java)
        val found = Channel<Int>(Channel.CONFLATED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, code: Int) = Unit
            override fun onServiceLost(s: NsdServiceInfo) = Unit
            override fun onServiceFound(s: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, code: Int) = Unit
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        @Suppress("DEPRECATION") val address = i.host ?: return
                        val mine = NetworkInterface.getNetworkInterfaces().asSequence()
                            .flatMap { it.inetAddresses.asSequence() }.any { it.hostAddress == address.hostAddress }
                        if (mine) found.trySend(i.port)
                    }
                })
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        return try {
            withTimeoutOrNull(timeoutMs) { found.receive() }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    companion object {
        const val LOCAL = "127.0.0.1"
        private const val FIXED_PORT = 5555
        private const val WIFI_KEY = "adb_wifi_enabled"
    }
}
