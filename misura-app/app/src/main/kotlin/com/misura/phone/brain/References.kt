package com.misura.phone.brain

import android.content.SharedPreferences
import com.misura.phone.store.StorageCipher
import com.misura.phone.store.privateString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.coroutines.resume

/** Keys in the "brain" prefs. The token is stored only through putSecret. */
const val REF_REPO = "ref_repo"
const val REF_BRANCH = "ref_branch"
const val REF_TOKEN = "ref_token"

private const val FILE_MAX = 64 * 1024
private const val TEXT_MAX = 2 * 1024 * 1024 // UTF-8 bytes
private const val ENTRIES_MAX = 20_000 // zip entries scanned
private const val FILES_MAX = 2_000 // Markdown files kept
const val REF_DOWNLOAD_MAX = 20 * 1024 * 1024
private const val INFLATE_MAX = 256L * 1024 * 1024 // every byte the zip unpacks to, skipped entries included
private const val STALE_MS = 30 * 60_000L
private const val DAY_MS = 86_400_000L

private fun dayAge(at: Long, now: Long): String {
    val days = ((now - at) / DAY_MS).coerceAtLeast(0)
    return when { days == 0L -> "today"; days == 1L -> "yesterday"; days < 60 -> "$days days ago"; else -> "${days / 30} months ago" }
}

/** Age of a moment with a real time of day: hours under a day, else days. */
fun ageWords(at: Long, now: Long): String {
    val hours = ((now - at) / 3_600_000L).coerceAtLeast(0)
    return when { hours < 1 -> "just now"; hours < 24 -> "$hours h ago"; else -> dayAge(at, now) }
}

@Serializable data class RefFile(val path: String, val text: String, val sha: String, val changedAt: Long?)
data class RefStatus(val files: Int, val lastOk: Long?, val lastError: String?)
@Serializable private data class Stored(val files: List<RefFile>, val lastOk: Long?)

/**
 * The owner's own Markdown files from a private GitHub repo, read-only: one zip download, kept as one sealed file (`references.bin`).
 * Only `*.md` up to 64 KB, nothing under a dot folder or `archive/`, at most 2 MB of text. Any failure keeps the last good copy.
 * Misura never writes to the repo; a turn never waits for a refresh.
 */
