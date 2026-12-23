package dev.jwise.rhubarb.ssh

import com.jcraft.jsch.JSch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

class SshTransportTest {

    @Test
    fun parseSshEndpoints() {
        val ep1 = SshEndpoint.parse("ssh://agent@rex.lennart.codes:2297")!!
        assertEquals("agent", ep1.user)
        assertEquals("rex.lennart.codes", ep1.host)
        assertEquals(2297, ep1.port)
        assertEquals("rex.lennart.codes:2297", ep1.hostKeyId)
        assertEquals("ssh://agent@rex.lennart.codes:2297", ep1.canonicalUrl)

        val ep2 = SshEndpoint.parse("ssh://agent@example.com:22/")!!
        assertEquals(22, ep2.port)
        assertEquals("ssh://agent@example.com", ep2.canonicalUrl)
        assertEquals("example.com:22", ep2.hostKeyId)

        val ep6 = SshEndpoint.parse("ssh://agent@[2001:db8::1]:2297")!!
        assertEquals("2001:db8::1", ep6.host)
        assertEquals(2297, ep6.port)
        assertEquals("[2001:db8::1]:2297", ep6.hostKeyId)
        assertEquals("ssh://agent@[2001:db8::1]:2297", ep6.canonicalUrl)

        assertNull(SshEndpoint.parse("https://rex.lennart.codes"))
        assertNull(SshEndpoint.parse("ssh://agent@host:99999"))
        assertNull(SshEndpoint.parse("ssh://"))
    }

