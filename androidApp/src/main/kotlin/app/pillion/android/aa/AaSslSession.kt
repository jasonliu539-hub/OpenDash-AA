package app.pillion.android.aa

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import app.pillion.R
import com.andrerinas.openheadunit.aap.protocol.proto.Common
import org.conscrypt.Conscrypt
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.Security
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin/Java Conscrypt mTLS engine for Android Auto Projection (AAP) over loopback TCP (`127.0.0.1:5277`).
 *
 * Encapsulates TLS handshake records inside cleartext AAP Channel 0 `MESSAGE_ENCAPSULATED_SSL (type = 3)` frames,
 * then drives post-handshake application record encryption/decryption (including TLS 1.3 KeyUpdate control records).
 */
internal class AaSslSession(context: Context) {

    private val sslContext: SSLContext = createSslContext(context.applicationContext)
    private lateinit var sslEngine: SSLEngine
    private lateinit var txNetBuffer: ByteBuffer
    private lateinit var rxAppBuffer: ByteBuffer
    private val encryptedOut = ByteArrayOutputStream(16384)
    private val controlQueue = ArrayDeque<ByteArray>()
    private val engineLock = Any()
    private val writeLock = Any()
    @Volatile private var poisoned = false

    fun performHandshake(input: InputStream, output: OutputStream, timeoutMs: Long = 15_000L): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(engineLock) {
            poisoned = false
            sslEngine = sslContext.createSSLEngine("android-auto", 5277).apply {
                useClientMode = true
            }
            val session = sslEngine.session
            txNetBuffer = ByteBuffer.allocateDirect(session.packetBufferSize.coerceAtLeast(32768))
            rxAppBuffer = ByteBuffer.allocateDirect((session.applicationBufferSize + 1024).coerceAtLeast(131080))
            controlQueue.clear()
            sslEngine.beginHandshake()
        }

