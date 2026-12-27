package dev.jwise.rhubarb.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Host key verification challenge that requires explicit user confirmation (fail-closed). */
data class SshHostKeyChallenge(
    val hostKeyId: String,
    val algorithm: String,
    val fingerprint: String,
    val expectedFingerprint: String?,
    val changed: Boolean,
)

sealed class SshTransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

class SshHostKeyException(val challenge: SshHostKeyChallenge) : SshTransportException(
    if (challenge.changed) {
        "SSH host key CHANGED for ${challenge.hostKeyId}! Expected ${challenge.expectedFingerprint}, got ${challenge.fingerprint}."
    } else {
        "Verify SSH host key for ${challenge.hostKeyId}: ${challenge.algorithm} ${challenge.fingerprint}"
    },
)

class SshAuthException(message: String, cause: Throwable? = null) : SshTransportException(message, cause)

class SshCommandException(message: String, cause: Throwable? = null) : SshTransportException(message, cause)

/** Supplies per-endpoint identity + pinned host-key lookup for [SshTunnel] (testable on plain JVM without Android Keystore). */
interface SshAuthProvider {
    fun configureIdentities(endpoint: SshEndpoint, jsch: JSch)
    fun pinnedFingerprint(hostKeyId: String): String?
}

/**
 * Single-SSH-session multiplexed transport for one `ssh://user@host[:port]` Rex server.
 *
 * Opens **one** shared JSch [Session] and multiplexes every OkHttp WebSocket (`control`,
 * `terminal`, `chat-helper`, `upload`, `download`) onto its own SSH `exec` channel running
 * `rex __internal dial-stdio`. This strictly respects HAProxy `conn_cur <= 4` / `conn_rate <= 10/60s`
 * and `sshd-rex` `AllowStreamLocalForwarding no` / `ForceCommand /usr/local/sbin/rex-ssh-gate`.
 */
