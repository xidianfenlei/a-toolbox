package com.filetoolbox.app

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 内置自检：在真机上用合成样本验证字节级逻辑，不需要用户准备任何文件。
 * 覆盖：媒体元数据处理、相似图、重命名、文本校验与 ZIP 路径安全。
 */
object SelfTest {

    fun run(cacheDir: File, cr: ContentResolver, log: (String) -> Unit): Pair<Int, Int> {
        var ok = 0
        var fail = 0

        fun check(name: String, body: () -> String?) {
            try {
                val detail = body()
                ok++
                log("✅ $name" + if (detail.isNullOrBlank()) "" else "：$detail")
            } catch (t: Throwable) {
                fail++
                log("❌ $name：${t.message}")
            }
        }

        val dir = File(cacheDir, "selftest").apply { mkdirs() }

        check("MP3 ID3 封面改写") {
            val src = File(dir, "in.mp3")
            val dst = File(dir, "out.mp3")
            src.writeBytes(fakeMp3())
            val cover = ByteArray(20 * 1024) { (it % 256).toByte() }
            FileInputStream(src).use { ins ->
                FileOutputStream(dst).use { outs ->
                    Id3Cover.writeWithCover(ins, cover, outs)
                }
            }
            require(Id3Cover.hasApic(cr, Uri.fromFile(dst))) { "输出里找不到 APIC 帧" }
            val out = dst.readBytes()
            val head = fakeMp3()
            require(String(out, 0, 3, Charsets.ISO_8859_1) == "ID3") { "缺少 ID3 头" }
            require(containsBytes(out, "TIT2".toByteArray())) { "原有 TIT2 帧被弄丢了" }
            require(out.size > head.size) { "输出反而变小了" }
            "输出 ${out.size} 字节，APIC 与 TIT2 都在"
        }

        check("EXIF 拍摄时间读取") {
            val f = File(dir, "exif.jpg")
            f.writeBytes(fakeJpeg(withExif = true))
            val info = ExifUtil.read(cr, Uri.fromFile(f)) ?: error("读不到 EXIF")
            require(info.dateTimeOriginal > 0) { "没解析出 DateTimeOriginal" }
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
            val s = fmt.format(java.util.Date(info.dateTimeOriginal))
            require(s.startsWith("2024-01-15")) { "日期解析错误：$s" }
            s
        }

        check("EXIF 剥离") {
            val f = File(dir, "strip_in.jpg")
            val o = File(dir, "strip_out.jpg")
            f.writeBytes(fakeJpeg(withExif = true))
            val removed = FileInputStream(f).use { ins ->
                FileOutputStream(o).use { outs -> ExifUtil.strip(ins, outs) }
            }
            val out = o.readBytes()
            require(removed >= 1) { "没有移除任何段" }
            require(!containsBytes(out, "Exif".toByteArray())) { "输出里仍有 Exif" }
            require(containsBytes(out, "JFIF".toByteArray())) { "APP0 被误删了" }
            require((out[0].toInt() and 0xff) == 0xFF && (out[1].toInt() and 0xff) == 0xD8) { "起始标记被破坏" }
            "移除 $removed 段，APP0 保留"
        }

        check("EPUB 换封面重打包") {
            val src = File(dir, "in.epub")
            val dst = File(dir, "out.epub")
            src.writeBytes(fakeEpub())
            val cover = ByteArray(4096) { ((it * 7) % 256).toByte() }
            FileInputStream(src).use { ins ->
                FileOutputStream(dst).use { outs ->
                    EpubCover.writeWithCover(ins, cover, outs)
                }
            }
            require(EpubCover.verify(cr, Uri.fromFile(dst))) { "重打包后结构校验失败" }
            val names = zipNames(dst)
            require(names.firstOrNull() == "mimetype") { "mimetype 不是第一个条目" }
            require(names.contains("OEBPS/cover.jpg")) { "找不到封面条目" }
            "条目顺序：${names.take(3).joinToString(" → ")}"
        }

        check("dHash 相似度") {
            val a = File(dir, "a.png")
            val b = File(dir, "b.png")
            val c = File(dir, "c.png")
            writePattern(a, 0)
            writePattern(b, 0)
            writePattern(c, 1)
            val ha = SimilarImages.hash(cr, Uri.fromFile(a)) ?: error("a 无法计算")
            val hb = SimilarImages.hash(cr, Uri.fromFile(b)) ?: error("b 无法计算")
            val hc = SimilarImages.hash(cr, Uri.fromFile(c)) ?: error("c 无法计算")
            val same = java.lang.Long.bitCount(ha xor hb)
            val diff = java.lang.Long.bitCount(ha xor hc)
            require(same == 0) { "相同图距离应为 0，实际 $same" }
            require(diff >= 32) { "不同图距离应明显更大，实际 $diff" }
            "相同图距离 $same，镜像图距离 $diff"
        }

        check("重命名计划生成") {
            val files = listOf(
                entry("b.mp3", 1_700_000_000_000L),
                entry("a.mp3", 1_700_000_000_000L)
            )
            val plan = BatchRenamer.buildPlan(
                files,
                BatchRenamer.Options("旅行", addDate = false, addIndex = true),
                setOf("b.mp3", "a.mp3")
            )
            require(plan.size == 2) { "计划条数不对" }
            require(plan[0].newName.startsWith("旅行_01_")) { "序号或前缀不对：${plan[0].newName}" }
            require(plan[1].newName.startsWith("旅行_02_")) { "序号不递增：${plan[1].newName}" }
            plan[0].newName
        }

        check("重名自动加序号") {
            val n = FileOps.uniqueName("photo.jpg", setOf("photo.jpg", "photo (1).jpg"))
            require(n == "photo (2).jpg") { "实际得到 $n" }
            n
        }

        check("非法字符拦截") {
            require(BatchRenamer.containsIllegal("a:b")) { "冒号没拦住" }
            require(!BatchRenamer.containsIllegal("正常-名字_2024")) { "正常名字被误判" }
            "ok"
        }

        check("文本编辑拒绝二进制内容") {
            val text = TextBatch.readText(ByteArrayInputStream("你好\nhello".toByteArray(Charsets.UTF_8)))
            require(text.contains("你好")) { "UTF-8 文本内容不正确" }
            try {
                TextBatch.readText(ByteArrayInputStream(byteArrayOf(0, 1, 2, 3)))
                error("二进制文件不应被当作文本")
            } catch (_: IOException) {
                // Expected for binary content.
            }
            "文本正常读取，二进制内容被拦截"
        }

        check("JSON 严格校验") {
            TextBatch.validateJson("""{"ok":true}""")
            TextBatch.validateJson("true")
            try {
                TextBatch.validateJson("""{"ok":true} trailing""")
                error("JSON 后的多余内容未被拦截")
            } catch (_: IOException) {
                // Expected for trailing content.
            }
            "尾随内容被拦截"
        }

        check("ZIP 路径防穿越") {
            require(ZipOps.safeEntryParts("docs/readme.txt") == listOf("docs", "readme.txt")) {
                "正常相对路径未通过"
            }
            require(ZipOps.safeEntryParts("../outside.txt") == null) { "未拦截 .. 路径" }
            require(ZipOps.safeEntryParts("/absolute.txt") == null) { "未拦截绝对路径" }
            require(ZipOps.safeEntryParts("C:/outside.txt") == null) { "未拦截盘符路径" }
            "路径穿越与绝对路径已拦截"
        }

        runCatching { dir.deleteRecursively() }
        return ok to fail
    }

