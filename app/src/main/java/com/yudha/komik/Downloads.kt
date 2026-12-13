package com.yudha.komik

import android.net.Uri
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

    private fun root() = File(App.instance.filesDir, "downloads").apply { mkdirs() }
    private fun dir(id: String) = File(root(), id)

    fun idOf(url: String): String? = Regex("""/g/(\d+)""").find(url)?.groupValues?.get(1)

    private fun pageFiles(id: String): List<File> =
        dir(id).listFiles { f -> pageName.matches(f.name) && f.length() > 0 }?.sortedBy { it.name }.orEmpty()

    fun item(id: String): Item? {
        val meta = File(dir(id), "meta.json")
        if (!meta.exists()) return null
        return try {
            val o = JSONObject(meta.readText())
            val coverFile = File(dir(id), "cover.jpg")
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
        root().listFiles { f -> f.isDirectory }.orEmpty()
            .sortedByDescending { File(it, "meta.json").lastModified() }
            .mapNotNull { item(it.name) }

    fun isComplete(id: String) = item(id)?.complete == true
    fun isRunning(id: String) = jobs[id]?.isActive == true

    /** Halaman lokal per nomor halaman (0 = halaman 1). */
    fun localPages(id: String): Map<Int, String> =
        pageFiles(id).associate { (it.name.take(4).toInt() - 1) to Uri.fromFile(it).toString() }

    fun delete(id: String) {
        jobs.remove(id)?.cancel()
        dir(id).deleteRecursively()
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
                val d = dir(id).apply { mkdirs() }
                val urls = src.pages(comic.url)
                if (urls.isEmpty()) throw IOException("Daftar halaman kosong.")
                File(d, "meta.json").writeText(
                    JSONObject()
                        .put("title", comic.title).put("url", comic.url).put("coverUrl", comic.cover)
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
