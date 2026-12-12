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
            return parseFrames(body, version)
                .any { String(it, 0, 4, Charsets.ISO_8859_1) == frameId }
        }
    }

    // ---------------- 内部 ----------------

    private fun apicSize(frames: List<ByteArray>): Int {
        var total = 0
        for (f in frames) total += f.size
        return total
    }

    private fun parseFrames(body: ByteArray, version: Int): MutableList<ByteArray> {
        val out = ArrayList<ByteArray>()
        var p = 0
        while (p + 10 <= body.size) {
            if (body[p].toInt() == 0) break
            val id = String(body, p, 4, Charsets.ISO_8859_1)
            if (id.any { it.code < 0x20 }) break
            val size = if (version >= 4) syncsafe(body, p + 4) else {
                ((body[p + 4].toInt() and 0xff) shl 24) or
                    ((body[p + 5].toInt() and 0xff) shl 16) or
                    ((body[p + 6].toInt() and 0xff) shl 8) or
                    (body[p + 7].toInt() and 0xff)
            }
            if (size < 0 || p + 10 + size > body.size) break
            out.add(body.copyOfRange(p, p + 10 + size))
            p += 10 + size
        }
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
