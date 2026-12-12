package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * 纯字节操作改写 MP3 的 ID3v2 标签：保留原有全部帧，只把 APIC（封面）换成新图。
 * 不依赖任何第三方库；音频数据整段流式拷贝，内存占用只与标签和封面大小有关。
 */
object Id3Cover {

    private const val MAX_TAG = 16 * 1024 * 1024

    /** 把带新封面的完整 MP3 写入 out（源文件只读不写） */
    fun writeWithCover(cr: ContentResolver, srcUri: Uri, cover: ByteArray, out: OutputStream) {
        val input = cr.openInputStream(srcUri) ?: throw IOException("无法读取源文件")
        input.use { writeWithCover(it, cover, out) }
    }

    /** 从任意输入流改写（自测与内部调用共用） */
    fun writeWithCover(ins: java.io.InputStream, cover: ByteArray, out: OutputStream) {
        run {
            val head = ByteArray(10)
            val n = readFully(ins, head, 10)
            val hasTag = n == 10 && head[0].toInt() == 0x49 && head[1].toInt() == 0x44 && head[2].toInt() == 0x33
            var version = 3
            var frames: MutableList<ByteArray> = ArrayList()

            if (hasTag) {
                version = head[3].toInt() and 0xff
                if (version < 3) throw IOException("这是 ID3v2.$version 标签，版本过旧，暂不支持")
                if (version > 4) throw IOException("未知的 ID3 版本 v2.$version")
                val flags = head[5].toInt() and 0xff
                if (flags and 0x80 != 0) throw IOException("标签含 unsynchronisation 标志，暂不支持")
                val size = syncsafe(head, 6)
                if (size < 0 || size > MAX_TAG) throw IOException("ID3 标签大小异常：$size 字节")
                val body = ByteArray(size)
                if (readFully(ins, body, size) != size) throw IOException("标签数据不完整")
                if (flags and 0x10 != 0) skipFully(ins, 10)
                frames = parseFrames(body, version, dropApic = true)
            }

            val apic = buildApic(cover, version)
            var total = apic.size
            for (f in frames) total += f.size

            val header = ByteArray(10)
            header[0] = 0x49
            header[1] = 0x44
            header[2] = 0x33
            header[3] = version.toByte()
            header[4] = 0
            header[5] = 0
            writeSyncsafe(header, 6, total)

            out.write(header)
            for (f in frames) out.write(f)
            out.write(apic)

            if (!hasTag && n > 0) out.write(head, 0, n)
            copyRest(ins, out)
            out.flush()
        }
    }

    /** 校验：新文件是否确实含有 APIC 帧 */
    fun hasApic(cr: ContentResolver, uri: Uri): Boolean {
        val input = cr.openInputStream(uri) ?: return false
        input.use { ins ->
            val head = ByteArray(10)
            if (readFully(ins, head, 10) != 10) return false
            if (head[0].toInt() != 0x49 || head[1].toInt() != 0x44 || head[2].toInt() != 0x33) return false
            val version = head[3].toInt() and 0xff
            val size = syncsafe(head, 6)
            if (size <= 0 || size > MAX_TAG) return false
            val body = ByteArray(size)
            if (readFully(ins, body, size) != size) return false
            return parseFrames(body, version, dropApic = false)
                .any { String(it, 0, 4, Charsets.ISO_8859_1) == "APIC" }
        }
    }

    // ---------------- 内部实现 ----------------

    private fun parseFrames(body: ByteArray, version: Int, dropApic: Boolean): MutableList<ByteArray> {
        val out = ArrayList<ByteArray>()
        var p = 0
        while (p + 10 <= body.size) {
            if (body[p].toInt() == 0) break                        // 进入填充区
            val id = String(body, p, 4, Charsets.ISO_8859_1)
            if (id.any { it.code < 0x20 }) break
            val size = if (version >= 4) {
                syncsafe(body, p + 4)
            } else {
                ((body[p + 4].toInt() and 0xff) shl 24) or
                    ((body[p + 5].toInt() and 0xff) shl 16) or
                    ((body[p + 6].toInt() and 0xff) shl 8) or
                    (body[p + 7].toInt() and 0xff)
            }
            if (size < 0 || p + 10 + size > body.size) break
            if (!(dropApic && (id == "APIC" || id == "PIC"))) {
                out.add(body.copyOfRange(p, p + 10 + size))
            }
            p += 10 + size
        }
        return out
    }

    private fun buildApic(cover: ByteArray, version: Int): ByteArray {
        val payload = ByteArrayOutputStream()
        payload.write(0x00)                                     // 文本编码：ISO-8859-1
        payload.write("image/jpeg".toByteArray(Charsets.ISO_8859_1))
        payload.write(0x00)
        payload.write(0x03)                                     // 图片类型：正面封面
        payload.write(0x00)                                     // 描述结束符
        payload.write(cover)
        val data = payload.toByteArray()

        val header = ByteArray(10)
        val id = "APIC".toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(id, 0, header, 0, 4)
        if (version >= 4) writeSyncsafe(header, 4, data.size) else writeInt(header, 4, data.size)
        return header + data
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
