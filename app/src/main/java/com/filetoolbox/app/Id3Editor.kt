package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** 批量编辑 MP3 的常见文本标签：标题 / 艺术家 / 专辑 / 音轨号。保留封面与其他帧。 */
object Id3Editor {

    data class Tags(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val track: String? = null
    ) {
        fun isEmpty(): Boolean =
            title == null && artist == null && album == null && track == null
    }

    private const val MAX_TAG = 16 * 1024 * 1024

    fun writeWithTags(cr: ContentResolver, srcUri: Uri, tags: Tags, out: OutputStream) {
        val input = cr.openInputStream(srcUri) ?: throw IOException("无法读取源文件")
        input.use { writeWithTags(it, tags, out) }
    }

    fun writeWithTags(ins: InputStream, tags: Tags, out: OutputStream) {
        val head = ByteArray(10)
        val n = readFully(ins, head, 10)
        val hasTag = n == 10 && head[0].toInt() == 0x49 && head[1].toInt() == 0x44 && head[2].toInt() == 0x33
        var version = 3
        var frames: MutableList<ByteArray> = ArrayList()

        if (hasTag) {
            version = head[3].toInt() and 0xff
            if (version < 3) throw IOException("ID3v2.$version 过旧，暂不支持")
            val flags = head[5].toInt() and 0xff
            if (flags and 0x80 != 0) throw IOException("标签含 unsynchronisation，暂不支持")
            val size = syncsafe(head, 6)
            if (size < 0 || size > MAX_TAG) throw IOException("标签大小异常")
            val body = ByteArray(size)
            if (readFully(ins, body, size) != size) throw IOException("标签数据不完整")
            if (flags and 0x10 != 0) skipFully(ins, 10)
            frames = parseFrames(body, version)
        }

        // 需要替换的帧 id
        val drop = HashSet<String>()
        if (tags.title != null) drop.add("TIT2")
        if (tags.artist != null) drop.add("TPE1")
        if (tags.album != null) drop.add("TALB")
        if (tags.track != null) drop.add("TRCK")

        val kept = frames.filter { f -> String(f, 0, 4, Charsets.ISO_8859_1) !in drop }
            .map { normalizeFrame(it, version) }
        val added = ArrayList<ByteArray>()
        tags.title?.let { added.add(textFrame("TIT2", it, version)) }
        tags.artist?.let { added.add(textFrame("TPE1", it, version)) }
        tags.album?.let { added.add(textFrame("TALB", it, version)) }
        tags.track?.let { added.add(textFrame("TRCK", it, version)) }

        var total = apicSize(kept)
        for (f in added) total += f.size

        val header = ByteArray(10)
        header[0] = 0x49; header[1] = 0x44; header[2] = 0x33
        header[3] = (if (version >= 4) 4 else 3).toByte()
        header[4] = 0; header[5] = 0
        writeSyncsafe(header, 6, total)

        out.write(header)
        for (f in kept) out.write(f)
        for (f in added) out.write(f)
        if (!hasTag && n > 0) out.write(head, 0, n)
        copyRest(ins, out)
        out.flush()
    }

    /** 校验：输出里是否包含指定 id 的帧 */
    fun hasFrame(cr: ContentResolver, uri: Uri, frameId: String): Boolean {
        val input = cr.openInputStream(uri) ?: return false
        input.use { ins ->
            val head = ByteArray(10)
            if (readFully(ins, head, 10) != 10) return false
            if (head[0].toInt() != 0x49 || head[2].toInt() != 0x33) return false
            val version = head[3].toInt() and 0xff
            val size = syncsafe(head, 6)
            if (size <= 0 || size > MAX_TAG) return false
            val body = ByteArray(size)
            if (readFully(ins, body, size) != size) return false
            return try {
                parseFrames(body, version)
                    .any { String(it, 0, 4, Charsets.ISO_8859_1) == frameId }
            } catch (e: Exception) {
                false
            }
        }
    }

    // ---------------- 内部 ----------------

    private fun apicSize(frames: List<ByteArray>): Int {
        var total = 0
        for (f in frames) total += f.size
        return total
    }

