package com.misura.phone.store

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyStoreException
import java.util.Base64
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StorageCipherTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = StorageCipher({ key }, { })
    private fun newPrefs(): SharedPreferences = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("crypto-test-${System.nanoTime()}", Context.MODE_PRIVATE)

    @Test fun textAndPhotoRoundTripsUseFreshIvsAndSurviveANewHelper() {
        val text = "Grüße\nprivate conversation"
        val first = cipher.encrypt(text)
        assertTrue(first.startsWith(StorageCipher.PREFIX))
        assertFalse(first.contains(text))
        assertNotEquals(first, cipher.encrypt(text))
        assertEquals(text, StorageCipher({ key }, { }).decrypt(first))
        val photo = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0, 1, 2)
        assertArrayEquals(photo, cipher.decrypt(cipher.encrypt(photo)))
        assertEquals("", cipher.decrypt(cipher.encrypt("")))
    }

    @Test fun tamperWrongKeyTruncationAndUnknownVersionNeverReturnCiphertextAsPlaintext() {
        val stored = cipher.encrypt("synthetic secret")
        val bytes = Base64.getDecoder().decode(stored.removePrefix(StorageCipher.PREFIX))
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        assertNull(cipher.decrypt(StorageCipher.PREFIX + Base64.getEncoder().encodeToString(bytes)))
        val wrongKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertNull(StorageCipher({ wrongKey }, { }).decrypt(stored))
        assertNull(cipher.decrypt(StorageCipher.PREFIX + "broken"))
        assertNull(cipher.decrypt(stored.replace(":v1:", ":v2:")))
        val photo = cipher.encrypt(byteArrayOf(1, 2, 3))
        photo[photo.lastIndex] = (photo.last().toInt() xor 1).toByte()
        assertNull(cipher.decrypt(photo))
    }

    @Test fun unavailableKeystoreFallsBackWithOneWarningAndRetriesMigrationWhenAvailable() {
        var available = false
        var warnings = 0
        val retrying = StorageCipher({ if (available) key else throw KeyStoreException("test unavailable") }, { warnings++ })
        val prefs = newPrefs()
        prefs.putPrivateString("credential", "synthetic value", retrying)
        assertEquals("synthetic value", prefs.getString("credential", null))
        assertEquals("synthetic value", prefs.privateString("credential", retrying))
        assertArrayEquals(byteArrayOf(1, 2), retrying.encrypt(byteArrayOf(1, 2)))
        assertEquals(1, warnings)
        available = true
        assertEquals("synthetic value", prefs.privateString("credential", retrying))
        val stored = prefs.getString("credential", null)!!
        assertTrue(stored.startsWith(StorageCipher.PREFIX))
        available = false
        assertNull(prefs.privateString("credential", retrying))
        assertEquals(stored, prefs.getString("credential", null))
    }

    @Test fun legacyPlaintextMigratesOnceAndFailedPersistenceStillReturnsTheValue() {
        assertEquals("legacy", cipher.decrypt("legacy"))
        assertArrayEquals(byteArrayOf(1, 2), cipher.decrypt(byteArrayOf(1, 2)))
        val prefs = newPrefs()
        prefs.edit().putString("credential", "legacy").commit()
        assertEquals("legacy", prefs.privateString("credential", cipher))
        val encrypted = prefs.getString("credential", null)
        assertEquals("legacy", prefs.privateString("credential", cipher))
        assertEquals(encrypted, prefs.getString("credential", null))

        // Failed disk commit: retain the legacy credential, never require deletion before migration.
        val disk = newPrefs()
        disk.edit().putString("credential", "keep").commit()
        val failing = object : SharedPreferences by disk {
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by disk.edit() {
                override fun putString(key: String?, value: String?): SharedPreferences.Editor = this
                override fun commit() = false
            }
        }
        assertEquals("keep", failing.privateString("credential", cipher))
        assertEquals("keep", disk.getString("credential", null))
    }

    private val failing = StorageCipher({ throw IllegalStateException() }, { })

    @Test fun strictEncryptReturnsNullWhenKeyFails() {
        assertNull(failing.encryptStrict("x"))
        assertNull(failing.encryptStrict(byteArrayOf(1, 2)))
        val sealed = cipher.encryptStrict("x")!!
        assertTrue(sealed.startsWith(StorageCipher.PREFIX))
        assertEquals("x", cipher.decrypt(sealed))
        assertArrayEquals(byteArrayOf(1, 2), cipher.decrypt(cipher.encryptStrict(byteArrayOf(1, 2))!!))
    }

    @Test fun putSecretWritesNothingWhenKeyFails() {
        val prefs = newPrefs()
        assertFalse(prefs.putSecret("credential", "synthetic value", failing))
        assertFalse(prefs.contains("credential"))
    }

    @Test fun putSecretRoundTrips() {
        val prefs = newPrefs()
        assertTrue(prefs.putSecret("credential", "synthetic value", cipher))
        assertFalse(prefs.getString("credential", null)!!.contains("synthetic value"))
        assertEquals("synthetic value", prefs.privateString("credential", cipher))
    }

    @Test fun cachedKeyAsksTheProviderOnceForManyOperations() {
        var calls = 0
        val c = StorageCipher(CachedKey { calls++; key }, { })
        val sealed = (1..5).map { c.encrypt("m$it") }
        sealed.forEachIndexed { i, s -> assertEquals("m${i + 1}", c.decrypt(s)) }
        assertEquals(1, calls)
    }

    @Test fun cachedKeyNeverCachesAFailure() {
        var calls = 0
        val c = StorageCipher(CachedKey { calls++; if (calls == 1) throw KeyStoreException("busy") else key }, { })
        assertNull(c.encryptStrict("x"))
        val sealed = c.encryptStrict("x")
        assertNotNull(sealed)
        assertEquals("x", c.decrypt(sealed!!))
        assertEquals(2, calls)
    }

    @Test fun cachedKeyIsSafeUnderConcurrentFirstUse() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val k = CachedKey { calls.incrementAndGet(); Thread.sleep(20); key }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        (1..8).map { pool.submit<Any> { k() } }.forEach { it.get() }
        pool.shutdown()
        assertEquals(1, calls.get())
    }
}
