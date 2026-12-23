package dev.jwise.rhubarb.ssh

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class SshKeyKind {
    /** Ed25519 key generated in-app or imported from OpenSSH PEM; private key encrypted with Keystore AES-256-GCM. */
    PEM_ENCRYPTED,
    /** Hardware-backed ECDSA P-256 key living directly in AndroidKeyStore (private key never leaves keystore). */
    ANDROID_KEYSTORE_P256,
}

data class SshKeyMeta(
    val id: String,
    val label: String,
    val kind: SshKeyKind,
    val algorithm: String,
    val publicKeyOpenSsh: String,
    val fingerprint: String,
    val keystoreAlias: String? = null,
)

data class PinnedHostKey(
    val hostKeyId: String,
    val algorithm: String,
    val fingerprint: String,
)

/** Persistence seam so [SshKeyStore] can be unit-tested on plain JVM without Android SharedPreferences. */
internal interface SshPrefsStorage {
    fun getString(key: String): String?
    fun update(block: SshPrefsEditor.() -> Unit)
}

internal interface SshPrefsEditor {
    fun putString(key: String, value: String?)
    fun remove(key: String)
}

/** Secret wrapping seam so [SshKeyStore] can be unit-tested on plain JVM without AndroidKeyStore. */
internal interface SshSecretBox {
    fun encrypt(plain: String): String
    fun decrypt(encoded: String): String
}

private class SharedPrefsSshStorage(private val prefs: SharedPreferences) : SshPrefsStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun update(block: SshPrefsEditor.() -> Unit) {
        val ed = prefs.edit()
        object : SshPrefsEditor {
            override fun putString(key: String, value: String?) {
                ed.putString(key, value)
            }

            override fun remove(key: String) {
                ed.remove(key)
            }
        }.block()
        ed.apply()
    }
}

private class AndroidKeystoreSecretBox : SshSecretBox {
    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    override fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        return "v1:" + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(encoded: String): String {
        require(encoded.startsWith("v1:")) { "Unknown secret format" }
        val combined = Base64.decode(encoded.removePrefix("v1:"), Base64.NO_WRAP)
        require(combined.size > 12) { "Truncated ciphertext" }
        val iv = combined.copyOfRange(0, 12)
        val ct = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val WRAP_ALIAS = "rhubarb_ssh_wrap_v1"
    }
}

/**
 * Manages SSH client identities (Ed25519 encrypted at rest with Android Keystore AES-256-GCM +
 * hardware-backed Android Keystore ECDSA P-256), per-server key assignments (with global default
 * fallback for unassigned servers), and pinned SHA-256 server host keys.
 */
