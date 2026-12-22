package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ZipOps {

    data class Source(val entry: DocEntry, val path: String)
    data class Result(val files: Int, val bytes: Long)

    private const val MAX_ENTRIES = 100_000
    private const val MAX_EXPANDED_BYTES = 2L * 1024 * 1024 * 1024

    fun collectSources(
        cr: ContentResolver,
        treeUri: Uri,
        roots: List<DocEntry>,
        isCancelled: () -> Boolean
    ): List<Source> {
        val out = LinkedHashMap<String, Source>()
        val visitedDirs = HashSet<String>()
        val queue = ArrayDeque<Pair<DocEntry, String>>()

        fun addFile(entry: DocEntry, path: String) {
            if (entry.name.startsWith(".") || entry.name.startsWith(FileOps.TEMP_PREFIX)) return
            val safe = safeEntryParts(path) ?: throw IOException("无效文件名：$path")
            if (safe.isNotEmpty() && entry.documentId !in out) {
                out[entry.documentId] = Source(entry, safe.joinToString("/"))
            }
        }

        for (root in roots) {
            if (root.name.startsWith(".") || root.name.startsWith(FileOps.TEMP_PREFIX)) continue
            if (root.isDir) {
                if (visitedDirs.add(root.documentId)) queue.addLast(root to root.name)
            } else {
                addFile(root, root.name)
            }
        }

        while (queue.isNotEmpty()) {
            if (isCancelled()) throw InterruptedIOException("操作已取消")
            val (dir, prefix) = queue.removeFirst()
            for (child in FileOps.childrenStrict(cr, treeUri, dir.documentId)) {
                if (isCancelled()) throw InterruptedIOException("操作已取消")
                if (child.name.startsWith(".") || child.name.startsWith(FileOps.TEMP_PREFIX)) continue
                val path = "$prefix/${child.name}"
                safeEntryParts(path) ?: throw IOException("无效文件名：$path")
                if (child.isDir) {
                    if (child.documentId != dir.documentId && visitedDirs.add(child.documentId)) {
                        queue.addLast(child to path)
                    }
                } else {
                    addFile(child, path)
                }
            }
        }
        return out.values.toList()
    }

    fun createArchive(
        cr: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        archiveName: String,
        sources: List<Source>,
        isCancelled: () -> Boolean,
        progress: (Int, Int) -> Unit
    ): Uri {
        if (sources.isEmpty()) throw IOException("没有可压缩的文件")
        val tempName = "${FileOps.TEMP_PREFIX}zip_${System.nanoTime()}.tmp"
        val tempUri = FileOps.createFile(cr, treeUri, parentDocId, tempName, "application/octet-stream")
        try {
            val seen = HashSet<String>()
            val out = cr.openOutputStream(tempUri, "wt") ?: throw IOException("无法创建 ZIP 文件")
            ZipOutputStream(out).use { zip ->
                val buffer = ByteArray(64 * 1024)
                sources.forEachIndexed { index, source ->
                    if (isCancelled()) throw InterruptedIOException("操作已取消")
                    val parts = safeEntryParts(source.path) ?: throw IOException("ZIP 路径无效：${source.path}")
                    if (parts.isEmpty()) throw IOException("ZIP 路径为空")
                    val path = parts.joinToString("/")
                    if (!seen.add(path.lowercase(Locale.ROOT))) throw IOException("ZIP 内有重名路径：$path")
                    val entry = ZipEntry(path).apply {
                        if (source.entry.lastModified > 0) time = source.entry.lastModified
                    }
                    zip.putNextEntry(entry)
                    val input = cr.openInputStream(source.entry.uri)
                        ?: throw IOException("无法读取 ${source.entry.name}")
                    input.use { ins ->
                        while (true) {
                            if (isCancelled()) throw InterruptedIOException("操作已取消")
                            val n = ins.read(buffer)
                            if (n <= 0) break
                            if (n > 0) zip.write(buffer, 0, n)
                        }
                    }
                    zip.closeEntry()
                    progress(index + 1, sources.size)
                }
            }
            return FileOps.renameRaw(cr, tempUri, archiveName)
                ?: throw IOException("ZIP 已生成，但无法改名为 $archiveName")
        } catch (t: Throwable) {
            FileOps.delete(cr, tempUri)
            throw t
        }
    }

    fun extract(
        cr: ContentResolver,
        treeUri: Uri,
        archive: DocEntry,
        destinationDocId: String,
        isCancelled: () -> Boolean
    ): Result {
        var files = 0
        var totalBytes = 0L
        var entryCount = 0
        val seenFiles = HashSet<String>()
        val seenDirs = HashSet<String>()
        val dirIds = HashMap<String, String>()
        dirIds[""] = destinationDocId
        val input = cr.openInputStream(archive.uri) ?: throw IOException("无法读取 ${archive.name}")
        val zipStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ZipInputStream(input, Charset.forName("GBK"))
        } else {
            ZipInputStream(input)
        }
        zipStream.use { zip ->
            while (true) {
                if (isCancelled()) throw InterruptedIOException("操作已取消")
                val entry = zip.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ENTRIES) throw IOException("ZIP 条目过多，已停止解压")
                val parts = safeEntryParts(entry.name)
                    ?: throw IOException("ZIP 含有不安全路径：${entry.name}")
                if (parts.isEmpty()) {
                    zip.closeEntry()
                    continue
                }
                val path = parts.joinToString("/")
                val key = path.lowercase(Locale.ROOT)
                val directory = entry.isDirectory
                if (directory) {
                    if (key in seenFiles) throw IOException("文件与目录路径冲突：$path")
                    seenDirs.add(key)
                } else {
                    if (key in seenFiles || key in seenDirs) throw IOException("ZIP 内有重复路径：$path")
                    seenFiles.add(key)
                }

                var parentId = destinationDocId
                var parentPath = ""
                for (part in parts.dropLast(1)) {
                    parentPath = if (parentPath.isEmpty()) part else "$parentPath/$part"
                    val parentKey = parentPath.lowercase(Locale.ROOT)
                    if (parentKey in seenFiles) throw IOException("文件与目录路径冲突：$parentPath")
                    if (parentKey !in dirIds) {
                        val dir = FileOps.ensureDirStrict(cr, treeUri, parentId, part)
                        dirIds[parentKey] = dir.documentId
                        seenDirs.add(parentKey)
                    }
                    parentId = dirIds.getValue(parentKey)
                }

                if (directory) {
                    val dir = FileOps.ensureDirStrict(cr, treeUri, parentId, parts.last())
                    dirIds[key] = dir.documentId
                } else {
                    if (FileOps.findChildStrict(cr, treeUri, parentId, parts.last()) != null) {
                        throw IOException("目标中已存在同名文件：$path")
                    }
                    val tempName = "${FileOps.TEMP_PREFIX}extract_${System.nanoTime()}.tmp"
                    val tempUri = FileOps.createFile(
                        cr, treeUri, parentId, tempName, "application/octet-stream"
                    )
                    try {
                        val out = cr.openOutputStream(tempUri, "wt")
                            ?: throw IOException("无法写入 $path")
                        val buffer = ByteArray(64 * 1024)
                        out.use { stream ->
                            while (true) {
                                if (isCancelled()) throw InterruptedIOException("操作已取消")
                                val n = zip.read(buffer)
                                if (n <= 0) break
                                if (n > 0) {
                                    totalBytes += n
                                    if (totalBytes > MAX_EXPANDED_BYTES) {
                                        throw IOException("解压内容超过 2GB，已停止")
                                    }
                                    stream.write(buffer, 0, n)
                                }
                            }
                        }
                        if (FileOps.renameRaw(cr, tempUri, parts.last()) == null) {
                            throw IOException("无法创建文件：$path")
                        }
                    } catch (t: Throwable) {
                        FileOps.delete(cr, tempUri)
                        throw t
                    }
                    files++
                }
                zip.closeEntry()
            }
        }
        return Result(files, totalBytes)
    }

    fun deleteTree(cr: ContentResolver, treeUri: Uri, rootDocId: String) {
        val stack = ArrayDeque<Pair<String, Boolean>>()
        val visited = HashSet<String>()
        stack.addLast(rootDocId to false)
        visited.add(rootDocId)
        while (stack.isNotEmpty()) {
            val (docId, expanded) = stack.removeLast()
            if (expanded) {
                if (!FileOps.delete(cr, FileOps.docUri(treeUri, docId))) {
                    throw IOException("无法删除暂存项目：$docId")
                }
                continue
            }
            stack.addLast(docId to true)
            for (child in FileOps.childrenStrict(cr, treeUri, docId)) {
                if (child.isDir) {
                    if (visited.add(child.documentId)) stack.addLast(child.documentId to false)
                } else if (!FileOps.delete(cr, child.uri)) {
                    throw IOException("无法删除暂存文件：${child.name}")
                }
            }
        }
    }

    fun safeEntryParts(path: String): List<String>? {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || '\\' in path || '\u0000' in path) {
            return null
        }
        val normalized = path.removeSuffix("/")
        if (normalized.isEmpty()) return emptyList()
        val parts = normalized.split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." || ':' in it }) return null
        return parts
    }
}
