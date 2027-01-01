package app.wtm.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wtm.R
import app.wtm.WtmApp
import app.wtm.core.Role
import app.wtm.display.ClientState
import app.wtm.display.Keys
import app.wtm.display.Phase
import app.wtm.display.SessionView
import app.wtm.display.Trouble
import app.wtm.host.HostService
import app.wtm.host.HostState
import app.wtm.host.Need
import app.wtm.host.Power

private data class Words(val title: String, val detail: String?, val code: Boolean = false)

private fun spaced(code: String) = code.chunked(3).joinToString(" ")

/** Portada comun: las losas arriba, el texto y las acciones debajo. */
@Composable
private fun Stage(gap: Float, lit: Float, words: Words, footer: @Composable () -> Unit, actions: @Composable () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize().background(Ink.ground)) {
    val wide = maxWidth > maxHeight
    val tall = maxHeight
    Hero(Modifier.fillMaxSize(), gap, lit, if (wide) 1333f * (maxWidth / maxHeight) / 1.667f else 540f, if (wide) .36f else .30f)
    Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(tall * if (wide) .635f else .52f))
        AnimatedContent(words, transitionSpec = { fadeIn(tween(260, 90)) togetherWith fadeOut(tween(120)) }, label = "texto") { w ->
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                BasicText(w.title, style = if (w.code) Type.code else Type.title, modifier = Modifier.widthIn(max = 620.dp))
                w.detail?.let { BasicText(it, Modifier.padding(top = 10.dp).widthIn(max = 460.dp), style = Type.body) }
            }
        }
        Spacer(Modifier.height(if (wide) 26.dp else 34.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { actions() }
        Spacer(Modifier.weight(1f))
        footer()
        Spacer(Modifier.height(10.dp))
    }
}

// --- telefono --------------------------------------------------------------------------------

