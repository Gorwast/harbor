package com.markwhite.harbor.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.ArrayDeque

/** Metadata for one firmware web editor mirrored locally for offline use. */
@Serializable
data class OfflineEditor(
    val id: String,
    val name: String,
    val originUrl: String,
    val entryPath: String,
    val savedAt: Long,
    val bytes: Long,
    val fileCount: Int,
)

data class EditorMirrorProgress(
    val editorId: String,
    val fetchedFiles: Int,
    val fetchedBytes: Long,
)

/**
 * Mirrors community FM-1 web editors into app-private storage (`filesDir/editors/<id>/`) so they
 * can be served locally over `https://editors.harbor.local/` when offline.
 *
 * Each editor's directory preserves the remote origin's URL path layout (e.g.
 * `/Felucca/webapp/editor/index.html`), so both relative (`../shared/midi.js`) and root-relative
 * (`/assets/app.js`) imports resolve without rewriting HTML or JS.
 */
class EditorStore(context: Context) {
    private val root = File(context.filesDir, "editors").apply { mkdirs() }
    private val indexFile = File(root, "index.json")
    private val json = Json { ignoreUnknownKeys = true }

    private val _saved = MutableStateFlow(loadIndex())
    val saved: StateFlow<List<OfflineEditor>> = _saved

    private val _mirroring = MutableStateFlow<Map<String, EditorMirrorProgress>>(emptyMap())
    val mirroring: StateFlow<Map<String, EditorMirrorProgress>> = _mirroring

    private fun loadIndex(): List<OfflineEditor> = runCatching {
        json.decodeFromString(ListSerializer(OfflineEditor.serializer()), indexFile.readText())
    }.getOrDefault(emptyList()).filter { editorDir(it.id).isDirectory }

    @Synchronized
    private fun saveIndex(list: List<OfflineEditor>) {
        val tmp = File(root, "index.json.tmp")
        tmp.writeText(json.encodeToString(ListSerializer(OfflineEditor.serializer()), list))
        if (!tmp.renameTo(indexFile)) throw IOException("could not update the offline editor index")
        _saved.value = list
    }

    fun editorDir(id: String): File = File(root, safeId(id))

    fun find(id: String): OfflineEditor? = _saved.value.firstOrNull { it.id == id }

    fun isSaved(id: String): Boolean = find(id) != null

    /** Local HTTPS URL for serving a mirrored editor via WebViewAssetLoader. */
    fun localEntryUrl(editor: OfflineEditor): String {
        val path = editor.entryPath.trimStart('/')
        return "https://$LOCAL_HOST/$path"
    }

    /** Resolve a local file inside [id]'s mirror for a request path (with safe directory traversal guard). */
    fun resolveFile(id: String, rawPath: String): File? {
        val dir = editorDir(id)
        if (!dir.isDirectory) return null
        val rel = normalizeLocalPath(rawPath)
        val candidate = File(dir, rel)
        val canonicalDir = runCatching { dir.canonicalPath }.getOrNull() ?: return null
        val canonicalFile = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
        if (!canonicalFile.startsWith(canonicalDir + File.separator) && canonicalFile != canonicalDir) return null
        if (candidate.isFile) return candidate
        val withIndex = File(candidate, "index.html")
        if (withIndex.isFile) return withIndex
        return null
    }

