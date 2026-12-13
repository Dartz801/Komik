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
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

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

    /** Progres yang sedang berjalan, untuk bar persen di layar. */
    data class Status(
        val phase: String, val percent: Int, val bytes: Long = 0, val totalBytes: Long = 0,
        val speed: Long = 0 // byte per detik
    ) {
        val text: String
            get() {
                val spd = if (speed > 0) " · ${mb(speed)} MB/s" else ""
                return if (totalBytes > 0) "$phase $percent% (${mb(bytes)}/${mb(totalBytes)} MB)$spd"
                else if (bytes > 0) "$phase ${mb(bytes)} MB$spd" else "$phase $percent%"
            }
    }

    private fun mb(b: Long) = String.format("%.1f", b / 1048576.0)
    private val status = ConcurrentHashMap<String, Status>()
    fun status(id: String): Status? = status[id]

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val pageName = Regex("""^\d{4}\.\w+$""")

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)
    @Volatile private var notifyPending = false

    /** Gabungkan banyak perubahan jadi paling banyak ~4x per detik supaya layar tidak berat. */
    private fun notifyChanged() {
        if (notifyPending) return
        notifyPending = true
        main.postDelayed({
            notifyPending = false
            listeners.forEach { it() }
        }, 250)
    }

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

    @Volatile private var scanned = false

    /** Pindai folder unduhan sekali saja, lalu pakai daftar di memori (bukan baca disk tiap kali). */
    private fun scanAll() {
        allDirs().forEach { d -> readId(d)?.let { dirCache.putIfAbsent(it, d) } }
        scanned = true
    }

    private fun dir(id: String): File? {
        dirCache[id]?.let { return it }
        if (scanned) return null
        synchronized(this) { if (!scanned) scanAll() }
        return dirCache[id]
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

    private val itemCache = ConcurrentHashMap<String, Pair<Long, Item>>()

    fun item(id: String): Item? {
        val now = System.currentTimeMillis()
        itemCache[id]?.let { (t, it) -> if (now - t < 1500) return it }
        val fresh = readItem(id)
        if (fresh != null) itemCache[id] = now to fresh else itemCache.remove(id)
        return fresh
    }

    private fun readItem(id: String): Item? {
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
        allDirs().also { scanned = true }.sortedByDescending { File(it, "meta.json").lastModified() }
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
        itemCache.remove(id)
        notifyChanged()
    }

    /** Galeri yang sedang diunduh. */
    fun activeIds(): List<String> = jobs.filterValues { it.isActive }.keys.toList()

    fun stopAll() {
        jobs.keys.toList().forEach { stop(it) }
    }

    fun stop(id: String) {
        jobs.remove(id)?.cancel()
        status.remove(id)
        notifyChanged()
    }

    /** Mulai/lanjutkan unduhan. Halaman yang sudah ada dilewati. */
    fun start(comic: Comic, src: Source, lang: String, onError: (String) -> Unit = {}) {
        val id = idOf(comic.url) ?: return
        if (isRunning(id)) return
        jobs[id] = scope.launch {
            try {
                itemCache.remove(id)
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
                // 1) Cara utama: ZIP resmi dari situs (lebih cepat), lalu ekstrak dan hapus ZIP
                var zipOk = false
                if (src is Nhentai && Prefs.apiKey.isNotBlank() && pageFiles(id).isEmpty()) {
                    try {
                        zipDownload(id, d, comic.url, src)
                        zipOk = true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        File(d, "$id.zip.part").delete()
                        File(d, "$id.zip").delete()
                        main.post { onError("ZIP gagal (${e.message}). Beralih ke unduh per halaman.") }
                    }
                }
                // 2) Cadangan: unduh per halaman (melewati halaman yang sudah ada)
                if (!zipOk) for ((i, u) in urls.withIndex()) {
                    ensureActive()
                    val ext = u.substringAfterLast('.', "jpg").substringBefore('?').take(4).ifBlank { "jpg" }
                    val f = File(d, "%04d.%s".format(i + 1, ext))
                    val prefix = "%04d.".format(i + 1)
                    if (d.listFiles { x -> x.name.startsWith(prefix) && pageName.matches(x.name) && x.length() > 0 }
                            ?.isNotEmpty() == true
                    ) continue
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
                    status[id] = Status("Mengunduh", ((i + 1) * 100) / urls.size)
                    notifyChanged()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.toString()) }
            } finally {
                jobs.remove(id)
                status.remove(id)
                notifyChanged()
            }
        }
        notifyChanged()
        DownloadService.ensureStarted(App.instance) // tetap jalan di latar belakang
    }

    private val zipClient get() = Net.downloadClient
    private val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp")

    /** Unduh ZIP resmi dengan progres persen, ekstrak ke folder judul, lalu hapus ZIP-nya. */
    private suspend fun zipDownload(id: String, d: File, galleryUrl: String, src: Nhentai) {
        status[id] = Status("Menyiapkan ZIP", 0)
        notifyChanged()
        val zurl = src.zipUrl(galleryUrl)
        val part = File(d, "$id.zip.part")
        val zip = File(d, "$id.zip")
        part.delete()

        // Link ZIP sudah ditandatangani situs; API key hanya dikirim ulang bila diminta dan host-nya milik situs.
        var req = Request.Builder().url(zurl).header("User-Agent", Net.UA).build()
        var resp = zipClient.newCall(req).execute()
        val host = req.url.host
        if ((resp.code == 401 || resp.code == 403) && host.endsWith("nhentai.net")) {
            resp.close()
            val key = Prefs.apiKey.trim()
            req = req.newBuilder().header("Authorization", if (key.startsWith("nhk_")) "Key $key" else "User $key").build()
            resp = zipClient.newCall(req).execute()
        }
        resp.use { r ->
            if (!r.isSuccessful) throw IOException("kode ${r.code}")
            val body = r.body ?: throw IOException("kosong")
            val total = body.contentLength()
            var done = 0L
            var lastUi = 0L
            val started = System.currentTimeMillis()
            body.byteStream().use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastUi > 300) {
                            lastUi = now
                            val pct = if (total > 0) (done * 100 / total).toInt() else 0
                            val secs = ((now - started) / 1000.0).coerceAtLeast(0.5)
                            status[id] = Status("Mengunduh ZIP", pct, done, total, (done / secs).toLong())
                            notifyChanged()
                        }
                    }
                }
            }
        }
        if (!part.renameTo(zip)) throw IOException("gagal menyimpan ZIP")

        // Ekstrak: urutkan sesuai nomor halaman di nama file, simpan sebagai 0001.jpg, 0002.jpg, ...
        status[id] = Status("Mengekstrak", 0)
        notifyChanged()
        var count = 0
        ZipFile(zip).use { zf ->
            val entries = zf.entries().toList()
                .filter { !it.isDirectory && it.name.substringAfterLast('.').lowercase() in imageExt }
                .sortedWith(compareBy<ZipEntry>({ e ->
                    Regex("""(\d+)""").findAll(e.name.substringAfterLast('/')).lastOrNull()?.value?.toLongOrNull() ?: Long.MAX_VALUE
                }, { it.name }))
            if (entries.isEmpty()) throw IOException("ZIP tidak berisi gambar")
            for ((i, e) in entries.withIndex()) {
                coroutineContext.ensureActive()
                val ext = e.name.substringAfterLast('.').lowercase()
                val out = File(d, "%04d.%s".format(i + 1, ext))
                val tmp = File(out.path + ".part")
                zf.getInputStream(e).use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                if (!tmp.renameTo(out)) throw IOException("gagal mengekstrak ${e.name}")
                count = i + 1
                status[id] = Status("Mengekstrak", (count * 100) / entries.size)
                if (count % 5 == 0 || count == entries.size) notifyChanged()
            }
        }
        // Perbarui jumlah halaman sesuai isi ZIP, lalu hapus ZIP-nya
        runCatching {
            val meta = File(d, "meta.json")
            meta.writeText(JSONObject(meta.readText()).put("total", count).toString())
        }
        zip.delete()
        status.remove(id)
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