        var pendingTlsData = ByteArray(0)
        while (true) {
            val hs = sslEngine.handshakeStatus
            if (hs == HandshakeStatus.FINISHED || hs == HandshakeStatus.NOT_HANDSHAKING) {
                Log.i(TAG, "AAP TLS handshake completed (${sslEngine.session.protocol} / ${sslEngine.session.cipherSuite})")
                return true
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                Log.e(TAG, "AAP TLS handshake timed out after ${timeoutMs}ms")
                return false
            }
            when (hs) {
                HandshakeStatus.NEED_TASK -> runDelegatedTasks()
                HandshakeStatus.NEED_WRAP -> {
                    val recordBytes = synchronized(engineLock) {
                        txNetBuffer.clear()
                        val res = sslEngine.wrap(EMPTY_BUF.duplicate(), txNetBuffer)
                        if (res.handshakeStatus == HandshakeStatus.NEED_TASK) runDelegatedTasksLocked()
                        if (res.status != Status.OK) {
                            Log.e(TAG, "TLS handshake wrap failed: ${res.status}")
                            return false
                        }
                        txNetBuffer.flip()
                        ByteArray(txNetBuffer.remaining()).also { txNetBuffer.get(it) }
                    }
                    val frame = buildCleartextAapFrame(channel = 0, flags = 0x03, type = 3, payload = recordBytes)
                    synchronized(writeLock) {
                        output.write(frame)
                        output.flush()
                    }
                }
                HandshakeStatus.NEED_UNWRAP -> {
                    if (pendingTlsData.isEmpty()) {
                        pendingTlsData = readHandshakeTlsPayload(input, deadline) ?: return false
                    }
                    val src = ByteBuffer.wrap(pendingTlsData)
                    val res = synchronized(engineLock) {
                        rxAppBuffer.clear()
                        sslEngine.unwrap(src, rxAppBuffer).also {
                            if (it.handshakeStatus == HandshakeStatus.NEED_TASK) runDelegatedTasksLocked()
                        }
                    }
                    when (res.status) {
                        Status.OK -> {
                            pendingTlsData = if (src.hasRemaining()) {
                                ByteArray(src.remaining()).also { src.get(it) }
                            } else {
                                ByteArray(0)
                            }
                        }
                        Status.BUFFER_UNDERFLOW -> {
                            val more = readHandshakeTlsPayload(input, deadline) ?: return false
                            pendingTlsData += more
                        }
                        else -> {
                            Log.e(TAG, "TLS handshake unwrap failed: ${res.status}")
                            return false
                        }
                    }
                }
                else -> {
                    // NEED_UNWRAP_AGAIN on Conscrypt
                    val src = ByteBuffer.wrap(pendingTlsData)
                    val res = synchronized(engineLock) {
                        rxAppBuffer.clear()
                        sslEngine.unwrap(src, rxAppBuffer).also {
                            if (it.handshakeStatus == HandshakeStatus.NEED_TASK) runDelegatedTasksLocked()
                        }
                    }
                    if (res.status == Status.OK) {
                        pendingTlsData = if (src.hasRemaining()) {
                            ByteArray(src.remaining()).also { src.get(it) }
                        } else {
                            ByteArray(0)
                        }
                    } else if (res.status == Status.BUFFER_UNDERFLOW) {
                        val more = readHandshakeTlsPayload(input, deadline) ?: return false
                        pendingTlsData += more
                    } else {
                        Log.e(TAG, "TLS handshake status $hs failed: ${res.status}")
                        return false
                    }
                }
            }
        }
    }

    /** Send a plaintext AAP frame (used for `VersionRequest` and `AuthComplete` before encrypted traffic starts). */
    fun sendRawCleartext(output: OutputStream, frame: ByteArray) {
        synchronized(writeLock) {
            output.write(frame)
            output.flush()
        }
    }

    /** Encrypt `[type: u16 BE][payload]` and write `[channel:1][flags:1][enc_len:u16 BE][ciphertext]` atomically. */
    fun sendEncrypted(
        output: OutputStream,
        channel: Int,
        flags: Int,
        type: Int,
        payload: ByteArray,
    ) {
        val plain = ByteArray(2 + payload.size)
        plain[0] = ((type ushr 8) and 0xFF).toByte()
        plain[1] = (type and 0xFF).toByte()
        payload.copyInto(plain, 2)

        synchronized(writeLock) {
            if (poisoned) {
                throw IOException("AAP TLS write channel poisoned by prior write failure")
            }
            val (controls, cipher) = synchronized(engineLock) {
                if (poisoned) {
                    throw IOException("AAP TLS write channel poisoned by prior write failure")
                }
                val pendingCtrl = drainControlsLocked()
                val enc = wrapApplicationLocked(ByteBuffer.wrap(plain))
                pendingCtrl to enc
            }
            try {
                for (ctrl in controls) {
                    writeControlRecordLocked(output, ctrl)
                }
                val frame = ByteArray(4 + cipher.size)
                frame[0] = channel.toByte()
                frame[1] = flags.toByte()
                frame[2] = ((cipher.size ushr 8) and 0xFF).toByte()
                frame[3] = (cipher.size and 0xFF).toByte()
                cipher.copyInto(frame, 4)
                output.write(frame)
                output.flush()
            } catch (t: Throwable) {
                // Once sslEngine.wrap() has incremented the TLS AEAD write sequence counter, any failed
                // socket write (e.g. NetworkOnMainThreadException or IOException) desynchronizes the MAC;
                // poison immediately so the session reconnects cleanly instead of triggering BAD_RECORD_MAC.
                poisoned = true
                throw t
            }
        }
    }

    /**
     * Decrypt an inbound encrypted AAP body (`enc_len` bytes) into plaintext bytes.
     * Automatically flushes any TLS 1.3 KeyUpdate control records generated during `unwrap`.
     */
    fun decrypt(encrypted: ByteArray, offset: Int, length: Int, output: OutputStream): ByteArray {
        val (plaintext, controls) = synchronized(engineLock) {
            rxAppBuffer.clear()
            val src = ByteBuffer.wrap(encrypted, offset, length)
            var rounds = 0
            var hs = sslEngine.handshakeStatus
            while (src.hasRemaining() || hs == HandshakeStatus.NEED_WRAP || hs == HandshakeStatus.NEED_TASK) {
                if (++rounds > MAX_PUMP_ROUNDS) throw SSLException("TLS unwrap exceeded max rounds")
                hs = runTasksLocked(hs)
                if (hs == HandshakeStatus.NEED_WRAP) {
                    txNetBuffer.clear()
                    val prev = hs
                    val res = sslEngine.wrap(EMPTY_BUF.duplicate(), txNetBuffer)
                    if (res.status != Status.OK) throw SSLException("TLS control wrap status=${res.status}")
                    hs = runTasksLocked(res.handshakeStatus)
                    if (txNetBuffer.position() == 0 && hs == prev) {
                        throw SSLException("TLS control wrap made no progress")
                    }
                    if (txNetBuffer.position() > 0) {
                        txNetBuffer.flip()
                        val ctrl = ByteArray(txNetBuffer.remaining()).also { txNetBuffer.get(it) }
                        controlQueue.addLast(ctrl)
                    }
                    continue
                }
                if (!src.hasRemaining()) break
                val prev = hs
                val res = sslEngine.unwrap(src, rxAppBuffer)
                if (res.status != Status.OK) throw SSLException("TLS application unwrap status=${res.status}")
                hs = runTasksLocked(res.handshakeStatus)
                if (res.bytesConsumed() == 0 && res.bytesProduced() == 0 && hs == prev) {
                    throw SSLException("TLS unwrap made no progress")
                }
            }
            rxAppBuffer.flip()
            val out = ByteArray(rxAppBuffer.remaining()).also { rxAppBuffer.get(it) }
            out to drainControlsLocked()
        }
        if (controls.isNotEmpty()) {
            synchronized(writeLock) {
                for (ctrl in controls) {
                    writeControlRecordLocked(output, ctrl)
                }
                output.flush()
            }
        }
        return plaintext
    }

    private fun wrapApplicationLocked(source: ByteBuffer): ByteArray {
        encryptedOut.reset()
        var rounds = 0
        var hs = sslEngine.handshakeStatus
        while (source.hasRemaining() || hs == HandshakeStatus.NEED_WRAP || hs == HandshakeStatus.NEED_TASK) {
            if (++rounds > MAX_PUMP_ROUNDS) throw SSLException("TLS wrap exceeded max rounds")
            hs = runTasksLocked(hs)
            if (!source.hasRemaining() && hs != HandshakeStatus.NEED_WRAP) break
            if (hs == HandshakeStatus.NEED_UNWRAP) {
                throw SSLException("TLS wrap unexpectedly requested peer handshake data")
            }
            txNetBuffer.clear()
            val prev = hs
            val res = sslEngine.wrap(source, txNetBuffer)
            if (res.status != Status.OK) throw SSLException("TLS application wrap status=${res.status}")
            hs = runTasksLocked(res.handshakeStatus)
            if (res.bytesConsumed() == 0 && res.bytesProduced() == 0 && hs == prev) {
                throw SSLException("TLS wrap made no progress")
            }
            txNetBuffer.flip()
            val produced = txNetBuffer.remaining()
            if (encryptedOut.size() + produced > 65535) {
                throw SSLException("Encrypted AAP frame exceeds 65535 bytes")
            }
            val tmp = ByteArray(produced)
            txNetBuffer.get(tmp)
            encryptedOut.write(tmp)
        }
        return encryptedOut.toByteArray()
    }

    private fun drainControlsLocked(): List<ByteArray> {
        if (controlQueue.isEmpty()) return emptyList()
        val list = controlQueue.toList()
        controlQueue.clear()
        return list
    }

    private fun writeControlRecordLocked(output: OutputStream, ctrl: ByteArray) {
        val frame = ByteArray(4 + ctrl.size)
        frame[0] = 0
        frame[1] = 0x0b
        frame[2] = ((ctrl.size ushr 8) and 0xFF).toByte()
        frame[3] = (ctrl.size and 0xFF).toByte()
        ctrl.copyInto(frame, 4)
        output.write(frame)
    }

    private fun runDelegatedTasks() {
        synchronized(engineLock) {
            runDelegatedTasksLocked()
        }
    }

    private fun runDelegatedTasksLocked() {
        runTasksLocked(sslEngine.handshakeStatus)
    }

    private fun runTasksLocked(initial: HandshakeStatus): HandshakeStatus {
        var hs = initial
        var count = 0
        while (hs == HandshakeStatus.NEED_TASK) {
            if (++count > MAX_PUMP_ROUNDS) throw SSLException("TLS delegated task loop did not converge")
            val task = sslEngine.delegatedTask ?: break
            task.run()
            hs = sslEngine.handshakeStatus
        }
        return hs
    }

    private fun readHandshakeTlsPayload(input: InputStream, deadlineMs: Long): ByteArray? {
        val hdr = ByteArray(4)
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            readFully(input, hdr, 0, 4)
            val chan = hdr[0].toInt() and 0xFF
            val flags = hdr[1].toInt() and 0xFF
            val len = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
            val extraLenBytes = if ((flags and 0x01) != 0 && (flags and 0x02) == 0) 4 else 0
            if (extraLenBytes > 0) {
                readFully(input, ByteArray(4), 0, 4)
            }
            if (len < 2 || len > 131072) {
                Log.e(TAG, "Invalid cleartext handshake frame len=$len")
                return null
            }
            val body = ByteArray(len)
            readFully(input, body, 0, len)
            val msgType = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
            if (chan == 0 && msgType == 2 && len >= 8) {
                // Late duplicate VersionResponse: check status != STATUS_NO_COMPATIBLE_VERSION (-1)
                val rawStatus = ((body[6].toInt() and 0xFF) shl 8) or (body[7].toInt() and 0xFF)
                val signedStatus = if (rawStatus >= 0x8000) rawStatus - 0x10000 else rawStatus
                if (signedStatus == Common.MessageStatus.STATUS_NO_COMPATIBLE_VERSION_VALUE) {
                    Log.e(TAG, "Late VersionResponse rejected protocol version")
                    return null
                }
                continue
            }
            if (chan != 0 || msgType != 3) {
                Log.e(TAG, "Expected channel 0 SSL_HANDSHAKE (type 3), got chan=$chan type=$msgType")
                return null
            }
            return body.copyOfRange(2, body.size)
        }
        return null
    }

    companion object {
        private const val TAG = "PillionAA-SSL"
        private const val MAX_PUMP_ROUNDS = 256
        private val EMPTY_BUF: ByteBuffer = ByteBuffer.allocate(0)
        @Volatile private var conscryptInstalled = false

        fun buildCleartextAapFrame(channel: Int, flags: Int, type: Int, payload: ByteArray): ByteArray {
            val bodyLen = 2 + payload.size
            val out = ByteArray(4 + bodyLen)
            out[0] = channel.toByte()
            out[1] = flags.toByte()
            out[2] = ((bodyLen ushr 8) and 0xFF).toByte()
            out[3] = (bodyLen and 0xFF).toByte()
            out[4] = ((type ushr 8) and 0xFF).toByte()
            out[5] = (type and 0xFF).toByte()
            payload.copyInto(out, 6)
            return out
        }

        fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
            var readTotal = 0
            while (readTotal < length) {
                val n = input.read(dest, offset + readTotal, length - readTotal)
                if (n < 0) throw EOFException("AAP stream closed after $readTotal/$length bytes")
                readTotal += n
            }
        }

        private fun ensureConscryptProvider(): String? {
            if (!conscryptInstalled) {
                runCatching {
                    if (Conscrypt.isAvailable()) {
                        val provider = Conscrypt.newProvider()
                        if (Security.getProvider(provider.name) == null) {
                            Security.insertProviderAt(provider, 1)
                        }
                    }
                    conscryptInstalled = true
                }.onFailure {
                    Log.w(TAG, "Conscrypt provider unavailable, falling back to system TLS", it)
                }
            }
            return runCatching {
                if (Conscrypt.isAvailable()) Conscrypt.newProvider().name else null
            }.getOrNull()
        }

        private fun createSslContext(context: Context): SSLContext {
            val cert = context.resources.openRawResource(R.raw.aap_cert).use { stream ->
                CertificateFactory.getInstance("X.509").generateCertificate(stream) as X509Certificate
            }
            val pem = context.resources.openRawResource(R.raw.aap_privkey).bufferedReader().use { it.readText() }
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("\\s+".toRegex(), "")
            val key = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT)))

            val keyManager = StaticClientKeyManager(cert, key)
            val trustManager = PermissiveTrustManager()
            val providerName = ensureConscryptProvider()
            val ctx = if (providerName != null) {
                runCatching { SSLContext.getInstance("TLS", providerName) }
                    .getOrElse { SSLContext.getInstance("TLS") }
            } else {
                SSLContext.getInstance("TLS")
            }
            ctx.init(arrayOf(keyManager), arrayOf(trustManager), null)
            return ctx
        }
    }

    private class StaticClientKeyManager(
        certificate: X509Certificate,
        privateKey: PrivateKey,
    ) : X509ExtendedKeyManager() {
        private val delegate: X509KeyManager
        private val alias: String

        init {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null)
            ks.setCertificateEntry(ALIAS, certificate)
            ks.setKeyEntry(ALIAS, privateKey, charArrayOf(), arrayOf(certificate))
            alias = ks.aliases().toList().firstOrNull() ?: ALIAS
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, charArrayOf())
            delegate = kmf.keyManagers[0] as X509KeyManager
        }

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            delegate.getClientAliases(keyType, issuers)

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            delegate.getServerAliases(keyType, issuers)

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
            delegate.chooseServerAlias(keyType, issuers, socket)

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            delegate.getCertificateChain(alias)

        override fun getPrivateKey(alias: String?): PrivateKey? =
            delegate.getPrivateKey(alias)

        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String =
            alias

        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String =
            alias

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String =
            alias

        private companion object {
            const val ALIAS = "aap_headunit_client"
        }
    }

    private class PermissiveTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
