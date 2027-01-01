package com.mibandhub.app.proto.xiaomi

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 小米表盘文件（小米 Vela 容器，文件头 `5A A5`）的解析与预览解码。
 *
 * 字节布局照 Gadgetbridge `XiaomiFWHelper` / `XiaomiBitmapUtils` 移植：
 *   - `0x00`：文件头 `5A A5`
 *   - `0x20`：预览图偏移（u32le，0 = 没有预览图）
 *   - `0x28`：表盘 id（`\0` 结尾的 ASCII 数字串）
 *   - `0x68`：表盘名（`\0` 结尾的 UTF-8；若 `0x68` 起 4 字节全是 `FF` 则是多语言表）
 *   - `0x74` / `0x78`：多语言表的偏移 / 长度（u32le）
 *
 * 只用来校验文件并取 id/名字/预览图；真正的字节原样交给手环上传。
 */
class XiaomiWatchfaceFile(
    val id: String,
    val name: String,
    val bytes: ByteArray,
    val preview: Bitmap?,
) {
    val sizeBytes: Int get() = bytes.size

    companion object {
        /** 与 Gadgetbridge 一致的上限（128 MB）。 */
        private const val MAX_SIZE = 128 * 1024 * 1024

        private val FACE_LOCALE_BITMAP_LIST = listOf(
            "en_US", "zh_CN", "zh_TW", "ja_JP", "es_ES", "fr_FR", "de_DE", "ru_RU",
            "pt_BR", "pt_PT", "it_IT", "ko_KR", "tr_TR", "nl_NL", "th_TH", "sv_SE",
            "da_DK", "vi_VN", "nb_NO", "pl_PL", "fi_FI", "in_ID", "el_GR", "ro_RO",
            "cs_CZ", "uk_UA", "hu_HU", "sk_SK", "ar_EG", "iw_IL", "zh_HK",
        )

        private val LVGL_RLE_HEADER = byteArrayOf(0xE0.toByte(), 0x21, 0xA5.toByte(), 0x5A)

        fun parse(bytes: ByteArray, includePreview: Boolean = true): Result<XiaomiWatchfaceFile> {
            if (bytes.size > MAX_SIZE) {
                return Result.failure(IllegalArgumentException("文件太大（${bytes.size / 1024 / 1024} MB）"))
            }
            if (bytes.size < 0x7C) {
                return Result.failure(IllegalArgumentException("不是小米表盘文件（文件太小）"))
            }
            if (bytes[0] != 0x5A.toByte() || bytes[1] != 0xA5.toByte()) {
                return Result.failure(IllegalArgumentException("不是小米表盘文件（文件头不是 5A A5）"))
            }
            val id = untilNull(bytes, 0x28, minOf(0x68, bytes.size))
                ?: return Result.failure(IllegalArgumentException("表盘文件里找不到 id"))
            if (id.isEmpty() || !id.all { it in '0'..'9' }) {
                return Result.failure(IllegalArgumentException("表盘 id 不合法：$id"))
            }
            val name = parseName(bytes)?.takeIf { it.isNotBlank() } ?: id
            val preview = if (includePreview) {
                runCatching { decodePreview(bytes) }.getOrNull()
            } else {
                null
            }
            return Result.success(XiaomiWatchfaceFile(id, name, bytes, preview))
        }

        private fun parseName(bytes: ByteArray): String? {
            val localized = (0x68..0x6B).all { bytes[it] == 0xFF.toByte() }
            if (!localized) {
                return untilNull(bytes, 0x68, minOf(bytes.size, 0x68 + 512))
            }
            val tableOffset = u32le(bytes, 0x74)
            val tableSize = u32le(bytes, 0x78)
            return extractTranslatableString(bytes, tableOffset, tableSize)
        }

        /** 多语言表：u64 可用语言位图 + 各语言长度（u32le）+ 语言串。优先中文，其次英文。 */
        private fun extractTranslatableString(bytes: ByteArray, tableOffset: Int, tableSize: Int): String? {
            if (tableOffset < 0 || tableSize <= 8 || tableOffset + tableSize > bytes.size) return null
            val bb = ByteBuffer.wrap(bytes, tableOffset, tableSize).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.remaining() < 8) return null
            val available = bb.long
            if (available == 0L) return null
            val count = java.lang.Long.bitCount(available)
            if (tableSize < count * 4 + 8) return null

            // 选目标语言：zh_CN(1) → en_US(0) → 第一个可用
            val preferred = listOf(1, 0)
            var target = preferred.firstOrNull { (available and (1L shl it)) != 0L }
            if (target == null) {
                target = (0 until FACE_LOCALE_BITMAP_LIST.size).firstOrNull { (available and (1L shl it)) != 0L }
                    ?: return null
            }

            var targetOffset = 0
            var targetSize = 0
            var bits = available
            var i = 0
            while (bits != 0L) {
                if ((bits and 1L) != 0L) {
                    if (bb.remaining() < 4) return null
                    val size = bb.int
                    if (size < 0) return null
                    if (i < target) targetOffset += size
                    if (i == target) targetSize = size
                }
                bits = bits ushr 1
                i++
            }
            if (targetSize <= 0 || bb.remaining() < targetOffset + targetSize) return null
            bb.position(bb.position() + targetOffset)
            val out = ByteArray(targetSize)
            bb.get(out)
            return String(out, Charsets.UTF_8).trim('\u0000')
        }

        private fun untilNull(bytes: ByteArray, start: Int, endExclusive: Int): String? {
            if (start < 0 || start >= endExclusive) return null
            var end = start
            while (end < endExclusive && bytes[end] != 0.toByte()) end++
            if (end >= endExclusive && end == bytes.size) return null
            return String(bytes, start, end - start, Charsets.UTF_8)
        }

        private fun u32le(bytes: ByteArray, offset: Int): Int =
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(offset)

        // ---- 预览图解码（Gadgetbridge XiaomiBitmapUtils 移植）----

        private fun decodePreview(bytes: ByteArray): Bitmap? {
            if (bytes.size < 0x24) return null
            val previewOffset = u32le(bytes, 0x20)
            if (previewOffset == 0 || previewOffset < 0 || previewOffset + 12 > bytes.size) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(previewOffset)
            val bitmapType = bb.get().toInt() and 0xff
            val compressionType = bb.get().toInt() and 0xff
            bb.short // ignore
            val width = bb.short.toInt() and 0xffff
            val height = bb.short.toInt() and 0xffff
            val bitmapSize = bb.int
            if (width <= 0 || height <= 0 || width > 2048 || height > 2048) return null
            if (bitmapSize <= 0 || bitmapSize > 32 * 1024 * 1024 || bb.remaining() < bitmapSize) return null
            var data = ByteArray(bitmapSize)
            bb.get(data)
            if (compressionType != 0) {
                data = when (compressionType) {
                    4 -> decompressLvglRleV2(data)
                    8 -> decompressLvglRleV1(data)
                    else -> null
                } ?: return null
            }
            return decodeWatchfaceImage(data, bitmapType, compressionType == 8, width, height)
        }

        private fun decompressLvglRleV1(bitmapData: ByteArray): ByteArray? {
            if (bitmapData.size < 8) return null
            for (i in LVGL_RLE_HEADER.indices) {
                if (bitmapData[i] != LVGL_RLE_HEADER[i]) return null
            }
            var chunkSize = bitmapData[4].toInt() and 0x0f
            if (chunkSize == 0) chunkSize = 1
            val bb = ByteBuffer.wrap(bitmapData).order(ByteOrder.LITTLE_ENDIAN)
            bb.int
            val decompressedSize = (bb.int shr 4) and 0x0fffffff
            if (decompressedSize <= 0 || decompressedSize > 32 * 1024 * 1024) return null
            val out = ByteArray(decompressedSize)
            var outOff = 0
            while (bb.hasRemaining()) {
                val control = bb.get().toInt()
                val n = control and 0x7f
                if (outOff + chunkSize * (n + 1) > out.size) return null
                if ((control and 0x80) != 0) {
                    if (bb.remaining() < chunkSize) return null
                    val chunk = ByteArray(chunkSize)
                    bb.get(chunk)
                    for (i in 0..n) {
                        System.arraycopy(chunk, 0, out, outOff, chunk.size)
                        outOff += chunk.size
                    }
                } else {
                    val need = chunkSize * (n + 1)
                    if (bb.remaining() < need) return null
                    val chunk = ByteArray(need)
                    bb.get(chunk)
                    System.arraycopy(chunk, 0, out, outOff, chunk.size)
                    outOff += chunk.size
                }
            }
            return out
        }

        private fun decompressLvglRleV2(bitmapData: ByteArray): ByteArray? {
            if (bitmapData.size < 8) return null
            for (i in LVGL_RLE_HEADER.indices) {
                if (bitmapData[i] != LVGL_RLE_HEADER[i]) return null
            }
            var chunkSize = bitmapData[4].toInt() and 0x0f
            if (chunkSize == 0) chunkSize = 1
            val bb = ByteBuffer.wrap(bitmapData).order(ByteOrder.LITTLE_ENDIAN)
            bb.int
            val decompressedSize = (bb.int shr 4) and 0x0fffffff
            if (decompressedSize <= 0 || decompressedSize > 32 * 1024 * 1024) return null
            val out = ByteArray(decompressedSize)
            var outOff = 0
            while (bb.hasRemaining()) {
                val control = bb.get().toInt()
                val n = control and 0x7f
                if (outOff + chunkSize * n > out.size) return null
                if ((control and 0x80) != 0) {
                    val need = chunkSize * n
                    if (bb.remaining() < need) return null
                    val chunk = ByteArray(need)
                    bb.get(chunk)
                    System.arraycopy(chunk, 0, out, outOff, chunk.size)
                    outOff += chunk.size
                } else {
                    if (bb.remaining() < chunkSize) return null
                    val chunk = ByteArray(chunkSize)
                    bb.get(chunk)
                    for (i in 0 until n) {
                        System.arraycopy(chunk, 0, out, outOff, chunk.size)
                        outOff += chunk.size
                    }
                }
            }
            return out
        }

        private fun decodeWatchfaceImage(
            bitmapData: ByteArray,
            bitmapFormat: Int,
            swapRedBlueChannel: Boolean,
            width: Int,
            height: Int,
        ): Bitmap? {
            val expectedInputSize = when (bitmapFormat) {
                0 -> width * height * 4
                1, 4, 7 -> width * height * 2
                16 -> 256 * 4 + width * height
                else -> return null
            }
            if (expectedInputSize > bitmapData.size) return null
            val pixels = IntArray(width * height)
            val bb = ByteBuffer.wrap(bitmapData).order(
                if (bitmapFormat == 7) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN,
            )
            val palette = if (bitmapFormat == 16) {
                IntArray(256) { bb.int }
            } else {
                IntArray(0)
            }
            var idx = 0
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val pixel = when (bitmapFormat) {
                        0 -> bb.int
                        1, 4, 7 -> {
                            val c565 = bb.short.toInt() and 0xffff
                            0xff000000.toInt() or
                                ((c565 and 0xf800) shl 8) or
                                ((c565 and 0x07e0) shl 5) or
                                ((c565 and 0x001f) shl 3)
                        }
                        16 -> palette[bb.get().toInt() and 0xff]
                        else -> 0
                    }
                    pixels[idx++] = pixel
                }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            return bitmap
        }
    }
}
