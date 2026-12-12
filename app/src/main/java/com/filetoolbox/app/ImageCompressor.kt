package com.filetoolbox.app

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import java.io.IOException

/**
 * 图片批量压缩：降采样解码 → 等比缩放到最长边 maxSize → 重新编码。
 * 全程用 BitmapFactory 的 inSampleSize，避免把 4000×3000 原图整张读进内存。
 */
object ImageCompressor {

    data class Result(val before: Long, val after: Long) {
        val saved: Long get() = (before - after).coerceAtLeast(0L)
    }

    @Suppress("DEPRECATION")
    private fun formatOf(webp: Boolean): Bitmap.CompressFormat =
        if (webp) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
            else Bitmap.CompressFormat.WEBP
        } else {
            Bitmap.CompressFormat.JPEG
        }

    /**
     * 压缩单个文件并写入 out。
     * 返回压缩前后字节数（before 用原文件大小，after 用实际写出大小）。
     */
    fun compressTo(
        cr: ContentResolver,
        src: Uri,
        maxSize: Int,
        quality: Int,
        webp: Boolean,
        out: java.io.OutputStream
    ): Result {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(src)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("无法解码这张图片")

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSize && bounds.outHeight / (sample * 2) >= maxSize) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = cr.openInputStream(src)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException("无法读取图片")

        val scale = minOf(maxSize.toFloat() / bmp.width, maxSize.toFloat() / bmp.height, 1f)
        val w = maxOf(1, (bmp.width * scale).toInt())
        val h = maxOf(1, (bmp.height * scale).toInt())
        val target = if (w == bmp.width && h == bmp.height) bmp else {
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            bmp.recycle()
            scaled
        }

        val counter = CountingOutputStream(out)
        target.compress(formatOf(webp), quality, counter)
        target.recycle()

        val before = FileOps.byteSize(src, cr)
        return Result(before.coerceAtLeast(0L), counter.count)
    }

    private class CountingOutputStream(private val inner: java.io.OutputStream) :
        java.io.OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            inner.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            inner.write(b, off, len)
            count += len
        }

        override fun flush() = inner.flush()
        override fun close() = inner.close()
    }
}