class SshTunnel(
    val endpoint: SshEndpoint,
    auth: SshAuthProvider,
    private val connectTimeoutMs: Int = 15_000,
) {
    @Volatile private var auth: SshAuthProvider = auth
    private val sessionLock = Any()
    @Volatile private var session: Session? = null
    @Volatile private var closed = false
    @Volatile private var lastTransportError: SshTransportException? = null

    internal fun setAuthProvider(newAuth: SshAuthProvider) {
        auth = newAuth
    }

    /** Command executed on every channel; matches `rex-ssh-gate` (`*"__internal dial-stdio"*`) and vanilla hosts. */
    private val dialCommand =
        "command -v rex >/dev/null 2>&1 && exec rex __internal dial-stdio; " +
            "for p in \"\$HOME/.local/bin/rex\" /usr/local/bin/rex /usr/bin/rex; do " +
            "if [ -x \"\$p\" ]; then exec \"\$p\" __internal dial-stdio; fi; done; " +
            "echo \"rex was not found on this machine\" >&2; exit 127"

    private val httpLazy = lazy {
        OkHttpClient.Builder()
            .socketFactory(TunnelSocketFactory())
            // Never pool closed exec channels; each WebSocket owns one fresh dial-stdio channel.
            // Keep keepAliveDuration at minutes (never nanoseconds): OkHttp's RealConnectionPool
            // cleanup loop returns keepAliveDurationNs while connections are in use, so 1ns
            // creates a 100% CPU busy-spin on futex/hrtimers.
            .connectionPool(ConnectionPool(0, 5, TimeUnit.MINUTES))
            .pingInterval(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
    }

    /** OkHttpClient for control & terminal WebSockets over this shared SSH session. */
    val http: OkHttpClient by httpLazy

    /** OkHttpClient for uncompressed `rex.data.bytes.v1` uploads/downloads over this shared SSH session. */
    val dataHttp: OkHttpClient by lazy {
        http.newBuilder()
            .minWebSocketMessageToCompress(Long.MAX_VALUE)
            .build()
    }

    fun lastFailure(): SshTransportException? = lastTransportError

    fun clearFailure() {
        lastTransportError = null
    }

    fun close() {
        closed = true
        synchronized(sessionLock) {
            runCatching { session?.disconnect() }
            session = null
        }
        if (httpLazy.isInitialized()) {
            val client = httpLazy.value
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }
    }

    internal fun openDialChannel(): Pair<ChannelExec, ByteArrayOutputStream> {
        if (closed) throw IOException("SSH tunnel closed")
        clearFailure()

        // Try on the existing session first; if opening the channel fails due to a stale TCP link
        // (e.g., Wi-Fi <-> 5G switch), drop the dead session and reconnect ONCE.
        var lastErr: Exception? = null
        for (attempt in 0..1) {
            val s = ensureSession(forceReconnect = attempt > 0)
            try {
                val ch = s.openChannel("exec") as ChannelExec
                ch.setCommand(dialCommand)
                val stderr = BoundedByteArrayOutputStream(4096)
                ch.setErrStream(stderr)
                ch.connect(connectTimeoutMs)
                return ch to stderr
            } catch (e: Exception) {
                lastErr = e
                if (e is SshTransportException) {
                    lastTransportError = e
                    throw e
                }
                // Tear down stale session before second attempt.
                synchronized(sessionLock) {
                    if (session === s) {
                        runCatching { s.disconnect() }
                        session = null
                    }
                }
            }
        }
        throw IOException("Couldn't open Rex SSH channel: ${lastErr?.message}", lastErr)
    }

    private fun ensureSession(forceReconnect: Boolean): Session {
        synchronized(sessionLock) {
            if (closed) throw IOException("SSH tunnel closed")
            val cur = session
            if (!forceReconnect && cur != null && cur.isConnected) return cur
            if (cur != null) {
                runCatching { cur.disconnect() }
                session = null
            }

            SshCrypto.ensureJschConfigured()
            val jsch = JSch()
            val currentAuth = auth
            try {
                currentAuth.configureIdentities(endpoint, jsch)
            } catch (e: SshAuthException) {
                lastTransportError = e
                throw e
            }

            var hostKeyChallenge: SshHostKeyChallenge? = null
            jsch.hostKeyRepository = object : HostKeyRepository {
                override fun check(host: String, key: ByteArray): Int {
                    val hk = HostKey(host, key)
                    val fp = SshCrypto.sha256Fingerprint(key)
                    val alg = hk.type ?: "unknown"
                    val pinned = currentAuth.pinnedFingerprint(endpoint.hostKeyId)
                    return when {
                        pinned == null -> {
                            hostKeyChallenge = SshHostKeyChallenge(
                                hostKeyId = endpoint.hostKeyId,
                                algorithm = alg,
                                fingerprint = fp,
                                expectedFingerprint = null,
                                changed = false,
                            )
                            HostKeyRepository.NOT_INCLUDED
                        }
                        pinned == fp -> HostKeyRepository.OK
                        else -> {
                            hostKeyChallenge = SshHostKeyChallenge(
                                hostKeyId = endpoint.hostKeyId,
                                algorithm = alg,
                                fingerprint = fp,
                                expectedFingerprint = pinned,
                                changed = true,
                            )
                            HostKeyRepository.CHANGED
                        }
                    }
                }

                override fun add(hostkey: HostKey?, ui: UserInfo?) {}
                override fun remove(host: String?, type: String?) {}
                override fun remove(host: String?, type: String?, key: ByteArray?) {}
                override fun getKnownHostsRepositoryID(): String = "rhubarb-pinned"
                override fun getHostKey(): Array<HostKey> = emptyArray()
                override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
            }

            val user = endpoint.user.ifBlank {
                val e = SshAuthException("SSH username is required (e.g. ssh://agent@${endpoint.host}:${endpoint.port})")
                lastTransportError = e
                throw e
            }
            val s = jsch.getSession(user, endpoint.host, endpoint.port)
            // Disable Nagle's algorithm so small interactive keystrokes & scroll batches flush immediately
            // without 40ms TCP delayed-ACK stalls.
            s.setSocketFactory(object : com.jcraft.jsch.SocketFactory {
                override fun createSocket(host: String, port: Int): Socket =
                    Socket(host, port).apply { runCatching { tcpNoDelay = true } }
                override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
                override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
            })
            s.setConfig("StrictHostKeyChecking", "yes")
            // Strictly publickey only: never waste MaxAuthTries on password/keyboard-interactive.
            s.setConfig("PreferredAuthentications", "publickey")
            s.setConfig("MaxAuthTries", "1")
            // serverAliveInterval configures socket read timeout for keepalives; connect(connectTimeoutMs) bounds connect.
            s.serverAliveInterval = 20_000
            s.serverAliveCountMax = 3

            try {
                s.connect(connectTimeoutMs)
            } catch (e: JSchException) {
                runCatching { s.disconnect() }
                val challenge = hostKeyChallenge
                if (challenge != null) {
                    val ex = SshHostKeyException(challenge)
                    lastTransportError = ex
                    throw ex
                }
                val msg = e.message.orEmpty()
                if (isAuthError(msg)) {
                    val ex = SshAuthException(
                        "SSH key authentication was refused by ${endpoint.hostKeyId}. " +
                            "Ensure your public key is authorized on the server.",
                        e,
                    )
                    lastTransportError = ex
                    throw ex
                }
                throw IOException("SSH connect failed (${endpoint.hostKeyId}): $msg", e)
            }

            session = s
            return s
        }
    }

    private inner class TunnelSocketFactory : SocketFactory() {
        override fun createSocket(): Socket = ChannelSocket()
        override fun createSocket(host: String, port: Int): Socket = ChannelSocket().also { it.connectInternal() }
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            ChannelSocket().also { it.connectInternal() }
        override fun createSocket(host: InetAddress, port: Int): Socket = ChannelSocket().also { it.connectInternal() }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            ChannelSocket().also { it.connectInternal() }
    }

    /**
     * Wraps one SSH `ChannelExec` (`rex __internal dial-stdio`) as a `java.net.Socket` for OkHttp.
     */
    private inner class ChannelSocket : Socket() {
        @Volatile private var channel: ChannelExec? = null
        @Volatile private var stderrBuf: ByteArrayOutputStream? = null
        @Volatile private var rawIn: InputStream? = null
        @Volatile private var rawOut: OutputStream? = null
        @Volatile private var socketClosed = false

        fun connectInternal() {
            val (ch, err) = openDialChannel()
            channel = ch
            stderrBuf = err
            rawIn = CheckedInputStream(ch.inputStream, err)
            // JSch's channel OutputStream buffers until flush(); flush every write so HTTP/WS frames go immediately.
            rawOut = AutoFlushOutputStream(ch.outputStream)
        }

        override fun connect(endpoint: SocketAddress?) = connectInternal()
        override fun connect(endpoint: SocketAddress?, timeout: Int) = connectInternal()

        override fun getInputStream(): InputStream = rawIn ?: throw IOException("ChannelSocket not connected")
        override fun getOutputStream(): OutputStream = rawOut ?: throw IOException("ChannelSocket not connected")

        override fun isConnected(): Boolean = channel?.isConnected == true && !socketClosed
        override fun isClosed(): Boolean = socketClosed || channel?.isClosed == true

        // Intentionally ignored: Rex WebSockets keep connections alive via 30s pings; read timeouts kill idle panes.
        override fun setSoTimeout(timeout: Int) {}
        override fun getSoTimeout(): Int = 0
        override fun setTcpNoDelay(on: Boolean) {}
        override fun getTcpNoDelay(): Boolean = true
        override fun setKeepAlive(on: Boolean) {}
        override fun getKeepAlive(): Boolean = true
        override fun shutdownInput() {}
        override fun shutdownOutput() {
            runCatching { rawOut?.flush() }
        }

        override fun close() {
            socketClosed = true
            runCatching { channel?.disconnect() }
        }
    }

    private inner class CheckedInputStream(
        private val delegate: InputStream,
        private val stderr: ByteArrayOutputStream,
    ) : InputStream() {
        override fun read(): Int {
            val b = delegate.read()
            if (b < 0) checkRemoteError()
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n < 0) checkRemoteError()
            return n
        }

        private fun checkRemoteError() {
            val err = stderr.toString(Charsets.UTF_8.name()).trim()
            if (err.isNotEmpty() && isFatalCommandStderr(err)) {
                val ex = SshCommandException("Remote SSH gate/Rex error: $err")
                lastTransportError = ex
                throw ex
            }
        }

        override fun close() = delegate.close()
    }

    private class AutoFlushOutputStream(private val delegate: OutputStream) : OutputStream() {
        override fun write(b: Int) {
            delegate.write(b)
            delegate.flush()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            delegate.flush()
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    private class BoundedByteArrayOutputStream(private val limit: Int) : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (count < limit) super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val avail = (limit - count).coerceAtLeast(0)
            if (avail > 0) super.write(b, off, minOf(len, avail))
        }
    }

    companion object {
        internal fun isAuthError(msg: String): Boolean =
            msg.contains("Auth fail", ignoreCase = true) ||
                msg.contains("Auth cancel", ignoreCase = true) ||
                msg.contains("USERAUTH fail", ignoreCase = true) ||
                msg.contains("too many authentication", ignoreCase = true)

        internal fun isFatalCommandStderr(stderr: String): Boolean {
            val s = stderr.lowercase()
            return s.contains("rex was not found") ||
                s.contains("command not found") ||
                s.contains("no such file") ||
                s.contains("unknown command") ||
                s.contains("unknown flag") ||
                s.contains("rex-ssh-gate:") ||
                s.contains("only rex control/data streams are permitted")
        }
    }
}

