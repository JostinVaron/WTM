package app.wtm

import android.app.Application
import android.content.Context
import app.wtm.core.Store
import app.wtm.display.Client
import app.wtm.host.HostEngine

class WtmApp : Application() {
    val store by lazy { Store(this) }
    val host by lazy { HostEngine(this, store) }
    val client by lazy { Client(this, store) }

    companion object { fun of(c: Context) = c.applicationContext as WtmApp }
}
