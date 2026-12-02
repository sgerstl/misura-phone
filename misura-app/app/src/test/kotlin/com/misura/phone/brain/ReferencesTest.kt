package com.misura.phone.brain

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.misura.phone.store.StorageCipher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

private const val DAY = 86_400_000L

private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { z -> entries.forEach { (name, body) -> z.putNextEntry(ZipEntry(name)); z.write(body); z.closeEntry() } }
    return out.toByteArray()
}
private fun md(text: String) = text.toByteArray()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReferencesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private var sealFails = false
    private val cipher = StorageCipher({ if (sealFails) throw java.security.KeyStoreException("test unavailable") else key }, { })
    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("refs-test-${System.nanoTime()}", Context.MODE_PRIVATE)
    private var now = 1_800_000_000_000L
    private var served: ByteArray? = ByteArray(0)
    private val calls = mutableListOf<Triple<String, Map<String, String>, Int>>()

    private fun refs(dir: java.io.File = tmp.newFolder()) = References(dir, prefs, { now }, { url, headers, max -> calls += Triple(url, headers, max); served }, cipher).also {
        prefs.edit().putString(REF_REPO, "owner/notes").putString(REF_BRANCH, "main").commit()
        prefs.edit().putString(REF_TOKEN, cipher.encryptStrict("tok-fixture")!!).commit()
    }

    @Test fun downloadsOnlySmallMarkdown() = runBlocking {
        served = zip(
            "owner-notes-abc/a.md" to md("# A"), "owner-notes-abc/b.txt" to md("no"), "owner-notes-abc/big.md" to ByteArray(70 * 1024) { 'x'.code.toByte() },
            "owner-notes-abc/.hidden/c.md" to md("h"), "owner-notes-abc/archive/d.md" to md("d"), "owner-notes-abc/x/archive/e.md" to md("e"),
        )
        val r = refs()
        val status = r.refresh()
        assertEquals(listOf("a.md"), r.files().map { it.path })
        assertEquals("# A", r.files().single().text)
        assertEquals(1, status.files); assertNull(status.lastError); assertEquals(now, status.lastOk)
        val (url, headers, max) = calls.single()
        assertEquals("https://api.github.com/repos/owner/notes/zipball/main", url)
        assertEquals("Bearer tok-fixture", headers["Authorization"]); assertEquals("application/vnd.github+json", headers["Accept"])
        assertEquals(20 * 1024 * 1024, max)
    }

    @Test fun storedFileIsSealed() = runBlocking {
        served = zip("t/a.md" to md("secret words"))
        val dir = tmp.newFolder(); val r = refs(dir); r.refresh()
        val bytes = java.io.File(dir, "references.bin").readBytes()
        assertTrue(bytes.decodeToString(0, StorageCipher.PREFIX.length).startsWith(StorageCipher.PREFIX))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("secret words"))
        assertEquals(listOf("a.md"), refs(dir).files().map { it.path })
    }

    @Test fun failedRefreshKeepsLastGoodCopy() = runBlocking {
        served = zip("t/a.md" to md("one"))
        val r = refs(); r.refresh()
        val before = r.files()
        served = null
        val status = r.refresh()
        assertEquals(before, r.files())
        assertNotNull(status.lastError)
        assertEquals(1, status.files)
    }

    @Test fun badZipKeepsLastGoodCopy() = runBlocking {
        served = zip("t/a.md" to md("one"))
        val r = refs(); r.refresh()
        served = "not a zip at all".toByteArray()
        assertNotNull(r.refresh().lastError)
        assertEquals(listOf("a.md"), r.files().map { it.path })
    }

    @Test fun stopsAtDownloadCap() = runBlocking {
        served = zip("t/a.md" to md("one"))
        val r = refs(); r.refresh()
        served = ByteArray(20 * 1024 * 1024 + 1)
        val status = r.refresh()
        assertEquals(20 * 1024 * 1024, calls.last().third)
        assertNotNull(status.lastError)
        assertEquals(listOf("a.md"), r.files().map { it.path })
    }

    @Test fun capsSizeAndSkipsHiddenAndArchive() = runBlocking {
        val body = ByteArray(60 * 1024) { 'y'.code.toByte() }
        served = zip(*((1..40).map { "t/f%02d.md".format(it) to body } + ("t/.x/z.md" to body)).toTypedArray())
        val r = refs()
        val status = r.refresh()
        val total = r.files().sumOf { it.text.length }
        assertTrue(total <= 2 * 1024 * 1024)
        assertTrue(r.files().size in 30..39)
        assertTrue(status.lastError!!.contains("2 MB"))
        assertNotNull(status.lastOk)
        assertTrue(r.files().none { it.path.startsWith(".") })
    }

    @Test fun zipBombEntryIsSkippedNotLoaded() = runBlocking {
        served = zip("t/bomb.md" to ByteArray(30 * 1024 * 1024), "t/ok.md" to md("fine"))
        val r = refs(); r.refresh()
        assertEquals(listOf("ok.md"), r.files().map { it.path })
    }

    @Test fun ageFromFrontmatterElseFirstSeenChange() = runBlocking {
        served = zip("t/a.md" to md("---\ntitle: x\nmeta:\n  modified: 2026-11-20\n---\nbody"), "t/b.md" to md("plain"))
        val r = refs(); r.refresh()
        now = LocalDate.of(2026, 12, 2).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + 3600_000
        val a = r.files().first { it.path == "a.md" }; val b = r.files().first { it.path == "b.md" }
        assertEquals("12 days ago", r.ageOf(a))
        assertNull(b.changedAt); assertNull(r.ageOf(b)) // very first sync: unknown
        now += DAY
        served = zip("t/a.md" to md("---\ntitle: x\nmeta:\n  modified: 2026-11-20\n---\nbody"), "t/b.md" to md("plain, changed"), "t/c.md" to md("new"))
        r.refresh()
        val b2 = r.files().first { it.path == "b.md" }; val c = r.files().first { it.path == "c.md" }
        assertEquals(now, b2.changedAt); assertEquals("today", r.ageOf(b2)); assertEquals(now, c.changedAt)
        val a2 = r.files().first { it.path == "a.md" }
        assertNull(a2.changedAt) // unchanged sha keeps what it had
        now += 5 * DAY
        served = zip("t/a.md" to md("---\nmodified: 2026-11-20\n---\nbody"), "t/b.md" to md("plain, changed"), "t/c.md" to md("new"))
        r.refresh()
        assertEquals("5 days ago", r.ageOf(r.files().first { it.path == "b.md" }))
    }

    @Test fun indexHeadPrefersMemoryMd() = runBlocking {
        served = zip("t/z.md" to md("zed"), "t/sub/MEMORY.md" to md("deep"), "t/MEMORY.md" to md("# Index\n- one\n- two"))
        val r = refs(); r.refresh()
        assertEquals("# Index\n- one", r.indexHead(13))
        served = zip("t/z.md" to md("zed"), "t/a.md" to md("a"))
        r.refresh()
        assertEquals("a.md\nz.md", r.indexHead(100))
        assertNull(refs().indexHead(10))
    }

    @Test fun encryptionFailureKeepsOldFile() = runBlocking {
        served = zip("t/a.md" to md("one"))
        val dir = tmp.newFolder(); val r = refs(dir); r.refresh()
        val old = java.io.File(dir, "references.bin").readBytes()
        sealFails = true
        served = zip("t/a.md" to md("two"), "t/b.md" to md("new"))
        val status = r.refresh()
        assertNotNull(status.lastError)
        assertArrayEquals(old, java.io.File(dir, "references.bin").readBytes())
        assertEquals(listOf("one"), r.files().map { it.text })
        assertFalse(java.io.File(dir, "references.bin.tmp").exists())
    }

    @Test fun unconfiguredRefreshDoesNothing() = runBlocking {
        val r = References(tmp.newFolder(), prefs, { now }, { _, _, _ -> error("must not fetch") }, cipher)
        assertNotNull(r.refresh().lastError)
    }

    // ---- ZipDownload against a real local server ----
    private val local = setOf("127.0.0.1", "localhost")

    @Test fun zipDownloadStopsMidStream() = runBlocking {
        TinyHttp { 200 to "" }.use { s ->
            s.binary = ByteArray(100_000)
            assertNull(ZipDownload(local, https = false).fetch(s.base + "/z", emptyMap(), 50_000))
            assertEquals(100_000, ZipDownload(local, https = false).fetch(s.base + "/z", emptyMap(), 200_000)!!.size)
        }
    }

    @Test fun redirectToOtherHostRefused() = runBlocking {
        TinyHttp { 200 to "" }.use { dest ->
            TinyHttp(mapOf("Location" to "http://localhost:${dest.base.substringAfterLast(':')}/z")) { 302 to "" }.use { first ->
                assertNull(ZipDownload(setOf("127.0.0.1"), https = false).fetch(first.base + "/z", emptyMap(), 1000))
                assertTrue(dest.requests.isEmpty())
            }
        }
        // the shipped defaults refuse anything but https GitHub hosts
        TinyHttp(mapOf("Location" to "https://evil.example/z")) { 302 to "" }.use { first ->
            assertNull(ZipDownload(setOf("127.0.0.1"), https = false).fetch(first.base + "/z", emptyMap(), 1000))
        }
        assertNull(ZipDownload().fetch("http://api.github.com/x", emptyMap(), 1000))
    }

    @Test fun authHeaderDroppedOnHostChange() = runBlocking {
        TinyHttp { 200 to "" }.use { dest ->
            dest.binary = "payload".toByteArray()
            TinyHttp(mapOf("Location" to "http://localhost:${dest.base.substringAfterLast(':')}/z")) { 302 to "" }.use { first ->
                val got = ZipDownload(local, https = false).fetch(first.base + "/z?token=SECRET", mapOf("Authorization" to "Bearer t", "Accept" to "x"), 1000)
                assertEquals("payload", got!!.decodeToString())
                assertEquals("Bearer t", first.requests.single().headers["authorization"])
                assertNull(dest.requests.single().headers["authorization"])
                assertEquals("x", dest.requests.single().headers["accept"])
            }
        }
    }

    @Test fun zipDownloadFollowsAtMostThreeRedirects() = runBlocking {
        val headers = mutableMapOf<String, String>()
        TinyHttp(headers) { 302 to "" }.use { loop ->
            headers["Location"] = loop.base + "/again"
            assertNull(ZipDownload(local, https = false).fetch(loop.base + "/z", emptyMap(), 1000))
            assertEquals(4, loop.requests.size) // the first request plus three redirects, then stop
        }
    }
}
