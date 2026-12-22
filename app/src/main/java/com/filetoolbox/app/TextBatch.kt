package com.filetoolbox.app

import android.util.JsonReader
import android.util.JsonToken
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.Charset

/** 文本文件批量处理：换行符统一、去 BOM、编码转换 */
object TextBatch {

    enum class Ending(val label: String) { KEEP("保持原样"), LF("统一为 LF（Unix）"), CRLF("统一为 CRLF（Windows）") }
    enum class Enc(val label: String) { KEEP("保持原样"), UTF8("UTF-8"), GBK("GBK / GB18030") }

    data class Options(val ending: Ending, val encoding: Enc, val stripBom: Boolean)

    data class Info(val charset: String, val hadBom: Boolean, val crlf: Int, val lf: Int)

    fun readText(input: InputStream, cap: Int = 8 * 1024 * 1024): String {
        val raw = readAll(input, cap)
        val text = decode(raw)
        if ('\u0000' in text) throw IOException("文件包含二进制内容，不能作为文本编辑")
        val controls = text.count { it < ' ' && it != '\n' && it != '\r' && it != '\t' && it != '\u000C' }
        if (text.isNotEmpty() && controls * 100 > text.length * 2) {
            throw IOException("文件包含过多控制字符，不能作为文本编辑")
        }
        return text
    }

    fun validateJson(text: String) {
        val reader = JsonReader(StringReader(text)).apply { isLenient = false }
        fun readValue() {
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) readValue()
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        reader.nextName()
                        readValue()
                    }
                    reader.endObject()
                }
                JsonToken.STRING -> reader.nextString()
                JsonToken.NUMBER -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> reader.nextNull()
                else -> throw IOException("JSON 内容不完整")
            }
        }
        reader.use {
            readValue()
            if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("JSON 末尾存在多余内容")
        }
    }

    fun detect(input: InputStream): Info {
        val head = ByteArray(4)
        val n = input.read(head)
        if (n <= 0) return Info("UTF-8", false, 0, 0)
        val hadBom = (n >= 3 && head[0].toInt() == 0xEF.toInt() && head[1].toInt() == 0xBB.toInt() && head[2].toInt() == 0xBF.toInt()) ||
            (n >= 2 && (head[0].toInt() == 0xFF.toInt() || head[0].toInt() == 0xFE.toInt()))
        var crlf = 0
        var lf = 0
        val buf = ByteArray(8192)
        var prev = head[n - 1].toInt()
        if (prev == 0x0A) lf++
        while (true) {
            val r = input.read(buf)
            if (r <= 0) break
            for (i in 0 until r) {
                val c = buf[i].toInt()
                if (c == 0x0A) {
                    if (prev == 0x0D) crlf++ else lf++
                }
                prev = c
            }
        }
        val charset = when {
            n >= 2 && head[0].toInt() == 0xFF.toInt() && head[1].toInt() == 0xFE.toInt() -> "UTF-16LE"
            n >= 2 && head[0].toInt() == 0xFE.toInt() && head[1].toInt() == 0xFF.toInt() -> "UTF-16BE"
            else -> "UTF-8"
        }
        return Info(charset, hadBom, crlf, lf)
    }

    /** 读全文 → 按选项转换 → 返回新内容的字节 */
    fun convert(input: InputStream, options: Options): ByteArray {
        val raw = readAll(input)
        var text = decode(raw)
        if (options.stripBom && text.isNotEmpty() && text[0] == '\uFEFF') text = text.substring(1)
        text = text.replace("\r\n", "\n").replace('\r', '\n')
        if (options.ending == Ending.CRLF) text = text.replace("\n", "\r\n")

        val charset = when (options.encoding) {
            Enc.GBK -> Charset.forName("GBK")
            else -> Charsets.UTF_8
        }
        return text.toByteArray(charset)
    }

    private fun decode(raw: ByteArray): String {
        if (raw.size >= 2 && raw[0].toInt() == 0xFF.toInt() && raw[1].toInt() == 0xFE.toInt()) {
            return String(raw, 2, raw.size - 2, Charset.forName("UTF-16LE"))
        }
        if (raw.size >= 2 && raw[0].toInt() == 0xFE.toInt() && raw[1].toInt() == 0xFF.toInt()) {
            return String(raw, 2, raw.size - 2, Charset.forName("UTF-16BE"))
        }
        if (raw.size >= 3 && raw[0].toInt() == 0xEF.toInt() && raw[1].toInt() == 0xBB.toInt() && raw[2].toInt() == 0xBF.toInt()) {
            return String(raw, 3, raw.size - 3, Charsets.UTF_8)
        }
        // 先按 UTF-8 严格解码，失败再退回 GBK（中文旧文件常见）
        return try {
            val dec = Charsets.UTF_8.newDecoder()
            dec.decode(ByteBuffer.wrap(raw)).toString()
        } catch (t: Throwable) {
            String(raw, Charset.forName("GBK"))
        }
    }

    private fun readAll(input: InputStream, cap: Int = 8 * 1024 * 1024): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > cap) throw IOException("文件超过 ${cap / 1024 / 1024}MB，已跳过")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
