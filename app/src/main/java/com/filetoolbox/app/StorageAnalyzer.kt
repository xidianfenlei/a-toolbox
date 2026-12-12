package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.util.Locale

/** 存储分析：目录占用、Top 大文件、空目录、0 字节文件 */
object StorageAnalyzer {

    data class DirStat(val path: String, val bytes: Long, val files: Int)

    data class Report(
        val totalBytes: Long,
        val totalFiles: Int,
        val topFiles: List<DocEntry>,
        val emptyDirs: List<String>,
        val zeroFiles: List<DocEntry>,
        val dirs: List<DirStat>
    )

    fun analyze(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean
    ): Report {
        val dirBytes = LinkedHashMap<String, Long>()
        val dirFiles = LinkedHashMap<String, Int>()
        val emptyDirs = ArrayList<String>()
        val zeroFiles = ArrayList<DocEntry>()
        val allFiles = ArrayList<DocEntry>()

        val queue = ArrayDeque<Pair<String, String>>()   // docId to 显示路径
        queue.addLast(rootDocId to "")
        var visited = 0

        while (queue.isNotEmpty()) {
            if (isCancelled()) {
                log("⏹ 已被用户取消")
                break
            }
            val (id, path) = queue.removeFirst()
            visited++
            if (visited % 20 == 0) progress(visited, visited + queue.size)
            val children = try {
                FileOps.children(cr, treeUri, id)
            } catch (t: Throwable) {
                continue
            }
            var fileCount = 0
            var bytes = 0L
            for (c in children) {
                if (c.isDir) {
                    queue.addLast(c.documentId to (if (path.isEmpty()) c.name else "$path/${c.name}"))
                } else {
                    fileCount++
                    val sz = maxOf(0L, c.size)
                    bytes += sz
                    allFiles.add(c)
                    if (sz == 0L) zeroFiles.add(c)
                }
            }
            dirBytes[path] = bytes
            dirFiles[path] = fileCount
            if (fileCount == 0 && path.isNotEmpty()) emptyDirs.add(path)
        }

        val top = allFiles.sortedByDescending { it.size }.take(30)
        val dirs = dirBytes.entries
            .map { DirStat(it.key.ifEmpty { "（根目录）" }, it.value, dirFiles[it.key] ?: 0) }
            .filter { it.bytes > 0 }
            .sortedByDescending { it.bytes }
            .take(30)

        return Report(
            totalBytes = allFiles.sumOf { maxOf(0L, it.size) },
            totalFiles = allFiles.size,
            topFiles = top,
            emptyDirs = emptyDirs.take(50),
            zeroFiles = zeroFiles.take(50),
            dirs = dirs
        )
    }
}
