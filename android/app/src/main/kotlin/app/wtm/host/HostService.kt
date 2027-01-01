package app.wtm.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import app.wtm.MainActivity
import app.wtm.R
import app.wtm.WtmApp
import app.wtm.core.Log
import app.wtm.core.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Mantiene vivo el telefono como fuente mientras la pantalla esta bloqueada o se usa otra app. */
class HostService : Service() {
    private val scope = MainScope()
    private val engine get() = WtmApp.of(this).host
    private val manager get() = getSystemService(NotificationManager::class.java)
    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        channels(this)
        ServiceCompat.startForeground(
            this, NOTE, note(engine.state.value), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        scope.launch {
            // fps y Mbps cambian cada segundo; la notificacion solo cuando cambia algo que se lee.
            engine.state.map { it.copy(live = it.live?.copy(fps = 0, mbps = 0f)) }.distinctUntilChanged().collect { s ->
                manager.notify(NOTE, note(s))
                pairing(s.pairing)
                hold(s.power == Power.LIVE)
                if (s.power == Power.OFF && (s.need != null || s.problem != null)) stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { engine.stop(); stopSelf(); return START_NOT_STICKY }
            ACTION_DROP -> engine.disconnectClient()
            else -> engine.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        hold(false)
        manager.cancel(NOTE_PAIR)
        super.onDestroy()
    }

    private fun hold(on: Boolean) {
        if (on && cpu == null) {
            cpu = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wtm:sesion").apply { acquire(12 * 3600_000L) }
            @Suppress("DEPRECATION")
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wtm:sesion").apply { acquire() }
        } else if (!on) {
            cpu?.let { if (it.isHeld) it.release() }
            wifi?.let { if (it.isHeld) it.release() }
            cpu = null
            wifi = null
        }
    }

    private fun note(s: HostState): Notification {
        val live = s.live
        val b = NotificationCompat.Builder(this, CHANNEL_STATE)
            .setSmallIcon(R.drawable.ic_mark)
            .setContentTitle(
                when {
                    live != null -> getString(R.string.note_live, live.name)
                    s.power == Power.READY -> getString(R.string.note_ready)
                    else -> getString(R.string.note_starting)
                }
            )
            .setContentText(if (live == null && s.power == Power.READY) getString(R.string.note_ready_detail) else null)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), IMMUTABLE))
            .setOngoing(true).setSilent(true).setShowWhen(live != null).setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (live != null) {
            b.setWhen(live.since).setUsesChronometer(true)
            b.addAction(0, getString(R.string.action_disconnect), service(ACTION_DROP))
        }
        b.addAction(0, getString(R.string.action_turn_off), service(ACTION_STOP))
        return b.build()
    }

    /** Con la app cerrada, el permiso para una tablet nueva se pide en una notificacion. */
    private fun pairing(p: PairRequest?) {
        if (p == null || MainActivity.visible) return manager.cancel(NOTE_PAIR)
        manager.notify(
            NOTE_PAIR,
            NotificationCompat.Builder(this, CHANNEL_PAIR).setSmallIcon(R.drawable.ic_mark)
                .setContentTitle(getString(R.string.note_pair, p.name))
                .setContentText(getString(R.string.note_pair_detail, p.code.chunked(3).joinToString(" ")))
                .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_CALL).setAutoCancel(true)
                .setTimeoutAfter(90_000)
                .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), IMMUTABLE))
                .addAction(0, getString(R.string.pair_yes), answer(true)).addAction(0, getString(R.string.pair_no), answer(false)).build(),
        )
    }

    private fun service(action: String) =
        PendingIntent.getService(this, action.hashCode(), Intent(this, HostService::class.java).setAction(action), IMMUTABLE)

    private fun answer(yes: Boolean) = PendingIntent.getBroadcast(
        this, if (yes) 2 else 3, Intent(this, HostReceiver::class.java).setAction(if (yes) HostReceiver.YES else HostReceiver.NO), IMMUTABLE,
    )

    companion object {
        const val ACTION_STOP = "app.wtm.STOP"
        const val ACTION_DROP = "app.wtm.DROP"
        const val CHANNEL_STATE = "estado"
        const val CHANNEL_PAIR = "emparejar"
        const val NOTE = 1
        const val NOTE_PAIR = 2
        const val NOTE_SETUP = 3
        private const val IMMUTABLE = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        fun start(c: Context) = runCatching { c.startForegroundService(Intent(c, HostService::class.java)) }
            .onFailure { Log.w("host", "no se pudo iniciar el servicio", it) }

        fun stop(c: Context) { c.startService(Intent(c, HostService::class.java).setAction(ACTION_STOP)) }

        fun channels(c: Context) {
            val m = c.getSystemService(NotificationManager::class.java)
            m.createNotificationChannel(NotificationChannel(CHANNEL_STATE, c.getString(R.string.channel_state), NotificationManager.IMPORTANCE_LOW))
            m.createNotificationChannel(NotificationChannel(CHANNEL_PAIR, c.getString(R.string.channel_pair), NotificationManager.IMPORTANCE_HIGH))
        }

        /** El codigo de Ajustes desaparece si se cambia de app: se escribe en la notificacion, sin salir de ahi. */
        fun askSetupCode(c: Context) {
            channels(c)
            val input = RemoteInput.Builder(HostReceiver.EXTRA_CODE).setLabel(c.getString(R.string.setup_code_hint)).build()
            val reply = PendingIntent.getBroadcast(
                c, 4, Intent(c, HostReceiver::class.java).setAction(HostReceiver.CODE), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            c.getSystemService(NotificationManager::class.java).notify(
                NOTE_SETUP,
                NotificationCompat.Builder(c, CHANNEL_PAIR).setSmallIcon(R.drawable.ic_mark).setContentTitle(c.getString(R.string.note_code))
                    .setContentText(c.getString(R.string.note_code_detail)).setPriority(NotificationCompat.PRIORITY_HIGH)
                    .addAction(NotificationCompat.Action.Builder(0, c.getString(R.string.note_code_action), reply).addRemoteInput(input).build()).build(),
            )
        }
    }
}

