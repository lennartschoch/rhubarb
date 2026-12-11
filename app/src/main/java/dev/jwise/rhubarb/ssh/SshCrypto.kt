package dev.jwise.rhubarb.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.bouncycastle.asn1.ASN1InputStream
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemWriter
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.StringWriter
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.Base64

data class GeneratedEd25519Key(
    val privateKeyPem: String,
    val publicKeyOpenSsh: String,
    val fingerprint: String,
)

/**
 * Pure-JVM SSH cryptography utilities backed by maintained `mwiede/jsch` + Bouncy Castle (`bcprov-jdk18on`).
 * Configures JSch to use its `com.jcraft.jsch.bc.*` implementations so Ed25519, X25519, ML-KEM-768,
 * SNTRUP761, and ChaCha20-Poly1305 work identically on Android API 28+ and desktop JVM tests.
 */
object SshCrypto {
    @Volatile private var initialized = false

    @Synchronized
    fun ensureJschConfigured() {
        if (initialized) return
        // Force Bouncy Castle implementations instead of Java 15+ JCE classes missing on Android ART.
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
        JSch.setConfig("ssh-ed448", "com.jcraft.jsch.bc.SignatureEd448")
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
        JSch.setConfig("mlkem768", "com.jcraft.jsch.bc.MLKEM768")
        JSch.setConfig("mlkem1024", "com.jcraft.jsch.bc.MLKEM1024")
        JSch.setConfig("sntrup761", "com.jcraft.jsch.bc.SNTRUP761")
        JSch.setConfig("chacha20-poly1305@openssh.com", "com.jcraft.jsch.bc.ChaCha20Poly1305")
        JSch.setConfig("argon2", "com.jcraft.jsch.bc.Argon2")
        JSch.setConfig("scrypt", "com.jcraft.jsch.bc.SCrypt")

        // Prefer modern post-quantum hybrid + curve25519 + NIST P-256 KEX (matches OpenSSH 10.2p1).
        JSch.setConfig(
            "kex",
            "mlkem768x25519-sha256,sntrup761x25519-sha512,curve25519-sha256,curve25519-sha256@libssh.org," +
                "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
                "diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256",
        )
        JSch.setConfig(
            "server_host_key",
            "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256",
        )
        JSch.setConfig(
            "PubkeyAcceptedAlgorithms",
            "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521",
        )
        initialized = true
    }