    /**
     * Download [entryUrl] and its same-origin static assets (HTML/CSS/JS/images/JSON/WASM) into
     * `filesDir/editors/<id>/` atomically.
     */
    suspend fun saveOffline(
        id: String,
        name: String,
        entryUrl: String,
        onProgress: ((EditorMirrorProgress) -> Unit)? = null,
    ): OfflineEditor = withContext(Dispatchers.IO) {
        val startUri = URI(entryUrl)
        val origin = "${startUri.scheme}://${startUri.authority}"
        val safe = safeId(id)
        val tmpDir = File(root, "$safe.tmp")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        val visited = HashSet<String>()
        val queue = ArrayDeque<URI>()
        queue.add(stripFragmentAndQuery(startUri))

        var fileCount = 0
        var totalBytes = 0L

        try {
            while (queue.isNotEmpty() && fileCount < MAX_FILES && totalBytes < MAX_BYTES) {
                val uri = queue.removeFirst()
                val key = uri.toString()
                if (!visited.add(key)) continue
                if (!sameOrigin(startUri, uri)) continue

                val fetched = fetchUrl(uri.toString()) ?: continue
                if (totalBytes + fetched.bytes.size > MAX_BYTES) continue

                val localRel = normalizeLocalPath(uri.path.orEmpty().ifBlank { "/" })
                val outFile = File(tmpDir, localRel)
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(fetched.bytes)

                fileCount++
                totalBytes += fetched.bytes.size
                val prog = EditorMirrorProgress(id, fileCount, totalBytes)
                _mirroring.value = _mirroring.value + (id to prog)
                onProgress?.invoke(prog)

                // Crawl static references from HTML, CSS, and JS files.
                val mime = (fetched.contentType ?: guessMimeType(localRel)).lowercase()
                if (mime.contains("html") || mime.contains("css") || mime.contains("javascript") || localRel.endsWith(".mjs")) {
                    val text = fetched.bytes.toString(Charsets.UTF_8)
                    val refs = when {
                        mime.contains("html") -> extractHtmlRefs(text)
                        mime.contains("css") -> extractCssRefs(text)
                        else -> extractJsRefs(text)
                    }
                    for (ref in refs) {
                        val resolved = resolveRef(uri, ref) ?: continue
                        if (sameOrigin(startUri, resolved) && !visited.contains(resolved.toString())) {
                            queue.add(resolved)
                        }
                    }
                }
            }

            if (fileCount == 0) throw IOException("Could not download editor from $entryUrl")

            val finalDir = editorDir(id)
            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!tmpDir.renameTo(finalDir)) {
                tmpDir.copyRecursively(finalDir, overwrite = true)
                tmpDir.deleteRecursively()
            }

            val entryPath = normalizeLocalPath(startUri.path.orEmpty().ifBlank { "/" })
            val meta = OfflineEditor(
                id = id,
                name = name,
                originUrl = origin,
                entryPath = entryPath,
                savedAt = System.currentTimeMillis(),
                bytes = totalBytes,
                fileCount = fileCount,
            )
            saveIndex(_saved.value.filterNot { it.id == id } + meta)
            meta
        } catch (t: Throwable) {
            tmpDir.deleteRecursively()
            throw t
        } finally {
            _mirroring.value = _mirroring.value - id
        }
    }

    /**
     * Save a dynamically fetched runtime asset into an already-mirrored editor so lazy-loaded JS
     * chunks, presets, or WASM files also work offline next time.
     */
    fun captureRuntimeAsset(id: String, urlPath: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) return
        val existing = find(id) ?: return
        val dir = editorDir(id)
        if (!dir.isDirectory) return
        val rel = normalizeLocalPath(urlPath)
        val out = File(dir, rel)
        val canonicalDir = runCatching { dir.canonicalPath }.getOrNull() ?: return
        val canonicalOut = runCatching { out.canonicalPath }.getOrNull() ?: return
        if (!canonicalOut.startsWith(canonicalDir + File.separator)) return
        if (out.isFile && out.length() == bytes.size.toLong()) return
        runCatching {
            val prevSize = if (out.isFile) out.length() else 0L
            val isNew = !out.isFile
            out.parentFile?.mkdirs()
            out.writeBytes(bytes)
            val updated = existing.copy(
                bytes = (existing.bytes - prevSize + bytes.size).coerceAtLeast(0L),
                fileCount = existing.fileCount + if (isNew) 1 else 0,
            )
            saveIndex(_saved.value.map { if (it.id == id) updated else it })
        }
    }

    fun delete(id: String) {
        editorDir(id).deleteRecursively()
        saveIndex(_saved.value.filterNot { it.id == id })
    }

    fun clearAll() {
        for (e in _saved.value) editorDir(e.id).deleteRecursively()
        saveIndex(emptyList())
    }

    fun diskBytes(): Long = _saved.value.sumOf { it.bytes }

    private data class Fetched(val bytes: ByteArray, val contentType: String?)

    private fun fetchUrl(urlStr: String): Fetched? = runCatching {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", Catalog.USER_AGENT)
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            return null
        }
        val ct = conn.contentType
        val out = ByteArrayOutputStream()
        conn.inputStream.use { inp ->
            val buf = ByteArray(16_384)
            var total = 0
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                total += n
                if (total > 8 * 1024 * 1024) break
                out.write(buf, 0, n)
            }
        }
        conn.disconnect()
        Fetched(out.toByteArray(), ct)
    }.getOrNull()

    companion object {
        const val LOCAL_HOST = "editors.harbor.local"
        private const val MAX_FILES = 250
        private const val MAX_BYTES = 25L * 1024L * 1024L

        private val HTML_ATTR = Regex("""(?:src|href)\s*=\s*["']([^"'#?][^"']*)["']""", RegexOption.IGNORE_CASE)
        private val CSS_URL = Regex("""url\(\s*["']?([^"')]+)["']?\s*\)""", RegexOption.IGNORE_CASE)
        private val JS_IMPORT = Regex("""(?:from\s+|import\s*\(\s*)["'](\.{1,2}/[^"']+|/[^"']+)["']""")

        fun safeId(id: String): String =
            id.lowercase().replace(Regex("[^a-z0-9._-]+"), "_").ifBlank { "editor" }

        /** Map a URL path like `/Felucca/webapp/editor/` to `Felucca/webapp/editor/index.html`. */
        fun normalizeLocalPath(rawPath: String): String {
            val clean = rawPath.substringBefore('?').substringBefore('#').trimStart('/')
            return when {
                clean.isEmpty() -> "index.html"
                clean.endsWith("/") -> "${clean}index.html"
                !clean.substringAfterLast('/').contains('.') -> "$clean/index.html"
                else -> clean
            }
        }

        fun extractHtmlRefs(html: String): List<String> =
            HTML_ATTR.findAll(html).map { it.groupValues[1].trim() }.filter(::isCrawlableRef).toList()

        fun extractCssRefs(css: String): List<String> =
            CSS_URL.findAll(css).map { it.groupValues[1].trim() }.filter(::isCrawlableRef).toList()

        fun extractJsRefs(js: String): List<String> =
            JS_IMPORT.findAll(js).map { it.groupValues[1].trim() }.filter(::isCrawlableRef).toList()

        private fun isCrawlableRef(ref: String): Boolean {
            if (ref.isBlank()) return false
            val lo = ref.lowercase()
            if (lo.startsWith("data:") || lo.startsWith("blob:") || lo.startsWith("javascript:") || lo.startsWith("mailto:") || lo.startsWith("#")) {
                return false
            }
            return true
        }

        fun resolveRef(base: URI, ref: String): URI? = runCatching {
            val resolved = base.resolve(ref)
            if (resolved.scheme != "http" && resolved.scheme != "https") return null
            stripFragmentAndQuery(resolved)
        }.getOrNull()

        private fun stripFragmentAndQuery(uri: URI): URI =
            URI(uri.scheme, uri.authority, uri.path.orEmpty().ifBlank { "/" }, null, null)

        fun sameOrigin(a: URI, b: URI): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) && a.authority.equals(b.authority, ignoreCase = true)

        fun guessMimeType(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "wasm" -> "application/wasm"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }

        /** Heuristic check for firmware installer/flasher URLs that warrant a warning on physical FM-1. */
        fun isInstallerUrl(url: String): Boolean {
            val lo = url.lowercase()
            return lo.contains("/installer") ||
                lo.contains("/install/") ||
                lo.contains("index_pkg") ||
                lo.contains("/flash") ||
                lo.contains("/rescue")
        }
    }
}
