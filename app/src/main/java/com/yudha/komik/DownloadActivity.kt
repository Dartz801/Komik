package com.yudha.komik

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load

/** Isi satu galeri yang sudah diunduh: sampul, judul, lokasi folder, tombol Baca/Hapus, grid halaman. */
class DownloadActivity : AppCompatActivity() {
    private lateinit var id: String
    private var item: Downloads.Item? = null
    private var pages: List<Pair<Int, String>> = emptyList() // (nomor halaman 0-based, file)
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        id = intent.getStringExtra("id").orEmpty()
        val rv = findViewById<RecyclerView>(R.id.list)
        val glm = GridLayoutManager(this, 3)
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (position == 0) 3 else 1
        }
        rv.layoutManager = glm
        rv.adapter = adapter
    }

    private var lastPagesAt = 0L
    private var headerRefresh: (() -> Unit)? = null
    private var runKey: Boolean? = null
    private val onChange: () -> Unit = onChange@{
        val running = Downloads.isRunning(id)
        val now = System.currentTimeMillis()
        if (runKey != running) { // mulai/berhenti -> muat ulang sekali
            runKey = running
            reload()
            return@onChange
        }
        headerRefresh?.invoke()
        if (now - lastPagesAt > 2000) { // daftar halaman cukup diperbarui tiap 2 detik
            lastPagesAt = now
            val old = pages.size
            val fresh = Downloads.localPages(id).toSortedMap().toList()
            if (fresh.size != old) {
                val prefixSame = fresh.size > old && fresh.take(old) == pages
                pages = fresh
                if (prefixSame) adapter.notifyItemRangeInserted(1 + old, fresh.size - old)
                else adapter.notifyDataSetChanged()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Downloads.addListener(onChange)
        reload()
    }

    override fun onStop() {
        super.onStop()
        Downloads.removeListener(onChange)
    }

    private fun reload() {
        item = Downloads.item(id)
        if (item == null) {
            finish()
            return
        }
        title = item?.title
        runKey = Downloads.isRunning(id)
        lastPagesAt = System.currentTimeMillis()
        pages = Downloads.localPages(id).toSortedMap().toList()
        adapter.notifyDataSetChanged()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /** Baca dari unduhan; page = -1 berarti lanjut dari halaman terakhir. */
    private fun read(page: Int = -1) {
        val di = item ?: return
        Session.comicUrl = di.url
        Session.chapters = listOf(Chapter("Baca", di.url, ""))
        Session.lang = di.lang
        Session.comic = Comic(di.title, di.url, di.cover)
        startActivity(Intent(this, ReaderActivity::class.java).putExtra("index", 0).putExtra("page", page))
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1 + pages.size
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = if (viewType == 0) R.layout.item_download_header else R.layout.item_thumb
            return object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val v = h.itemView
            val di = item ?: return
            if (position == 0) {
                v.findViewById<ImageView>(R.id.cover).load(di.cover) { placeholder(R.color.placeholder) }
                v.findViewById<TextView>(R.id.title).text = di.title
                val info = v.findViewById<TextView>(R.id.info)
                val dlRow = v.findViewById<View>(R.id.dlRow)
                val folder = Downloads.folderLabel(id)
                val upd = {
                    val cur = Downloads.item(id) ?: di
                    val status = when {
                        Downloads.isRunning(id) -> Downloads.status(id)?.text ?: "Sedang diunduh: ${cur.done} dari ${cur.total} halaman"
                        cur.complete -> "${cur.total} halaman · bisa dibaca offline"
                        else -> "${cur.done} dari ${cur.total} halaman terunduh"
                    }
                    info.text = "$status\nTersimpan di: $folder"
                    bindDownloadBar(dlRow, id)
                }
                upd()
                headerRefresh = upd
                val resume = Prefs.lastPage(di.url)
                v.findViewById<Button>(R.id.read).apply {
                    text = if (resume > 0) "Lanjut hal. ${resume + 1}" else "📖 Baca"
                    isEnabled = pages.isNotEmpty()
                    setOnClickListener { read() }
                }
                // Lanjutkan / hentikan unduhan langsung dari sini
                val running = Downloads.isRunning(id)
                val st = Downloads.status(id)
                val resumeBtn = v.findViewById<Button>(R.id.resume)
                resumeBtn.text = if (running) "⏸ Hentikan unduhan" else "⬇ Lanjutkan unduhan (${di.done}/${di.total})"
                resumeBtn.setOnClickListener {
                    if (Downloads.isRunning(id)) {
                        Downloads.stop(id)
                    } else {
                        val src = Sources.current() ?: return@setOnClickListener
                        DownloadService.askPermission(this@DownloadActivity)
                        Downloads.start(Comic(di.title, di.url, di.cover), src, di.lang) { msg ->
                            Toast.makeText(this@DownloadActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }

                v.findViewById<Button>(R.id.delete).setOnClickListener {
                    AlertDialog.Builder(this@DownloadActivity)
                        .setMessage("Hapus \"${di.title}\" dari HP? Folder dan semua gambarnya ikut terhapus.")
                        .setPositiveButton("Hapus") { _, _ ->
                            Downloads.delete(id)
                            finish()
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                }
            } else {
                val (pageIdx, url) = pages.getOrNull(position - 1) ?: return
                v.findViewById<ImageView>(R.id.thumb).load(url) {
                    placeholder(R.color.placeholder)
                    size(300, 426) // cukup kecil untuk grid, hemat memori
                }
                v.findViewById<TextView>(R.id.num).text = (pageIdx + 1).toString()
                v.setOnClickListener { read(pageIdx) }
            }
        }
    }
}
