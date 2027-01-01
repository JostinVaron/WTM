package app.wtm.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Registro corto en memoria para poder compartirlo cuando algo falla. Nunca guarda claves. */
object Log {
    private const val MAX = 500
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    fun i(tag: String, msg: String) = add(tag, msg, null)
    fun w(tag: String, msg: String, e: Throwable? = null) = add(tag, msg, e)

    private fun add(tag: String, msg: String, e: Throwable?) {
        val text = if (e == null) msg else "$msg: ${e.javaClass.simpleName} ${e.message.orEmpty()}"
        if (e == null) android.util.Log.i("WTM/$tag", text) else android.util.Log.w("WTM/$tag", text)
        synchronized(lines) {
            lines.addLast("${clock.format(Date())} $tag  $text")
            while (lines.size > MAX) lines.removeFirst()
        }
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }
}