class References(
    private val dir: File,
    private val prefs: SharedPreferences,
    private val clock: () -> Long,
    private val fetch: suspend (url: String, headers: Map<String, String>, maxBytes: Int) -> ByteArray?,
    private val cipher: StorageCipher = StorageCipher.shared,
) {
    private val lock = Mutex()
    private val running = AtomicBoolean()
    private val json = Json { ignoreUnknownKeys = true }
    private val target get() = File(dir, "references.bin")
    @Volatile private var cache: Stored? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastAttempt = 0L

    private fun stored(): Stored = cache ?: synchronized(this) {
        cache ?: run {
            val loaded = runCatching {
                val sealed = target.takeIf { it.isFile }?.readBytes() ?: return@runCatching null
                val plain = cipher.decrypt(sealed) ?: return@runCatching null
                json.decodeFromString(Stored.serializer(), plain.decodeToString())
            }.getOrNull() ?: Stored(emptyList(), null)
            loaded.also { cache = it }
        }
    }

    fun files(): List<RefFile> = stored().files
    fun status(): RefStatus = stored().let { RefStatus(it.files.size, it.lastOk, lastError) }

    /** Starts a refresh in the background when the last one is over 30 minutes old; one at a time. */
    fun refreshIfStale(scope: CoroutineScope) {
        if (prefs.getString(REF_REPO, null).isNullOrBlank() || running.get()) return
        if (clock() - maxOf(lastAttempt, stored().lastOk ?: 0L) <= STALE_MS) return
        scope.launch { refresh() }
    }

    suspend fun refresh(): RefStatus {
        if (!running.compareAndSet(false, true)) return status()
        try {
            lock.withLock { run() }
        } finally { running.set(false) }
        return status()
    }

    private suspend fun run() {
        lastAttempt = clock()
        File(dir, "references.zip.tmp").delete() // left by an earlier build that wrote the archive to disk
        val repo = prefs.getString(REF_REPO, null)?.trim().orEmpty()
        val branch = prefs.getString(REF_BRANCH, null)?.trim().orEmpty().ifEmpty { "main" }
        val token = prefs.privateString(REF_TOKEN, cipher)?.trim().orEmpty()
        if (!REPO.matches(repo) || !BRANCH.matches(branch) || token.isEmpty()) { lastError = "not set up: needs repo, branch and token"; return }
        val bytes = try {
            fetch("https://api.github.com/repos/$repo/zipball/$branch", mapOf("Authorization" to "Bearer $token", "Accept" to "application/vnd.github+json"), REF_DOWNLOAD_MAX)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (bytes == null) { lastError = "download failed"; return }
        if (bytes.size > REF_DOWNLOAD_MAX) { lastError = "download over the 20 MB limit"; return }
        val unpacked = try { unpack(bytes) } catch (e: Refused) { lastError = e.message; return } catch (_: Exception) { null }
        if (unpacked == null) { lastError = "not a readable or complete zip"; return }
        val before = stored()
        val old = before.files.associateBy { it.path }
        val first = before.lastOk == null
        val now = clock()
        val files = unpacked.files.map { (path, text) ->
            val sha = sha256(text)
            val prev = old[path]
            RefFile(path, text, sha, if (prev != null && prev.sha == sha) prev.changedAt else if (first) null else now)
        }
        val next = Stored(files, now)
        if (!write(next)) { lastError = "could not store securely; kept the last copy"; return }
        cache = next
        lastError = if (unpacked.hitTextCap) "stopped at 2 MB of text: ${files.size} files kept" else null
    }

    private fun write(value: Stored): Boolean {
        val tmp = File(dir, "references.bin.tmp")
        return try {
            val sealed = cipher.encryptStrict(json.encodeToString(Stored.serializer(), value).toByteArray(Charsets.UTF_8)) ?: return false
            dir.mkdirs()
            tmp.writeBytes(sealed)
            // Atomic or nothing: a non-atomic replace could lose the old file on a failure half-way.
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: Exception) { false } finally { if (tmp.exists()) tmp.delete() }
    }

    private class Unpacked(val files: List<Pair<String, String>>, val hitTextCap: Boolean)
    private class Refused(message: String) : Exception(message)

    /**
     * Walks the downloaded bytes in memory (never written to disk: the repo text must only ever rest sealed) with [ZipInputStream], through
     * EVERY entry to the end, so each entry's CRC and size are verified; past a cap an entry is drained, not kept. A bad entry throws
     * (no copy is published). Completeness: the end-of-central-directory record must exist and state exactly the entries seen.
     * Only the first 64 KB + 1 of a candidate is kept; all reading stops at [INFLATE_MAX]; too many entries or files = refused.
     */
    private fun unpack(zip: ByteArray): Unpacked {
        val out = mutableListOf<Pair<String, String>>()
        var total = 0
        var inflated = 0L
        var capped = false
        var scanned = 0
        var wrapper: String? = null
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            val buffer = ByteArray(8192)
            while (true) {
                val entry = z.nextEntry ?: break
                if (++scanned > ENTRIES_MAX) throw Refused("zip has over $ENTRIES_MAX entries")
                val first = entry.name.takeIf { cleanPath(it) }?.split('/')?.first()
                if (wrapper == null) wrapper = first
                val path = if (entry.isDirectory || first == null || first != wrapper) null else wanted(entry.name)
                val keep = path != null && !capped
                val body = ByteArrayOutputStream()
                var tooBig = false
                while (true) {
                    val n = z.read(buffer)
                    if (n < 0) break
                    inflated += n
                    require(inflated <= INFLATE_MAX) { "zip unpacks too large" }
                    if (keep && !tooBig) { body.write(buffer, 0, n); if (body.size() > FILE_MAX) { tooBig = true; body.reset() } }
                }
                z.closeEntry()
                if (!keep || tooBig) continue
                val raw = body.toByteArray()
                if (raw.any { it == 0.toByte() }) continue
                if (total + raw.size > TEXT_MAX) { capped = true; continue } // the rest is still read to the end and checked
                if (out.size >= FILES_MAX) throw Refused("over $FILES_MAX Markdown files")
                total += raw.size
                out += path!! to raw.toString(Charsets.UTF_8)
            }
        }
        require(scanned > 0) { "no entries: not a zip" }
        require(declaredEntries(zip) == scanned) { "zip is incomplete" }
        return Unpacked(out, capped)
    }

    /**
     * Entry count from the archive's own end-of-central-directory record, or -1. A candidate (scanned backwards from the end) counts only if
     * it ends exactly at the end of the download, its directory (offset + size) sits right before it and starts with the central-directory
     * signature: so an end record inside an entry's data (a nested zip) cannot vouch for a truncated download. Zip64 is refused.
     */
    private fun declaredEntries(z: ByteArray): Int {
        fun u16(o: Int) = (z[o].toInt() and 0xff) or ((z[o + 1].toInt() and 0xff) shl 8)
        fun u32(o: Int) = u16(o).toLong() or (u16(o + 2).toLong() shl 16)
        fun sig(o: Int, a: Int, b: Int) = z[o] == 0x50.toByte() && z[o + 1] == 0x4b.toByte() && z[o + 2] == a.toByte() && z[o + 3] == b.toByte()
        var i = z.size - 22
        val lowest = maxOf(0, z.size - 22 - 65535)
        while (i >= lowest) {
            if (sig(i, 5, 6) && i + 22 + u16(i + 20) == z.size) {
                val count = u16(i + 10)
                val dirAt = u32(i + 16)
                if (count != 0xFFFF && dirAt + u32(i + 12) == i.toLong() && dirAt + 4 <= z.size && sig(dirAt.toInt(), 1, 2)) return count
            }
            i--
        }
        return -1
    }

    /** No empty, `.` or `..` segment and no leading slash (one trailing slash for a folder is fine). */
    private fun cleanPath(name: String): Boolean {
        val n = name.replace('\\', '/')
        if (n.startsWith("/")) return false
        val parts = n.removeSuffix("/").split('/')
        return parts.all { it.isNotEmpty() && it != "." && it != ".." }
    }

    /** The path inside the repo (the zip's wrapper folder dropped), or null for anything that is not a plain Markdown file to read. */
    private fun wanted(name: String): String? {
        if (!cleanPath(name)) return null
        val parts = name.replace('\\', '/').split('/')
        if (parts.size < 2) return null
        val wrapper = parts.first()
        if (wrapper.startsWith(".") || wrapper.equals("archive", ignoreCase = true)) return null
        val inner = parts.drop(1)
        if (inner.any { it.startsWith(".") } || inner.dropLast(1).any { it.equals("archive", ignoreCase = true) }) return null
        if (!inner.last().endsWith(".md", ignoreCase = true)) return null
        return inner.joinToString("/")
    }

    /** The top-level `MEMORY.md`, else `README.md`, else `index.md` (any case) cut to [max] characters, else the file paths, one per line; null = nothing synced. */
    fun indexHead(max: Int): String? {
        val all = files()
        if (all.isEmpty()) return null
        for (name in listOf("MEMORY.md", "README.md", "index.md")) {
            all.firstOrNull { '/' !in it.path && it.path.equals(name, ignoreCase = true) }?.let { return it.text.take(max) }
        }
        val sb = StringBuilder()
        for (f in all.sortedBy { it.path }) {
            val add = (if (sb.isEmpty()) "" else "\n") + f.path
            if (sb.length + add.length > max) break
            sb.append(add)
        }
        return sb.toString().ifEmpty { null }
    }

    /**
     * "just now", "3 h ago" (under a day, from when the phone first saw the file change), "today", "yesterday", "12 days ago", "3 months ago":
     * a `modified:` date has no time of day, so it is read in days only; null = unknown.
     */
    fun ageOf(f: RefFile): String? {
        frontmatterModified(f.text)?.let { return dayAge(it, clock()) }
        val at = f.changedAt ?: return null
        return ageWords(at, clock())
    }

    /**
     * Line rules, no YAML library. Frontmatter = line 1 `---` to the next line that is exactly `---`. `modified:` counts at column 0, or
     * inside a column-0 `metadata:` block at exactly the indent of the block's first line (deeper lines are ignored: block scalars, nested
     * maps). The value must be an ISO date or date-time, else null. Known gap: a multi-line quoted scalar inside `metadata:` whose
     * continuation line sits at the child indent and starts with `modified:`.
     */
    private fun frontmatterModified(text: String): Long? {
        val lines = text.lines()
        if (lines.firstOrNull()?.trimEnd() != "---") return null
        val end = lines.drop(1).indexOfFirst { it.trimEnd() == "---" }
        if (end < 0) return null
        var inMetadata = false
        var childIndent = -1
        for (line in lines.subList(1, end + 1)) {
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            val indent = line.length - line.trimStart().length
            if (indent == 0) {
                inMetadata = METADATA.matches(line); childIndent = -1
                if (line.startsWith("modified:")) return parseDate(line)
                continue
            }
            if (!inMetadata) continue
            if (childIndent < 0) childIndent = indent
            if (indent == childIndent && line.trim().startsWith("modified:")) return parseDate(line.trim())
        }
        return null
    }

    private fun parseDate(line: String): Long? = MODIFIED.matchEntire(line)?.groupValues?.get(1)
        ?.let { runCatching { LocalDate.parse(it).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull() }

    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private companion object {
        val REPO = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        val BRANCH = Regex("[A-Za-z0-9._/-]+")
        val MODIFIED = Regex("""modified:\s*["']?(\d{4}-\d{2}-\d{2})(?:[T ][^"'#]*)?["']?\s*(?:#.*)?""")
        val METADATA = Regex("""metadata:\s*(?:#.*)?""")
    }
}

/**
 * A dedicated zip download, separate from [http]: streams and stops past `maxBytes`; follows at most 3 redirects and only to
 * https hosts in [allowedHosts]; drops the Authorization header the moment the host changes. Returns null on any refusal or failure.
 * The URL (it can carry a query) and the headers are never logged. [https] = false is for tests against a local server only.
 */
class ZipDownload(
    private val allowedHosts: Set<String> = setOf("api.github.com", "codeload.github.com"),
    private val https: Boolean = true,
    private val timeoutMs: Int = 30_000,
) {
    suspend fun fetch(url: String, headers: Map<String, String>, maxBytes: Int): ByteArray? = suspendCancellableCoroutine { cont ->
        val open = AtomicReference<HttpURLConnection?>()
        cont.invokeOnCancellation { runCatching { open.get()?.disconnect() } }
        thread(isDaemon = true, name = "misura-zip") {
            val result = try { download(url, headers, maxBytes, open) } catch (_: Exception) { null }
            if (cont.isActive) cont.resume(result)
        }
    }

    private fun ok(u: URL) = u.host in allowedHosts && (u.protocol == "https" || (!https && u.protocol == "http"))

    private fun download(start: String, startHeaders: Map<String, String>, maxBytes: Int, open: AtomicReference<HttpURLConnection?>): ByteArray? {
        var current = URL(start)
        var headers = startHeaders
        if (!ok(current)) return null
        for (hop in 0..MAX_REDIRECTS) {
            val conn = current.openConnection() as HttpURLConnection
            open.set(conn)
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = timeoutMs; conn.readTimeout = timeoutMs
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                val code = conn.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val next = URL(current, conn.getHeaderField("Location") ?: return null)
                    if (!ok(next)) return null
                    if (next.host != current.host) headers = headers.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                    current = next
                    continue
                }
                if (code != 200) return null
                if (conn.contentLengthLong > maxBytes) return null
                return conn.inputStream.use { readCapped(it, maxBytes) }
            } finally { conn.disconnect() }
        }
        return null
    }

    private fun readCapped(input: InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > max) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private companion object { const val MAX_REDIRECTS = 3 }
}
