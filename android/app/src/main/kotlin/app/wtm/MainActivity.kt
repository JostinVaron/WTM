package app.wtm

import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wtm.core.Role
import app.wtm.display.Keys
import app.wtm.display.Phase
import app.wtm.host.HostService
import app.wtm.host.Power
import app.wtm.ui.PhoneScreen
import app.wtm.ui.TabletScreen

class MainActivity : ComponentActivity() {
    private val app get() = WtmApp.of(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContent {
            val settings by app.store.settings.collectAsStateWithLifecycle()
            if (settings.role == Role.DISPLAY) {
                val s by app.client.state.collectAsStateWithLifecycle()
                val session = s.phase == Phase.LIVE || s.phase == Phase.RECONNECTING || s.phase == Phase.PREPARING
                LaunchedEffect(session) { immersive(session) }
                TabletScreen(s, app)
            } else {
                LaunchedEffect(Unit) { immersive(false) }
                val s by app.host.state.collectAsStateWithLifecycle()
                PhoneScreen(s, app)
            }
        }
    }

    private fun immersive(on: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (app.store.settings.value.role == Role.DISPLAY) app.client.search()
        else if (app.store.sourceReady && app.host.state.value.power == Power.OFF) HostService.start(this)
    }

    override fun onStop() { visible = false; app.client.stopSearch(); super.onStop() }

    /** El teclado fisico de la tablet se vuelve el teclado del escritorio. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (app.store.settings.value.role == Role.DISPLAY && app.client.state.value.phase == Phase.LIVE) {
            val usage = Keys.usage(e.scanCode)
            if (usage != 0) { if (e.repeatCount == 0) app.client.send(Keys.message(usage, e.action == KeyEvent.ACTION_DOWN)); return true }
        }
        return super.dispatchKeyEvent(e)
    }

    companion object { @Volatile var visible = false }
}
