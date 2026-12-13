package com.yudha.komik

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import org.json.JSONArray
import org.json.JSONObject

class App : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Net.initCronet(this)
    }

    // Gambar diambil lewat OkHttp yang sama (User-Agent, Referer, cookie).
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { Net.imageClient }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(Prefs.cacheMb * 1024L * 1024) // batas cache, diatur di Pengaturan
                    .build()
            }
            .crossfade(true)
            .build()

    companion object {
        lateinit var instance: App
    }
}

object Prefs {
    private val sp by lazy { App.instance.getSharedPreferences("komik", Context.MODE_PRIVATE) }

    /** Link situs komik — diisi sekali di layar Pengaturan. */
    var baseUrl: String
        get() = sp.getString("base", "") ?: ""
        set(v) = sp.edit().putString("base", v).apply()

    /** API key resmi situs (nhentai: "nhk_..."). Dipakai untuk API v2. */
    var apiKey: String
        get() = sp.getString("apiKey", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.NH_API_KEY
        set(v) = sp.edit().putString("apiKey", v.trim()).apply()

    /** Mode baca: "gulir" (ke bawah) atau "geser" (ke samping, per halaman). */
    var readMode: String
        get() = sp.getString("readMode", "gulir") ?: "gulir"
        set(v) = sp.edit().putString("readMode", v).apply()

    /** Terjemahan otomatis di layar baca (saklar). */
    var translate: Boolean
        get() = sp.getBoolean("translate", false)
        set(v) = sp.edit().putBoolean("translate", v).apply()

    /** Batas cache gambar (MB). Berlaku setelah aplikasi dibuka ulang. */
    /** Urutan beranda: date, popular-today, popular-week, popular. */
    var sort: String
        get() = sp.getString("sort", "date") ?: "date"
        set(v) = sp.edit().putString("sort", v).apply()

    /** Filter bahasa beranda: "" (semua), english, japanese, chinese. */
    var langFilter: String
        get() = sp.getString("langFilter", "") ?: ""
        set(v) = sp.edit().putString("langFilter", v).apply()

    var cacheMb: Int
        get() = sp.getInt("cacheMb", 500)
        set(v) = sp.edit().putInt("cacheMb", v).apply()

    var theme: String
        get() = sp.getString("theme", "themesia") ?: "themesia"
        set(v) = sp.edit().putString("theme", v).apply()

    fun favorites(): List<Comic> {
        val arr = JSONArray(sp.getString("fav", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Comic(o.getString("t"), o.getString("u"), o.optString("c"), o.optString("l"), o.optInt("p"))
        }
    }

    fun isFav(url: String) = favorites().any { it.url == url }

    /** Mengembalikan true jika sekarang menjadi favorit. */
    fun toggleFav(c: Comic): Boolean {
        val list = favorites().toMutableList()
        val removed = list.removeAll { it.url == c.url }
        if (!removed) list.add(0, c)
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("t", it.title).put("u", it.url).put("c", it.cover).put("l", it.lang).put("p", it.pages)) }
        sp.edit().putString("fav", arr.toString()).apply()
        return !removed
    }

    /** Pasang status favorit di HP secara langsung (dipakai saat sinkron dengan akun situs). */
    fun setFav(c: Comic, on: Boolean) {
        if (isFav(c.url) != on) toggleFav(c)
    }

    /** Halaman terakhir yang dibaca (0 = halaman pertama), per chapter/galeri. */
    fun lastPage(chapterUrl: String): Int = sp.getInt("page:$chapterUrl", 0)

    fun setLastPage(chapterUrl: String, page: Int) = sp.edit().putInt("page:$chapterUrl", page).apply()

    /** Riwayat baca, terbaru di depan. */
    fun history(): List<Comic> {
        val arr = JSONArray(sp.getString("hist", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Comic(o.getString("t"), o.getString("u"), o.optString("c"), o.optString("l"), o.optInt("p"))
        }
    }

    fun addHistory(c: Comic) {
        if (c.url.isBlank()) return
        val list = history().filter { it.url != c.url }.toMutableList()
        list.add(0, c)
        val arr = JSONArray()
        list.take(200).forEach { arr.put(JSONObject().put("t", it.title).put("u", it.url).put("c", it.cover).put("l", it.lang).put("p", it.pages)) }
        sp.edit().putString("hist", arr.toString()).apply()
    }

    fun removeHistory(url: String) {
        val arr = JSONArray()
        history().filter { it.url != url }
            .forEach { arr.put(JSONObject().put("t", it.title).put("u", it.url).put("c", it.cover).put("l", it.lang).put("p", it.pages)) }
        sp.edit().putString("hist", arr.toString()).apply()
    }

    fun clearHistory() = sp.edit().putString("hist", "[]").apply()

    fun lastRead(comicUrl: String): String? = sp.getString("last:$comicUrl", null)

    fun setLastRead(comicUrl: String, chapterUrl: String) =
        sp.edit().putString("last:$comicUrl", chapterUrl).apply()
}
