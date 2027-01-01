package app.wtm.core

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class Role { DISPLAY, SOURCE }
enum class Quality { AUTO, SMOOTH, SHARP }
enum class Scale(val factor: Float) { MORE_SPACE(0.83f), NORMAL(1f), LARGER(1.2f) }
enum class Side { LEFT, RIGHT }
enum class Strip { SCROLL, ZOOM, BRUSH }

/** Lo que el usuario puede ajustar. Un solo objeto inmutable: la interfaz siempre ve un estado coherente. */
data class AppSettings(
    val role: Role,
    val autoConnect: Boolean = true,
    val quality: Quality = Quality.AUTO,
    val scale: Scale = Scale.NORMAL,
    val railSide: Side = Side.LEFT,
    val railOpen: Boolean = true,
    val strip: Strip = Strip.SCROLL,
    val trackpad: Boolean = false,
    val penOnly: Boolean = false,
    val stats: Boolean = false,
    val phoneScreenOff: Boolean = false,
    val audioHere: Boolean = false,
    val clipboard: Boolean = true,
    val alwaysReady: Boolean = true,
)


/** Un telefono con el que esta tablet ya se emparejo. */
data class KnownHost(
    val id: String, val name: String, val model: String,
    val fingerprint: String, val token: String, val address: String?, val lastSeen: Long,
)

/** Una tablet autorizada a usar este telefono. Guarda la huella de su credencial, no la credencial. */
data class KnownClient(
    val id: String, val name: String, val model: String, val tokenHash: String, val pairedAt: Long, val lastSeen: Long,
)

class Store(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("wtm2", Context.MODE_PRIVATE)

    val deviceId: String = prefs.getString("id", null) ?: UUID.randomUUID().toString().also { id -> prefs.edit { putString("id", id) } }

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _hosts = MutableStateFlow(readHosts())
    val hosts: StateFlow<List<KnownHost>> = _hosts.asStateFlow()

    private val _clients = MutableStateFlow(readClients())
    val clients: StateFlow<List<KnownClient>> = _clients.asStateFlow()

    /** El telefono termino la preparacion al menos una vez. */
    var sourceReady: Boolean
        get() = prefs.getBoolean("sourceReady", false)
        set(v) = prefs.edit { putBoolean("sourceReady", v) }

    init {
        // La app anterior guardaba la clave del servidor de Termux en texto plano. Ya no se usa: se borra.
        context.getSharedPreferences("wtm", Context.MODE_PRIVATE).let { old ->
            if (old.contains("viewer_token")) old.edit { clear() }
        }
    }

    fun update(change: (AppSettings) -> AppSettings) {
        val next = synchronized(this) { change(_settings.value).also { _settings.value = it } }
        prefs.edit {
            putString("role", next.role.name); putBoolean("autoConnect", next.autoConnect)
            putString("quality", next.quality.name); putString("scale", next.scale.name)
            putString("railSide", next.railSide.name); putBoolean("railOpen", next.railOpen)
            putString("strip", next.strip.name); putBoolean("trackpad", next.trackpad)
            putBoolean("penOnly", next.penOnly); putBoolean("stats", next.stats)
            putBoolean("phoneScreenOff", next.phoneScreenOff); putBoolean("audioHere", next.audioHere)
            putBoolean("clipboard", next.clipboard); putBoolean("alwaysReady", next.alwaysReady)
        }
    }

    private fun readSettings(): AppSettings {
        val tablet = context.resources.configuration.smallestScreenWidthDp >= 600
        val d = AppSettings(role = if (tablet) Role.DISPLAY else Role.SOURCE)
        return AppSettings(
            role = enum("role", d.role), autoConnect = prefs.getBoolean("autoConnect", d.autoConnect),
            quality = enum("quality", d.quality), scale = enum("scale", d.scale),
            railSide = enum("railSide", d.railSide), railOpen = prefs.getBoolean("railOpen", d.railOpen),
            strip = enum("strip", d.strip), trackpad = prefs.getBoolean("trackpad", d.trackpad),
            penOnly = prefs.getBoolean("penOnly", d.penOnly), stats = prefs.getBoolean("stats", d.stats),
            phoneScreenOff = prefs.getBoolean("phoneScreenOff", d.phoneScreenOff),
            audioHere = prefs.getBoolean("audioHere", d.audioHere),
            clipboard = prefs.getBoolean("clipboard", d.clipboard), alwaysReady = prefs.getBoolean("alwaysReady", d.alwaysReady),
        )
    }

    private inline fun <reified T : Enum<T>> enum(key: String, default: T): T =
        prefs.getString(key, null)?.let { v -> enumValues<T>().firstOrNull { it.name == v } } ?: default

    // --- telefonos conocidos (lado tablet) ---

    fun saveHost(h: KnownHost) = saveHosts(listOf(h) + _hosts.value.filter { it.id != h.id })
    fun forgetHost(id: String) = saveHosts(_hosts.value.filter { it.id != id })

    private fun saveHosts(list: List<KnownHost>) {
        _hosts.value = list
        prefs.edit {
            putString("hosts", JSONArray(list.map {
                JSONObject().put("id", it.id).put("name", it.name).put("model", it.model).put("fp", it.fingerprint)
                    .put("token", it.token).put("addr", it.address).put("seen", it.lastSeen)
            }).toString())
        }
    }

    private fun readHosts() = array("hosts") {
        KnownHost(it.getString("id"), it.getString("name"), it.optString("model"), it.getString("fp"),
            it.getString("token"), it.optString("addr").ifEmpty { null }, it.optLong("seen"))
    }

    // --- tablets autorizadas (lado telefono) ---

    fun saveClient(c: KnownClient) = saveClients(listOf(c) + _clients.value.filter { it.id != c.id })
    fun forgetClient(id: String) = saveClients(_clients.value.filter { it.id != id })

    private fun saveClients(list: List<KnownClient>) {
        _clients.value = list
        prefs.edit {
            putString("clients", JSONArray(list.map {
                JSONObject().put("id", it.id).put("name", it.name).put("model", it.model).put("th", it.tokenHash)
                    .put("paired", it.pairedAt).put("seen", it.lastSeen)
            }).toString())
        }
    }

    private fun readClients() = array("clients") {
        KnownClient(it.getString("id"), it.getString("name"), it.optString("model"), it.getString("th"),
            it.optLong("paired"), it.optLong("seen"))
    }

    private fun <T> array(key: String, parse: (JSONObject) -> T): List<T> = runCatching {
        val a = JSONArray(prefs.getString(key, "[]"))
        (0 until a.length()).mapNotNull { i -> runCatching { parse(a.getJSONObject(i)) }.getOrNull() }
    }.getOrDefault(emptyList())
}

object Device {
    val model: String get() = Build.MODEL

    /** El nombre que el usuario le puso al equipo; si no hay, el modelo. */
    fun name(context: Context): String =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL
}
