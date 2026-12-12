package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 最小化 EXIF 处理：只做两件事
 *   1) 读出拍摄时间 / 机型 / 是否有 GPS（用于按日期归档、隐私提示）
 *   2) 剥离 EXIF 与 XMP（分享前抹掉位置和机型）
 *
 * 手写解析而不是用 android.media.ExifInterface，是因为后者接受 InputStream 需要 API 24+，
 * 而我们要支持到 API 23；同时也避免引入 AndroidX ExifInterface（+200KB）。
 */
object ExifUtil {

    data class Info(
        val dateTimeOriginal: Long,   // 毫秒；0 表示没有
        val make: String?,
        val model: String?,
        val hasGps: Boolean
    )

    private const val MAX_APP1 = 128 * 1024

    /** 读取 JPEG 的 EXIF；不是 JPEG 或没有 EXIF 时返回 null */
    fun read(cr: ContentResolver, uri: Uri): Info? {
        val input = cr.openInputStream(uri) ?: return null
        input.use { ins ->
            val payload = readApp1(ins) ?: return null
            if (!isExif(payload)) return null
            return parseTiff(payload, 6)
        }
    }

    /** 剥离 EXIF / XMP，返回被删除的段数 */
    fun strip(input: InputStream, output: OutputStream): Int {
        val soi = ByteArray(2)
        if (readFully(input, soi, 2) != 2 || (soi[0].toInt() and 0xff) != 0xFF || (soi[1].toInt() and 0xff) != 0xD8) {
            throw IOException("不是 JPEG 文件，无法剥离 EXIF")
        }
        output.write(soi)
        var removed = 0
        while (true) {
            val first = input.read()
            if (first < 0) break
            if ((first and 0xff) != 0xFF) throw IOException("JPEG 结构异常")
            var marker = input.read()
            if (marker < 0) break
            while ((marker and 0xff) == 0xFF) {
                marker = input.read()
                if (marker < 0) return removed
            }
            val m = marker and 0xff
            if (m == 0xD8 || m == 0x01 || (m in 0xD0..0xD7)) {
                output.write(0xFF); output.write(m)
                continue
            }
            if (m == 0xDA) {
                output.write(0xFF); output.write(m)
                copyRest(input, output)
                break
            }
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) break
            val len = ((hi and 0xff) shl 8) or (lo and 0xff)
            if (len < 2) throw IOException("JPEG 段长度异常")
            val payload = ByteArray(len - 2)
            if (readFully(input, payload, payload.size) != payload.size) break
            val drop = m == 0xE1 && (isExif(payload) || isXmp(payload))
            if (drop) {
                removed++
            } else {
                output.write(0xFF); output.write(m)
                output.write(hi and 0xff); output.write(lo and 0xff)
                output.write(payload)
            }
        }
        output.flush()
        return removed
    }

    // ---------------- 内部实现 ----------------

    /** 只读第一个 APP1 段的内容（跳过 APP0/JFIF） */
    private fun readApp1(ins: InputStream): ByteArray? {
        val soi = ByteArray(2)
        if (readFully(ins, soi, 2) != 2) return null
        if ((soi[0].toInt() and 0xff) != 0xFF || (soi[1].toInt() and 0xff) != 0xD8) return null
        while (true) {
            val first = ins.read()
            if (first < 0) return null
            if ((first and 0xff) != 0xFF) return null
            var marker = ins.read()
            if (marker < 0) return null
            while ((marker and 0xff) == 0xFF) {
                marker = ins.read()
                if (marker < 0) return null
            }
            val m = marker and 0xff
            if (m == 0xDA) return null
            val hi = ins.read()
            val lo = ins.read()
            if (hi < 0 || lo < 0) return null
            val len = ((hi and 0xff) shl 8) or (lo and 0xff)
            if (len < 2) return null
            val size = len - 2
            if (m == 0xE1 && size in 1..MAX_APP1) {
                val payload = ByteArray(size)
                if (readFully(ins, payload, size) != size) return null
                return payload
            }
            if (size > MAX_APP1) return null
            var left = size.toLong()
            while (left > 0) {
                val skipped = ins.skip(left)
                if (skipped <= 0) return null
                left -= skipped
            }
        }
    }

    private fun isExif(b: ByteArray): Boolean =
        b.size > 6 && b[0] == 'E'.code.toByte() && b[1] == 'x'.code.toByte() &&
            b[2] == 'i'.code.toByte() && b[3] == 'f'.code.toByte() && b[4].toInt() == 0 && b[5].toInt() == 0

    private fun isXmp(b: ByteArray): Boolean {
        val head = "http://ns.adobe.com/xap/1.0/"
        if (b.size <= head.length) return false
        for (i in head.indices) if (b[i] != head[i].toByte()) return false
        return true
    }

    private fun parseTiff(b: ByteArray, base: Int): Info? {
        if (base + 8 > b.size) return null
        val order = ((b[base].toInt() and 0xff) shl 8) or (b[base + 1].toInt() and 0xff)
        val little = when (order) {
            0x4949 -> true
            0x4D4D -> false
            else -> return null
        }

        fun u16(off: Int): Int =
            if (little) ((b[off + 1].toInt() and 0xff) shl 8) or (b[off].toInt() and 0xff)
            else ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

        fun u32(off: Int): Long =
            if (little) {
                ((b[off + 3].toLong() and 0xff) shl 24) or ((b[off + 2].toLong() and 0xff) shl 16) or
                    ((b[off + 1].toLong() and 0xff) shl 8) or (b[off].toLong() and 0xff)
            } else {
                ((b[off].toLong() and 0xff) shl 24) or ((b[off + 1].toLong() and 0xff) shl 16) or
                    ((b[off + 2].toLong() and 0xff) shl 8) or (b[off + 3].toLong() and 0xff)
            }

        if (u16(base + 2) != 42) return null
        val ifd0 = base + u32(base + 4).toInt()
        if (ifd0 + 2 > b.size) return null

        var dateStr: String? = null
        var make: String? = null
        var model: String? = null
        var hasGps = false
        var exifIfd = -1

        fun asciiAt(entry: Int, count: Long): String? {
            val off = if (count <= 4) entry + 8 else base + u32(entry + 8).toInt()
            val end = minOf(b.size, off + count.toInt())
            if (off < 0 || off >= end) return null
            var realEnd = end
            while (realEnd > off && b[realEnd - 1].toInt() == 0) realEnd--
            return String(b, off, realEnd - off, Charsets.ISO_8859_1).trim()
        }

        fun walk(off: Int, onEntry: (tag: Int, entry: Int, count: Long) -> Unit) {
            val n = u16(off)
            for (i in 0 until n) {
                val e = off + 2 + i * 12
                if (e + 12 > b.size) break
                onEntry(u16(e), e, u32(e + 4))
            }
        }

        walk(ifd0) { tag, e, count ->
            when (tag) {
                0x010F -> make = asciiAt(e, count)
                0x0110 -> model = asciiAt(e, count)
                0x8769 -> exifIfd = base + u32(e + 8).toInt()
                0x8825 -> hasGps = true
            }
        }
        if (exifIfd in 0 until b.size) {
            walk(exifIfd) { tag, e, count ->
                if (tag == 0x9003) dateStr = asciiAt(e, count)
            }
        }

        var millis = 0L
        if (dateStr != null && dateStr!!.length >= 19) {
            try {
                val df = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.ROOT)
                df.timeZone = TimeZone.getDefault()
                millis = df.parse(dateStr!!)?.time ?: 0L
            } catch (e: Exception) {
                millis = 0L
            }
        }
        return Info(millis, make, model, hasGps)
    }

    private fun readFully(ins: InputStream, buf: ByteArray, len: Int): Int {
        var read = 0
        while (read < len) {
            val n = ins.read(buf, read, len - read)
            if (n <= 0) break
            read += n
        }
        return read
    }

    private fun copyRest(ins: InputStream, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
    }
}