    /**
     * 解析帧表。要求帧“正好铺满”整个标签体（末尾允许全零 padding）；
     * 不自洽就抛异常，调用方放弃改写 —— 原文件一个字节都不动。
     *
     * 为什么两套长度编码都要试：规范上 v2.4 帧长是 syncsafe、v2.3 是普通 32 位，
     * 但现实中有大量文件写反了（iTunes 系和不少安卓工具都干过）。
     * 以前只按规范硬解析，遇到这类文件会算出错误长度、把封面截断再写回，属于静默损坏。
     */
    private fun parseFrames(body: ByteArray, version: Int): MutableList<ByteArray> {
        if (version >= 4) {
            scanFrames(body, sync = true)?.let { return it }
            scanFrames(body, sync = false)?.let { return it }
        } else {
            scanFrames(body, sync = false)?.let { return it }
            scanFrames(body, sync = true)?.let { return it }
        }
        throw IOException("ID3v2.$version 帧结构不自洽（疑似非标准写法），已放弃改写，原文件未改动")
    }

    /** 按指定长度编码扫描一遍；结构不自洽返回 null */
    private fun scanFrames(body: ByteArray, sync: Boolean): MutableList<ByteArray>? {
        val out = ArrayList<ByteArray>()
        var p = 0
        while (p < body.size) {
            if (body[p].toInt() == 0) {
                for (q in p until body.size) if (body[q].toInt() != 0) return null
                return out
            }
            if (p + 10 > body.size) return null
            val id = String(body, p, 4, Charsets.ISO_8859_1)
            if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) return null
            val size = if (sync) syncsafeStrict(body, p + 4) else plain32(body, p + 4)
            if (size < 0 || p + 10 + size > body.size) return null
            out.add(body.copyOfRange(p, p + 10 + size))
            p += 10 + size
        }
        return out
    }

    /** syncsafe 解码；任一字节带高位就不是合法 syncsafe，返回 -1 */
    private fun syncsafeStrict(b: ByteArray, off: Int): Int {
        for (i in 0 until 4) if (b[off + i].toInt() and 0x80 != 0) return -1
        return syncsafe(b, off)
    }

    /** 普通 32 位大端；负数（超过 2GB）视为非法，返回 -1 */
    private fun plain32(b: ByteArray, off: Int): Int {
        val v = ((b[off].toInt() and 0xff) shl 24) or
            ((b[off + 1].toInt() and 0xff) shl 16) or
            ((b[off + 2].toInt() and 0xff) shl 8) or
            (b[off + 3].toInt() and 0xff)
        return if (v < 0) -1 else v
    }

    /** 把帧头长度字段改写成该版本规范要求的编码，保证输出是合规标签 */
    private fun normalizeFrame(frame: ByteArray, version: Int): ByteArray {
        if (frame.size < 10) return frame
        val payload = frame.size - 10
        val out = frame.copyOf()
        if (version >= 4) writeSyncsafe(out, 4, payload) else writeInt(out, 4, payload)
        return out
    }

    private fun textFrame(id: String, value: String, version: Int): ByteArray {
        val bytes = ByteArray(2 + value.length * 2)
        bytes[0] = 0xFF.toByte()   // UTF-16LE BOM
        bytes[1] = 0xFE.toByte()
        var i = 2
        for (ch in value) {
            bytes[i++] = (ch.code and 0xff).toByte()
            bytes[i++] = ((ch.code shr 8) and 0xff).toByte()
        }
        val payload = ByteArray(1 + bytes.size)
        payload[0] = 1            // 编码：UTF-16 带 BOM
        System.arraycopy(bytes, 0, payload, 1, bytes.size)

        val header = ByteArray(10)
        System.arraycopy(id.toByteArray(Charsets.ISO_8859_1), 0, header, 0, 4)
        if (version >= 4) writeSyncsafe(header, 4, payload.size) else writeInt(header, 4, payload.size)
        return header + payload
    }

    private fun syncsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7f) shl 21) or
            ((b[off + 1].toInt() and 0x7f) shl 14) or
            ((b[off + 2].toInt() and 0x7f) shl 7) or
            (b[off + 3].toInt() and 0x7f)

    private fun writeSyncsafe(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v shr 21) and 0x7f).toByte()
        b[off + 1] = ((v shr 14) and 0x7f).toByte()
        b[off + 2] = ((v shr 7) and 0x7f).toByte()
        b[off + 3] = (v and 0x7f).toByte()
    }

    private fun writeInt(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v shr 24) and 0xff).toByte()
        b[off + 1] = ((v shr 16) and 0xff).toByte()
        b[off + 2] = ((v shr 8) and 0xff).toByte()
        b[off + 3] = (v and 0xff).toByte()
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

    private fun skipFully(ins: InputStream, len: Int) {
        var left = len.toLong()
        while (left > 0) {
            val skipped = ins.skip(left)
            if (skipped <= 0) break
            left -= skipped
        }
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
