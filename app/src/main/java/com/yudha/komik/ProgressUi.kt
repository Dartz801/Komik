package com.yudha.komik

import android.view.View
import android.widget.ProgressBar
import android.widget.TextView

/** Tampilkan garis progres + persen untuk unduhan [id] di baris [row]. */
fun bindDownloadBar(row: View, id: String) {
    val running = Downloads.isRunning(id)
    row.visibility = if (running) View.VISIBLE else View.GONE
    if (!running) return
    val st = Downloads.status(id)
    val known0 = st != null && (st.percent > 0 || st.totalBytes > 0)
    val item = if (known0) null else Downloads.item(id)
    val bar = row.findViewById<ProgressBar>(R.id.dlProgress)
    val pct = row.findViewById<TextView>(R.id.dlPercent)
    val known = st != null && (st.percent > 0 || st.totalBytes > 0)
    val percent = when {
        known -> st!!.percent
        item != null && item.total > 0 -> item.done * 100 / item.total
        else -> 0
    }
    bar.isIndeterminate = !known && percent == 0
    bar.progress = percent
    pct.text = if (bar.isIndeterminate) "…" else "$percent%"
}