class SshKeyStore internal constructor(
    private val storage: SshPrefsStorage,
    private val secretBox: SshSecretBox,
    private val deleteKeystoreAlias: (String) -> Unit = {},
) {
    constructor(ctx: Context) : this(
        storage = SharedPrefsSshStorage(ctx.getSharedPreferences("rhubarb_ssh", Context.MODE_PRIVATE)),
        secretBox = AndroidKeystoreSecretBox(),
        deleteKeystoreAlias = { alias ->
            runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (ks.containsAlias(alias)) ks.deleteEntry(alias)
            }
        },
    )

    private val lock = Any()

    private val _keys = MutableStateFlow(loadKeys())
    val keys: StateFlow<List<SshKeyMeta>> = _keys

    private val _defaultKeyId = MutableStateFlow(storage.getString(KEY_DEFAULT_ID))
    val defaultKeyId: StateFlow<String?> = _defaultKeyId

    private val _serverKeyIds = MutableStateFlow(loadServerKeys(_keys.value))
    /** Explicit per-server SSH key assignments keyed by [SshEndpoint.serverKey] (`ssh://user@host[:port]` lowercase). */
    val serverKeyIds: StateFlow<Map<String, String>> = _serverKeyIds

    private val _pinnedHosts = MutableStateFlow(loadPinnedHosts())
    val pinnedHosts: StateFlow<Map<String, PinnedHostKey>> = _pinnedHosts

    /** Global fallback key used when a server has no explicit key assigned. */
    fun activeKey(): SshKeyMeta? {
        val list = _keys.value
        val def = _defaultKeyId.value
        return list.firstOrNull { it.id == def } ?: list.firstOrNull()
    }

    fun keyById(id: String?): SshKeyMeta? = id?.let { target -> _keys.value.firstOrNull { it.id == target } }

    /** Explicit SSH key ID assigned to [serverUrl], or null if using the global default fallback. */
    fun assignedKeyId(serverUrl: String): String? {
        val sk = SshEndpoint.serverKey(serverUrl) ?: return null
        val id = _serverKeyIds.value[sk] ?: return null
        return id.takeIf { keyById(it) != null }
    }

    /** Explicit SSH key ID assigned to [endpoint], or null if using the global default fallback. */
    fun assignedKeyId(endpoint: SshEndpoint): String? {
        val id = _serverKeyIds.value[endpoint.serverKey] ?: return null
        return id.takeIf { keyById(it) != null }
    }

    /** Explicit SSH key assigned to [serverUrl], or null if using the global default fallback. */
    fun assignedKey(serverUrl: String): SshKeyMeta? = keyById(assignedKeyId(serverUrl))

    /** Explicit SSH key assigned to [endpoint], or null if using the global default fallback. */
    fun assignedKey(endpoint: SshEndpoint): SshKeyMeta? = keyById(assignedKeyId(endpoint))

    /** Effective SSH key that will be used for [serverUrl]: explicit server key if set, else global default. */
    fun effectiveKey(serverUrl: String): SshKeyMeta? = assignedKey(serverUrl) ?: activeKey()

    /** Effective SSH key that will be used for [endpoint]: explicit server key if set, else global default. */
    fun effectiveKey(endpoint: SshEndpoint): SshKeyMeta? = assignedKey(endpoint) ?: activeKey()

    /** Canonical server keys (`ssh://user@host[:port]`) explicitly assigned to [keyId]. */
    fun serversUsingKey(keyId: String): List<String> =
        _serverKeyIds.value.entries.filter { it.value == keyId }.map { it.key }

    /**
     * Assign [keyId] to [serverUrl], or pass null to clear the explicit binding (falling back to global default).
     * Closes any cached pooled SSH tunnel for [serverUrl] when the binding changes.
     */
    fun setServerKey(serverUrl: String, keyId: String?) {
        val sk = SshEndpoint.serverKey(serverUrl) ?: return
        var changed = false
        synchronized(lock) {
            if (keyId != null) {
                require(_keys.value.any { it.id == keyId }) { "Unknown SSH key ID: $keyId" }
            }
            val current = _serverKeyIds.value
            val updated = if (keyId == null) current - sk else current + (sk to keyId)
            if (updated != current) {
                storage.update { putString(KEY_SERVER_KEYS, encodeServerKeys(updated)) }
                _serverKeyIds.value = updated
                changed = true
            }
        }
        if (changed) {
            SshTunnelPool.close(serverUrl)
        }
    }

    fun clearServerKey(serverUrl: String) = setServerKey(serverUrl, null)

    /** Move an explicit server-key binding when a saved server's SSH address changes. */
    fun migrateServerKey(oldUrl: String, newUrl: String) {
        val oldKey = SshEndpoint.serverKey(oldUrl) ?: return
        val newKey = SshEndpoint.serverKey(newUrl)
        if (oldKey == newKey) return
        synchronized(lock) {
            val current = _serverKeyIds.value
            val existingId = current[oldKey]
            val updated = buildMap {
                putAll(current - oldKey)
                if (existingId != null && newKey != null && _keys.value.any { it.id == existingId }) {
                    put(newKey, existingId)
                }
            }
            if (updated != current) {
                storage.update { putString(KEY_SERVER_KEYS, encodeServerKeys(updated)) }
                _serverKeyIds.value = updated
            }
        }
        SshTunnelPool.close(oldUrl)
    }

    fun setDefaultKey(id: String) {
        var changed = false
        val explicitServers: Set<String>
        synchronized(lock) {
            if (_defaultKeyId.value != id) {
                storage.update { putString(KEY_DEFAULT_ID, id) }
                _defaultKeyId.value = id
                changed = true
            }
            explicitServers = _serverKeyIds.value.keys
        }
        if (changed) {
            // Only drop pooled tunnels for servers that rely on the global default key.
            SshTunnelPool.closeMatching { it.serverKey !in explicitServers }
        }
    }

    /** Rename an existing SSH key (updates display label and OpenSSH public key comment). */
    fun renameKey(id: String, newLabel: String): SshKeyMeta? {
        val trimmed = newLabel.trim()
        if (trimmed.isEmpty()) return null
        synchronized(lock) {
            val existing = _keys.value.firstOrNull { it.id == id } ?: return null
            val updated = existing.copy(
                label = trimmed,
                publicKeyOpenSsh = replacePublicKeyComment(existing.publicKeyOpenSsh, trimmed),
            )
            val list = _keys.value.map { if (it.id == id) updated else it }
            storage.update { putString(KEY_META_LIST, encodeKeys(list)) }
            _keys.value = list
            return updated
        }
    }

    /** Generate a new Ed25519 key, encrypt its private key with Android Keystore AES-256-GCM, and save it. */
    fun generateEd25519Key(label: String): SshKeyMeta {
        val cleanLabel = label.trim().ifBlank { "Ed25519 key" }
        val generated = SshCrypto.generateEd25519(comment = cleanLabel)
        val id = UUID.randomUUID().toString().take(12)
        val encPem = secretBox.encrypt(generated.privateKeyPem)
        val meta = SshKeyMeta(
            id = id,
            label = cleanLabel,
            kind = SshKeyKind.PEM_ENCRYPTED,
            algorithm = "ssh-ed25519",
            publicKeyOpenSsh = generated.publicKeyOpenSsh,
            fingerprint = generated.fingerprint,
        )
        synchronized(lock) {
            storage.update { putString(privKeyPref(id), encPem) }
            saveKeyMetaLocked(meta)
        }
        return meta
    }

    /** Generate a hardware-backed ECDSA P-256 key directly inside AndroidKeyStore. */
    fun generateKeystoreP256Key(label: String): SshKeyMeta {
        val cleanLabel = label.trim().ifBlank { "Keystore P-256" }
        val id = UUID.randomUUID().toString().take(12)
        val alias = "rhubarb_ssh_ec_$id"
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        kpg.initialize(spec)
        val kp = kpg.generateKeyPair()
        val ecPub = kp.public as ECPublicKey
        val (blob, pubLine) = SshCrypto.encodeEcdsaP256PublicKey(ecPub, comment = cleanLabel)
        val meta = SshKeyMeta(
            id = id,
            label = cleanLabel,
            kind = SshKeyKind.ANDROID_KEYSTORE_P256,
            algorithm = "ecdsa-sha2-nistp256",
            publicKeyOpenSsh = pubLine,
            fingerprint = SshCrypto.sha256Fingerprint(blob),
            keystoreAlias = alias,
        )
        synchronized(lock) {
            saveKeyMetaLocked(meta)
        }
        return meta
    }

    /** Import an OpenSSH/PEM private key (Ed25519 or ECDSA), encrypted at rest with Keystore AES-256-GCM. */
    fun importPrivateKey(label: String, pemText: String, passphrase: String?): SshKeyMeta {
        val pemBytes = pemText.trim().toByteArray(Charsets.UTF_8)
        val passBytes = passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        val (alg, pubLine, fp) = SshCrypto.inspectPrivateKey(pemBytes, passBytes, comment = label.trim().ifBlank { "rhubarb" })
        val id = UUID.randomUUID().toString().take(12)
        val encPem = secretBox.encrypt(pemText.trim())
        val encPass = passphrase?.takeIf { it.isNotEmpty() }?.let { secretBox.encrypt(it) }
        val meta = SshKeyMeta(
            id = id,
            label = label.trim().ifBlank { "Imported ($alg)" },
            kind = SshKeyKind.PEM_ENCRYPTED,
            algorithm = alg,
            publicKeyOpenSsh = pubLine,
            fingerprint = fp,
        )
        synchronized(lock) {
            storage.update {
                putString(privKeyPref(id), encPem)
                if (encPass != null) putString(passPref(id), encPass)
            }
            saveKeyMetaLocked(meta)
        }
        return meta
    }

    fun deleteKey(id: String) {
        val existing: SshKeyMeta?
        val affectedExplicitServers: Set<String>
        val wasDefault: Boolean
        val remainingExplicitServers: Set<String>
        synchronized(lock) {
            existing = _keys.value.firstOrNull { it.id == id }
            val remaining = _keys.value.filterNot { it.id == id }
            affectedExplicitServers = _serverKeyIds.value.filterValues { it == id }.keys
            val updatedServerKeys = _serverKeyIds.value.filterValues { it != id }
            remainingExplicitServers = updatedServerKeys.keys
            wasDefault = _defaultKeyId.value == id
            val nextDefault = if (wasDefault) remaining.firstOrNull()?.id else _defaultKeyId.value

            storage.update {
                remove(privKeyPref(id))
                remove(passPref(id))
                putString(KEY_META_LIST, encodeKeys(remaining))
                putString(KEY_SERVER_KEYS, encodeServerKeys(updatedServerKeys))
                if (wasDefault) putString(KEY_DEFAULT_ID, nextDefault)
            }
            _keys.value = remaining
            _serverKeyIds.value = updatedServerKeys
            if (wasDefault) _defaultKeyId.value = nextDefault
        }
        existing?.keystoreAlias?.let { deleteKeystoreAlias(it) }
        if (affectedExplicitServers.isNotEmpty() || wasDefault) {
            SshTunnelPool.closeMatching { ep ->
                ep.serverKey in affectedExplicitServers || (wasDefault && ep.serverKey !in remainingExplicitServers)
            }
        }
    }

    /**
     * Resolve the key for [endpoint] (explicit override -> explicit per-server binding -> global default)
     * and attach it to [jsch].
     */
    fun attachIdentityForServer(jsch: JSch, endpoint: SshEndpoint, overrideKeyId: String? = null) {
        val explicitId = overrideKeyId ?: assignedKeyId(endpoint)
        attachIdentity(jsch, keyId = explicitId, strictKeyId = overrideKeyId != null)
    }

    /** Create an [SshAuthProvider] backed by this key store (optionally overriding the client key ID for setup tests). */
    fun authProvider(overrideKeyId: String? = null): SshAuthProvider = object : SshAuthProvider {
        override fun configureIdentities(endpoint: SshEndpoint, jsch: JSch) {
            attachIdentityForServer(jsch, endpoint, overrideKeyId = overrideKeyId)
        }

        override fun pinnedFingerprint(hostKeyId: String): String? =
            pinnedHostKey(hostKeyId)?.fingerprint
    }

    /**
     * Load the active (or specified) key into a JSch instance for publickey authentication.
     * When [strictKeyId] is true and [keyId] does not exist, fails closed with [SshAuthException]
     * rather than silently falling back to another key.
     */
    fun attachIdentity(jsch: JSch, keyId: String? = null, strictKeyId: Boolean = false) {
        val meta = when {
            keyId != null -> _keys.value.firstOrNull { it.id == keyId }
                ?: if (strictKeyId) {
                    throw SshAuthException("Selected SSH key was not found. Pick or generate a key for this server.")
                } else {
                    activeKey()
                }
            else -> activeKey()
        } ?: throw SshAuthException("No SSH key configured. Generate or import an Ed25519 or P-256 key first.")

        when (meta.kind) {
            SshKeyKind.PEM_ENCRYPTED -> {
                val encPem = storage.getString(privKeyPref(meta.id))
                    ?: throw SshAuthException("Stored SSH private key is missing; re-import or regenerate it.")
                val pem = runCatching { secretBox.decrypt(encPem) }
                    .getOrElse { throw SshAuthException("Couldn't unlock SSH key from Android Keystore; re-import or regenerate it.") }
                val encPass = storage.getString(passPref(meta.id))
                val pass = encPass?.let {
                    runCatching { secretBox.decrypt(it) }
                        .getOrElse { throw SshAuthException("Couldn't unlock key passphrase; re-import the key.") }
                }
                jsch.addIdentity(
                    meta.id,
                    pem.toByteArray(Charsets.UTF_8),
                    null,
                    pass?.toByteArray(Charsets.UTF_8),
                )
            }
            SshKeyKind.ANDROID_KEYSTORE_P256 -> {
                val alias = meta.keystoreAlias
                    ?: throw SshAuthException("Hardware P-256 keystore alias is missing.")
                jsch.addIdentity(AndroidKeystoreP256Identity(meta.label, alias), null)
            }
        }
    }

    // ---- Host key pinning ----

    fun pinnedHostKey(hostKeyId: String): PinnedHostKey? = _pinnedHosts.value[hostKeyId.lowercase()]

    fun pinHostKey(hostKeyId: String, algorithm: String, fingerprint: String) {
        val k = hostKeyId.lowercase()
        synchronized(lock) {
            val updated = _pinnedHosts.value + (k to PinnedHostKey(hostKeyId, algorithm, fingerprint))
            storage.update { putString(KEY_PINNED_HOSTS, encodePinned(updated)) }
            _pinnedHosts.value = updated
        }
    }

    fun forgetHostKey(hostKeyId: String) {
        synchronized(lock) {
            val updated = _pinnedHosts.value - hostKeyId.lowercase()
            storage.update { putString(KEY_PINNED_HOSTS, encodePinned(updated)) }
            _pinnedHosts.value = updated
        }
    }

    // ---- Persistence helpers ----

    private fun saveKeyMetaLocked(meta: SshKeyMeta) {
        val list = _keys.value.filterNot { it.id == meta.id } + meta
        val setAsDefault = _defaultKeyId.value == null
        storage.update {
            putString(KEY_META_LIST, encodeKeys(list))
            if (setAsDefault) putString(KEY_DEFAULT_ID, meta.id)
        }
        if (setAsDefault) _defaultKeyId.value = meta.id
        _keys.value = list
    }

    private fun loadKeys(): List<SshKeyMeta> = runCatching {
        val raw = storage.getString(KEY_META_LIST) ?: "[]"
        val arr = Json.parseToJsonElement(raw).jsonArray
        arr.mapNotNull { el ->
            val o = el.jsonObject
            SshKeyMeta(
                id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                label = o["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                kind = SshKeyKind.valueOf(o["kind"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null),
                algorithm = o["alg"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                publicKeyOpenSsh = o["pub"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                fingerprint = o["fp"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                keystoreAlias = o["alias"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
            )
        }
    }.getOrDefault(emptyList())

    private fun encodeKeys(list: List<SshKeyMeta>): String = buildJsonArray {
        for (k in list) {
            add(
                buildJsonObject {
                    put("id", k.id)
                    put("label", k.label)
                    put("kind", k.kind.name)
                    put("alg", k.algorithm)
                    put("pub", k.publicKeyOpenSsh)
                    put("fp", k.fingerprint)
                    if (k.keystoreAlias != null) put("alias", k.keystoreAlias)
                },
            )
        }
    }.toString()

    private fun loadServerKeys(knownKeys: List<SshKeyMeta>): Map<String, String> = runCatching {
        val validIds = knownKeys.map { it.id }.toSet()
        val raw = storage.getString(KEY_SERVER_KEYS) ?: return emptyMap()
        val obj = Json.parseToJsonElement(raw).jsonObject
        buildMap {
            for ((k, v) in obj) {
                val canonical = SshEndpoint.serverKey(k) ?: continue
                val keyId = v.jsonPrimitive.contentOrNull ?: continue
                if (keyId in validIds) put(canonical, keyId)
            }
        }
    }.getOrDefault(emptyMap())

    private fun encodeServerKeys(map: Map<String, String>): String = buildJsonObject {
        for ((k, v) in map) put(k, v)
    }.toString()

    private fun loadPinnedHosts(): Map<String, PinnedHostKey> = runCatching {
        val raw = storage.getString(KEY_PINNED_HOSTS) ?: "[]"
        val arr = Json.parseToJsonElement(raw).jsonArray
        buildMap {
            for (el in arr) {
                val o = el.jsonObject
                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: continue
                val alg = o["alg"]?.jsonPrimitive?.contentOrNull ?: continue
                val fp = o["fp"]?.jsonPrimitive?.contentOrNull ?: continue
                put(id.lowercase(), PinnedHostKey(id, alg, fp))
            }
        }
    }.getOrDefault(emptyMap())

    private fun encodePinned(map: Map<String, PinnedHostKey>): String = buildJsonArray {
        for (p in map.values) {
            add(
                buildJsonObject {
                    put("id", p.hostKeyId)
                    put("alg", p.algorithm)
                    put("fp", p.fingerprint)
                },
            )
        }
    }.toString()

    private fun privKeyPref(id: String) = "priv_$id"
    private fun passPref(id: String) = "pass_$id"

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_META_LIST = "keys_meta"
        private const val KEY_DEFAULT_ID = "default_key_id"
        private const val KEY_SERVER_KEYS = "server_keys"
        private const val KEY_PINNED_HOSTS = "pinned_hosts"

        internal fun replacePublicKeyComment(publicKeyOpenSsh: String, newComment: String): String {
            val parts = publicKeyOpenSsh.trim().split(Regex("\\s+"), limit = 3)
            if (parts.size < 2) return publicKeyOpenSsh
            val clean = newComment.trim().replace(Regex("[\\r\\n]+"), " ")
            return if (clean.isEmpty()) "${parts[0]} ${parts[1]}" else "${parts[0]} ${parts[1]} $clean"
        }
    }
}

/**
 * Hardware-backed AndroidKeyStore ECDSA P-256 identity for JSch (`ecdsa-sha2-nistp256`).
 * Signs directly inside KeyStore without ever exporting private key material.
 */
internal class AndroidKeystoreP256Identity(
    private val displayName: String,
    private val alias: String,
) : Identity {
    private val entry: KeyStore.PrivateKeyEntry by lazy {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getEntry(alias, null) as? KeyStore.PrivateKeyEntry
            ?: throw SshAuthException("Android Keystore key '$alias' no longer exists.")
    }

    private val pubBlob: ByteArray by lazy {
        val pub = entry.certificate.publicKey as ECPublicKey
        SshCrypto.encodeEcdsaP256PublicKey(pub).first
    }

    override fun setPassphrase(passphrase: ByteArray?): Boolean = true
    override fun getPublicKeyBlob(): ByteArray = pubBlob
    override fun getSignature(data: ByteArray): ByteArray = getSignature(data, "ecdsa-sha2-nistp256")
    override fun getSignature(data: ByteArray, alg: String?): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(entry.privateKey)
        sig.update(data)
        return SshCrypto.derEcdsaToSshSignature(sig.sign())
    }
    override fun getAlgName(): String = "ecdsa-sha2-nistp256"
    override fun getName(): String = displayName
    override fun isEncrypted(): Boolean = false
    override fun clear() {}
}