    // ---------------- 合成样本 ----------------

    private fun entry(name: String, ts: Long) =
        DocEntry(Uri.parse("content://test/$name"), name, name, "audio/mpeg", 100, ts, "root")

    private fun fakeMp3(): ByteArray {
        val title = "TestTitle".toByteArray(Charsets.ISO_8859_1)
        val payload = ByteArray(title.size + 1)
        payload[0] = 0
        System.arraycopy(title, 0, payload, 1, title.size)
        val frame = ByteArray(10 + payload.size)
        System.arraycopy("TIT2".toByteArray(Charsets.ISO_8859_1), 0, frame, 0, 4)
        val sz = payload.size
        frame[4] = ((sz shr 24) and 0xff).toByte()
        frame[5] = ((sz shr 16) and 0xff).toByte()
        frame[6] = ((sz shr 8) and 0xff).toByte()
        frame[7] = (sz and 0xff).toByte()
        System.arraycopy(payload, 0, frame, 10, payload.size)

        val body = frame + ByteArray(64)
        val header = ByteArray(10)
        header[0] = 0x49; header[1] = 0x44; header[2] = 0x33
        header[3] = 3; header[4] = 0; header[5] = 0
        val size = body.size
        header[6] = ((size shr 21) and 0x7f).toByte()
        header[7] = ((size shr 14) and 0x7f).toByte()
        header[8] = ((size shr 7) and 0x7f).toByte()
        header[9] = (size and 0x7f).toByte()
        val audio = ByteArray(2048) { (it % 251).toByte() }
        return header + body + audio
    }

