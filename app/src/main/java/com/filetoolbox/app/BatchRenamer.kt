package com.filetoolbox.app

import android.content.ContentResolver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BatchRenamer {

    data class Options(val prefix: String, val addDate: Boolean, val addIndex: Boolean)

    data class PlanItem(val entry: DocEntry, val oldName: String, val newName: String)

    /** 非法文件名字符，由调用方在开始前拦截 */
    private val ILLEGAL = charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')

    fun containsIllegal(s: String): Boolean = s.any { it in ILLEGAL }

    /**
     * 生成重命名计划（不触碰文件）。
     * 命名格式：前缀_日期_序号_原名.ext
     * 日期取文件自身修改时间，取不到才退回当前时间。
     */
    fun buildPlan(files: List<DocEntry>, options: Options, existingNames: Set<String>): List<PlanItem> {
        val sorted = files.sortedBy { it.name.lowercase(Locale.ROOT) }
        val width = maxOf(2, sorted.size.toString().length)
        val df = SimpleDateFormat("yyyyMMdd", Locale.ROOT)

        val ownNames = sorted.map { it.name.lowercase(Locale.ROOT) }.toSet()
        val taken = existingNames.map { it.lowercase(Locale.ROOT) }
            .filter { it !in ownNames }
            .toMutableSet()

        return sorted.mapIndexed { i, f ->
            val parts = ArrayList<String>()
            if (options.prefix.isNotBlank()) parts.add(options.prefix.trim())
            if (options.addDate) {
                val ts = if (f.lastModified > 0) f.lastModified else System.currentTimeMillis()
                parts.add(df.format(Date(ts)))
            }
            if (options.addIndex) parts.add((i + 1).toString().padStart(width, '0'))

            val dot = f.name.lastIndexOf('.')
            val stem = if (dot > 0) f.name.substring(0, dot) else f.name
            val ext = if (dot > 0) f.name.substring(dot) else ""
            val base = if (parts.isEmpty()) stem else parts.joinToString("_") + "_" + stem
            val target = FileOps.uniqueName("$base$ext", taken)
            taken.add(target.lowercase(Locale.ROOT))
            PlanItem(f, f.name, target)
        }
    }

    /** 逐条执行；每条结果写日志，返回 (成功, 失败) */
    fun apply(
        cr: ContentResolver,
        plan: List<PlanItem>,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean,
        record: ((Journal.Item) -> Unit)? = null
    ): Pair<Int, Int> {
        var ok = 0
        var fail = 0
        plan.forEachIndexed { i, item ->
            if (isCancelled()) {
                log("⏹ 已在第 ${i + 1} 条前取消")
                return Pair(ok, fail)
            }
            if (FileOps.rename(cr, item.entry.uri, item.newName)) {
                ok++
                record?.invoke(
                    Journal.Item(
                        Journal.TYPE_RENAME,
                        item.entry.documentId,
                        item.entry.parentDocId,
                        item.oldName,
                        item.entry.parentDocId,
                        item.newName
                    )
                )
                log("✔ ${item.oldName} → ${item.newName}")
            } else {
                fail++
                log("✖ ${item.oldName} → ${item.newName} 失败")
            }
            progress(i + 1, plan.size)
        }
        return Pair(ok, fail)
    }
}