/** Respuestas desde las notificaciones y arranque con el telefono. */
class HostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = WtmApp.of(context)
        when (intent.action) {
            YES -> app.host.answerPairing(true)
            NO -> app.host.answerPairing(false)
            CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(EXTRA_CODE)?.filter { it.isDigit() }?.toString().orEmpty()
                val pending = goAsync()
                CoroutineScope(Dispatchers.Default).launch {
                    val ok = runCatching { app.host.pair(code) }.onFailure { Log.w("adb", "codigo", it) }.isSuccess
                    val m = context.getSystemService(NotificationManager::class.java)
                    if (ok) { m.cancel(HostService.NOTE_SETUP); HostService.start(context) } else HostService.askSetupCode(context)
                    pending.finish()
                }
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val s = app.store.settings.value
                if (s.role == Role.SOURCE && s.alwaysReady && app.store.sourceReady) HostService.start(context)
            }
        }
    }

    companion object {
        const val YES = "app.wtm.PAIR_YES"
        const val NO = "app.wtm.PAIR_NO"
        const val CODE = "app.wtm.SETUP_CODE"
        const val EXTRA_CODE = "code"
    }
}

/** Boton en los ajustes rapidos: encender y apagar sin abrir la app. */
class HostTile : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        scope = MainScope().also { s ->
            s.launch {
                WtmApp.of(this@HostTile).host.state.collect { st ->
                    val t = qsTile ?: return@collect
                    t.state = if (st.power == Power.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                    if (Build.VERSION.SDK_INT >= 29) t.subtitle = st.live?.name ?: getString(if (st.power == Power.OFF) R.string.tile_off else R.string.tile_ready)
                    t.updateTile()
                }
            }
        }
    }

    override fun onStopListening() { scope?.cancel(); scope = null }

    override fun onClick() {
        if (WtmApp.of(this).host.state.value.power == Power.OFF) HostService.start(this) else HostService.stop(this)
    }
}
