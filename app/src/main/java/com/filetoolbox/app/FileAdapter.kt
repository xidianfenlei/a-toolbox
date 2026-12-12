package com.filetoolbox.app

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 文件列表适配器：纯代码构建 item 视图，不依赖 XML 布局 */
class FileAdapter(
    private val context: Context,
    private val accent: Int,
    private val onTap: (DocEntry) -> Unit,
    private val onHold: (DocEntry) -> Unit
) : RecyclerView.Adapter<FileAdapter.Holder>() {

    private var items: List<DocEntry> = emptyList()
    private var selected: Set<String> = emptySet()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun submit(list: List<DocEntry>, selectedIds: Set<String>) {
        items = list
        selected = selectedIds
        notifyDataSetChanged()
    }

    class Holder(
        val card: MaterialCardView,
        val icon: TextView,
        val name: TextView,
        val meta: TextView,
        val check: TextView
    ) : RecyclerView.ViewHolder(card)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val card = MaterialCardView(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            radius = dp(14).toFloat()
            cardElevation = 0f
            isClickable = true
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val icon = TextView(context).apply {
            textSize = 20f
            setPadding(0, 0, dp(10), 0)
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val name = TextView(context).apply {
            textSize = 14f
            maxLines = 2
        }
        val meta = TextView(context).apply {
            textSize = 11f
            alpha = 0.7f
        }
        val check = TextView(context).apply {
            text = "✓"
            textSize = 20f
            setPadding(dp(10), 0, 0, 0)
            visibility = View.GONE
        }
        col.addView(name)
        col.addView(meta)
        row.addView(icon)
        row.addView(col)
        row.addView(check)
        card.addView(row)
        return Holder(card, icon, name, meta, check)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val e = items[position]
        holder.icon.text = iconFor(e)
        holder.name.text = e.name
        holder.meta.text = if (e.isDir) "文件夹" else "${fmtSize(e.size)} · ${dateFmt.format(Date(e.lastModified))}"
        val isSel = e.documentId in selected
        holder.check.visibility = if (isSel) View.VISIBLE else View.GONE
        holder.check.setTextColor(accent)
        holder.card.strokeWidth = if (isSel) dp(2) else 0
        holder.card.strokeColor = accent
        holder.card.setOnClickListener { onTap(e) }
        holder.card.setOnLongClickListener {
            onHold(e)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    private fun iconFor(e: DocEntry): String = when {
        e.isDir -> "📁"
        SimilarImages.isImage(e.name) -> "🖼"
        e.name.lowercase().endsWith(".mp3") -> "🎵"
        e.name.lowercase().endsWith(".epub") -> "📖"
        FileOrganizer.categoryOf(e.name) == "VIDEO" -> "🎬"
        FileOrganizer.categoryOf(e.name) == "DOCUMENT" -> "📄"
        else -> "📦"
    }

    private fun fmtSize(bytes: Long): String {
        if (bytes < 0) return "大小未知"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes.toDouble() / 1024
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return String.format(Locale.ROOT, "%.1f %s", v, units[i])
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
