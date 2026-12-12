package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 按拍摄日期归档：2024/01/xxx.jpg
 * 优先读 JPEG 的 EXIF DateTimeOriginal，读不到回退文件修改时间。
 */
object DateArchiver {

    data class Stats(var moved: Int = 0, var skipped: Int = 0, var noExif: Int = 0)

    fun archive(
        cr: ContentResolver,
        treeUri: Uri,
        recursive: Boolean,
        renameByDate: Boolean,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean,
        record: ((Journal.Item) -> Unit)? = null,
        rootDocId: String? = null
    ): Stats {
        val stats = Stats()
        val rootId = rootDocId ?: DocumentsContract.getTreeDocumentId(treeUri)

        // 已经存在的年份目录要跳过，避免二次归档越搬越深
        val yearDirs = HashSet<String>()
        for (child in FileOps.children(cr, treeUri, rootId)) {
            if (child.isDir && child.name.matches(Regex("\\d{4}"))) {
                yearDirs.add(child.documentId)
            }
        }
        if (yearDirs.isNotEmpty()) log("ⓘ 已跳过 ${yearDirs.size} 个年份目录（不重复归档）")

        val files = FileOps.collectFiles(cr, treeUri, rootId, recursive, emptySet())
            .filter { it.parentDocId !in yearDirs }
        log("📂 待归档 ${files.size} 个文件")
        if (files.isEmpty()) return stats

        val yearFmt = SimpleDateFormat("yyyy", Locale.ROOT)
        val monthFmt = SimpleDateFormat("MM", Locale.ROOT)
        val nameFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT)

        val dirCache = HashMap<String, DocEntry>()
        val namesCache = HashMap<String, MutableSet<String>>()

        files.forEachIndexed { index, f ->
            progress(index + 1, files.size)
            if (isCancelled()) {
                log("⏹ 已被用户取消")
                return stats
            }
            try {
                var ts = 0L
                if (SimilarImages.isImage(f.name)) {
                    val info = try {
                        ExifUtil.read(cr, f.uri)
                    } catch (t: Throwable) {
                        null
                    }
                    if (info != null && info.dateTimeOriginal > 0) ts = info.dateTimeOriginal
                }
                if (ts <= 0) {
                    ts = if (f.lastModified > 0) f.lastModified else System.currentTimeMillis()
                    stats.noExif++
                }

                val date = Date(ts)
                val y = yearFmt.format(date)
                val m = monthFmt.format(date)
                val key = "$y/$m"

                val monthDir = dirCache.getOrPut(key) {
                    val yDir = FileOps.ensureDir(cr, treeUri, rootId, y)
                    val mDir = FileOps.ensureDir(cr, treeUri, yDir.documentId, m)
                    namesCache[key] = FileOps.children(cr, treeUri, mDir.documentId)
                        .map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
                    log("📁 目标目录就绪: $key")
                    mDir
                }

                val taken = namesCache.getOrPut(key) { mutableSetOf() }
                val dot = f.name.lastIndexOf('.')
                val ext = if (dot > 0) f.name.substring(dot) else ""
                val base = if (renameByDate) "IMG_" + nameFmt.format(date) else f.name
                val target = FileOps.uniqueName(
                    if (renameByDate) "$base$ext" else base,
                    taken
                )

                FileOps.move(cr, treeUri, f, monthDir.documentId, target)
                taken.add(target.lowercase(Locale.ROOT))
                record?.invoke(
                    Journal.Item(Journal.TYPE_MOVE, f.documentId, f.parentDocId, f.name, monthDir.documentId, target)
                )
                stats.moved++
                log("✔ ${f.name} → $key/$target")
            } catch (t: Throwable) {
                stats.skipped++
                log("✖ ${f.name} 失败: ${t.message}")
            }
        }
        if (stats.noExif > 0) log("ⓘ 其中 ${stats.noExif} 个没有 EXIF 日期，用的是修改时间")
        return stats
    }
}
