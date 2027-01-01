package app.wtm.link

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Emparejamiento por comparacion de numeros, el mismo esquema que usa Bluetooth.
 *
 * El telefono se compromete con su numero aleatorio antes de ver el de la tablet, y el
 * codigo depende del certificado que cada lado ve. Un intermediario tendria que presentar
 * otro certificado, los codigos saldrian distintos y solo acertaria 1 de cada 1.000.000.
 */
object Pairing {
    const val NONCE = 32
    private val random = SecureRandom()

    fun nonce(): ByteArray = ByteArray(NONCE).also(random::nextBytes)

    fun commit(hostNonce: ByteArray): ByteArray = sha256("WTM-COMMIT-1".toByteArray(), hostNonce)

    fun code(fingerprint: String, clientId: String, clientNonce: ByteArray, hostNonce: ByteArray): String {
        val h = sha256(
            "WTM-CODE-1".toByteArray(), fingerprint.lowercase().toByteArray(), byteArrayOf(0),
            clientId.toByteArray(), byteArrayOf(0), clientNonce, hostNonce,
        )
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (h[i].toLong() and 0xFF)
        return java.lang.Long.remainderUnsigned(v, 1_000_000L).toString().padStart(6, '0')
    }

    fun newToken(): String = ByteArray(32).also(random::nextBytes).hex()

    /** El telefono guarda solo la huella de la credencial, nunca la credencial. */
    fun tokenHash(token: String): String = sha256("WTM-TOKEN-1".toByteArray(), token.toByteArray()).hex()

    fun same(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}

fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest()

fun ByteArray.hex(): String {
    val d = "0123456789abcdef"
    val s = StringBuilder(size * 2)
    for (b in this) { s.append(d[b.toInt() shr 4 and 0xF]).append(d[b.toInt() and 0xF]) }
    return s.toString()
}
