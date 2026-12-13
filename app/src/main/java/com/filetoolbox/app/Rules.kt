package com.filetoolbox.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自定义分类规则引擎。
 * 匹配方式：后缀列表 / 通配符 / 正则；目标路径支持 {yyyy} {MM} {dd} {name} {ext} 模板与多级目录。
 * 规则按顺序匹配，第一条命中即止。
 */
object Rules {

    const val KIND_EXT = "EXT"
    const val KIND_WILDCARD = "WILDCARD"
    const val KIND_REGEX = "REGEX"

    data class Rule(
        val id: Long,
        val name: String,
        val kind: String,
        val pattern: String,
        val target: String,
        val enabled: Boolean = true
    )

    data class Stats(var moved: Int = 0, var skipped: Int = 0, var unmatched: Int = 0)

    private const val PREF = "rules"
    private const val KEY = "list"

    fun load(context: Context): MutableList<Rule> {
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        if (raw.isBlank()) return defaultRules().toMutableList()
        val out = parse(raw)
        return if (out.isEmpty()) defaultRules().toMutableList() else out.toMutableList()
    }

    fun save(context: Context, list: List<Rule>) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY, toTsv(list)).apply()
    }

    /** SharedPreferences 里到底存没存过规则（空 = 首次运行，或换签名重装后） */
    fun hasStored(context: Context): Boolean =
        (context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, "") ?: "").isNotBlank()

    private fun toTsv(list: List<Rule>): String = list.joinToString("\n") { r ->
        listOf(
            r.id.toString(), escape(r.name), r.kind, escape(r.pattern), escape(r.target),
            if (r.enabled) "1" else "0"
        ).joinToString("\t")
    }

    private fun parse(raw: String): List<Rule> {
        val out = ArrayList<Rule>()
        for (line in raw.split('\n')) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            if (p.size < 6) continue
            out.add(
                Rule(
                    id = p[0].toLongOrNull() ?: 0L,
                    name = unescape(p[1]),
                    kind = p[2],
                    pattern = unescape(p[3]),
                    target = unescape(p[4]),
                    enabled = p[5] == "1"
                )
            )
        }
        return out
    }

    // ---------------- 落盘：<选定目录>/._filetoolbox/rules.tsv ----------------
    // 换签名重装 / 清应用数据会清空 SharedPreferences，但文件夹里的这份不会丢。

    private const val FILE = "rules.tsv"

    /** 从选定目录的 rules.tsv 读规则；文件不存在或读失败返回 null */
    fun readFromFolder(cr: ContentResolver, treeUri: Uri): List<Rule>? {
        return try {
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            val dir = FileOps.findChild(cr, treeUri, rootId, Journal.DIR) ?: return null
            if (!dir.isDir) return null
            val f = FileOps.children(cr, treeUri, dir.documentId)
                .firstOrNull { !it.isDir && it.name.lowercase().startsWith(FILE) } ?: return null
            val list = parse(FileOps.readText(cr, f.uri))
            if (list.isEmpty()) null else list
        } catch (t: Throwable) {
            null
        }
    }

    /** 把规则写进选定目录（复用已有文件，避免被系统补成 rules.tsv.txt 后越堆越多） */
    fun writeToFolder(cr: ContentResolver, treeUri: Uri, list: List<Rule>): Boolean {
        return try {
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            val dir = FileOps.ensureDir(cr, treeUri, rootId, Journal.DIR)
            val existing = FileOps.children(cr, treeUri, dir.documentId)
                .firstOrNull { !it.isDir && it.name.lowercase().startsWith(FILE) }
            val uri = existing?.uri
                ?: FileOps.createFile(cr, treeUri, dir.documentId, FILE, "application/octet-stream")
            cr.openOutputStream(uri, "wt")?.use { it.write(toTsv(list).toByteArray(Charsets.UTF_8)) }
            true
        } catch (t: Throwable) {
            false
        }
    }

    fun defaultRules(): List<Rule> = listOf(
        Rule(1, "图片", KIND_EXT, "jpg,jpeg,png,gif,webp,heic,heif,bmp", "IMAGE"),
        Rule(2, "音频", KIND_EXT, "mp3,flac,wav,m4a,aac,ogg,opus,wma", "AUDIO"),
        Rule(3, "视频", KIND_EXT, "mp4,mkv,avi,mov,webm,3gp,m4v", "VIDEO"),
        Rule(4, "文档", KIND_EXT, "pdf,doc,docx,xls,xlsx,ppt,pptx,txt,md,epub,rtf,csv", "DOCUMENT"),
        Rule(5, "压缩包", KIND_EXT, "zip,rar,7z,tar,gz,bz2,xz,iso,apk", "ARCHIVE")
    )

    /** 判断某个文件名是否命中规则 */
    fun matches(rule: Rule, fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return when (rule.kind) {
            KIND_EXT -> {
                val dot = lower.lastIndexOf('.')
                if (dot <= 0) false
                else {
                    val ext = lower.substring(dot + 1)
                    rule.pattern.split(',', ' ', ';').map { it.trim().removePrefix(".") }
                        .any { it.isNotEmpty() && it == ext }
                }
            }
            KIND_WILDCARD -> {
                val re = wildcardToRegex(rule.pattern)
                Regex(re, RegexOption.IGNORE_CASE).matches(fileName)
            }
            KIND_REGEX -> Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(fileName)
            else -> false
        }
    }

    private fun wildcardToRegex(pattern: String): String {
        val sb = StringBuilder()
        for (c in pattern) {
            when (c) {
                '*' -> sb.append(".*")
                '?' -> sb.append(".")
                '.', '(', ')', '[', ']', '{', '}', '+', '^', '$', '|', '\\' -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    fun expandTarget(template: String, fileName: String, lastModified: Long): List<String> {
        val ts = if (lastModified > 0) lastModified else System.currentTimeMillis()
        val d = Date(ts)
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot + 1).lowercase(Locale.ROOT) else ""
        val text = template
            .replace("{yyyy}", SimpleDateFormat("yyyy", Locale.ROOT).format(d))
            .replace("{MM}", SimpleDateFormat("MM", Locale.ROOT).format(d))
            .replace("{dd}", SimpleDateFormat("dd", Locale.ROOT).format(d))
            .replace("{name}", stem)
            .replace("{ext}", ext)
        return text.split('/').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun organize(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        recursive: Boolean,
        rules: List<Rule>,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean,
        record: ((Journal.Item) -> Unit)? = null
    ): Stats {
        val stats = Stats()
        val active = rules.filter { it.enabled }
        if (active.isEmpty()) {
            log("没有启用的规则")
            return stats
        }
        val files = FileOps.collectFiles(cr, treeUri, rootDocId, recursive)
        log("📂 待匹配 ${files.size} 个文件，规则 ${active.size} 条")

        val dirCache = HashMap<String, String>()
        val namesCache = HashMap<String, MutableSet<String>>()

        files.forEachIndexed { index, f ->
            progress(index + 1, files.size)
            if (isCancelled()) {
                log("⏹ 已被用户取消")
                return stats
            }
            val rule = active.firstOrNull { matches(it, f.name) }
            if (rule == null) {
                stats.unmatched++
                return@forEachIndexed
            }
            try {
                val segments = expandTarget(rule.target, f.name, f.lastModified)
                if (segments.isEmpty()) throw IllegalArgumentException("目标是空的")

                var parentId = rootDocId
                val pathKey = segments.joinToString("/")
                parentId = dirCache.getOrPut(pathKey) {
                    var id = rootDocId
                    for (seg in segments) {
                        id = FileOps.ensureDir(cr, treeUri, id, seg).documentId
                    }
                    namesCache[pathKey] = FileOps.children(cr, treeUri, id)
                        .map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
                    log("📁 ${rule.name} → $pathKey")
                    id
                }
                // 已经在目标目录里就跳过。否则重复运行会把文件改成「名字 (1).ext」，每跑一次多一层，
                // 而且同目录“改名式移动”会走复制+删除回退，风险白担。
                if (parentId == f.parentDocId) {
                    stats.skipped++
                    log("⏭ 已在目标位置：${f.name}")
                    return@forEachIndexed
                }
                val taken = namesCache.getOrPut(pathKey) { mutableSetOf() }
                val target = FileOps.uniqueName(f.name, taken)
                FileOps.move(cr, treeUri, f, parentId, target)
                taken.add(target.lowercase(Locale.ROOT))
                record?.invoke(
                    Journal.Item(Journal.TYPE_MOVE, f.documentId, f.parentDocId, f.name, parentId, target)
                )
                stats.moved++
                log("✔ ${f.name} → $pathKey/$target")
            } catch (t: Throwable) {
                stats.skipped++
                log("✖ ${f.name} 失败: ${t.message}")
            }
        }
        return stats
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun unescape(s: String) = s.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")
}