    /** OpenSSH SHA-256 fingerprint format (`SHA256:<base64-no-pad>`), matching `ssh-keygen -lf`. */
    fun sha256Fingerprint(publicKeyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /** Generate a fresh Ed25519 key pair in OpenSSH private-key PEM and `authorized_keys` formats. */
    fun generateEd25519(comment: String = "rhubarb-android"): GeneratedEd25519Key {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val priv = pair.private as Ed25519PrivateKeyParameters
        val pub = pair.public as Ed25519PublicKeyParameters

        val privBytes = OpenSSHPrivateKeyUtil.encodePrivateKey(priv)
        val sw = StringWriter()
        PemWriter(sw).use { it.writeObject(PemObject("OPENSSH PRIVATE KEY", privBytes)) }
        val pem = sw.toString()

        val pubBlob = OpenSSHPublicKeyUtil.encodePublicKey(pub)
        val pubB64 = Base64.getEncoder().encodeToString(pubBlob)
        val suffix = if (comment.isBlank()) "" else " ${comment.trim()}"
        val pubLine = "ssh-ed25519 $pubB64$suffix"
        return GeneratedEd25519Key(
            privateKeyPem = pem,
            publicKeyOpenSsh = pubLine,
            fingerprint = sha256Fingerprint(pubBlob),
        )
    }

    /**
     * Validate an imported OpenSSH/PEM private key (Ed25519 or ECDSA) and return
     * `(algorithmName, openSshPublicKeyLine, sha256Fingerprint)`.
     */
    fun inspectPrivateKey(
        privatePem: ByteArray,
        passphrase: ByteArray? = null,
        comment: String = "rhubarb-imported",
    ): Triple<String, String, String> {
        ensureJschConfigured()
        val jsch = JSch()
        val kp = KeyPair.load(jsch, privatePem, null)
        try {
            if (kp.isEncrypted) {
                val ok = passphrase != null && kp.decrypt(passphrase)
                if (!ok) throw IllegalArgumentException("Passphrase required or incorrect")
            }
            val blob = kp.publicKeyBlob ?: throw IllegalArgumentException("Could not read public key blob")
            val alg = readSshKeyBlobAlgorithm(blob)
                ?: throw IllegalArgumentException("Unsupported key format")
            if (alg != "ssh-ed25519" && !alg.startsWith("ecdsa-sha2-")) {
                throw IllegalArgumentException("Key type '$alg' is not accepted (use Ed25519 or ECDSA P-256)")
            }
            val b64 = Base64.getEncoder().encodeToString(blob)
            val suffix = if (comment.isBlank()) "" else " ${comment.trim()}"
            return Triple(alg, "$alg $b64$suffix", sha256Fingerprint(blob))
        } finally {
            kp.dispose()
        }
    }

    /** Extract the leading SSH algorithm string (e.g. "ssh-ed25519") from a public key wire blob. */
    fun readSshKeyBlobAlgorithm(blob: ByteArray): String? {
        if (blob.size < 4) return null
        val len = ((blob[0].toInt() and 0xFF) shl 24) or
            ((blob[1].toInt() and 0xFF) shl 16) or
            ((blob[2].toInt() and 0xFF) shl 8) or
            (blob[3].toInt() and 0xFF)
        if (len <= 0 || len > 128 || 4 + len > blob.size) return null
        return String(blob, 4, len, Charsets.US_ASCII)
    }

    /**
     * Encode an EC P-256 (`secp256r1`) public key into SSH wire format (`ecdsa-sha2-nistp256`)
     * per RFC 5656 §3.1, returning `(wireBlob, authorizedKeysLine)`.
     */
    fun encodeEcdsaP256PublicKey(pub: ECPublicKey, comment: String = "rhubarb-keystore"): Pair<ByteArray, String> {
        val w = pub.w
        val x = toFixedUnsigned(w.affineX, 32)
        val y = toFixedUnsigned(w.affineY, 32)
        val q = ByteArray(65)
        q[0] = 0x04 // uncompressed EC point
        System.arraycopy(x, 0, q, 1, 32)
        System.arraycopy(y, 0, q, 33, 32)

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        writeSshString(dos, "ecdsa-sha2-nistp256".toByteArray(Charsets.US_ASCII))
        writeSshString(dos, "nistp256".toByteArray(Charsets.US_ASCII))
        writeSshString(dos, q)
        dos.flush()

        val blob = baos.toByteArray()
        val b64 = Base64.getEncoder().encodeToString(blob)
        val suffix = if (comment.isBlank()) "" else " ${comment.trim()}"
        return blob to "ecdsa-sha2-nistp256 $b64$suffix"
    }

    /**
     * Convert a JCA `SHA256withECDSA` ASN.1 DER signature into SSH wire format per RFC 5656 §3.1.2:
     * `string("ecdsa-sha2-nistp256") || string(mpint(r) || mpint(s))`.
     */
    fun derEcdsaToSshSignature(derSig: ByteArray): ByteArray {
        val seq = ASN1InputStream(derSig).use { it.readObject() as ASN1Sequence }
        val r = (seq.getObjectAt(0) as ASN1Integer).positiveValue
        val s = (seq.getObjectAt(1) as ASN1Integer).positiveValue

        val inner = ByteArrayOutputStream()
        val innerDos = DataOutputStream(inner)
        writeSshMpint(innerDos, r)
        writeSshMpint(innerDos, s)
        innerDos.flush()

        val outer = ByteArrayOutputStream()
        val outerDos = DataOutputStream(outer)
        writeSshString(outerDos, "ecdsa-sha2-nistp256".toByteArray(Charsets.US_ASCII))
        writeSshString(outerDos, inner.toByteArray())
        outerDos.flush()
        return outer.toByteArray()
    }

    private fun toFixedUnsigned(v: BigInteger, len: Int): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(len)
        val srcPos = if (raw.size > len) raw.size - len else 0
        val dstPos = if (raw.size < len) len - raw.size else 0
        val copyLen = minOf(raw.size, len)
        System.arraycopy(raw, srcPos, out, dstPos, copyLen)
        return out
    }

    private fun writeSshString(dos: DataOutputStream, bytes: ByteArray) {
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun writeSshMpint(dos: DataOutputStream, v: BigInteger) {
        if (v == BigInteger.ZERO) {
            dos.writeInt(0)
            return
        }
        val bytes = v.toByteArray() // BigInteger.toByteArray() is already two's-complement minimal with leading 0x00 when MSB is set.
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }
}
