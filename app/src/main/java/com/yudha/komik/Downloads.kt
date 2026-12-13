package com.yudha.komik

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Unduh galeri untuk dibaca offline.
 * Disimpan di penyimpanan internal aplikasi: files/downloads/<id>/0001.jpg, 0002.jpg, ..., cover.jpg, meta.json
 * Halaman diunduh SATU PER SATU (tidak bersamaan) supaya tidak memicu blokir server.
 */
object Downloads {
    data class Item(
        val id: String, val title: String, val url: String, val cover: String,
        val total: Int, val done: Int, val lang: String
    ) {
        val complete get() = total > 0 && done >= total
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val pageName = Regex("""^\d{4}\.\w+$""")

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    private fun notifyChanged() = main.post { listeners.forEach { it() } }

    /** Folder umum: Download/NHENTAI (Android 11+). File .nomedia supaya halaman tidak muncul di Galeri. */
    private fun publicRoot(): File? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val r = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "NHENTAI")
            r.mkdirs()
            val nomedia = File(r, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
            r.takeIf { it.isDirectory }
        } catch (e: Exception) {
            null
        }
    }

    /** Lokasi lama (versi sebelumnya), tetap dibaca supaya unduhan lama tidak hilang. */
    private fun internalRoot() = File(App.instance.filesDir, "downloads").apply { mkdirs() }

    private val dirCache = ConcurrentHashMap<String, File>()

    private fun allDirs(): List<File> =
        listOfNotNull(publicRoot(), internalRoot()).flatMap { it.listFiles { f -> f.isDirectory }.orEmpty().toList() }

    private fun readId(d: File): String? {
        val fromMeta = runCatching { JSONObject(File(d, "meta.json").readText()).optString("id") }.getOrNull()
        return fromMeta?.ifBlank { null } ?: d.name.takeIf { n -> n.isNotEmpty() && n.all { it.isDigit() } }
    }

    private fun dir(id: String): File? {
        dirCache[id]?.let { if (File(it, "meta.json").exists()) return it }
        return allDirs().firstOrNull { readId(it) == id }?.also { dirCache[id] = it }
    }

    /** Nama folder = judul komik (karakter yang tidak boleh dipakai di nama file dibuang). */
    private fun safeName(title: String) = title
        .replace(Regex("""[\\/:*?"<>|#%\u0000-\u001F]"""), " ")
        .replace(Regex("""\s+"""), " ").trim().take(120).trimEnd('.', ' ')

    private fun newDir(id: String, title: String): File {
        val root = publicRoot() ?: internalRoot()
        val base = safeName(title).ifBlank { id }
        var d = File(root, base)
        if (d.exists() && readId(d) != id) d = File(root, "$base ($id)")
        d.mkdirs()
        if (!d.isDirectory) { // folder umum tidak bisa ditulis -> pakai penyimpanan internal
            d = File(internalRoot(), id).apply { mkdirs() }
        }
        dirCache[id] = d
        return d
    }

    /** Lokasi folder untuk ditampilkan, mis. "Download/NHENTAI/Judul". */
    fun folderLabel(id: String): String {
        val d = dir(id) ?: return "-"
        val pub = publicRoot()
        return if (pub != null && d.parentFile == pub) "Download/NHENTAI/${d.name}" else "Penyimpanan aplikasi"
    }

    fun idOf(url: String): String? = Regex("""/g/(\d+)""").find(url)?.groupValues?.get(1)

    private fun pageFiles(id: String): List<File> =
        dir(id)?.listFiles { f -> pageName.matches(f.name) && f.length() > 0 }?.sortedBy { it.name }.orEmpty()

    fun item(id: String): Item? {
        val d = dir(id) ?: return null
        val meta = File(d, "meta.json")
        if (!meta.exists()) return null
        return try {
            val o = JSONObject(meta.readText())
            val coverFile = File(d, "cover.jpg")
            Item(
                id, o.optString("title"), o.optString("url"),
                if (coverFile.exists()) Uri.fromFile(coverFile).toString() else o.optString("coverUrl"),
                o.optInt("total"), pageFiles(id).size, o.optString("lang", "english")
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Semua unduhan, yang terbaru di atas. */
    fun list(): List<Item> =
        allDirs().sortedByDescending { File(it, "meta.json").lastModified() }
            .mapNotNull { d -> readId(d)?.also { dirCache[it] = d } }
            .distinct()
            .mapNotNull { item(it) }

    fun isComplete(id: String) = item(id)?.complete == true
    fun isRunning(id: String) = jobs[id]?.isActive == true

    /** Halaman lokal per nomor halaman (0 = halaman 1). */
    fun localPages(id: String): Map<Int, String> =
        pageFiles(id).associate { (it.name.take(4).toInt() - 1) to Uri.fromFile(it).toString() }

    fun delete(id: String) {
        jobs.remove(id)?.cancel()
        dir(id)?.deleteRecursively()
        dirCache.remove(id)
        notifyChanged()
    }

    fun stop(id: String) {
        jobs.remove(id)?.cancel()
        notifyChanged()
    }

    /** Mulai/lanjutkan unduhan. Halaman yang sudah ada dilewati. */
    fun start(comic: Comic, src: Source, lang: String, onError: (String) -> Unit = {}) {
        val id = idOf(comic.url) ?: return
        if (isRunning(id)) return
        jobs[id] = scope.launch {
            try {
                val d = dir(id) ?: newDir(id, comic.title)
                val urls = src.pages(comic.url)
                if (urls.isEmpty()) throw IOException("Daftar halaman kosong.")
                File(d, "meta.json").writeText(
                    JSONObject()
                        .put("id", id).put("title", comic.title).put("url", comic.url).put("coverUrl", comic.cover)
                        .put("total", urls.size).put("lang", lang)
                        .toString()
                )
                notifyChanged()
                val cover = File(d, "cover.jpg")
                if (!cover.exists() && comic.cover.startsWith("http")) {
                    runCatching { fetch(comic.cover, cover) }
                }
                for ((i, u) in urls.withIndex()) {
                    ensureActive()
                    val ext = u.substringAfterLast('.', "jpg").substringBefore('?').take(4).ifBlank { "jpg" }
                    val f = File(d, "%04d.%s".format(i + 1, ext))
                    if (f.exists() && f.length() > 0) continue
                    var ok = false
                    for (attempt in 1..3) {
                        ensureActive()
                        try {
                            fetch(u, f)
                            ok = true
                            break
                        } catch (e: IOException) {
                            delay(1500L * attempt) // tunggu sebentar sebelum mencoba lagi
                        }
                    }
                    if (!ok) throw IOException("Halaman ${i + 1} gagal diunduh. Ketuk Lanjutkan untuk mencoba lagi.")
                    notifyChanged()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.toString()) }
            } finally {
                jobs.remove(id)
                notifyChanged()
            }
        }
        notifyChanged()
    }

    private fun fetch(url: String, target: File) {
        Net.imageClient.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Kode ${r.code}")
            val body = r.body ?: throw IOException("Kosong")
            val tmp = File(target.path + ".part")
            body.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.renameTo(target)) throw IOException("Gagal menyimpan")
        }
    }
}