    private fun fakeJpeg(withExif: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xD8)                         // SOI
        // APP0 / JFIF
        val app0 = byteArrayOf(
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0,
            1, 1, 0, 0, 1, 0, 1, 0, 0
        )
        out.write(0xFF); out.write(0xE0)
        out.write(((app0.size + 2) shr 8) and 0xff); out.write((app0.size + 2) and 0xff)
        out.write(app0)
        if (withExif) {
            val app1 = exifPayload()
            out.write(0xFF); out.write(0xE1)
            out.write(((app1.size + 2) shr 8) and 0xff); out.write((app1.size + 2) and 0xff)
            out.write(app1)
        }
        // SOS 头（简化）
        out.write(0xFF); out.write(0xDA)
        out.write(0); out.write(8)
        out.write(byteArrayOf(1, 1, 0, 0, 63, 0))
        out.write(ByteArray(64) { (it % 200).toByte() })
        out.write(0xFF); out.write(0xD9)
        return out.toByteArray()
    }

    private fun exifPayload(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write("Exif".toByteArray(Charsets.ISO_8859_1))
        b.write(0); b.write(0)
        b.write('I'.code); b.write('I'.code)        // little endian
        b.write(0x2A); b.write(0)
        b.write(8); b.write(0); b.write(0); b.write(0)   // IFD0 偏移 = 8

        // IFD0: 1 个条目，指向 ExifIFD(26)
        b.write(1); b.write(0)
        b.write(0x69); b.write(0x87)                 // 0x8769
        b.write(4); b.write(0)                       // LONG
        b.write(1); b.write(0); b.write(0); b.write(0)
        b.write(26); b.write(0); b.write(0); b.write(0)
        b.write(0); b.write(0); b.write(0); b.write(0)   // 下一个 IFD = 0

        // ExifIFD: 1 个条目 DateTimeOriginal，字符串放在 44
        b.write(1); b.write(0)
        b.write(0x03); b.write(0x90)                 // 0x9003
        b.write(2); b.write(0)                       // ASCII
        b.write(20); b.write(0); b.write(0); b.write(0)
        b.write(44); b.write(0); b.write(0); b.write(0)
        b.write(0); b.write(0); b.write(0); b.write(0)

        val date = "2024:01:15 14:30:22".toByteArray(Charsets.ISO_8859_1)
        b.write(date)
        b.write(0)
        return b.toByteArray()
    }

    private fun fakeEpub(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            val mt = "application/epub+zip".toByteArray()
            val e = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mt.size.toLong()
                compressedSize = mt.size.toLong()
                crc = CRC32().apply { update(mt) }.value
            }
            z.putNextEntry(e); z.write(mt); z.closeEntry()

            z.putNextEntry(ZipEntry("META-INF/container.xml"))
            z.write(
                """<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>"""
                    .toByteArray()
            )
            z.closeEntry()

            z.putNextEntry(ZipEntry("OEBPS/content.opf"))
            z.write(
                """<?xml version="1.0"?><package><manifest>
                   <item id="cover-img" href="cover.jpg" media-type="image/jpeg" properties="cover-image"/>
                   </manifest></package>""".toByteArray()
            )
            z.closeEntry()

            z.putNextEntry(ZipEntry("OEBPS/cover.jpg"))
            z.write(ByteArray(1024) { 1 })
            z.closeEntry()
        }
        return out.toByteArray()
    }

    private fun zipNames(f: File): List<String> {
        val names = ArrayList<String>()
        java.util.zip.ZipInputStream(FileInputStream(f)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                names.add(e.name)
                z.closeEntry()
            }
        }
        return names
    }

    private fun writePattern(f: File, variant: Int) {
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until 32) {
            for (x in 0 until 32) {
                // variant 0：左暗右亮；variant 1：左亮右暗（镜像），两者指纹必须差异巨大
                val v = if (variant == 0) (x * 8) else ((31 - x) * 8)
                bmp.setPixel(x, y, Color.rgb(v, v, v))
            }
        }
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    private fun containsBytes(hay: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || hay.size < needle.size) return false
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
