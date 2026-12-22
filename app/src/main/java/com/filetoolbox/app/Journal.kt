package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.util.UUID

/**
 * 操作日志 + 撤销。
 *
 * 存放位置：选定目录（tree 根）下的隐藏目录 ._filetoolbox/journal.tsv
 *   - 目录名以点开头，本程序的扫描会跳过它，不会把自己整理掉
 *   - 纯文本 TSV，一行一个操作，每行带 taskId / 标题 / 时间戳
 *   - 只保留最近 10 个任务，超过则从最旧的开始丢
 *
 * 只有 MOVE（搬文件）和 RENAME（改名）可撤销；
 * DELETE 和换封面这类型操作不可撤销，只记录不参与回滚。
 */
object Journal {

    const val DIR = "._filetoolbox"
    private const val FILE = "journal.tsv"

    /**
     * 日志文件的 MIME。绝不能用 text/plain —— 多数 DocumentsProvider 会据此
     * 自动给显示名补上 .txt，于是文件变成 journal.tsv.txt，下次按名字就找不到了。
     */
    private const val FILE_MIME = "application/octet-stream"
    private const val KEEP_TASKS = 10
    private const val MAX_LINES = 20000

    const val TYPE_MOVE = "MOVE"
    const val TYPE_RENAME = "RENAME"
    const val TYPE_DELETE = "DELETE"

    data class Item(
        val type: String,
        val docId: String,
        val parentDocId: String,
        val name: String,
        val destParentDocId: String,
        val destName: String
    )

    data class Task(
        val id: String,
        val title: String,
        val time: Long,
        val undoable: Int,
        val total: Int
    )

    // ---------------- 记录 ----------------

    fun append(cr: ContentResolver, treeUri: Uri, title: String, items: List<Item>) {
        if (items.isEmpty()) return
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val dir = FileOps.ensureDir(cr, treeUri, rootId, DIR)
        val taskId = UUID.randomUUID().toString().take(8)
        val now = System.currentTimeMillis()

        val lines = readLines(cr, treeUri, dir).toMutableList()
        for (it in items) {
            if (it.docId.isBlank()) continue
            lines.add(encode(taskId, title, now, it))
        }
        while (lines.size > MAX_LINES) lines.removeAt(0)
        writeLines(cr, treeUri, dir, trimTasks(lines).joinToString("\n"))
    }

    // ---------------- 查询 ----------------

    /** 最近的任务（最新的在前），最多 10 个 */
    fun tasks(cr: ContentResolver, treeUri: Uri): List<Task> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val dir = FileOps.findChild(cr, treeUri, rootId, DIR) ?: return emptyList()
        if (!dir.isDir) return emptyList()

