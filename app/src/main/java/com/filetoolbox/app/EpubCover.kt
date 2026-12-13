package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * EPUB 换封面：解包 → 定位封面条目（没有声明就新建一条）→ 替换图片 → 重打包。
 * 重打包时 mimetype 必须是第一个条目且不压缩，否则阅读器会认为文件损坏。
 *
 * 封面声明的两种写法都支持：
 *   - EPUB3：manifest 里 <item ... properties="cover-image"/>
 *   - EPUB2：metadata 里 <meta name="cover" content="封面 item 的 id"/>
 * 两者都没有时（Calibre 转出来的书很常见），自动新增封面条目并补上声明。
 */
object EpubCover {

    private const val MAX_TOTAL = 50L * 1024 * 1024
    private const val MAX_ENTRY = 50L * 1024 * 1024

    private class Item(val name: String, val data: ByteArray)

    fun writeWithCover(cr: ContentResolver, srcUri: Uri, cover: ByteArray, out: OutputStream) {
        val input = cr.openInputStream(srcUri) ?: throw IOException("无法读取 EPUB")
        input.use { writeWithCover(it, cover, out) }
    }

    fun writeWithCover(input: InputStream, cover: ByteArray, out: OutputStream) {
        val items = ArrayList<Item>()
        var total = 0L
        val zis = ZipInputStream(BufferedInputStream(input))
        zis.use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) {
                    val data = readEntry(z, MAX_ENTRY)
                    total += data.size
                    if (total > MAX_TOTAL) throw IOException("EPUB 超过 50MB，暂不支持打包")
                    items.add(Item(e.name, data))
                }
                z.closeEntry()
            }
        }

        if (items.none { it.name == "mimetype" }) throw IOException("不是有效的 EPUB（缺少 mimetype 条目）")
        val container = items.firstOrNull { it.name == "META-INF/container.xml" }?.data?.toString(Charsets.UTF_8)
            ?: throw IOException("不是有效的 EPUB（缺少 container.xml）")
        val opfPath = Regex("<rootfile[^>]*full-path\\s*=\\s*\"([^\"]+)\"")
            .find(container)?.groupValues?.get(1)
            ?: throw IOException("无法从 container.xml 定位 opf 文件")

        val opfItem = items.firstOrNull { it.name == opfPath } ?: throw IOException("找不到 $opfPath")
        var opf = opfItem.data.toString(Charsets.UTF_8)
        val opfDir = opfPath.substringBeforeLast('/', "")

        val tagRegex = Regex("<item\\b[^>]*>")
        fun attr(tag: String, name: String): String? =
            Regex("\\b$name\\s*=\\s*\"([^\"]*)\"").find(tag)?.groupValues?.get(1)

        val coverTag = findCoverTag(opf, tagRegex, ::attr)

        val oldName: String?
        val newName: String

        if (coverTag != null) {
            // 已有封面声明：就地替换（必要时把 png/gif 改成 jpg 并同步 media-type）
            val oldHref = attr(coverTag, "href") ?: throw IOException("封面条目缺少 href")
            val lowerHref = oldHref.lowercase()
            val sameFormat = lowerHref.endsWith(".jpg") || lowerHref.endsWith(".jpeg")
            val stem = oldHref.substringBeforeLast('.', oldHref)
            val newHref = if (sameFormat) oldHref else "$stem.jpg"

            if (!sameFormat) {
                var newTag = coverTag.replace(Regex("(href\\s*=\\s*\")[^\"]*(\")"), "$" + "1" + newHref + "$" + "2")
                if (attr(coverTag, "media-type") != null) {
                    newTag = newTag.replace(
                        Regex("(media-type\\s*=\\s*\")[^\"]*(\")"),
                        "$" + "1image/jpeg$" + "2"
                    )
                }
                opf = opf.replace(coverTag, newTag)
            }
            oldName = resolve(opfDir, oldHref)
            newName = resolve(opfDir, newHref)
        } else {
            // 没有任何封面声明（读不到该用哪张图、也没地方挂）
            // → 在容器里挑一个不撞名的路径，往 opf 里补一条条目 + 一条声明
            newName = pickFreeName(items, opfDir)
            val newHref = if (opfDir.isEmpty()) newName else newName.removePrefix("$opfDir/")
            opf = declareNewCover(opf, newHref)
            oldName = null
        }

        val finalItems = ArrayList<Item>()
        for (it in items) {
            val keep: Item? = when {
                it.name == opfPath -> Item(it.name, opf.toByteArray(Charsets.UTF_8))
                it.name == oldName || it.name == newName -> null
                else -> it
            }
            if (keep != null) finalItems.add(keep)
        }
        finalItems.add(Item(newName, cover))

        val zos = ZipOutputStream(BufferedOutputStream(out))
        zos.use { z ->
            val mt = items.first { it.name == "mimetype" }.data
            val mtEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mt.size.toLong()
                compressedSize = mt.size.toLong()
                crc = CRC32().apply { update(mt) }.value
            }
            z.putNextEntry(mtEntry)
            z.write(mt)
            z.closeEntry()
            for (it in finalItems) {
                if (it.name == "mimetype") continue
                z.putNextEntry(ZipEntry(it.name))
                z.write(it.data)
                z.closeEntry()
            }
        }
    }

    /** 校验：能正常解析，且 mimetype 仍是第一个条目 */
    fun verify(cr: ContentResolver, uri: Uri): Boolean {
        val zis = ZipInputStream(
            BufferedInputStream(cr.openInputStream(uri) ?: return false)
        )
        zis.use { z ->
            val first = z.nextEntry ?: return false
            if (first.name != "mimetype") return false
            val mt = readEntry(z, 4096)
            z.closeEntry()
            var hasOpf = false
            var count = 1
            while (true) {
                val e = z.nextEntry ?: break
                count++
                if (e.name == "META-INF/container.xml") hasOpf = true
                z.closeEntry()
            }
            return mt.toString(Charsets.UTF_8).trim() == "application/epub+zip" && hasOpf && count >= 3
        }
    }

    // ---------------- 内部 ----------------

    /** 找已声明的封面 item：先看 EPUB3 的 properties="cover-image"，再看 EPUB2 的 meta name="cover" */
    private fun findCoverTag(
        opf: String,
        tagRegex: Regex,
        attr: (String, String) -> String?
    ): String? {
        tagRegex.findAll(opf)
            .map { it.value }
            .firstOrNull { (attr(it, "properties") ?: "").split(Regex("\\s+")).contains("cover-image") }
            ?.let { return it }

        val metaId = Regex("<meta[^>]*name\\s*=\\s*\"cover\"[^>]*content\\s*=\\s*\"([^\"]+)\"")
            .find(opf)?.groupValues?.get(1) ?: return null
        return tagRegex.findAll(opf).map { it.value }.firstOrNull { attr(it, "id") == metaId }
    }

    /** 在容器里挑一个不会撞名的封面路径（优先复用已有的 images 目录） */
    private fun pickFreeName(items: List<Item>, opfDir: String): String {
        val prefix = if (opfDir.isEmpty()) "" else "$opfDir/"
        val dir = if (items.any { it.name.startsWith("${prefix}images/") }) "${prefix}images/" else prefix
        var candidate = dir + "cover.jpg"
        var i = 2
        while (items.any { it.name.equals(candidate, ignoreCase = true) }) {
            candidate = dir + "cover-$i.jpg"
            i++
        }
        return candidate
    }

    /** 往 opf 里补一条封面条目和声明；href 相对 opf 所在目录 */
    private fun declareNewCover(opf: String, href: String): String {
        if (!opf.contains("</manifest>")) throw IOException("OPF 缺少 manifest 段，无法声明封面")

        var id = "cover-image"
        var n = 2
        while (Regex("<item\\b[^>]*\\bid\\s*=\\s*\"${Regex.escape(id)}\"").containsMatchIn(opf)) {
            id = "cover-image-$n"
            n++
        }
        val isEpub3 = Regex("<package\\b[^>]*\\bversion\\s*=\\s*\"3").containsMatchIn(opf)
        val props = if (isEpub3) " properties=\"cover-image\"" else ""

        var out = opf.replace(
            "</manifest>",
            "    <item id=\"$id\" href=\"$href\" media-type=\"image/jpeg\"$props/>\n  </manifest>"
        )
        out = if (out.contains("</metadata>")) {
            out.replace("</metadata>", "    <meta name=\"cover\" content=\"$id\"/>\n  </metadata>")
        } else {
            out.replace(
                "<manifest",
                "<metadata><meta name=\"cover\" content=\"$id\"/></metadata>\n  <manifest"
            )
        }
        return out
    }

    /** 把 opf 里的相对 href 解析成压缩包内的完整路径 */
    private fun resolve(opfDir: String, href: String): String {
        val raw = if (opfDir.isEmpty()) href else "$opfDir/$href"
        val stack = ArrayList<String>()
        for (part in raw.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(part)
            }
        }
        return stack.joinToString("/")
    }

    private fun readEntry(ins: InputStream, cap: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            total += n
            if (total > cap) throw IOException("条目过大，超过 $cap 字节上限")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
