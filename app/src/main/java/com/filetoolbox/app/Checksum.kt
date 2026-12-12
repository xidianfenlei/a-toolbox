package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** SHA-256 清单：生成与被校验 */
object Checksum {

    private const val DIR = Journal.DIR
    private const val PREFIX = "manifest-"

    data class Row(val path: String, val name: String, val size: Long, val hash: String)

    data class VerifyResult(val ok: Int, val changed: Int, val missing: Int, val extra: Int)

    fun sha256(cr: ContentResolver, uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        (cr.openInputStream(uri) ?: throw IOException("无法读取")).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val sb = StringBuilder()
        for (b in digest.digest()) sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** 生成清单并写入 ._filetoolbox/manifest-时间.tsv，返回 (文件名, 条目数) */
    fun buildManifest(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean
    ): Pair<String, Int> {
        val rows = ArrayList<Row>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue.addLast(rootDocId to "")
        while (queue.isNotEmpty()) {
            val (id, path) = queue.removeFirst()
            val children = try {
                FileOps.children(cr, treeUri, id)
            } catch (t: Throwable) {
                continue
            }
            for (c in children) {
                if (c.isDir) {
                    if (c.name == DIR) continue
                    queue.addLast(c.documentId to if (path.isEmpty()) c.name else "$path/${c.name}")
                } else {
                    if (isCancelled()) return "" to 0
                    val rel = if (path.isEmpty()) c.name else "$path/${c.name}"
                    progress(rows.size + 1, rows.size + 1)
                    val h = try {
                        sha256(cr, c.uri)
                    } catch (t: Throwable) {
                        log("✖ ${c.name}: ${t.message}")
                        continue
                    }
                    rows.add(Row(rel, c.name, c.size, h))
                }
            }
        }
        if (rows.isEmpty()) return "" to 0

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val fileName = "$PREFIX$stamp.tsv"
        val rootId = rootDocId
        val dir = FileOps.ensureDir(cr, treeUri, rootId, DIR)
        val uri = FileOps.createFile(cr, treeUri, dir.documentId, fileName, "text/tab-separated-values")
        val text = rows.joinToString("\n") { "${it.path}\t${it.name}\t${it.size}\t${it.hash}" }
        val out = cr.openOutputStream(uri, "wt") ?: throw IOException("无法写入清单")
        out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        log("📄 清单已写入 $DIR/$fileName（${rows.size} 条）")
        return fileName to rows.size
    }

    /** 用最近一份清单校验当前目录 */
    fun verifyLatest(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        log: (String) -> Unit,
        isCancelled: () -> Boolean
    ): VerifyResult? {
        val dir = FileOps.findChild(cr, treeUri, rootDocId, DIR) ?: return null
        if (!dir.isDir) return null
        val files = FileOps.children(cr, treeUri, dir.documentId)
            .filter { it.name.startsWith(PREFIX) && it.name.endsWith(".tsv") }
            .sortedByDescending { it.name }
        val latest = files.firstOrNull() ?: return null

        val content = FileOps.readText(cr, latest.uri)
        val expected = LinkedHashMap<String, Row>()
        for (line in content.split('\n')) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            if (p.size < 4) continue
            expected[p[0]] = Row(p[0], p[1], p[2].toLongOrNull() ?: 0L, p[3])
        }
        log("🔍 对比清单 ${latest.name}（${expected.size} 条）")

        var ok = 0
        var changed = 0
        var extra = 0
        val seen = HashSet<String>()

        val queue = ArrayDeque<Pair<String, String>>()
        queue.addLast(rootDocId to "")
        while (queue.isNotEmpty()) {
            if (isCancelled()) break
            val (id, path) = queue.removeFirst()
            val children = try {
                FileOps.children(cr, treeUri, id)
            } catch (t: Throwable) {
                continue
            }
            for (c in children) {
                if (c.isDir) {
                    if (c.name == DIR) continue
                    queue.addLast(c.documentId to if (path.isEmpty()) c.name else "$path/${c.name}")
                } else {
                    val rel = if (path.isEmpty()) c.name else "$path/${c.name}"
                    val old = expected[rel]
                    if (old == null) {
                        extra++
                        log("➕ 清单里没有：$rel")
                        continue
                    }
                    seen.add(rel)
                    val h = try {
                        sha256(cr, c.uri)
                    } catch (t: Throwable) {
                        continue
                    }
                    if (h == old.hash) ok++ else {
                        changed++
                        log("⚠️ 内容变了：$rel")
                    }
                }
            }
        }
        val missing = expected.keys.count { it !in seen }
        return VerifyResult(ok, changed, missing, extra)
    }
}
