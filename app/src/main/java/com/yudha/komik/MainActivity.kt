package com.yudha.komik

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var adapter: ComicAdapter
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var nav: BottomNavigationView
    private val navIds = intArrayOf(R.id.nav_home, R.id.nav_fav, R.id.nav_history, R.id.nav_download, R.id.nav_site)
    private var tab = 0 // 0 = Terbaru, 1 = Favorit (di HP), 2 = Riwayat, 3 = Unduhan (offline), 4 = Bookmark situs (akun)
    private var query: String? = null
    private var page = 1
    private var loading = false
    private var hasMore = true
    private var loadedBase = ""
    private var askedSettings = false
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        progress = findViewById(R.id.progress)
        message = findViewById(R.id.message)
        nav = findViewById(R.id.nav)
        val q0 = intent.getStringExtra("query")
        if (q0 != null) {
            query = q0
            title = q0
        } else {
            setBrandTitle()
        }
        setupFilters()

        adapter = ComicAdapter(onLongClick = { c ->
            if (tab == 3) {
                val gid = Downloads.idOf(c.url)
                if (gid != null) {
                    AlertDialog.Builder(this)
                        .setMessage("Hapus unduhan ini dari HP?")
                        .setPositiveButton("Hapus") { _, _ ->
                            Downloads.delete(gid)
                            load(true)
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                }
            }
            if (tab == 2) {
                AlertDialog.Builder(this)
                    .setMessage("Hapus \"${c.title}\" dari riwayat?")
                    .setPositiveButton("Hapus") { _, _ ->
                        Prefs.removeHistory(c.url)
                        load(true)
                    }
                    .setNegativeButton("Batal", null)
                    .show()
            }
        }) { c ->
            val gid = Downloads.idOf(c.url)
            val dl = gid?.let { Downloads.item(it) }
            if (tab == 3 && dl != null) {
                // Masuk ke isi unduhan (sampul, judul, grid halaman)
                startActivity(Intent(this, DownloadActivity::class.java).putExtra("id", dl.id))
                return@ComicAdapter
            }
            startActivity(
                Intent(this, DetailActivity::class.java)
                    .putExtra("url", c.url).putExtra("title", c.title).putExtra("cover", c.cover)
            )
        }
        val rv = findViewById<RecyclerView>(R.id.list)
        val glm = GridLayoutManager(this, 2)
        rv.layoutManager = glm
        rv.adapter = adapter
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(r: RecyclerView, dx: Int, dy: Int) {
                if ((tab == 0 || tab == 4) && dy > 0 && !loading && hasMore &&
                    glm.findLastVisibleItemPosition() >= adapter.itemCount - 6
                ) load(false)
            }
        })
        nav.setOnItemSelectedListener { mi ->
            tab = navIds.indexOf(mi.itemId).coerceAtLeast(0)
            findViewById<View>(R.id.filters).visibility = if (tab == 0) View.VISIBLE else View.GONE
            load(true)
            true
        }
        nav.setOnItemReselectedListener { rv.smoothScrollToPosition(0) }
        val startTab = intent.getIntExtra("tab", -1)
        if (startTab in 1..4) nav.selectedItemId = navIds[startTab]
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val t = intent.getIntExtra("tab", -1)
        if (t in 0..4) nav.selectedItemId = navIds[t]
    }

    private fun setBrandTitle() {
        val sp = SpannableString("NHENTAI")
        sp.setSpan(ForegroundColorSpan(Color.parseColor("#ED2553")), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        title = sp
    }

    private val langNames = linkedMapOf("" to "Semua", "english" to "Inggris", "japanese" to "Jepang", "chinese" to "China")
    private val sortNames = linkedMapOf("popular-today" to "Hari ini", "popular-week" to "Minggu ini", "popular" to "Sepanjang masa")

    private fun setupFilters() {
        val latest = findViewById<TextView>(R.id.chipLatest)
        val popular = findViewById<TextView>(R.id.chipPopular)
        val lang = findViewById<TextView>(R.id.chipLang)
        fun paint() {
            val isPop = Prefs.sort != "date"
            latest.setBackgroundResource(if (isPop) R.drawable.bg_pill else R.drawable.bg_pill_on)
            popular.setBackgroundResource(if (isPop) R.drawable.bg_pill_on else R.drawable.bg_pill)
            popular.text = if (isPop) "Populer · ${sortNames[Prefs.sort] ?: ""}" else "Populer"
            lang.text = "Bahasa: ${langNames[Prefs.langFilter] ?: "Semua"}"
            lang.setBackgroundResource(if (Prefs.langFilter.isEmpty()) R.drawable.bg_pill else R.drawable.bg_pill_on)
        }
        paint()
        latest.setOnClickListener {
            if (Prefs.sort != "date") {
                Prefs.sort = "date"
                paint()
                load(true)
            }
        }
        popular.setOnClickListener {
            val keys = sortNames.keys.toList()
            AlertDialog.Builder(this)
                .setTitle("Populer")
                .setSingleChoiceItems(sortNames.values.toTypedArray(), keys.indexOf(Prefs.sort)) { d, which ->
                    Prefs.sort = keys[which]
                    d.dismiss()
                    paint()
                    load(true)
                }
                .show()
        }
        lang.setOnClickListener {
            val keys = langNames.keys.toList()
            AlertDialog.Builder(this)
                .setTitle("Bahasa")
                .setSingleChoiceItems(langNames.values.toTypedArray(), keys.indexOf(Prefs.langFilter)) { d, which ->
                    Prefs.langFilter = keys[which]
                    d.dismiss()
                    paint()
                    load(true)
                }
                .show()
        }
    }

    private var runningSet: Set<String> = emptySet()
    private val onDownloadChange: () -> Unit = {
        val now = Downloads.activeIds().toSet()
        if (now != runningSet) { // ada unduhan mulai / selesai
            runningSet = now
            if (tab == 3) load(true) else adapter.notifyDataSetChanged()
        } else if (now.isNotEmpty()) {
            // Progres saja: cukup garis di kartu yang sedang tampil
            val rv = findViewById<RecyclerView>(R.id.list)
            for (i in 0 until rv.childCount) {
                val v = rv.getChildAt(i)
                val gid = v.tag as? String ?: continue
                if (gid in now) bindDownloadBar(v.findViewById(R.id.dlRow), gid)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        runningSet = Downloads.activeIds().toSet()
        Downloads.addListener(onDownloadChange)
    }

    override fun onStop() {
        super.onStop()
        Downloads.removeListener(onDownloadChange)
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.baseUrl.isEmpty()) {
            showMessage("Belum ada link situs komik.\nBuka menu ⋮ → Pengaturan untuk mengisinya.")
            if (!askedSettings) {
                askedSettings = true
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            return
        }
        if (loadedBase != Prefs.baseUrl) {
            loadedBase = Prefs.baseUrl
            load(true)
            return
        }
        // Kembali dari halaman detail: jangan mulai dari atas lagi.
        // Beranda & Situs (dari internet) dibiarkan apa adanya; Favorit/Riwayat/Unduhan
        // disegarkan tapi posisi gulir dipertahankan.
        if (tab in 1..3) {
            val lm = findViewById<RecyclerView>(R.id.list).layoutManager
            val state = lm?.onSaveInstanceState()
            load(true)
            if (state != null) lm.onRestoreInstanceState(state)
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    private fun load(reset: Boolean) {
        if (reset) {
            job?.cancel()
            page = 1
            hasMore = true
            adapter.set(emptyList())
        }
        message.visibility = View.GONE
        if (tab == 3) {
            val items = Downloads.list()
            adapter.set(items.map { d ->
                val status = if (!d.complete && !Downloads.isRunning(d.id)) " ⚠ belum selesai ${d.done}/${d.total}" else ""
                Comic(d.title + status, d.url, d.cover, d.lang, d.total)
            })
            if (items.isEmpty()) showMessage("Belum ada unduhan.\nBuka galeri lalu ketuk ⬇ Unduh untuk offline.")
            return
        }
        if (tab == 2) {
            val hist = Prefs.history()
            adapter.set(hist)
            if (hist.isEmpty()) showMessage("Belum ada riwayat baca.\nKomik yang Anda buka akan muncul di sini.")
            return
        }
        if (tab == 1) {
            val fav = Prefs.favorites()
            adapter.set(fav)
            if (fav.isEmpty()) showMessage("Belum ada favorit.\nBuka komik lalu tekan ☆ Favorit.")
            return
        }
        val src = Sources.current() ?: return
        loading = true
        progress.visibility = View.VISIBLE
        val q = query
        val p = page
        job = lifecycleScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    when {
                        tab == 4 -> src.siteFavorites(p)
                        else -> src.browse(p, Prefs.sort, Prefs.langFilter, q)
                    }
                }
                if (list.isEmpty()) hasMore = false
                if (p == 1) adapter.set(list) else adapter.add(list)
                page = p + 1
                if (adapter.itemCount == 0) {
                    showMessage(
                        when {
                            tab == 4 -> "Bookmark di akun situs masih kosong."
                            q.isNullOrBlank() -> "Tidak ada komik ditemukan."
                            else -> "Tidak ada hasil untuk \"$q\"."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                hasMore = false
                if (p == 1) showMessage(e.message ?: e.toString())
            } finally {
                loading = false
                progress.visibility = View.GONE
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        val item = menu.findItem(R.id.search)
        val sv = item.actionView as SearchView
        sv.queryHint = "Cari komik…"
        sv.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String): Boolean {
                query = q
                sv.clearFocus()
                title = q
                if (tab != 0) nav.selectedItemId = R.id.nav_home else load(true)
                return true
            }
            override fun onQueryTextChange(t: String) = false
        })
        item.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(i: MenuItem) = true
            override fun onMenuItemActionCollapse(i: MenuItem): Boolean {
                if (query != null) {
                    query = null
                    setBrandTitle()
                    if (tab == 0) load(true)
                }
                return true
            }
        })
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.clearHistory) {
            AlertDialog.Builder(this)
                .setTitle("Hapus riwayat?")
                .setMessage("Semua riwayat baca akan dihapus. Favorit dan halaman terakhir tidak ikut terhapus.")
                .setPositiveButton("Hapus") { _, _ ->
                    Prefs.clearHistory()
                    if (tab == 2) load(true)
                }
                .setNegativeButton("Batal", null)
                .show()
            return true
        }
        if (item.itemId == R.id.settings) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return true
        }
        if (item.itemId == R.id.login) {
            val url = Sources.current()?.loginUrl()
            if (url == null) {
                // Sumber berbasis API key: bookmark akun memakai API key dari Pengaturan.
                startActivity(Intent(this, SettingsActivity::class.java))
            } else {
                startActivity(
                    Intent(this, WebViewActivity::class.java)
                        .putExtra("url", url)
                        .putExtra("title", "Login ke situs")
                        .putExtra("hint", "Login seperti biasa di situsnya. Setelah berhasil masuk, tekan Selesai.")
                )
            }
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}

class ComicAdapter(
    private val onLongClick: (Comic) -> Unit = {},
    private val onClick: (Comic) -> Unit
) : RecyclerView.Adapter<ComicAdapter.VH>() {
    private val items = mutableListOf<Comic>()

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val title: TextView = v.findViewById(R.id.title)
        val lang: TextView = v.findViewById(R.id.lang)
        val pages: TextView = v.findViewById(R.id.pages)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_comic, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, i: Int) {
        val c = items[i]
        h.title.text = c.title
        val code = when (c.lang) {
            "english" -> "EN"
            "japanese" -> "JP"
            "chinese" -> "CN"
            else -> ""
        }
        h.lang.text = code
        h.lang.visibility = if (code.isEmpty()) View.GONE else View.VISIBLE
        h.pages.text = "${c.pages} hal"
        h.pages.visibility = if (c.pages > 0) View.VISIBLE else View.GONE
        h.cover.load(c.cover) {
            placeholder(R.color.placeholder)
            error(R.color.placeholder)
        }
        val gid = Downloads.idOf(c.url)
        h.itemView.tag = gid
        val row = h.itemView.findViewById<View>(R.id.dlRow)
        if (gid != null) bindDownloadBar(row, gid) else row.visibility = View.GONE
        h.itemView.setOnClickListener { onClick(c) }
        h.itemView.setOnLongClickListener {
            onLongClick(c)
            true
        }
    }

    fun set(list: List<Comic>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun add(list: List<Comic>) {
        val fresh = list.filter { n -> items.none { it.url == n.url } }
        val start = items.size
        items.addAll(fresh)
        notifyItemRangeInserted(start, fresh.size)
    }
}