/**
 * Shared registry of active [SshTunnel]s keyed by canonical `ssh://` URL, so control, terminal,
 * chat sidecar, upload, and download streams all multiplex over ONE SSH connection per host.
 */
object SshTunnelPool {
    private val tunnels = ConcurrentHashMap<String, SshTunnel>()

    fun getOrCreate(baseUrl: String, auth: SshAuthProvider): SshTunnel {
        val ep = SshEndpoint.parse(baseUrl)
            ?: throw IllegalArgumentException("Invalid SSH URL: $baseUrl")
        val key = ep.serverKey
        return tunnels.computeIfAbsent(key) { SshTunnel(ep, auth) }
    }

    /** Create a standalone tunnel outside the shared pool (e.g. to test a candidate server/key pair). */
    fun createIsolated(baseUrl: String, auth: SshAuthProvider): SshTunnel {
        val ep = SshEndpoint.parse(baseUrl)
            ?: throw IllegalArgumentException("Invalid SSH URL: $baseUrl")
        return SshTunnel(ep, auth)
    }

    /**
     * Promote a warm authenticated tunnel into the pool, replacing and closing any previous tunnel
     * for the same endpoint and switching it to [liveAuth] for future reconnects.
     */
    fun adopt(tunnel: SshTunnel, liveAuth: SshAuthProvider) {
        tunnel.setAuthProvider(liveAuth)
        val prev = tunnels.put(tunnel.endpoint.serverKey, tunnel)
        if (prev != null && prev !== tunnel) {
            prev.close()
        }
    }

    fun getIfPresent(baseUrl: String): SshTunnel? {
        val ep = SshEndpoint.parse(baseUrl) ?: return null
        return tunnels[ep.serverKey]
    }

    fun close(baseUrl: String) {
        val ep = SshEndpoint.parse(baseUrl) ?: return
        tunnels.remove(ep.serverKey)?.close()
    }

    fun closeMatching(predicate: (SshEndpoint) -> Boolean) {
        val toClose = tunnels.entries.filter { predicate(it.value.endpoint) }
        for ((k, t) in toClose) {
            if (tunnels.remove(k, t)) t.close()
        }
    }

    fun closeAll() {
        val all = tunnels.values.toList()
        tunnels.clear()
        all.forEach { it.close() }
    }
}
