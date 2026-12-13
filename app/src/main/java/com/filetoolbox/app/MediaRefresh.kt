package com.filetoolbox.app

import android.content.Context
import android.media.MediaScannerConnection

/**
 * 换封面 / 换图之后让系统媒体库重新扫这个文件，否则相册、音乐库、部分阅读器里
 * 显示的还是旧封面（它们缓存了自己那一份）。
 *
 * 为什么不用 MediaStore.createScanRequest：
 *   那个 API 是 Android 10（API 29）才有的，Android 9 及以下根本没有；
 *   而且它要的是 MediaStore 的 content Uri，我们手里只有 SAF 的 document Uri。
 * 所以这里统一用 MediaScannerConnection.scanFile —— 全版本可用，
 * 代价是必须给它一个文件系统绝对路径，由 SAF 的 documentId 反推：
 *   "primary:Music/a.mp3"      → /storage/emulated/0/Music/a.mp3
 *   "1A2B-3C4D:Pictures/b.jpg" → /storage/1A2B-3C4D/Pictures/b.jpg
 */
object MediaRefresh {

    /** docId 形如 "primary:相对路径"；推不出真实路径（比如云盘、USB）就返回 false */
    fun rescan(context: Context, docId: String): Boolean {
        val path = toPath(docId) ?: return false
        return try {
            MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 用「父目录 docId + 文件名」拼一个 docId 再扫描，swapIn 之后原 docId 已失效时用这个 */
    fun rescanChild(context: Context, parentDocId: String, name: String): Boolean =
        rescan(context, "$parentDocId/$name")

    private fun toPath(docId: String): String? {
        val sep = docId.indexOf(':')
        if (sep <= 0 || sep == docId.length - 1) return null
        val volume = docId.substring(0, sep)
        val rel = docId.substring(sep + 1)
        if (rel.isBlank() || rel.startsWith("/")) return null
        if (rel.split('/').any { it == ".." }) return null   // 别被拼出目录穿越
        val base = if (volume.equals("primary", ignoreCase = true)) "/storage/emulated/0"
        else "/storage/$volume"
        return "$base/$rel"
    }
}
