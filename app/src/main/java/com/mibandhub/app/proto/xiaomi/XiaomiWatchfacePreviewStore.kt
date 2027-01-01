package com.mibandhub.app.proto.xiaomi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * 小米手环 8 Pro 表盘预览缓存。
 *
 * 手环的 `Watchface.list`（type=4 subtype=0）只返回 id / name / active / canDelete，
 * 不带预览图；而表盘 `.bin` 文件本身在 0x20 处内嵌预览位图。
 * 因此选中或安装 `.bin` 时把解出的预览按表盘 id 缓存到本机，
 * 手环表盘列表再按 id 匹配显示真实预览。
 */
object XiaomiWatchfacePreviewStore {
    private const val DIR = "watchface_previews"

    private fun dir(context: Context): File =
        File(context.filesDir, DIR).apply { if (!exists()) mkdirs() }

    private fun fileFor(context: Context, id: String): File? {
        // 表盘 id 是纯数字串，做一层白名单避免路径穿越
        if (id.isEmpty() || !id.all { it in '0'..'9' }) return null
        return File(dir(context), "$id.png")
    }

    fun save(context: Context, id: String, bitmap: Bitmap) {
        val target = fileFor(context, id) ?: return
        val tmp = File(target.parentFile, "$id.tmp")
        runCatching {
            tmp.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    fun load(context: Context, id: String): Bitmap? {
        val file = fileFor(context, id) ?: return null
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    fun delete(context: Context, id: String) {
        fileFor(context, id)?.delete()
    }
}
