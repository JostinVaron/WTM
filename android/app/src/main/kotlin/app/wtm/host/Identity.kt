package app.wtm.host

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.wtm.core.Log
import app.wtm.link.hex
import app.wtm.link.sha256
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * Identidad del telefono: una llave que nace y vive en el hardware seguro y que nadie puede
 * extraer, ni siquiera esta app. Las tablets emparejadas recuerdan la huella de su certificado.
 */
class Identity private constructor(private val key: PrivateKey, private val certificate: X509Certificate) {
    val fingerprint: String = sha256(certificate.encoded).hex()

    fun serverContext(): SSLContext = SSLContext.getInstance("TLS").apply {
        init(arrayOf(object : X509ExtendedKeyManager() {
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = alias(keyType)
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(keyType)
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = alias(keyType)?.let { arrayOf(it) }
            override fun getCertificateChain(alias: String?) = arrayOf(certificate)
            override fun getPrivateKey(alias: String?) = key
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            private fun alias(keyType: String?) = if (keyType == null || keyType.startsWith("EC")) ALIAS else null
        }), null, null)
    }

    companion object {
        private const val ALIAS = "wtm-host-1"

        fun load(): Identity = runCatching { read() ?: create() }.getOrElse {
            Log.w("id", "llave ilegible, se crea otra", it)
            create()
        }

        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        private fun read(): Identity? {
            val ks = store()
            val key = ks.getKey(ALIAS, null) as? PrivateKey ?: return null
            return Identity(key, ks.getCertificate(ALIAS) as X509Certificate)
        }

        private fun create(): Identity {
            val now = System.currentTimeMillis()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(
                            KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512,
                        )
                        .setCertificateSubject(X500Principal("CN=WTM"))
                        .setCertificateSerialNumber(BigInteger.valueOf(now))
                        .setCertificateNotBefore(Date(now - DAY))
                        .setCertificateNotAfter(Date(now + 30L * 365 * DAY))
                        .build()
                )
                generateKeyPair()
            }
            return checkNotNull(read())
        }

        private const val DAY = 86_400_000L
    }
}
