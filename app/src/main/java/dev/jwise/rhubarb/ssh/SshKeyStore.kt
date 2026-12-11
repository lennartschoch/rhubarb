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
import org.json.JSONArray
import org.json.JSONObject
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

/**
 * Manages SSH client identities (Ed25519 encrypted at rest with Android Keystore AES-256-GCM +
 * hardware-backed Android Keystore ECDSA P-256) and pinned SHA-256 server host keys.
 */
class SshKeyStore(ctx: Context) {
    private val prefs: SharedPreferences = ctx.getSharedPreferences("rhubarb_ssh", Context.MODE_PRIVATE)

    private val _keys = MutableStateFlow(loadKeys())
    val keys: StateFlow<List<SshKeyMeta>> = _keys

    private val _defaultKeyId = MutableStateFlow(prefs.getString(KEY_DEFAULT_ID, null))
    val defaultKeyId: StateFlow<String?> = _defaultKeyId

    private val _pinnedHosts = MutableStateFlow(loadPinnedHosts())
    val pinnedHosts: StateFlow<Map<String, PinnedHostKey>> = _pinnedHosts

    fun activeKey(): SshKeyMeta? {
        val list = _keys.value
        val def = _defaultKeyId.value
        return list.firstOrNull { it.id == def } ?: list.firstOrNull()
    }

    fun setDefaultKey(id: String) {
        prefs.edit().putString(KEY_DEFAULT_ID, id).apply()
        _defaultKeyId.value = id
    }

    /** Generate a new Ed25519 key, encrypt its private key with Android Keystore AES-256-GCM, and save it. */
    fun generateEd25519Key(label: String): SshKeyMeta {
        val generated = SshCrypto.generateEd25519(comment = label.ifBlank { "rhubarb-android" })
        val id = UUID.randomUUID().toString().take(12)
        val encPem = encryptString(generated.privateKeyPem)
        val meta = SshKeyMeta(
            id = id,
            label = label.ifBlank { "Ed25519 key" },
            kind = SshKeyKind.PEM_ENCRYPTED,
            algorithm = "ssh-ed25519",
            publicKeyOpenSsh = generated.publicKeyOpenSsh,
            fingerprint = generated.fingerprint,
        )
        prefs.edit().putString(privKeyPref(id), encPem).apply()
        saveKeyMeta(meta)
        return meta
    }

    /** Generate a hardware-backed ECDSA P-256 key directly inside AndroidKeyStore. */
    fun generateKeystoreP256Key(label: String): SshKeyMeta {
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
        val (blob, pubLine) = SshCrypto.encodeEcdsaP256PublicKey(ecPub, comment = label.ifBlank { "rhubarb-p256" })
        val meta = SshKeyMeta(
            id = id,
            label = label.ifBlank { "Keystore P-256" },
            kind = SshKeyKind.ANDROID_KEYSTORE_P256,
            algorithm = "ecdsa-sha2-nistp256",
            publicKeyOpenSsh = pubLine,
            fingerprint = SshCrypto.sha256Fingerprint(blob),
            keystoreAlias = alias,
        )
        saveKeyMeta(meta)
        return meta
    }

    /** Import an OpenSSH/PEM private key (Ed25519 or ECDSA), encrypted at rest with Keystore AES-256-GCM. */
    fun importPrivateKey(label: String, pemText: String, passphrase: String?): SshKeyMeta {
        val pemBytes = pemText.trim().toByteArray(Charsets.UTF_8)
        val passBytes = passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        val (alg, pubLine, fp) = SshCrypto.inspectPrivateKey(pemBytes, passBytes, comment = label.ifBlank { "rhubarb" })
        val id = UUID.randomUUID().toString().take(12)
        val editor = prefs.edit().putString(privKeyPref(id), encryptString(pemText.trim()))
        if (!passphrase.isNullOrEmpty()) {
            editor.putString(passPref(id), encryptString(passphrase))
        }
        editor.apply()
        val meta = SshKeyMeta(
            id = id,
            label = label.ifBlank { "Imported ($alg)" },
            kind = SshKeyKind.PEM_ENCRYPTED,
            algorithm = alg,
            publicKeyOpenSsh = pubLine,
            fingerprint = fp,
        )
        saveKeyMeta(meta)
        return meta
    }

