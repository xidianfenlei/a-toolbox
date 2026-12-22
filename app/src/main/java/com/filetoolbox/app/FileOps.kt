package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.util.Locale

/** SAF 文档条目的轻量快照 */
class DocEntry(
    val uri: Uri,
    val documentId: String,
    val name: String,
    val mime: String,
    val size: Long,
    val lastModified: Long,
    val parentDocId: String = ""
) {
    val isDir: Boolean get() = mime == Document.MIME_TYPE_DIR
}

object FileOps {

    enum class SwapResult { SUCCESS, BACKUP_REMAINS, FAILED_RESTORED, FAILED_BEFORE_SWAP }

    /** 复制过程中的临时文件名前缀（点开头，会被当作隐藏文件跳过） */
    const val TEMP_PREFIX = ".fbtmp_"

    private val PROJECTION = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED
    )

    fun docUri(treeUri: Uri, docId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    /** 列出目录下的直接子项 */
    fun children(cr: ContentResolver, treeUri: Uri, parentDocId: String): List<DocEntry> =
        readChildren(cr, treeUri, parentDocId, strict = false)

    /** Strict variant for operations where treating a failed listing as an empty directory is unsafe. */
    fun childrenStrict(cr: ContentResolver, treeUri: Uri, parentDocId: String): List<DocEntry> =
        readChildren(cr, treeUri, parentDocId, strict = true)

    private fun readChildren(
        cr: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        strict: Boolean
    ): List<DocEntry> {
        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val out = ArrayList<DocEntry>()
        val cursor = try {
            cr.query(childUri, PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            if (strict) throw IOException("无法读取目录", e) else null
        } ?: if (strict) throw IOException("无法读取目录") else return out

        cursor.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                out.add(
                    DocEntry(
                        uri = docUri(treeUri, id),
                        documentId = id,
                        name = c.getString(1) ?: "",
                        mime = c.getString(2) ?: "",
                        size = if (c.isNull(3)) -1L else c.getLong(3),
                        lastModified = if (c.isNull(4)) 0L else c.getLong(4),
                        parentDocId = parentDocId
                    )
                )
            }
        }
        return out
    }

    fun findChildStrict(cr: ContentResolver, treeUri: Uri, parentDocId: String, name: String): DocEntry? =
        childrenStrict(cr, treeUri, parentDocId).firstOrNull { it.name.equals(name, ignoreCase = true) }

    /**
     * 广度优先收集文件；recursive=false 只看第一层。
     * skipDirNames（大写）内的目录整体跳过，避免重复整理已生成的类别目录。
     */
    fun collectFiles(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        recursive: Boolean,
        skipDirNames: Set<String> = emptySet()
    ): List<DocEntry> {
        val files = ArrayList<DocEntry>()
        val queue = ArrayDeque<String>()
        queue.addLast(rootDocId)
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (e in children(cr, treeUri, parent)) {
                if (e.isDir) {
                    if (!recursive) continue
                    if (e.name.startsWith(".")) continue
                    if (e.name.uppercase(Locale.ROOT) in skipDirNames) continue
                    queue.addLast(e.documentId)
                } else if (!e.name.startsWith(".")) {
                    files.add(e)
                }
            }
        }
        return files
    }

    fun findChild(cr: ContentResolver, treeUri: Uri, parentDocId: String, name: String): DocEntry? =
        children(cr, treeUri, parentDocId).firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** 找到或创建子文件夹 */
    fun ensureDir(cr: ContentResolver, treeUri: Uri, parentDocId: String, name: String): DocEntry {
        findChild(cr, treeUri, parentDocId, name)?.let { if (it.isDir) return it }
        val created = try {
            DocumentsContract.createDocument(cr, docUri(treeUri, parentDocId), Document.MIME_TYPE_DIR, name)
        } catch (e: Exception) {
            null
        }
        if (created == null) {
            findChild(cr, treeUri, parentDocId, name)?.let { if (it.isDir) return it }
            throw IOException("无法创建文件夹 $name")
        }
        return DocEntry(
            uri = created,
            documentId = DocumentsContract.getDocumentId(created),
            name = name,
            mime = Document.MIME_TYPE_DIR,
            size = -1L,
            lastModified = 0L,
            parentDocId = parentDocId
        )
    }

    fun ensureDirStrict(cr: ContentResolver, treeUri: Uri, parentDocId: String, name: String): DocEntry {
        findChildStrict(cr, treeUri, parentDocId, name)?.let {
            if (it.isDir) return it
            throw IOException("同名文件已存在：$name")
        }
        val created = try {
            DocumentsContract.createDocument(cr, docUri(treeUri, parentDocId), Document.MIME_TYPE_DIR, name)
        } catch (e: Exception) {
            throw IOException("无法创建文件夹 $name", e)
        }
        if (created == null) {
            findChildStrict(cr, treeUri, parentDocId, name)?.let { if (it.isDir) return it }
            throw IOException("无法创建文件夹 $name")
        }
        return DocEntry(
            uri = created,
            documentId = DocumentsContract.getDocumentId(created),
            name = name,
            mime = Document.MIME_TYPE_DIR,
            size = -1L,
            lastModified = 0L,
            parentDocId = parentDocId
        )
    }

    fun createFile(cr: ContentResolver, treeUri: Uri, parentDocId: String, name: String, mime: String): Uri {
        val uri = try {
            DocumentsContract.createDocument(cr, docUri(treeUri, parentDocId), mime, name)
        } catch (e: Exception) {
            null
        }
        return uri ?: throw IOException("无法创建文件 $name")
    }

    fun renameRaw(cr: ContentResolver, uri: Uri, newName: String): Uri? =
        try {
            DocumentsContract.renameDocument(cr, uri, newName)
        } catch (e: Exception) {
            null
        }

    fun rename(cr: ContentResolver, uri: Uri, newName: String): Boolean =
        renameRaw(cr, uri, newName) != null

    fun delete(cr: ContentResolver, uri: Uri): Boolean =
        try {
            DocumentsContract.deleteDocument(cr, uri)
        } catch (e: Exception) {
            false
        }

    /**
     * 复制：先写成隐藏临时文件，成功后改名为目标名。
     * 中途失败/被中断只会留下 .fbtmp_ 隐藏文件，不会出现“看起来正常但内容不完整”的文件。
     */
    fun copyFile(
        cr: ContentResolver,
        treeUri: Uri,
        src: DocEntry,
        destParentDocId: String,
        destName: String,
        buffer: ByteArray = ByteArray(64 * 1024)
    ): Uri {
        val mime = if (src.mime.isBlank()) "application/octet-stream" else src.mime
        val tag = System.nanoTime().toString().takeLast(9)
        val tempName = TEMP_PREFIX + tag + "_" + destName.take(60)
        val tempUri = createFile(cr, treeUri, destParentDocId, tempName, mime)
        try {
            val input = cr.openInputStream(src.uri) ?: throw IOException("无法读取 ${src.name}")
            var copied = 0L
            input.use { ins ->
                val out = cr.openOutputStream(tempUri, "wt") ?: throw IOException("无法写入 $tempName")
                out.use { os ->
                    while (true) {
                        val n = ins.read(buffer)
                        if (n <= 0) break
                        os.write(buffer, 0, n)
                        copied += n
                    }
                    os.flush()
                }
            }
            if (src.size >= 0 && copied != src.size) {
                throw IOException("复制字节数不符：预期 ${src.size}，实际 $copied")
            }
            val storedSize = byteSize(tempUri, cr)
            if (storedSize >= 0 && storedSize != copied) {
                throw IOException("目标文件大小不符：写入 $copied 字节，实际 $storedSize 字节")
            }
            return renameRaw(cr, tempUri, destName) ?: throw IOException("临时文件改名失败: $destName")
        } catch (t: Throwable) {
            delete(cr, tempUri)
            throw IOException("复制 ${src.name} 失败: ${t.message}")
        }
    }

    fun copyAndDelete(
        cr: ContentResolver,
        treeUri: Uri,
        src: DocEntry,
        destParentDocId: String,
        destName: String
    ) {
        copyFile(cr, treeUri, src, destParentDocId, destName)
        if (!delete(cr, src.uri)) throw IOException("已复制为 $destName，但删除源文件失败")
    }

    /**
     * 移动：优先用系统原生 moveDocument（同卷内是元数据操作，几乎瞬时完成），
     * 不支持或抛异常时回退到「复制 + 删除」。
     */
    fun move(
        cr: ContentResolver,
        treeUri: Uri,
        src: DocEntry,
        destParentDocId: String,
        destName: String
    ) {
        var moved: Uri? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && src.parentDocId.isNotBlank()) {
            try {
                moved = DocumentsContract.moveDocument(
                    cr,
                    src.uri,
                    docUri(treeUri, src.parentDocId),
                    docUri(treeUri, destParentDocId)
                )
            } catch (e: Exception) {
                moved = null
            }
        }
        if (moved != null) {
            if (destName != src.name && renameRaw(cr, moved, destName) == null) {
                var rolledBack = false
                try {
                    rolledBack = DocumentsContract.moveDocument(
                        cr,
                        moved,
                        docUri(treeUri, destParentDocId),
                        docUri(treeUri, src.parentDocId)
                    ) != null
                } catch (_: Exception) {
                    // Report that the file may remain in the destination if rollback fails.
                }
                val detail = if (rolledBack) "文件已移回原目录" else "文件可能仍在目标目录"
                throw IOException("移动后改名失败: $destName（$detail）")
            }
            return
        }
        copyAndDelete(cr, treeUri, src, destParentDocId, destName)
    }

    /** 重名时自动加 " (n)"；taken 内须为小写文件名 */
    fun uniqueName(name: String, taken: Set<String>): String {
        if (name.lowercase(Locale.ROOT) !in taken) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "$stem ($i)$ext"
            if (candidate.lowercase(Locale.ROOT) !in taken) return candidate
            i++
        }
    }

    /**
     * 计算 MD5。maxBytes >= 0 时只读前 maxBytes 字节（用于查重的“前缀比对”）；
     * maxBytes < 0 时读全文件。始终流式读取，内存占用固定 64KB。
     */
    fun hash(cr: ContentResolver, uri: Uri, maxBytes: Long = -1L): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
        val buf = ByteArray(64 * 1024)
        var remaining = maxBytes
        val input = cr.openInputStream(uri) ?: throw IOException("无法读取文件")
        input.use { ins ->
            while (true) {
                val want = if (remaining < 0) buf.size else minOf(buf.size.toLong(), remaining).toInt()
                if (want <= 0) break
                val n = ins.read(buf, 0, want)
                if (n <= 0) break
                digest.update(buf, 0, n)
                if (remaining > 0) remaining -= n
            }
        }
        val sb = StringBuilder()
        for (b in digest.digest()) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    fun md5(cr: ContentResolver, uri: Uri): String = hash(cr, uri, -1L)

    /** 读文本文件（上限 2MB，防止把大文件读进内存） */
    fun readText(cr: ContentResolver, uri: Uri, cap: Int = 2 * 1024 * 1024): String {
        val input = cr.openInputStream(uri) ?: throw IOException("无法读取")
        input.use { ins ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                if (out.size() > cap) throw IOException("文件过大")
            }
            return out.toString("UTF-8")
        }
    }

    fun prefixHash(cr: ContentResolver, uri: Uri, bytes: Long = 64L * 1024): String = hash(cr, uri, bytes)

    /**
     * 用 tempUri 的内容替换 target（同目录、同名）：
     * 原件 → 隐藏备份名；临时文件 → 原名；删除备份。
     * 替换失败会尝试恢复原件；如果备份删除失败，会返回 BACKUP_REMAINS 提示调用方。
     */
    fun swapIn(cr: ContentResolver, treeUri: Uri, target: DocEntry, tempUri: Uri): SwapResult {
        val backupName = TEMP_PREFIX + "old_" + target.name.take(50)
        val backup = renameRaw(cr, target.uri, backupName) ?: return SwapResult.FAILED_BEFORE_SWAP
        val swapped = renameRaw(cr, tempUri, target.name)
        if (swapped == null) {
            if (renameRaw(cr, backup, target.name) != null) return SwapResult.FAILED_RESTORED
            throw IOException("替换失败；原文件保存在隐藏备份 $backupName，请勿删除该备份")
        }
        return if (delete(cr, backup)) SwapResult.SUCCESS else SwapResult.BACKUP_REMAINS
    }

    fun byteSize(uri: Uri, cr: ContentResolver): Long = try {
        cr.query(uri, arrayOf(Document.COLUMN_SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (e: Exception) {
        -1L
    }
}
