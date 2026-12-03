package com.parentguard.core.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM box whose key lives in the Android Keystore and never leaves it. */
internal object KeystoreSecretBox {
    private const val ALIAS = "pg_secret_box_v1"
    private const val PROVIDER = "AndroidKeyStore"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return PairingProtocol.encodeB64(cipher.iv + cipher.doFinal(plain))
    }

    fun open(sealed: String): ByteArray {
        val raw = PairingProtocol.decodeB64(sealed)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12))) }
        return cipher.doFinal(raw, 12, raw.size - 12)
    }

    fun delete() {
        runCatching { KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(ALIAS) }
    }
}

/**
 * Owns this device's long-term keys:
 *  - a hardware-backed (where available) ECDSA P-256 signing key that never leaves the Keystore, and
 *  - an ECDH P-256 encryption key pair whose private half is stored wrapped by a Keystore AES key
 *    (Keystore ECDH is only available from API 31, and minSdk is 29).
 */
class DeviceKeyManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("pg_device_keys", Context.MODE_PRIVATE)

    fun ensureKeys() {
        signingKeyPairExists() || generateSigningKey()
        if (prefs.getString(ENC_PUB, null) == null) generateEncryptionKey()
    }

    fun signingPublicKeyBytes(): ByteArray { ensureKeys(); return keystore().getCertificate(SIGN_ALIAS).publicKey.encoded }
    fun encryptionPublicKeyBytes(): ByteArray { ensureKeys(); return PairingProtocol.decodeB64(prefs.getString(ENC_PUB, null)!!) }

    fun signingPrivateKey(): PrivateKey { ensureKeys(); return keystore().getKey(SIGN_ALIAS, null) as PrivateKey }

    fun encryptionPrivateKey(): PrivateKey {
        ensureKeys()
        val pkcs8 = KeystoreSecretBox.open(prefs.getString(ENC_PRIV, null)!!)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
    }

    /** Wipes every key. Called when unpairing so a later pairing starts with fresh identities. */
    fun reset() {
        runCatching { keystore().deleteEntry(SIGN_ALIAS) }
        prefs.edit().clear().apply()
        KeystoreSecretBox.delete()
    }

    private fun keystore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun signingKeyPairExists(): Boolean = keystore().containsAlias(SIGN_ALIAS)

    private fun generateSigningKey(): Boolean {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        kpg.initialize(
            KeyGenParameterSpec.Builder(SIGN_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        kpg.generateKeyPair()
        return true
    }

    private fun generateEncryptionKey() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        prefs.edit()
            .putString(ENC_PUB, PairingProtocol.encodeB64(kp.public.encoded))
            .putString(ENC_PRIV, KeystoreSecretBox.seal(kp.private.encoded))
            .apply()
    }

    companion object {
        private const val SIGN_ALIAS = "pg_signing_v1"
        private const val ENC_PUB = "enc_pub"
        private const val ENC_PRIV = "enc_priv_sealed"

        fun parseEcPublicKey(encoded: ByteArray): PublicKey =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
    }
}

/** Seals data for local storage with the Keystore-held key (used for the parent's copy of decrypted telemetry). */
object LocalVault {
    fun seal(plain: ByteArray): String = KeystoreSecretBox.seal(plain)
    fun open(sealed: String): ByteArray = KeystoreSecretBox.open(sealed)
}
