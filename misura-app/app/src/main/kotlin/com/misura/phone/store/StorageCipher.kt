package com.misura.phone.store

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.misura.phone.BuildConfig
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Versioned fields/files; legacy plaintext stays readable and is encrypted on the next write. */
class StorageCipher(
    private val key: () -> SecretKey = ::storageKey,
    private val warning: () -> Unit = { if (BuildConfig.DEBUG) Log.w("MisuraStorage", "Encrypted storage unavailable or damaged; plaintext writes may be used") },
) {
    private val warned = AtomicBoolean()
    internal fun warn() { if (warned.compareAndSet(false, true)) warning() }

    fun encrypt(value: String): String = seal(value.toByteArray(Charsets.UTF_8))?.let { PREFIX + Base64.getEncoder().encodeToString(it) } ?: value
    fun decrypt(value: String): String? = if (!value.startsWith(FAMILY)) value else read {
        require(value.startsWith(PREFIX))
        open(Base64.getDecoder().decode(value.removePrefix(PREFIX))).toString(Charsets.UTF_8)
    }

    fun encrypt(value: ByteArray): ByteArray = seal(value)?.let { PREFIX.toByteArray(Charsets.UTF_8) + it } ?: value
    /** For stores that must never hold plaintext: null when sealing fails, never the input. */
    fun encryptStrict(value: String): String? = seal(value.toByteArray(Charsets.UTF_8))?.let { PREFIX + Base64.getEncoder().encodeToString(it) }
    fun encryptStrict(value: ByteArray): ByteArray? = seal(value)?.let { PREFIX.toByteArray(Charsets.UTF_8) + it }

    fun decrypt(value: ByteArray): ByteArray? = if (!value.startsWith(FAMILY.toByteArray(Charsets.UTF_8))) value else read {
        val prefix = PREFIX.toByteArray(Charsets.UTF_8)
        require(value.startsWith(prefix))
        open(value.copyOfRange(prefix.size, value.size))
    }

    private fun seal(value: ByteArray): ByteArray? = read {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key()) // Keystore supplies a fresh random IV for every write.
        cipher.updateAAD(PREFIX.toByteArray(Charsets.UTF_8))
        cipher.iv + cipher.doFinal(value)
    }

    private fun open(value: ByteArray): ByteArray {
        require(value.size >= 12 + 16)
        val timed = TIMING
        val t0 = if (timed) System.nanoTime() else 0L
        val k = key()
        val t1 = if (timed) System.nanoTime() else 0L
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, value.copyOfRange(0, 12)))
        cipher.updateAAD(PREFIX.toByteArray(Charsets.UTF_8))
        val out = cipher.doFinal(value, 12, value.size - 12)
        if (timed) { CipherTiming.keyNs.addAndGet(t1 - t0); CipherTiming.cryptNs.addAndGet(System.nanoTime() - t1); CipherTiming.opens.incrementAndGet(); CipherTiming.bytes.addAndGet(value.size.toLong()) }
        return out
    }

    // Failed authentication/key access never turns ciphertext into plaintext. Callers leave unreadable records intact.
    private inline fun <T> read(block: () -> T): T? = try { block() } catch (_: Exception) { warn(); null }

    companion object {
        const val PREFIX = "misura:enc:v1:"
        private const val FAMILY = "misura:enc:"
        val shared = StorageCipher(CachedKey(::storageKey))
    }
}

/**
 * Keeps the key handle after the first successful lookup so each read does not re-open the Keystore.
 * A failure is never cached (a temporary Keystore error is retried next call); the Cipher stays per operation.
 */
class CachedKey(private val load: () -> SecretKey) : () -> SecretKey {
    @Volatile private var cached: SecretKey? = null
    override fun invoke(): SecretKey = cached ?: synchronized(this) { cached ?: load().also { cached = it } }
}

/** Timing and counters (clock reads, atomics, log strings) run only when this is true; release does none of it. */
internal val TIMING = BuildConfig.DEBUG || BuildConfig.DIAGNOSTICS

/** Debug measurement only (2 Dec speed work): time spent fetching the key vs running the cipher on reads. */
object CipherTiming {
    val keyNs = java.util.concurrent.atomic.AtomicLong(); val cryptNs = java.util.concurrent.atomic.AtomicLong()
    val opens = java.util.concurrent.atomic.AtomicLong(); val bytes = java.util.concurrent.atomic.AtomicLong()
    fun take(): String = "opens=${opens.getAndSet(0)} keyMs=${keyNs.getAndSet(0) / 1_000_000} cryptMs=${cryptNs.getAndSet(0) / 1_000_000} kb=${bytes.getAndSet(0) / 1024}"
}

private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

@Synchronized internal fun storageKey(): SecretKey {
    val alias = "misura.storage.v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    // Never replace an existing alias: doing so would strand previously encrypted data.
    if (store.containsAlias(alias)) return store.getKey(alias, null) as SecretKey
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
    }.generateKey()
}

/** Migrate only after successful encryption; a failed commit leaves the old disk value available. */
fun SharedPreferences.privateString(name: String, cipher: StorageCipher = StorageCipher.shared): String? = synchronized(this) {
    val stored = getString(name, null) ?: return@synchronized null
    val plain = cipher.decrypt(stored) ?: return@synchronized null
    if (stored == plain) {
        val encrypted = cipher.encrypt(plain)
        if (encrypted != stored && !edit().putString(name, encrypted).commit()) cipher.warn()
    }
    plain
}

fun SharedPreferences.putPrivateString(name: String, value: String, cipher: StorageCipher = StorageCipher.shared) = synchronized(this) {
    edit().putString(name, cipher.encrypt(value)).apply()
}

/**
 * Fail-closed write: true only when the value was sealed and the commit confirmed. False = not confirmed saved
 * (key unavailable: nothing written; or commit failed: Android may still hold it in memory), so callers must report
 * "not saved". Plaintext is never written.
 */
fun SharedPreferences.putSecret(name: String, value: String, cipher: StorageCipher = StorageCipher.shared): Boolean = synchronized(this) {
    val sealed = cipher.encryptStrict(value) ?: return@synchronized false
    edit().putString(name, sealed).commit()
}
