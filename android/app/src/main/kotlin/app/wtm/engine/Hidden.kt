package app.wtm.engine

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.InputEvent
import java.lang.reflect.Method

/**
 * Acceso a las funciones internas de Android que necesita el motor. Corre como "shell", el mismo
 * usuario de ADB. La forma de preparar el contexto viene de scrcpy (Apache-2.0, ver NOTICE).
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object Hidden {
    const val PACKAGE = "com.android.shell"
    private lateinit var thread: Any
    lateinit var context: Context; private set

    fun prepare() {
        @Suppress("DEPRECATION") Looper.prepareMainLooper()
        val cls = Class.forName("android.app.ActivityThread")
        thread = cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        cls.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        cls.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        runCatching {   // Samsung lo exige para leer datos de pantallas
            val c = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal")).apply { isAccessible = true }.newInstance(thread)
            cls.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(thread, c)
        }
        context = Shell(cls.getDeclaredMethod("getSystemContext").invoke(thread) as Context)
    }

    private class Shell(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = PACKAGE
        override fun getOpPackageName() = PACKAGE
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource = AttributionSource.Builder(2000).setPackageName(PACKAGE).build()
        override fun getDeviceId() = 0
    }

    fun displayManager(): DisplayManager =
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context)

    private fun service(name: String, type: String): Any {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name)
        return Class.forName("$type\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)!!
    }

    private val input by lazy { context.getSystemService(Context.INPUT_SERVICE) }
    private val inject: Method by lazy { input.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.java) }
    private val setDisplay: Method by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.java) }

    fun inject(e: InputEvent, display: Int) { setDisplay.invoke(e, display); inject.invoke(input, e, 0) }

    fun bindPort(port: String, displayId: String) =
        runCatching { input.javaClass.getMethod("addUniqueIdAssociationByPort", String::class.java, String::class.java).invoke(input, port, displayId) }

    fun bindDevice(descriptor: String, displayId: String) = runCatching {
        input.javaClass.getMethod("addUniqueIdAssociationByDescriptor", String::class.java, String::class.java).invoke(input, descriptor, displayId)
    }

    fun setActionButton(e: android.view.MotionEvent, b: Int) =
        runCatching { android.view.MotionEvent::class.java.getMethod("setActionButton", Int::class.java).invoke(e, b) }

    /** El teclado en pantalla sale en la tablet, no en el telefono. */
    fun localKeyboard(display: Int) = runCatching {
        val w = service("window", "android.view.IWindowManager")
        w.javaClass.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java).invoke(w, display, 0)
    }

    private val power by lazy { service("power", "android.os.IPowerManager") }
    fun stayAwake(display: Int) = runCatching {
        power.javaClass.getMethod("userActivity", Int::class.java, Long::class.java, Int::class.java, Int::class.java)
            .invoke(power, display, SystemClock.uptimeMillis(), 0, 0)
    }

    fun phoneScreen(on: Boolean) = runCatching {
        val g = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)!!
        g.javaClass.getMethod("requestDisplayPower", Int::class.java, Boolean::class.java).invoke(g, 0, on)
    }
}
