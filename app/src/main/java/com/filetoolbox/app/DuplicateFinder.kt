package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri

object DuplicateFinder {

    data class Group(val size: Long, val hash: String, val files: List<DocEntry>)

    /**
     * 三级比对，尽量少读数据：
     *   1) 文件大小     —— 纯目录元数据，零 I/O
     *   2) 前 64KB 哈希 —— 同尺寸但内容不同的常见情况（不同截图、不同文档）在这一步就被排除
     *   3) 全文件 MD5   —— 只对前两步都相同的文件读取完整内容
     */
    fun find(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        recursive: Boolean,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean
    ): List<Group> {
        val all = FileOps.collectFiles(cr, treeUri, rootDocId, recursive)
        log("📂 扫描到 ${all.size} 个文件")

        val unknown = all.count { it.size <= 0 }
        if (unknown > 0) log("ⓘ 跳过 $unknown 个 0 字节或大小未知的文件")

        val sizeGroups = all.filter { it.size > 0 }.groupBy { it.size }.filter { it.value.size > 1 }
        val candidates = sizeGroups.values.flatten()
        log("① 大小相同：${candidates.size} 个候选（${sizeGroups.size} 组）")
        if (candidates.isEmpty()) return emptyList()

        // 第一层：前缀哈希
        val prefixGroups = ArrayList<List<DocEntry>>()
        var done = 0
        for ((_, list) in sizeGroups) {
            val map = LinkedHashMap<String, MutableList<DocEntry>>()
            for (f in list) {
                if (isCancelled()) {
                    log("⏹ 已被用户取消")
                    return emptyList()
                }
                try {
                    map.getOrPut(FileOps.prefixHash(cr, f.uri)) { mutableListOf() }.add(f)
                } catch (t: Throwable) {
                    log("✖ 读取失败 ${f.name}: ${t.message}")
                }
                done++
                progress(done, candidates.size)
            }
            for (v in map.values) if (v.size > 1) prefixGroups.add(v)
        }

        val need = prefixGroups.sumOf { it.size }
        log("② 前缀相同：$need 个文件需要完整比对")
        if (need == 0) return emptyList()

        // 第二层：全量 MD5
        val byHash = LinkedHashMap<String, MutableList<DocEntry>>()
        var done2 = 0
        for (list in prefixGroups) {
            for (f in list) {
                if (isCancelled()) {
                    log("⏹ 已被用户取消")
                    return emptyList()
                }
                try {
                    byHash.getOrPut(FileOps.md5(cr, f.uri)) { mutableListOf() }.add(f)
                } catch (t: Throwable) {
                    log("✖ 读取失败 ${f.name}: ${t.message}")
                }
                done2++
                progress(done2, need)
            }
        }

        val groups = ArrayList<Group>()
        for ((hash, list) in byHash) {
            if (list.size > 1) groups.add(Group(list[0].size, hash, list))
        }
        groups.sortByDescending { it.size * it.files.size }
        return groups
    }
}