    fun deleteKey(id: String) {
        val existing = _keys.value.firstOrNull { it.id == id }
        if (existing?.keystoreAlias != null) {
            runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (ks.containsAlias(existing.keystoreAlias)) ks.deleteEntry(existing.keystoreAlias)
            }
        }
        val remaining = _keys.value.filterNot { it.id == id }
        val ed = prefs.edit()
            .remove(privKeyPref(id))
            .remove(passPref(id))
            .putString(KEY_META_LIST, encodeKeys(remaining))
        if (_defaultKeyId.value == id) {
            val next = remaining.firstOrNull()?.id
            ed.putString(KEY_DEFAULT_ID, next)
            _defaultKeyId.value = next
        }
        ed.apply()
        _keys.value = remaining
    }

    /** Load the active (or specified) key into a JSch instance for publickey authentication. */
    fun attachIdentity(jsch: JSch, keyId: String? = null) {
        val meta = keyId?.let { id -> _keys.value.firstOrNull { it.id == id } }
            ?: activeKey()
            ?: throw SshAuthException("No SSH key configured. Generate or import an Ed25519 or P-256 key first.")

        when (meta.kind) {
            SshKeyKind.PEM_ENCRYPTED -> {
                val encPem = prefs.getString(privKeyPref(meta.id), null)
                    ?: throw SshAuthException("Stored SSH private key is missing; re-import or regenerate it.")
                val pem = runCatching { decryptString(encPem) }
                    .getOrElse { throw SshAuthException("Couldn't unlock SSH key from Android Keystore; re-import or regenerate it.") }
                val encPass = prefs.getString(passPref(meta.id), null)
                val pass = encPass?.let {
                    runCatching { decryptString(it) }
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
        val updated = _pinnedHosts.value + (k to PinnedHostKey(hostKeyId, algorithm, fingerprint))
        prefs.edit().putString(KEY_PINNED_HOSTS, encodePinned(updated)).apply()
        _pinnedHosts.value = updated
    }

    fun forgetHostKey(hostKeyId: String) {
        val updated = _pinnedHosts.value - hostKeyId.lowercase()
        prefs.edit().putString(KEY_PINNED_HOSTS, encodePinned(updated)).apply()
        _pinnedHosts.value = updated
    }

    // ---- Keystore AES-256-GCM wrapping ----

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

    private fun encryptString(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        return "v1:" + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptString(encoded: String): String {
        require(encoded.startsWith("v1:")) { "Unknown secret format" }
        val combined = Base64.decode(encoded.removePrefix("v1:"), Base64.NO_WRAP)
        require(combined.size > 12) { "Truncated ciphertext" }
        val iv = combined.copyOfRange(0, 12)
        val ct = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    // ---- Persistence helpers ----

    private fun saveKeyMeta(meta: SshKeyMeta) {
        val list = _keys.value.filterNot { it.id == meta.id } + meta
        val ed = prefs.edit().putString(KEY_META_LIST, encodeKeys(list))
        if (_defaultKeyId.value == null) {
            ed.putString(KEY_DEFAULT_ID, meta.id)
            _defaultKeyId.value = meta.id
        }
        ed.apply()
        _keys.value = list
    }

    private fun loadKeys(): List<SshKeyMeta> = runCatching {
        val a = JSONArray(prefs.getString(KEY_META_LIST, "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            SshKeyMeta(
                id = o.getString("id"),
                label = o.getString("label"),
                kind = SshKeyKind.valueOf(o.getString("kind")),
                algorithm = o.getString("alg"),
                publicKeyOpenSsh = o.getString("pub"),
                fingerprint = o.getString("fp"),
                keystoreAlias = o.optString("alias", "").ifEmpty { null },
            )
        }
    }.getOrDefault(emptyList())

    private fun encodeKeys(list: List<SshKeyMeta>): String = JSONArray(
        list.map { k ->
            JSONObject()
                .put("id", k.id)
                .put("label", k.label)
                .put("kind", k.kind.name)
                .put("alg", k.algorithm)
                .put("pub", k.publicKeyOpenSsh)
                .put("fp", k.fingerprint)
                .apply { if (k.keystoreAlias != null) put("alias", k.keystoreAlias) }
        },
    ).toString()

    private fun loadPinnedHosts(): Map<String, PinnedHostKey> = runCatching {
        val a = JSONArray(prefs.getString(KEY_PINNED_HOSTS, "[]"))
        buildMap {
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val hk = PinnedHostKey(o.getString("id"), o.getString("alg"), o.getString("fp"))
                put(hk.hostKeyId.lowercase(), hk)
            }
        }
    }.getOrDefault(emptyMap())

    private fun encodePinned(map: Map<String, PinnedHostKey>): String = JSONArray(
        map.values.map { p ->
            JSONObject().put("id", p.hostKeyId).put("alg", p.algorithm).put("fp", p.fingerprint)
        },
    ).toString()

    private fun privKeyPref(id: String) = "priv_$id"
    private fun passPref(id: String) = "pass_$id"

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val WRAP_ALIAS = "rhubarb_ssh_wrap_v1"
        private const val KEY_META_LIST = "keys_meta"
        private const val KEY_DEFAULT_ID = "default_key_id"
        private const val KEY_PINNED_HOSTS = "pinned_hosts"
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
