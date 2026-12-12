package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.util.Locale

object FileOrganizer {

    data class Stats(var moved: Int = 0, var skipped: Int = 0)

    private val EXT = mapOf(
        "AUDIO" to setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "oga", "opus", "wma", "ape", "amr", "mid", "midi", "aiff", "mka"),
        "IMAGE" to setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif", "avif", "tif", "tiff", "svg", "dng"),
        "VIDEO" to setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "3gp", "m4v", "ts", "rmvb", "mpg", "mpeg", "vob"),
        "DOCUMENT" to setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "epub", "mobi", "azw3", "rtf", "csv", "json", "xml", "html", "htm", "log", "ini", "yaml", "yml")
    )

    /** 递归整理时跳过的目录名，防止把已整理好的文件再搬一遍 */
    val CATEGORY_NAMES: Set<String> = (EXT.keys + "OTHER").map { it.uppercase(Locale.ROOT) }.toSet()

    fun categoryOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return "OTHER"
        val ext = fileName.substring(dot + 1).lowercase(Locale.ROOT)
        for ((cat, exts) in EXT) if (ext in exts) return cat
        return "OTHER"
    }

    fun organize(
        cr: ContentResolver,
        treeUri: Uri,
        recursive: Boolean,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean,
        record: ((Journal.Item) -> Unit)? = null,
        rootDocId: String? = null
    ): Stats {
        val stats = Stats()
        val rootId = rootDocId ?: DocumentsContract.getTreeDocumentId(treeUri)
        val files = FileOps.collectFiles(cr, treeUri, rootId, recursive, CATEGORY_NAMES)
        val scope = if (recursive) "（含子文件夹）" else "（仅第一层）"
        log("📂 扫描到 ${files.size} 个文件$scope，已跳过隐藏文件与临时文件")
        if (files.isEmpty()) return stats

        val dirCache = HashMap<String, String>()
        val namesCache = HashMap<String, MutableSet<String>>()

        files.forEachIndexed { index, f ->
            progress(index + 1, files.size)
            if (isCancelled()) {
                log("⏹ 已被用户取消")
                return stats
            }
            try {
                val cat = categoryOf(f.name)
                val dirId = dirCache.getOrPut(cat) {
                    val dir = FileOps.ensureDir(cr, treeUri, rootId, cat)
                    namesCache[cat] = FileOps.children(cr, treeUri, dir.documentId)
                        .map { it.name.lowercase(Locale.ROOT) }
                        .toMutableSet()
                    log("📁 目标目录就绪: $cat")
                    dir.documentId
                }
                val taken = namesCache.getOrPut(cat) { mutableSetOf() }
                val target = FileOps.uniqueName(f.name, taken)
                FileOps.move(cr, treeUri, f, dirId, target)
                taken.add(target.lowercase(Locale.ROOT))
                record?.invoke(
                    Journal.Item(Journal.TYPE_MOVE, f.documentId, f.parentDocId, f.name, dirId, target)
                )
                stats.moved++
                log("✔ ${f.name} → $cat/$target")
            } catch (t: Throwable) {
                stats.skipped++
                log("✖ ${f.name} 失败: ${t.message}")
            }
        }
        return stats
    }
}
