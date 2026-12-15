package dev.nik.tvupdater

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The updater's own ADB link to its TV (127.0.0.1:5555, ADB debugging on), so `pm install -r` runs as
 * ADB's shell user and needs no press on the TV. The first connection asks "Allow USB debugging?" on the
 * TV once (tick Always allow). Same library and key handling as couch-tv's Adb.kt (MIT).
 */
class AdbLink(c: Context) {
    private val mgr = Manager(c)
    private val io = Executors.newCachedThreadPool()

    /** Connects, waiting up to [allowSeconds] for "Allow" on the TV the first time. */
    fun connect(allowSeconds: Long = 60): Boolean {
        mgr.setTimeout(allowSeconds, TimeUnit.SECONDS)
        val f = io.submit<Boolean> { runCatching { mgr.connect("127.0.0.1", 5555) }.getOrDefault(false) }
        return try { f.get(allowSeconds + 10, TimeUnit.SECONDS) } catch (e: Exception) { f.cancel(true); false }
    }

    fun close() {
        runCatching { mgr.disconnect() }
        io.shutdownNow()
    }

    fun shell(cmd: String, timeoutMs: Long = 20_000): String {
        val s: AdbStream = mgr.openStream("shell:$cmd")
        val f = io.submit<String> {
            val out = ByteArrayOutputStream()
            s.openInputStream().use { inp ->
                val buf = ByteArray(16384)
                while (true) { val n = try { inp.read(buf) } catch (e: Exception) { -1 }; if (n < 0) break; out.write(buf, 0, n) }
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: Exception) {
            runCatching { s.close() }
            throw IOException("adb shell timed out: ${cmd.take(60)}")
        }
    }

    /** `adb push`: ADB's sync service. */
    fun push(file: File, remote: String, timeoutMs: Long = 300_000) {
        require(Rules.safe(remote))
        val s = mgr.openStream("sync:")
        val f = io.submit<Unit> {
            val out = s.openOutputStream()
            val inp = DataInputStream(s.openInputStream())
            fun head(id: String, n: Int) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put(id.toByteArray(Charsets.US_ASCII)).putInt(n).array()
            val spec = "$remote,${0x8000 or 0x1a4}".toByteArray()
            out.write(head("SEND", spec.size) + spec)
            file.inputStream().use { fin ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = fin.read(buf)
                    if (n < 0) break
                    out.write(head("DATA", n)); out.write(buf, 0, n)
                }
            }
            out.write(head("DONE", (System.currentTimeMillis() / 1000).toInt()))
            out.flush()
            val id = ByteArray(4).also { inp.readFully(it) }.toString(Charsets.US_ASCII)
            val len = ByteBuffer.wrap(ByteArray(4).also { inp.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN).int
            if (id != "OKAY") {
                val why = if (id == "FAIL" && len in 1..4096) ByteArray(len).also { inp.readFully(it) }.toString(Charsets.UTF_8) else id
                throw IOException("push failed: $why")
            }
            runCatching { out.write(head("QUIT", 0)); out.flush() }
        }
        try { f.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (e: java.util.concurrent.ExecutionException) { throw (e.cause as? Exception) ?: e }
        catch (e: java.util.concurrent.TimeoutException) { f.cancel(true); throw IOException("push timed out") }
        finally { runCatching { s.close() } }
    }

    private class Manager(c: Context) : AbsAdbConnectionManager() {
        val key: PrivateKey
        val cert: Certificate

        init {
            setApi(Build.VERSION.SDK_INT)
            setThrowOnUnauthorised(false)
            val dir = File(c.filesDir, "adb").apply { mkdirs() }
            val kf = File(dir, "key.pk8"); val cf = File(dir, "cert.der")
            if (kf.isFile && cf.isFile) {
                key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
                cert = CertificateFactory.getInstance("X.509").generateCertificate(cf.inputStream())
            } else {
                val kpg = KeyPairGenerator.getInstance("RSA"); kpg.initialize(2048, SecureRandom())
                val kp = kpg.generateKeyPair()
                val name = X500Name("CN=tv-updater")
                val now = Date()
                val holder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(SecureRandom().nextLong() and Long.MAX_VALUE),
                    Date(now.time - 86_400_000L), Date(now.time + 20L * 365 * 86_400_000L), name, kp.public)
                    .build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
                key = kp.private
                cert = JcaX509CertificateConverter().getCertificate(holder)
                kf.writeBytes(key.encoded)
                cf.writeBytes(cert.encoded)
            }
        }

        override fun getPrivateKey() = key
        override fun getCertificate() = cert
        override fun getDeviceName() = "tv-updater"
    }
}
