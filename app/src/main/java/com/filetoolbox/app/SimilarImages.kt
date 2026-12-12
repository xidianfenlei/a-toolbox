package com.filetoolbox.app

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.IOException
import java.util.Locale

/**
 * 相似图片检测：64 位 dHash（差分哈希）。
 * 把图缩到 9×8 灰度，比较相邻像素亮度，得到 64 位指纹；
 * 两张图的指纹汉明距离越小越相似。字节不同但视觉几乎一样的图也能找出来。
 */
object SimilarImages {

    enum class Level(val threshold: Int, val label: String) {
        STRICT(4, "严格（几乎一模一样）"),
        STANDARD(6, "标准（推荐）"),
        LOOSE(10, "宽松（连相似的一起找）")
    }

    data class Group(val hash: Long, val files: List<DocEntry>)

    private val IMAGE_EXT = setOf(
        "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif", "tif", "tiff", "dng"
    )

    fun isImage(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return false
        return name.substring(dot + 1).lowercase(Locale.ROOT) in IMAGE_EXT
    }

    fun find(
        cr: ContentResolver,
        treeUri: Uri,
        rootDocId: String,
        recursive: Boolean,
        level: Level,
        log: (String) -> Unit,
        progress: (Int, Int) -> Unit,
        isCancelled: () -> Boolean
    ): List<Group> {
        val images = FileOps.collectFiles(cr, treeUri, rootDocId, recursive)
            .filter { isImage(it.name) }
        log("🖼 找到 ${images.size} 张图片")
        if (images.size < 2) return emptyList()

        val hashes = LongArray(images.size)
        val valid = BooleanArray(images.size)
        var done = 0
        var failed = 0
        for (i in images.indices) {
            if (isCancelled()) {
                log("⏹ 已被用户取消")
                return emptyList()
            }
            val h = try {
                hash(cr, images[i].uri)
            } catch (t: Throwable) {
                null
            }
            if (h == null) {
                failed++
            } else {
                hashes[i] = h
                valid[i] = true
            }
            done++
            progress(done, images.size)
        }
        if (failed > 0) log("ⓘ 有 $failed 张无法解码，已跳过")

        val parent = IntArray(images.size) { it }
        fun findRoot(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val next = parent[c]
                parent[c] = r
                c = next
            }
            return r
        }

        var compared = 0
        for (i in images.indices) {
            if (!valid[i]) continue
            for (j in i + 1 until images.size) {
                if (!valid[j]) continue
                compared++
                if (java.lang.Long.bitCount(hashes[i] xor hashes[j]) <= level.threshold) {
                    val a = findRoot(i)
                    val b = findRoot(j)
                    if (a != b) parent[a] = b
                }
            }
        }
        log("🔍 完成 ${compared} 次比对（阈值 ≤${level.threshold}）")

        val buckets = LinkedHashMap<Int, MutableList<DocEntry>>()
        for (i in images.indices) {
            if (!valid[i]) continue
            buckets.getOrPut(findRoot(i)) { mutableListOf() }.add(images[i])
        }
        val groups = ArrayList<Group>()
        for ((root, list) in buckets) {
            if (list.size > 1) groups.add(Group(hashes[root], list))
        }
        groups.sortByDescending { g -> g.files.sumOf { maxOf(0L, it.size) } }
        return groups
    }

    /** 计算 64 位 dHash；无法解码返回 null */
    fun hash(cr: ContentResolver, uri: Uri): Long? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > 64 && bounds.outHeight / sample > 64) sample *= 2

        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: return null

        val small = Bitmap.createScaledBitmap(bmp, 9, 8, true)
        if (small !== bmp) bmp.recycle()
        if (small.width < 9 || small.height < 8) {
            small.recycle()
            throw IOException("图片尺寸过小")
        }

        var hash = 0L
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val left = lum(small.getPixel(x, y))
                val right = lum(small.getPixel(x + 1, y))
                hash = (hash shl 1) or (if (left > right) 1L else 0L)
            }
        }
        small.recycle()
        return hash
    }

    private fun lum(color: Int): Int =
        (((color shr 16) and 0xff) * 299 + ((color shr 8) and 0xff) * 587 + (color and 0xff) * 114) / 1000
}