    @Test
    fun ed25519KeygenAndJschLoad() {
        val gen = SshCrypto.generateEd25519("phone-test")
        assertTrue(gen.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertTrue(gen.publicKeyOpenSsh.startsWith("ssh-ed25519 "))
        assertTrue(gen.publicKeyOpenSsh.endsWith(" phone-test"))
        assertTrue(gen.fingerprint.startsWith("SHA256:"))

        val (alg, pubLine, fp) = SshCrypto.inspectPrivateKey(
            gen.privateKeyPem.toByteArray(Charsets.UTF_8),
            comment = "phone-test",
        )
        assertEquals("ssh-ed25519", alg)
        assertEquals(gen.publicKeyOpenSsh, pubLine)
        assertEquals(gen.fingerprint, fp)
    }

    @Test
    fun ecdsaP256PublicKeyAndSignatureEncoding() {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val (blob, pubLine) = SshCrypto.encodeEcdsaP256PublicKey(kp.public as ECPublicKey, "hw-key")

        assertTrue(pubLine.startsWith("ecdsa-sha2-nistp256 "))
        assertTrue(pubLine.endsWith(" hw-key"))
        val dis = DataInputStream(ByteArrayInputStream(blob))
        val typeLen = dis.readInt()
        val typeBytes = ByteArray(typeLen).also { dis.readFully(it) }
        assertEquals("ecdsa-sha2-nistp256", String(typeBytes, Charsets.US_ASCII))
        val curveLen = dis.readInt()
        val curveBytes = ByteArray(curveLen).also { dis.readFully(it) }
        assertEquals("nistp256", String(curveBytes, Charsets.US_ASCII))
        val qLen = dis.readInt()
        assertEquals(65, qLen)
        assertEquals(0x04.toByte(), dis.readByte())

        // Sign payload with JCA SHA256withECDSA and convert DER -> SSH wire format
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(kp.private)
        signer.update("hello-rex-ssh".toByteArray())
        val sshSig = SshCrypto.derEcdsaToSshSignature(signer.sign())
        val sdis = DataInputStream(ByteArrayInputStream(sshSig))
        val algLen = sdis.readInt()
        val algBytes = ByteArray(algLen).also { sdis.readFully(it) }
        assertEquals("ecdsa-sha2-nistp256", String(algBytes, Charsets.US_ASCII))
        val rsLen = sdis.readInt()
        assertTrue(rsLen >= 64)
    }

    @Test
    fun stderrAndAuthClassifiers() {
        assertTrue(SshTunnel.isFatalCommandStderr("rex-ssh-gate: only Rex control/data streams are permitted"))
        assertTrue(SshTunnel.isFatalCommandStderr("rex was not found on this machine"))
        assertFalse(SshTunnel.isFatalCommandStderr("warning: slow network"))
        assertTrue(SshTunnel.isAuthError("Auth fail for methods 'publickey'"))
        assertFalse(SshTunnel.isAuthError("Connection timed out"))
    }

    @Test
    fun httpClientSharesPoolWithoutNanosecondBusySpinAndCleansUpOnClose() {
        val tunnel = SshTunnel(
            SshEndpoint("agent", "example.com", 22),
            object : SshAuthProvider {
                override fun configureIdentities(endpoint: SshEndpoint, jsch: JSch) {}
                override fun pinnedFingerprint(hostKeyId: String): String? = null
            },
        )
        try {
            assertTrue("dataHttp should share http's ConnectionPool", tunnel.http.connectionPool === tunnel.dataHttp.connectionPool)
            assertTrue("dataHttp should share http's Dispatcher", tunnel.http.dispatcher === tunnel.dataHttp.dispatcher)

            // Verify OkHttp's RealConnectionPool keepAliveDurationNs is >= 60s so cleanup() doesn't busy-spin
            // while WebSockets are in use (1ns caused a 100% CPU futex/hrtimer storm).
            val pool = tunnel.http.connectionPool
            val delegateField = pool.javaClass.getDeclaredField("delegate").apply { isAccessible = true }
            val realPool = delegateField.get(pool)!!
            val keepAliveField = realPool.javaClass.getDeclaredField("keepAliveDurationNs").apply { isAccessible = true }
            val keepAliveNs = keepAliveField.getLong(realPool)
            val maxIdleField = realPool.javaClass.getDeclaredField("maxIdleConnections").apply { isAccessible = true }
            val maxIdle = maxIdleField.getInt(realPool)

            assertEquals("Idle SSH exec channels must not be pooled", 0, maxIdle)
            assertTrue(
                "keepAliveDurationNs must be >= 60s to avoid OkHttp TaskRunner busy-spin, was ${keepAliveNs}ns",
                keepAliveNs >= java.util.concurrent.TimeUnit.SECONDS.toNanos(60),
            )
        } finally {
            tunnel.close()
        }
        assertTrue(
            "SshTunnel.close() should shut down OkHttp dispatcher executor",
            tunnel.http.dispatcher.executorService.isShutdown,
        )
    }

    @Test
    fun hostKeyPinningFailsClosedAgainstLiveGateWhenEnabled() {
        // Optional live host-key handshake check against rex.lennart.codes:2297 (1 connection total,
        // disconnects before authentication so zero MaxAuthTries are consumed).
        val host = System.getenv("REX_LIVE_SSH_HOST") ?: return
        val port = System.getenv("REX_LIVE_SSH_PORT")?.toIntOrNull() ?: 2297
        val expectedFp = System.getenv("REX_LIVE_SSH_FP")
        val gen = SshCrypto.generateEd25519("probe")

        val ep = SshEndpoint("agent", host, port)
        val tunnel = SshTunnel(
            ep,
            object : SshAuthProvider {
                override fun configureIdentities(endpoint: SshEndpoint, jsch: JSch) {
                    jsch.addIdentity("probe", gen.privateKeyPem.toByteArray(), null, null)
                }
                override fun pinnedFingerprint(hostKeyId: String): String? = null
            },
        )
        try {
            var caught: SshHostKeyException? = null
            try {
                tunnel.openDialChannel()
            } catch (e: SshHostKeyException) {
                caught = e
            }
            assertNotNull("Expected fail-closed SshHostKeyException on unpinned host", caught)
            assertFalse(caught!!.challenge.changed)
            assertEquals("ssh-ed25519", caught.challenge.algorithm)
            if (expectedFp != null) {
                assertEquals(expectedFp, caught.challenge.fingerprint)
            }
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun multiplexedChannelsOverSingleSshSessionWhenEnabled() {
        // End-to-end test against a real sshd running ForceCommand /usr/local/sbin/rex-ssh-gate
        // with AllowStreamLocalForwarding no, DisableForwarding yes, MaxAuthTries 3, MaxSessions 32.
        val host = System.getenv("REX_E2E_SSH_HOST") ?: return
        val port = System.getenv("REX_E2E_SSH_PORT")?.toIntOrNull() ?: return
        val user = System.getenv("REX_E2E_SSH_USER") ?: return
        val keyPath = System.getenv("REX_E2E_SSH_KEY") ?: return
        val fp = System.getenv("REX_E2E_SSH_FP") ?: return
        val pemBytes = java.io.File(keyPath).readBytes()

        val ep = SshEndpoint(user, host, port)
        val tunnel = SshTunnel(
            ep,
            object : SshAuthProvider {
                override fun configureIdentities(endpoint: SshEndpoint, jsch: JSch) {
                    jsch.addIdentity("e2e", pemBytes, null, null)
                }
                override fun pinnedFingerprint(hostKeyId: String): String = fp
            },
        )
        try {
            // Open 3 concurrent HTTP/WS-style channels multiplexed over the SINGLE SSH session!
            val responses = (1..3).map { idx ->
                val req = okhttp3.Request.Builder().url("http://127.0.0.1:7297/api/help").build()
                tunnel.http.newCall(req).execute().use { resp ->
                    assertEquals("Channel $idx should return HTTP 200", 200, resp.code)
                    resp.body.string()
                }
            }
            assertTrue(responses.all { it.contains("session.list") })

            // Also verify WebSocket upgrade + rex.control.v1 hello/welcome over the SAME SSH session!
            val welcomeReceived = java.util.concurrent.CountDownLatch(1)
            var apiRevision = 0
            val wsReq = okhttp3.Request.Builder()
                .url("ws://127.0.0.1:7297/api/control")
                .header("Sec-WebSocket-Protocol", "rex.control.v1")
                .build()
            val ws = tunnel.http.newWebSocket(wsReq, object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                    webSocket.send(
                        """{"type":"hello","api_revision":13,"client":{"kind":"app","platform":"other","name":"RhubarbTest","version":"0.22.0"}}""",
                    )
                }
                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    if (text.contains("\"welcome\"")) {
                        apiRevision = Regex("\"api_revision\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toInt() ?: 0
                        welcomeReceived.countDown()
                    }
                }
            })
            assertTrue("Expected rex.control.v1 welcome over multiplexed SSH channel", welcomeReceived.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Expected api_revision >= 13, got $apiRevision", apiRevision >= 13)
            ws.close(1000, "test done")
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun fullStackSidecarChatOverMultiplexedSshWhenEnabled() {
        // Exercises: Single SSH Session -> rex-ssh-gate -> Rex (--no-fs) ->
        //   Channel 1: rex.control.v1 (session.create + session.new_block running SIDECAR_LAUNCHER_SH + terminal.write "\r")
        //   Channel 2: rex.data.terminal.v1 (streaming NDJSON v1 from ~/.local/bin/rex-sidecar)
        //   -> Rhubarb ChatModel for antigravity, claude_code, AND pi!
        val host = System.getenv("REX_E2E_SSH_HOST") ?: return
        val port = System.getenv("REX_E2E_SSH_PORT")?.toIntOrNull() ?: return
        val user = System.getenv("REX_E2E_SSH_USER") ?: return
        val keyPath = System.getenv("REX_E2E_SSH_KEY") ?: return
        val fp = System.getenv("REX_E2E_SSH_FP") ?: return
        val pemBytes = java.io.File(keyPath).readBytes()

        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val tunnel = SshTunnel(
            SshEndpoint(user, host, port),
            object : SshAuthProvider {
                override fun configureIdentities(endpoint: SshEndpoint, jsch: JSch) {
                    jsch.addIdentity("e2e", pemBytes, null, null)
                }
                override fun pinnedFingerprint(hostKeyId: String): String = fp
            },
        )
        try {
            val pending = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<kotlinx.serialization.json.JsonObject>>()
            val welcomed = java.util.concurrent.CompletableFuture<Unit>()
            val ctrlReq = okhttp3.Request.Builder()
                .url("ws://127.0.0.1:7297/api/control")
                .header("Sec-WebSocket-Protocol", "rex.control.v1")
                .build()
            val ctrlWs = tunnel.http.newWebSocket(ctrlReq, object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                    webSocket.send(
                        """{"type":"hello","api_revision":13,"client":{"kind":"app","platform":"other","name":"RhubarbE2E","version":"0.22.0"}}""",
                    )
                }
                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    val obj = json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
                    when (obj["type"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }) {
                        "welcome" -> welcomed.complete(Unit)
                        "response" -> {
                            val id = (obj["id"] as kotlinx.serialization.json.JsonPrimitive).content
                            pending.remove(id)?.complete(obj)
                        }
                    }
                }
            })
            welcomed.get(10, java.util.concurrent.TimeUnit.SECONDS)

            var seq = 1
            fun rpc(method: String, payload: String? = null): kotlinx.serialization.json.JsonObject {
                val id = (seq++).toString()
                val fut = java.util.concurrent.CompletableFuture<kotlinx.serialization.json.JsonObject>()
                pending[id] = fut
                val body = if (payload != null) {
                    """{"type":"request","id":"$id","method":"$method","payload":$payload}"""
                } else {
                    """{"type":"request","id":"$id","method":"$method"}"""
                }
                assertTrue(ctrlWs.send(body))
                val resp = fut.get(10, java.util.concurrent.TimeUnit.SECONDS)
                assertNull("RPC $method failed: $resp", resp["error"])
                return resp["payload"] as kotlinx.serialization.json.JsonObject
            }

            val created = rpc("session.create", """{"label":"e2e-chat"}""")
            val sid = (created["session_id"] as kotlinx.serialization.json.JsonPrimitive).content
            try {
                rpc("session.attach", """{"session_id":"$sid"}""")

                val cases = listOf(
                    Triple("antigravity", "/home/agent/workspace/rhubarb", "antigravity"),
                    Triple("claude_code", "/home/agent/workspace/defensin-cloud", "claude_code"),
                    Triple("pi", "/home/agent/workspace/defensin-cloud", "pi"),
                )
                for ((agentHint, cwd, expectedAgent) in cases) {
                    val cmdArr = kotlinx.serialization.json.JsonArray(
                        listOf(
                            "/bin/sh",
                            "-c",
                            dev.jwise.rhubarb.agent.TranscriptFollower.SIDECAR_LAUNCHER_SH,
                            "sh",
                            cwd,
                            "0",
                            agentHint,
                        ).map { kotlinx.serialization.json.JsonPrimitive(it) },
                    )
                    val newBlkPayload = kotlinx.serialization.json.buildJsonObject {
                        put("session_id", kotlinx.serialization.json.JsonPrimitive(sid))
                        put("flavor", kotlinx.serialization.json.JsonPrimitive("com.superlogical.terminal.shell"))
                        put("label", kotlinx.serialization.json.JsonPrimitive("e2e-$agentHint"))
                        put("options", kotlinx.serialization.json.buildJsonObject {
                            put("cwd", kotlinx.serialization.json.JsonPrimitive(cwd))
                            put("command", cmdArr)
                        })
                    }
                    val blk = rpc("session.new_block", newBlkPayload.toString())
                    val bid = (blk["block_id"] as kotlinx.serialization.json.JsonPrimitive).content

                    val ticketResp = rpc(
                        "data.connect",
                        """{"session_id":"$sid","block_id":"$bid","data_ref_id":"terminal","subprotocol":"rex.data.terminal.v1"}""",
                    )
                    val ticketStr = (ticketResp["ticket"] as kotlinx.serialization.json.JsonPrimitive).content
                    val ticket = java.util.Base64.getUrlDecoder().decode(ticketStr)

                    val model = dev.jwise.rhubarb.agent.ChatModel()
                    val done = java.util.concurrent.CountDownLatch(1)
                    val dataReq = okhttp3.Request.Builder()
                        .url("ws://127.0.0.1:7297/api/data")
                        .header("Sec-WebSocket-Protocol", "rex.data.terminal.v1")
                        .build()
                    val buf = java.io.ByteArrayOutputStream()
                    var gotWelcome = false
                    var sentGo = false
                    val dataWs = tunnel.http.newWebSocket(dataReq, object : okhttp3.WebSocketListener() {
                        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                            webSocket.send(okio.ByteString.of(*(byteArrayOf(0x01) + ticket)))
                        }
                        override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
                            val arr = bytes.toByteArray()
                            if (!gotWelcome) {
                                if (arr.firstOrNull() == 0x81.toByte()) {
                                    gotWelcome = true
                                    if (!sentGo) {
                                        sentGo = true
                                        Thread {
                                            Thread.sleep(150)
                                            rpc(
                                                "com.superlogical.terminal.write",
                                                """{"session_id":"$sid","block_id":"$bid","args":{"data":"\r"}}""",
                                            )
                                        }.start()
                                    }
                                }
                                return
                            }
                            buf.write(arr)
                            val all = buf.toByteArray()
                            val lastNl = all.lastIndexOf('\n'.code.toByte())
                            if (lastNl < 0) return
                            val text = String(all, 0, lastNl, Charsets.UTF_8)
                            buf.reset()
                            if (lastNl + 1 < all.size) buf.write(all, lastNl + 1, all.size - (lastNl + 1))
                            for (raw in text.split('\n')) {
                                val brace = raw.indexOf('{')
                                if (brace < 0) continue
                                val clean = raw.substring(brace).trim()
                                val obj = runCatching { json.parseToJsonElement(clean) as kotlinx.serialization.json.JsonObject }.getOrNull() ?: continue
                                model.feed(obj)
                                if (model.backlogComplete) done.countDown()
                            }
                        }
                    })
                    assertTrue("Timed out waiting for $agentHint backlog_end over multiplexed SSH", done.await(12, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(expectedAgent, model.meta.agent)
                    assertTrue("Expected chat items for $agentHint, got 0", model.items().isNotEmpty())
                    dataWs.close(1000, "done")
                    rpc("block.close", """{"session_id":"$sid","block_id":"$bid"}""")
                }
            } finally {
                runCatching { rpc("session.destroy", """{"session_id":"$sid"}""") }
                ctrlWs.close(1000, "bye")
            }
        } finally {
            tunnel.close()
        }
    }
}