        val byId = LinkedHashMap<String, MutableList<Array<String>>>()
        for (line in readLines(cr, treeUri, dir)) {
            val p = line.split('\t')
            if (p.size < 10 || p[0] != "v1") continue
            byId.getOrPut(p[1]) { mutableListOf() }.add(p.toTypedArray())
        }
        return byId.entries.toList().takeLast(KEEP_TASKS).reversed().map { (id, rows) ->
            val undoable = rows.count { it[4] == TYPE_MOVE || it[4] == TYPE_RENAME }
            Task(
                id = id,
                title = rows.firstOrNull()?.get(2) ?: "",
                time = rows.firstOrNull()?.get(3)?.toLongOrNull() ?: 0L,
                undoable = undoable,
                total = rows.size
            )
        }
    }

    // ---------------- 撤销 ----------------

    /** 撤销指定任务，返回 (成功条数, 失败条数) */
    fun undo(
        cr: ContentResolver,
        treeUri: Uri,
        taskId: String,
        log: (String) -> Unit
    ): Pair<Int, Int> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val dir = FileOps.findChild(cr, treeUri, rootId, DIR) ?: return 0 to 0
        if (!dir.isDir) return 0 to 0

        val all = readLines(cr, treeUri, dir)
        val target = all.map { it.split('\t') }
            .filter { it.size >= 10 && it[0] == "v1" && it[1] == taskId }
        if (target.isEmpty()) {
            log("这个任务的日志已经不存在了")
            return 0 to 0
        }

        var ok = 0
        var fail = 0
        val failedRows = HashSet<String>()
        for (row in target.asReversed()) {
            val type = row[4]
            val docId = row[5]
            val parentDocId = row[6]
            val name = row[7]
            val destParentDocId = row[8]
            val destName = row[9]
            try {
                when (type) {
                    TYPE_MOVE -> {
                        val cur = FileOps.children(cr, treeUri, destParentDocId)
                            .firstOrNull { it.name == destName }
                            ?: throw IllegalStateException("找不到 $destName")
                        val taken = FileOps.children(cr, treeUri, parentDocId)
                            .map { it.name.lowercase() }.toSet()
                        val back = FileOps.uniqueName(name, taken)
                        FileOps.move(cr, treeUri, cur, parentDocId, back)
                        ok++
                        log("↩ $destName → $back")
                    }
                    TYPE_RENAME -> {
                        val cur = FileOps.children(cr, treeUri, parentDocId)
                            .firstOrNull { it.name == destName }
                            ?: throw IllegalStateException("找不到 $destName")
                        if (!FileOps.rename(cr, cur.uri, name)) throw IllegalStateException("改名失败")
                        ok++
                        log("↩ $destName → $name")
                    }
                    else -> log("ⓘ 跳过不可撤销操作：$type $name")
                }
            } catch (t: Throwable) {
                fail++
                failedRows.add(row.joinToString("\t"))
                log("✖ 撤销失败 ${row[7]}: ${t.message}")
            }
        }

        // 全部成功时清掉任务；部分失败时只保留失败行，允许修复后重试。
        val rest = if (fail == 0) {
            all.filterNot { line ->
                val p = line.split('\t')
                p.size >= 10 && p[0] == "v1" && p[1] == taskId
            }
        } else {
            all.filter { line ->
                val p = line.split('\t')
                val isTask = p.size >= 10 && p[0] == "v1" && p[1] == taskId
                !isTask || line in failedRows
            }
        }
        writeLines(cr, treeUri, dir, rest.joinToString("\n"))
        return ok to fail
    }

    // ---------------- 内部 ----------------

    private fun encode(taskId: String, title: String, time: Long, it: Item): String =
        listOf(
            "v1", taskId,
            title.replace('\t', ' ').replace('\n', ' '),
            time.toString(), it.type,
            it.docId, it.parentDocId, it.name, it.destParentDocId, it.destName
        ).joinToString("\t")

    /**
     * 列出目录下所有“看起来是日志”的文件。
     * 兼容历史遗留命名：journal.tsv.txt / journal.tsv (1).txt / Journal.TSV 等。
     * 按修改时间升序（旧的在前），保证多碎片合并后顺序正确。
     */
    private fun journalFiles(cr: ContentResolver, treeUri: Uri, dir: DocEntry): List<DocEntry> =
        try {
            FileOps.children(cr, treeUri, dir.documentId)
                .filter { !it.isDir && it.name.lowercase().startsWith(FILE) }
                .sortedWith(compareBy({ it.lastModified }, { it.name }))
        } catch (e: Exception) {
            emptyList()
        }

    private fun readLines(cr: ContentResolver, treeUri: Uri, dir: DocEntry): List<String> {
        val out = ArrayList<String>()
        for (f in journalFiles(cr, treeUri, dir)) {
            try {
                out += FileOps.readText(cr, f.uri).split('\n').filter { it.isNotBlank() }
            } catch (e: Exception) {
                // 单个碎片坏了不影响其它碎片
            }
        }
        return out.distinct()
    }

    private fun writeLines(cr: ContentResolver, treeUri: Uri, dir: DocEntry, text: String) {
        val existing = journalFiles(cr, treeUri, dir)
        // 优先复用最早那个文件（保住系统给的真实名字），没有才新建
        val uri = existing.firstOrNull()?.uri
            ?: FileOps.createFile(cr, treeUri, dir.documentId, FILE, FILE_MIME)
        val out = cr.openOutputStream(uri, "wt") ?: return
        out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        // 迁移：历史碎片已合并进这一个，删掉其余，避免每跑一次堆一个
        for (f in existing) {
            if (f.uri != uri) FileOps.delete(cr, f.uri)
        }
    }

    /** 只保留最近 KEEP_TASKS 个任务的行 */
    private fun trimTasks(lines: List<String>): List<String> {
        val order = ArrayList<String>()
        for (line in lines) {
            val p = line.split('\t')
            if (p.size < 2) continue
            if (order.isEmpty() || order.last() != p[1]) {
                if (p[1] !in order) order.add(p[1])
            }
        }
        if (order.size <= KEEP_TASKS) return lines
        val keep = order.takeLast(KEEP_TASKS).toSet()
        return lines.filter { line ->
            val p = line.split('\t')
            p.size >= 2 && p[1] in keep
        }
    }
}