@Composable
fun PhoneScreen(s: HostState, app: WtmApp) {
    val c = LocalContext.current
    val pair = s.pairing
    LaunchedEffect(s.need) { if (s.need == Need.PAIRING) HostService.askSetupCode(c) }
    val words = when {
        pair != null -> Words(spaced(pair.code), stringResource(R.string.note_pair, pair.name) + ". " + stringResource(R.string.note_pair_detail, spaced(pair.code)), true)
        s.need == Need.APPROVAL -> Words(stringResource(R.string.need_approval), stringResource(R.string.need_approval_detail))
        s.need == Need.DEVELOPER_OPTIONS -> Words(stringResource(R.string.need_dev), stringResource(R.string.need_dev_detail))
        s.need == Need.WIRELESS_DEBUGGING -> Words(stringResource(R.string.need_wifi), stringResource(R.string.need_wifi_detail))
        s.need == Need.PAIRING -> Words(stringResource(R.string.need_pair), stringResource(R.string.need_pair_detail))
        s.power == Power.LIVE -> Words(stringResource(R.string.note_live, s.live?.name.orEmpty()), null)
        s.power == Power.READY -> Words(stringResource(R.string.note_ready), stringResource(R.string.note_ready_detail))
        s.power == Power.STARTING -> Words(stringResource(R.string.phone_starting), null)
        else -> Words(stringResource(R.string.phone_off), s.problem ?: stringResource(R.string.phone_off_detail))
    }
    val (gap, lit) = when { s.power == Power.LIVE -> 0f to 1f; pair != null -> 30f to .55f; s.power == Power.READY -> 78f to 0f; else -> 130f to 0f }
    Stage(gap, lit, words, footer = {
        s.live?.takeIf { s.power == Power.LIVE }?.let { BasicText(stringResource(R.string.phone_live_detail, it.fps, it.mbps), style = Type.small.copy(color = Ink.soft)) }
        if (s.power == Power.OFF) Quiet(stringResource(R.string.use_tablet)) { app.store.update { it.copy(role = Role.DISPLAY) }; app.client.search() }
    }) {
        when {
            pair != null -> { Glass(stringResource(R.string.pair_no)) { app.host.answerPairing(false) }; Lit(stringResource(R.string.pair_yes)) { app.host.answerPairing(true) } }
            s.need != null && s.need != Need.APPROVAL -> {
                Glass(stringResource(R.string.retry)) { HostService.start(c) }
                Lit(stringResource(R.string.open_settings)) { runCatching { c.startActivity(Intent(if (s.need == Need.DEVELOPER_OPTIONS) Settings.ACTION_DEVICE_INFO_SETTINGS else Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) } }
            }
            s.power == Power.LIVE -> Glass(stringResource(R.string.action_disconnect)) { app.host.disconnectClient() }
            s.power == Power.READY -> Glass(stringResource(R.string.action_turn_off)) { HostService.stop(c) }
            s.power == Power.OFF -> Lit(stringResource(if (s.need != null) R.string.retry else R.string.turn_on)) { HostService.start(c) }
        }
    }
}

// --- tablet ----------------------------------------------------------------------------------

@Composable
fun TabletScreen(s: ClientState, app: WtmApp) {
    val session = s.phase == Phase.PREPARING || s.phase == Phase.LIVE || s.phase == Phase.RECONNECTING
    val known by app.store.hosts.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Ink.ground)) {
        if (session) AndroidView({ SessionView(it, app.client, app.store.settings.value.scale.factor) }, Modifier.fillMaxSize())
        AnimatedVisibility(s.phase != Phase.LIVE && s.phase != Phase.RECONNECTING, enter = fadeIn(), exit = fadeOut(tween(420))) {
            val host = s.hosts.firstOrNull()
            val trouble = s.trouble?.let { stringResource(text(it)) }
            val words = when (s.phase) {
                Phase.SEARCHING -> Words(stringResource(R.string.search), trouble ?: stringResource(R.string.search_detail))
                Phase.FOUND -> Words(host?.name.orEmpty(), trouble ?: stringResource(R.string.found_detail))
                Phase.CONNECTING -> Words(stringResource(R.string.connecting), s.name)
                Phase.CODE -> Words(spaced(s.code.orEmpty()), stringResource(R.string.code_detail, s.name.orEmpty()), true)
                else -> Words(stringResource(R.string.preparing), s.name)
            }
            val (gap, lit) = when (s.phase) { Phase.SEARCHING -> 150f to 0f; Phase.FOUND -> 78f to 0f; Phase.CONNECTING -> 40f to .35f; Phase.CODE -> 30f to .55f; else -> 0f to 1f }
            Stage(gap, lit, words, footer = {
                if (s.phase == Phase.SEARCHING) Quiet(stringResource(R.string.use_phone)) { app.client.stopSearch(); app.store.update { it.copy(role = Role.SOURCE) } }
            }) {
                when (s.phase) {
                    Phase.FOUND -> {
                        val changed = s.trouble == Trouble.CHANGED && known.any { it.id == host?.id }
                        if (changed) Glass(stringResource(R.string.forget)) { host?.let { app.store.forgetHost(it.id) } }
                        Lit(stringResource(R.string.connect)) { host?.let(app.client::connect) }
                        s.hosts.drop(1).forEach { h -> Glass(h.name) { app.client.connect(h) } }
                    }
                    Phase.CONNECTING, Phase.CODE, Phase.PREPARING -> Glass(stringResource(R.string.cancel)) { app.client.disconnect() }
                    else -> Unit
                }
            }
        }
        if (s.phase == Phase.LIVE || s.phase == Phase.RECONNECTING) Session(s, app)
    }
}

private fun text(t: Trouble) = when (t) {
    Trouble.DENIED -> R.string.t_denied; Trouble.BUSY -> R.string.t_busy; Trouble.VERSION -> R.string.t_version
    Trouble.PHONE_SETUP -> R.string.t_setup; Trouble.SCREEN -> R.string.t_screen; Trouble.LOST -> R.string.t_lost; Trouble.CHANGED -> R.string.t_changed
}

