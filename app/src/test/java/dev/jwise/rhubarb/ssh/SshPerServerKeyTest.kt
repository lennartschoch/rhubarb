package dev.jwise.rhubarb.ssh

import com.jcraft.jsch.JSch
import dev.jwise.rhubarb.Settings
import dev.jwise.rhubarb.ui.suggestedSshKeyLabel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class SshPerServerKeyTest {

    private class InMemorySshPrefs : SshPrefsStorage {
        private val map = ConcurrentHashMap<String, String>()

        override fun getString(key: String): String? = map[key]

        override fun update(block: SshPrefsEditor.() -> Unit) {
            object : SshPrefsEditor {
                override fun putString(key: String, value: String?) {
                    if (value == null) map.remove(key) else map[key] = value
                }

                override fun remove(key: String) {
                    map.remove(key)
                }
            }.block()
        }
    }

    private class PlainTestSecretBox : SshSecretBox {
        override fun encrypt(plain: String): String = "test:$plain"
        override fun decrypt(encoded: String): String {
            require(encoded.startsWith("test:")) { "Unexpected test secret format" }
            return encoded.removePrefix("test:")
        }
    }

    private fun newStore(prefs: InMemorySshPrefs = InMemorySshPrefs()): SshKeyStore =
        SshKeyStore(prefs, PlainTestSecretBox())

    private fun loadedFingerprints(jsch: JSch): List<String> =
        jsch.identityRepository.identities.map { id -> SshCrypto.sha256Fingerprint(id.publicKeyBlob) }

    @After
    fun tearDown() {
        SshTunnelPool.closeAll()
    }

    @Test
    fun distinctSshKeysPerServerAreAttachedIndependently() {
        val store = newStore()
        val prodKey = store.generateEd25519Key("prod-key")
        val devKey = store.generateEd25519Key("dev-key")
        val defaultKey = store.generateEd25519Key("fallback-key")

        // Generating additional keys must not silently overwrite the first default key.
        assertEquals(prodKey.id, store.defaultKeyId.value)

        val prodUrl = "ssh://agent@prod.example.com:2297"
        val devUrl = "ssh://agent@dev.example.com:2298"
        val unassignedUrl = "ssh://agent@other.example.com"

        store.setServerKey(prodUrl, prodKey.id)
        store.setServerKey(devUrl, devKey.id)
        store.setDefaultKey(defaultKey.id)

        val auth = store.authProvider()

        val jschProd = JSch()
        auth.configureIdentities(SshEndpoint.parse(prodUrl)!!, jschProd)
        assertEquals(listOf(prodKey.fingerprint), loadedFingerprints(jschProd))

        val jschDev = JSch()
        auth.configureIdentities(SshEndpoint.parse(devUrl)!!, jschDev)
        assertEquals(listOf(devKey.fingerprint), loadedFingerprints(jschDev))

        // Unassigned server falls back to global default without disturbing dedicated servers.
        val jschOther = JSch()
        auth.configureIdentities(SshEndpoint.parse(unassignedUrl)!!, jschOther)
        assertEquals(listOf(defaultKey.fingerprint), loadedFingerprints(jschOther))

        assertNotEquals(prodKey.fingerprint, devKey.fingerprint)
        assertEquals(prodKey.id, store.effectiveKey(prodUrl)?.id)
        assertEquals(devKey.id, store.effectiveKey(devUrl)?.id)
        assertEquals(defaultKey.id, store.effectiveKey(unassignedUrl)?.id)
    }

    @Test
    fun sshTunnelsSelectPerServerKeyAndInvalidateOnlyAffectedTunnelOnChange() {
        val store = newStore()
        val keyA = store.generateEd25519Key("server-a-key")
        val keyB = store.generateEd25519Key("server-b-key")
        val keyC = store.generateEd25519Key("server-c-key")

        // Two local loopback sockets that immediately close each incoming TCP connection so
        // SshTunnel.ensureSession invokes auth.configureIdentities(endpoint, jsch) and fails fast.
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { sockA ->
            ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { sockB ->
                val acceptA = thread(isDaemon = true) {
                    repeat(4) { runCatching { sockA.accept().close() } }
                }
                val acceptB = thread(isDaemon = true) {
                    repeat(4) { runCatching { sockB.accept().close() } }
                }
                try {
                    val urlA = "ssh://alice@127.0.0.1:${sockA.localPort}"
                    val urlB = "ssh://bob@127.0.0.1:${sockB.localPort}"
                    store.setServerKey(urlA, keyA.id)
                    store.setServerKey(urlB, keyB.id)

                    val seenByEndpoint = ConcurrentHashMap<String, List<String>>()
                    val realAuth = store.authProvider()
                    val recordingAuth = object : SshAuthProvider {
                        override fun configureIdentities(endpoint: SshEndpoint, jsch: JSch) {
                            realAuth.configureIdentities(endpoint, jsch)
                            seenByEndpoint[endpoint.serverKey] = loadedFingerprints(jsch)
                        }

                        override fun pinnedFingerprint(hostKeyId: String): String? =
                            realAuth.pinnedFingerprint(hostKeyId)
                    }

                    val tunnelA = SshTunnelPool.getOrCreate(urlA, recordingAuth)
                    val tunnelB = SshTunnelPool.getOrCreate(urlB, recordingAuth)

                    try {
                        tunnelA.openDialChannel()
                        fail("Expected IOException from immediate loopback EOF")
                    } catch (_: IOException) {
                    }
                    try {
                        tunnelB.openDialChannel()
                        fail("Expected IOException from immediate loopback EOF")
                    } catch (_: IOException) {
                    }

                    assertEquals(listOf(keyA.fingerprint), seenByEndpoint[SshEndpoint.serverKey(urlA)])
                    assertEquals(listOf(keyB.fingerprint), seenByEndpoint[SshEndpoint.serverKey(urlB)])

                    // Reassigning Server A's key must close Server A's cached tunnel while leaving Server B's alone.
                    store.setServerKey(urlA, keyC.id)
                    assertNull("Server A tunnel should be invalidated when its key changes", SshTunnelPool.getIfPresent(urlA))
                    assertNotNull("Server B tunnel should stay intact when Server A's key changes", SshTunnelPool.getIfPresent(urlB))

                    val tunnelA2 = SshTunnelPool.getOrCreate(urlA, recordingAuth)
                    try {
                        tunnelA2.openDialChannel()
                        fail("Expected IOException from immediate loopback EOF")
                    } catch (_: IOException) {
                    }
                    assertEquals(listOf(keyC.fingerprint), seenByEndpoint[SshEndpoint.serverKey(urlA)])
                    assertEquals(listOf(keyB.fingerprint), seenByEndpoint[SshEndpoint.serverKey(urlB)])
                } finally {
                    runCatching { sockA.close() }
                    runCatching { sockB.close() }
                    acceptA.join(500)
                    acceptB.join(500)
                }
            }
        }
    }

    @Test
    fun sameHostDifferentUsersOrPortsKeepDistinctKeysAndCanonicalizeDefaultPort() {
        val store = newStore()
        val aliceKey = store.generateEd25519Key("alice")
        val bobKey = store.generateEd25519Key("bob")
        val altPortKey = store.generateEd25519Key("alt-port")

        store.setServerKey("ssh://alice@box.example.com:22/", aliceKey.id)
        store.setServerKey("ssh://bob@box.example.com", bobKey.id)
        store.setServerKey("ssh://alice@box.example.com:2297", altPortKey.id)

        // Default port 22, trailing slash, and case differences normalize to the same server key.
        assertEquals(aliceKey.id, store.assignedKeyId("ssh://alice@box.example.com"))
        assertEquals(aliceKey.id, store.assignedKeyId("SSH://ALICE@BOX.EXAMPLE.COM:22/"))
        assertEquals(bobKey.id, store.assignedKeyId("ssh://bob@box.example.com:22"))
        assertEquals(altPortKey.id, store.assignedKeyId("ssh://alice@box.example.com:2297"))

        assertEquals(
            Settings.hostKey("ssh://alice@box.example.com:22"),
            Settings.hostKey("ssh://alice@box.example.com"),
        )
    }

    @Test
    fun persistsBindingsRenamesMigratesAndCleansUpDeletedKeys() {
        val prefs = InMemorySshPrefs()
        val store1 = newStore(prefs)
        val keyA = store1.generateEd25519Key("initial-a")
        val keyB = store1.generateEd25519Key("initial-b")

        val server1 = "ssh://agent@one.example.com:2297"
        val server2 = "ssh://agent@two.example.com:2297"
        store1.setServerKey(server1, keyA.id)
        store1.setServerKey(server2, keyB.id)
        val renamed = store1.renameKey(keyA.id, "Work Mac")
        assertNotNull(renamed)
        assertEquals("Work Mac", renamed!!.label)
        assertTrue(renamed.publicKeyOpenSsh.endsWith(" Work Mac"))

        // Reload from persisted prefs to simulate app restart.
        val store2 = newStore(prefs)
        assertEquals(2, store2.keys.value.size)
        assertEquals("Work Mac", store2.keyById(keyA.id)?.label)
        assertEquals(keyA.id, store2.assignedKeyId(server1))
        assertEquals(keyB.id, store2.assignedKeyId(server2))
        assertEquals(listOf(SshEndpoint.serverKey(server1)), store2.serversUsingKey(keyA.id))

        // Migrating server1 to a new port moves its explicit binding cleanly.
        val server1New = "ssh://agent@one.example.com:2299"
        store2.migrateServerKey(server1, server1New)
        assertNull(store2.assignedKeyId(server1))
        assertEquals(keyA.id, store2.assignedKeyId(server1New))

        // Deleting keyB removes server2's explicit binding so server2 falls back to default (keyA).
        store2.deleteKey(keyB.id)
        assertNull(store2.assignedKeyId(server2))
        assertEquals(keyA.id, store2.effectiveKey(server2)?.id)

        // Passing an unknown explicit overrideKeyId fails closed instead of silently using another key.
        val overrideAuth = store2.authProvider(overrideKeyId = "nonexistent-key")
        try {
            overrideAuth.configureIdentities(SshEndpoint.parse(server2)!!, JSch())
            fail("Expected SshAuthException for missing explicit key override")
        } catch (e: SshAuthException) {
            assertTrue(e.message.orEmpty().contains("not found", ignoreCase = true))
        }
    }

    @Test
    fun isolatedTunnelAdoptionReplacesPreviousPooledTunnelAndSwitchesToLiveAuth() {
        val store = newStore()
        val key1 = store.generateEd25519Key("key-1")
        val key2 = store.generateEd25519Key("key-2")
        val url = "ssh://agent@adopt.example.com:2297"

        val original = SshTunnelPool.getOrCreate(url, store.authProvider())
        val isolated = SshTunnelPool.createIsolated(url, store.authProvider(overrideKeyId = key2.id))
        assertTrue("Isolated tunnel should not touch pool before adopt", SshTunnelPool.getIfPresent(url) === original)

        store.setServerKey(url, key1.id)
        SshTunnelPool.adopt(isolated, store.authProvider())
        assertTrue("Adopted tunnel should become the pooled tunnel", SshTunnelPool.getIfPresent(url) === isolated)
    }

    @Test
    fun suggestedSshKeyLabelGeneratesUniqueServerSpecificNames() {
        assertEquals(
            "prod-mac-ed25519",
            suggestedSshKeyLabel("Prod Mac", "ed25519", emptySet()),
        )
        assertEquals(
            "prod-mac-ed25519-2",
            suggestedSshKeyLabel("Prod Mac", "ed25519", setOf("prod-mac-ed25519")),
        )
        assertEquals(
            "rhubarb-p256-3",
            suggestedSshKeyLabel(null, "p256", setOf("rhubarb-p256", "rhubarb-p256-2")),
        )
    }
}
