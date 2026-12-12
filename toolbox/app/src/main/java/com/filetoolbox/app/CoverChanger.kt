package com.filetoolbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.IOException

/** 换封面的总调度：写临时文件 → 校验 → 用它替换原文件（同目录、同名） */
object CoverChanger {

    fun kindOf(name: String): String? {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".mp3") -> "mp3"
            lower.endsWith(".epub") -> "epub"
            else -> null
        }
    }

    fun replace(cr: ContentResolver, treeUri: Uri, target: DocEntry, cover: ByteArray): String {
        val kind = kindOf(target.name) ?: throw IOException("不支持的文件类型")
        val tempName = FileOps.TEMP_PREFIX + "cover_" + target.name.take(50)
        val tempUri = FileOps.createFile(
            cr, treeUri, target.parentDocId, tempName,
            if (target.mime.isBlank()) "application/octet-stream" else target.mime
        )
        try {
            val os = cr.openOutputStream(tempUri, "wt") ?: throw IOException("无法创建临时文件")
            os.use { out ->
                when (kind) {
                    "mp3" -> Id3Cover.writeWithCover(cr, target.uri, cover, out)
                    else -> EpubCover.writeWithCover(cr, target.uri, cover, out)
                }
            }

            val ok = when (kind) {
                "mp3" -> Id3Cover.hasApic(cr, tempUri)
                else -> EpubCover.verify(cr, tempUri)
            }
            if (!ok) throw IOException("生成结果校验失败，原文件未改动")

            if (!FileOps.swapIn(cr, treeUri, target, tempUri)) {
                throw IOException("替换原文件失败，原文件已还原")
            }
            return "已换封面（${FileOps.byteSize(tempUri, cr)} 字节），原件已用新文件替换"
        } catch (t: Throwable) {
            FileOps.delete(cr, tempUri)
            throw t
        }
    }
}