@Composable
private fun Session(s: ClientState, app: WtmApp) {
    var open by remember { mutableStateOf(false) }
    val settings by app.store.settings.collectAsStateWithLifecycle()
    var held by remember { mutableStateOf(setOf<Int>()) }
    fun key(u: Int, down: Boolean) = app.client.send(Keys.message(u, down))
    fun chord(vararg u: Int) { u.forEach { key(it, true) }; u.reversed().forEach { key(it, false) }; held = held - u.toSet() }
    fun hold(u: Int) { val on = u !in held; key(u, on); held = if (on) held + u else held - u }
    BackHandler { open = !open }
    Box(Modifier.fillMaxSize()) {
        // Tirador: una linea de luz en el borde. El area de toque es mayor que el dibujo.
        if (!open) Box(Modifier.align(Alignment.CenterStart).press(stringResource(R.string.tools)) { open = true }.size(24.dp, 120.dp), Alignment.CenterStart) {
            Box(Modifier.padding(start = 6.dp).size(4.dp, 56.dp).background(Color(0x99FFFFFF), CircleShape))
        }
        AnimatedVisibility(open, Modifier.align(Alignment.CenterStart), enter = slideInHorizontally { -it } + fadeIn(), exit = slideOutHorizontally { -it } + fadeOut()) {
            val shape = RoundedCornerShape(26.dp)
            Column(Modifier.padding(start = 12.dp).background(Color(0xE0121417), shape).border(1.dp, Ink.edge, shape).padding(9.dp), Arrangement.spacedBy(8.dp)) {
                Tool(stringResource(R.string.undo), Icons.UNDO) { chord(Keys.CTRL, Keys.Z) }
                Tool(stringResource(R.string.redo), Icons.REDO) { chord(Keys.CTRL, Keys.SHIFT, Keys.Z) }
                Tool("Shift", on = Keys.SHIFT in held) { hold(Keys.SHIFT) }
                Tool("Ctrl", on = Keys.CTRL in held) { hold(Keys.CTRL) }
                Tool("Alt", on = Keys.ALT in held) { hold(Keys.ALT) }
                Tool(stringResource(R.string.stats), Icons.STATS, settings.stats) { app.store.update { it.copy(stats = !it.stats) } }
                Tool(stringResource(R.string.leave), Icons.LEAVE) { held.forEach { key(it, false) }; app.client.disconnect() }
                Tool(stringResource(R.string.back), Icons.BACK) { open = false }
            }
        }
        if (settings.stats) Row(Modifier.align(Alignment.TopCenter).padding(top = 12.dp).background(Color(0xD9121417), CircleShape).border(1.dp, Ink.edge, CircleShape).padding(horizontal = 18.dp, vertical = 9.dp), Arrangement.spacedBy(18.dp)) {
            BasicText("${s.fps} fps", style = Type.small); BasicText("${s.latency} ms", style = Type.small)
            BasicText("%.1f Mbps".format(s.mbps), style = Type.small); BasicText("red %.1f ms".format(s.rtt), style = Type.small)
        }
        AnimatedVisibility(s.phase == Phase.RECONNECTING, Modifier.align(Alignment.Center), enter = fadeIn(tween(200, 350)), exit = fadeOut()) {
            Column(Modifier.background(Color(0xE6121417), RoundedCornerShape(28.dp)).border(1.dp, Ink.edge, RoundedCornerShape(28.dp)).padding(30.dp, 26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                BasicText(stringResource(R.string.reconnecting), style = Type.title.copy(fontSize = Type.action.fontSize * 1.3f))
                Spacer(Modifier.height(18.dp).width(1.dp))
                Glass(stringResource(R.string.leave)) { app.client.disconnect() }
            }
        }
    }
}
